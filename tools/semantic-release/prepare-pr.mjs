import assert from "node:assert/strict";
import { appendFile, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const repository = "amplitude/Amplitude-Kotlin";
const repositoryId = 448411338;
const repo = "/repos/" + repository;
const sha = /^[0-9a-f]{40}$/;
const commitFields = "oid tree { oid } parents(first: 2) { nodes { oid } } signature { isValid wasSignedByGitHub }";

async function github(path, { body, missing } = {}) {
  assert(process.env.GH_TOKEN, "A release PR token is required");
  const response = await fetch("https://api.github.com" + path, {
    method: body ? "POST" : "GET",
    headers: {
      Authorization: "Bearer " + process.env.GH_TOKEN,
      Accept: "application/vnd.github+json",
      "Content-Type": "application/json",
    },
    redirect: "error",
    signal: AbortSignal.timeout(30_000),
    body: JSON.stringify(body),
  });
  if (missing && response.status === 404) return undefined;
  assert(response.ok, "GitHub request failed with HTTP " + response.status);
  return response.json();
}

export async function prepareReleasePr({ api = github, draftDir, sourceSha, workflowSha, lane }) {
  const draft = JSON.parse(await readFile(join(draftDir, "plan.json"), "utf8"));
  assert(["analytics", "unified"].includes(lane), "Invalid release lane");
  const prefix = lane === "unified" ? "unified" : "";
  const files = ["gradle.properties", "CHANGELOG.md"].map((file) => join(prefix, file));
  assert(draft.schemaVersion === 1 && draft.repositoryId === repositoryId && draft.hasRelease === true &&
    draft.lane === lane && sha.test(sourceSha) && draft.sourceSha === sourceSha &&
    sha.test(workflowSha) && draft.prepareWorkflowSha === workflowSha && sha.test(draft.preparedTreeSha) &&
    /^\d+\.\d+\.\d+$/.test(draft.version) &&
    draft.tag === (lane === "unified" ? "unified-v" : "v") + draft.version, "Release draft does not match the request");
  assert.deepEqual(draft.files, files, "Release draft must contain only the version and changelog files");
  const additions = await Promise.all(files.map(async (path) => ({
    path,
    contents: (await readFile(join(draftDir, path))).toString("base64"),
  })));

  const branch = "release/" + draft.tag + "/" + sourceSha;
  const title = "chore(release): " + draft.tag;
  async function requireMainTip() {
    const main = await api(repo + "/branches/main");
    assert(main.protected === true && main.commit.sha === sourceSha, "Protected main has moved. Prepare from its current tip.");
  }

  await requireMainTip();
  const ref = await api(repo + "/git/ref/heads/" + branch, { missing: true });
  if (!ref) {
    await api(repo + "/git/refs", { body: { ref: "refs/heads/" + branch, sha: sourceSha } });
  }
  let commit;
  if (!ref || ref.object.sha === sourceSha) {
    const result = await api("/graphql", {
      body: {
        query: `mutation($input: CreateCommitOnBranchInput!) { createCommitOnBranch(input: $input) { commit { ${commitFields} } } }`,
        variables: {
          input: {
            branch: { repositoryNameWithOwner: repository, branchName: branch },
            expectedHeadOid: sourceSha,
            message: { headline: title },
            fileChanges: { additions },
          },
        },
      },
    });
    assert(!result.errors, "GitHub could not create the signed release commit");
    commit = result.data?.createCommitOnBranch?.commit;
  } else {
    const result = await api("/graphql", {
      body: {
        query: `query($oid: GitObjectID!) { repository(owner: "amplitude", name: "Amplitude-Kotlin") { object(oid: $oid) { ... on Commit { ${commitFields} } } } }`,
        variables: { oid: ref.object.sha },
      },
    });
    assert(!result.errors, "GitHub could not verify the existing release commit");
    commit = result.data?.repository?.object;
    assert.equal(commit?.oid, ref.object.sha, "Release branch does not match its commit");
  }
  const head = commit?.oid;
  assert(sha.test(head) && commit.signature?.isValid && commit.signature?.wasSignedByGitHub &&
    commit.tree.oid === draft.preparedTreeSha,
    "Release commit must be signed and match the planned tree");
  assert.deepEqual(commit.parents.nodes.map((parent) => parent.oid), [sourceSha], "Release commit has a different parent");

  await requireMainTip();
  const pulls = await api(repo + "/pulls?state=all&base=main&head=amplitude:" + encodeURIComponent(branch));
  assert(pulls.length <= 1, "Multiple release PRs use the same branch");
  const pr = pulls[0] ?? await api(repo + "/pulls", {
    body: {
      title, base: "main", head: branch, draft: true,
      body: "Update the version and changelog for " + draft.tag + ".\n\nSource commit: `" + sourceSha + "`.\n\n" +
        "Prepare marks this PR ready once its receipt is saved, so never mark it ready by hand. Merge it " +
        "as the next change on `main`. If prepare failed, start a new prepare run with the same source commit. " +
        "If `main` moved first, close this PR, delete its branch and prepare from the new commit.",
    },
  });
  assert(Number.isSafeInteger(pr.number) && pr.number > 0 && pr.state === "open" &&
    pr.base.ref === "main" && pr.base.repo.id === repositoryId &&
    pr.head.ref === branch && pr.head.sha === head && pr.head.repo.id === repositoryId,
    "Release PR is closed or does not match the prepared commit");
  return { ...draft, releasePr: pr.number, prHeadSha: head };
}

export async function markReleasePrReady({ api = github, releasePr, prHeadSha }) {
  assert(Number.isSafeInteger(releasePr) && releasePr > 0 && sha.test(prHeadSha), "Invalid release PR receipt");
  const pr = await api(repo + "/pulls/" + releasePr);
  assert(pr.state === "open", "Release PR is closed");
  assert.equal(pr.head.sha, prHeadSha, "Release PR head changed after preparation");
  if (!pr.draft) return;

  const result = await api("/graphql", {
    body: {
      query: "mutation($id: ID!) { markPullRequestReadyForReview(input: { pullRequestId: $id }) { pullRequest { isDraft } } }",
      variables: { id: pr.node_id },
    },
  });
  assert(!result.errors && result.data?.markPullRequestReadyForReview?.pullRequest?.isDraft === false,
    "GitHub could not mark the release PR ready for review");
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [, , commandOrDraftDir, planFile] = process.argv;
  if (commandOrDraftDir === "ready") {
    const { releasePr, prHeadSha } = JSON.parse(await readFile(planFile, "utf8"));
    await markReleasePrReady({ releasePr, prHeadSha });
  } else {
    const { SOURCE_SHA: sourceSha, WORKFLOW_SHA: workflowSha, LANE: lane, GITHUB_OUTPUT } = process.env;
    const plan = await prepareReleasePr({ draftDir: commandOrDraftDir, sourceSha, workflowSha, lane });
    await writeFile(planFile, JSON.stringify(plan));
    await appendFile(GITHUB_OUTPUT, `release_pr=${plan.releasePr}\n`);
  }
}
