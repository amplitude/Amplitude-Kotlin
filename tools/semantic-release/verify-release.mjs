import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { appendFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const repository = "amplitude/Amplitude-Kotlin";
const repositoryId = 448411338;
const archiveLimits = { maxBuffer: 256 * 1024, timeout: 30000 };
const sha = (value) => typeof value === "string" && /^(?!0{40})[a-f0-9]{40}$/.test(value);
function id(value) {
  assert(/^[1-9]\d*$/.test(value) && Number.isSafeInteger(Number(value)), "Expected a positive GitHub ID");
  return Number(value);
}

function readPlan(artifact) {
  const bytes = execFileSync("gh", ["api", "repos/" + process.env.GITHUB_REPOSITORY +
    "/actions/artifacts/" + id(artifact.id) + "/zip"], archiveLimits);
  return parsePlan(artifact, bytes, process.env.RUNNER_TEMP);
}

export function parsePlan(artifact, bytes, directory) {
  assert.equal(artifact.digest, "sha256:" + createHash("sha256").update(bytes).digest("hex"));
  const zip = join(directory, "plan.zip");
  writeFileSync(zip, bytes, { flag: "wx" });
  const unzip = (...args) => execFileSync("unzip", args, { ...archiveLimits, encoding: "utf8", env: {} });
  assert.equal(unzip("-Z1", zip), "release-plan.json\n");
  return JSON.parse(unzip("-p", zip, "release-plan.json"));
}

async function github(repo, path) {
  const response = await fetch("https://api.github.com/repos/" + repo + path, {
    headers: repo === repository ? {} : { Authorization: "Bearer " + process.env.GH_TOKEN },
    redirect: "error", signal: AbortSignal.timeout(30000),
  });
  assert(response.ok, "GitHub read failed: " + response.status);
  return response.json();
}

export async function verifyRelease(env, api = github, download = readPlan) {
  const { GITHUB_REPOSITORY: caller, WORKFLOW_SHA: pin, LANE: lane, MERGE_SHA: mergeSha } = env;
  const releasePr = id(env.RELEASE_PR);
  const prepareRunId = id(env.PREPARE_RUN_ID);
  const unified = lane === "unified";
  const prefix = unified ? "unified-v" : "v";
  assert(sha(env.GITHUB_SHA) && sha(pin) && sha(mergeSha) && (unified || lane === "analytics"), "Invalid release request");
  const path = "/actions/runs/" + prepareRunId;
  const run = await api(caller, path + "/attempts/1");
  const callerId = id(env.GITHUB_REPOSITORY_ID);
  assert(run.id === prepareRunId && run.repository.id === callerId && run.head_repository.id === callerId &&
    run.workflow_id === id(env.PREPARE_WORKFLOW_ID) && run.event === "workflow_dispatch" &&
    run.head_branch === "main" && sha(run.head_sha) && run.actor.type === "User" &&
    run.triggering_actor.id === id(run.actor.id) && run.run_attempt === 1 &&
    run.status === "completed" && run.conclusion === "success", "Unauthorized prepare run");
  assert(run.referenced_workflows.some((ref) => ref.sha === pin &&
    ref.path === repository + "/.github/workflows/publisher-prepare.yml@" + pin), "Unexpected prepare pin");

  const name = "release-plan-" + repositoryId + "-" + releasePr;
  const listing = await api(caller, path + "/artifacts?name=" + name);
  const [artifact] = listing.artifacts;
  const created = Date.parse(artifact?.created_at);
  assert(listing.total_count === 1 && artifact?.name === name && artifact.expired === false &&
    artifact.workflow_run.repository_id === callerId && artifact.workflow_run.head_repository_id === callerId &&
    artifact.workflow_run.head_branch === "main" && artifact.workflow_run.id === prepareRunId &&
    artifact.workflow_run.head_sha === run.head_sha &&
    created >= Date.parse(run.run_started_at) && created <= Date.parse(run.updated_at), "Invalid prepare artifact");
  const plan = await download(artifact);
  const { sourceSha, preparedTreeSha, prHeadSha, tag, version } = plan;
  assert(plan.schemaVersion === 1 && plan.repositoryId === repositoryId && plan.hasRelease === true &&
    plan.releasePr === releasePr && plan.lane === lane && plan.prepareWorkflowSha === pin &&
    sha(sourceSha) && sha(preparedTreeSha) && sha(prHeadSha) && typeof version === "string" &&
    /^(0|[1-9]\d*)(\.(0|[1-9]\d*)){2}$/.test(version) && tag === prefix + version && plan.previousTag.startsWith(prefix),
    "Mismatched release plan");
  const files = ["gradle.properties", "CHANGELOG.md"].map((file) => unified ? "unified/" + file : file);
  assert.deepEqual(plan.files, files);

  const read = (url) => api(repository, url);
  const pr = await read("/pulls/" + releasePr);
  const merged = Date.parse(pr.merged_at);
  assert(pr.number === releasePr && pr.state === "closed" && pr.merged === true && merged >= created &&
    pr.base.repo.id === repositoryId && pr.head.repo.id === repositoryId && pr.base.ref === "main" &&
    pr.head.ref === "release/" + tag + "/" + sourceSha && pr.head.sha === prHeadSha &&
    pr.merge_commit_sha === mergeSha, "Unexpected merged release PR");
  const main = await read("/branches/main");
  assert(main.name === "main" && main.protected === true && sha(main.commit.sha), "Expected protected main");
  if (main.commit.sha !== mergeSha) {
    const comparison = await read("/compare/" + mergeSha + "..." + main.commit.sha + "?per_page=1");
    assert(comparison.status === "ahead" && comparison.merge_base_commit.sha === mergeSha, "Merge not on main");
  }
  const commit = await read("/commits/" + mergeSha);
  assert(commit.sha === mergeSha && commit.commit.tree.sha === preparedTreeSha, "Unexpected release tree");
  assert.deepEqual(commit.parents.map((parent) => parent.sha), [sourceSha]);
  assert.deepEqual(commit.files.map((file) => file.filename).sort(), files.toSorted());
  assert(commit.files.every((file) => file.status === "modified"), "Unexpected release edits");
  async function contents(file, ref) {
    const blob = await read("/contents/" + file + "?ref=" + ref);
    assert(blob.encoding === "base64" && blob.content, "Missing release content");
    return Buffer.from(blob.content, "base64").toString("utf8");
  }
  const properties = await contents(files[0], sourceSha);
  const oldVersion = "VERSION_NAME=" + plan.previousTag.slice(prefix.length);
  assert.deepEqual(properties.match(/^VERSION_NAME=.*$/gm), [oldVersion]);
  assert(await contents(files[0], mergeSha) === properties.replace(/^VERSION_NAME=.*$/m, "VERSION_NAME=" + version),
    "Unexpected version edit");
  const previous = (await contents(files[1], sourceSha)).trim();
  const notes = plan.notes.trim();
  assert(notes && await contents(files[1], mergeSha) === notes + "\n\n" + previous + "\n",
    "Unexpected changelog edit");

  const reviewers = env.REVIEWER_IDS.split(",").map((value) => id(value.trim()));
  const reviews = await read("/pulls/" + releasePr + "/reviews?per_page=100");
  const decisions = new Map();
  assert(reviews.length < 100, "Review history may be incomplete");
  for (const review of reviews) {
    if (review.commit_id !== prHeadSha || !(Date.parse(review.submitted_at) <= merged) ||
        review.user.type !== "User" || review.user.id === pr.user.id || !reviewers.includes(review.user.id)) continue;
    if (["APPROVED", "CHANGES_REQUESTED", "DISMISSED"].includes(review.state)) {
      decisions.set(review.user.id, review.state);
    }
  }
  const approved = [...decisions].some(([user, state]) => state === "APPROVED" && user !== run.actor.id);
  assert(approved && ![...decisions.values()].includes("CHANGES_REQUESTED"), "Missing release approval");
  return { repositoryId, lane, releasePr, prepareRunId, sourceSha, preparedTreeSha, prHeadSha, mergeSha,
    tag, version, notes, workflowSha: pin, callerId, callerSha: env.GITHUB_SHA, runId: id(env.GITHUB_RUN_ID) };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const release = await verifyRelease(process.env);
  appendFileSync(process.env.GITHUB_OUTPUT, "release=" + JSON.stringify(release) + "\n");
}
