import assert from "node:assert/strict";
import { mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { markReleasePrReady, prepareReleasePr } from "./prepare-pr.mjs";

const repositoryId = 448411338;
const sourceSha = "a".repeat(40);
const workflowSha = "b".repeat(40);
const tree = "c".repeat(40);
const head = "d".repeat(40);

async function fixture(t, lane = "analytics") {
  const draftDir = await mkdtemp(join(tmpdir(), "prepare-pr-"));
  t.after(() => rm(draftDir, { recursive: true, force: true }));
  const unified = lane === "unified";
  const prefix = unified ? "unified/" : "";
  const tag = prefix ? "unified-v1.2.3" : "v1.2.3";
  const files = [prefix + "gradle.properties", prefix + "CHANGELOG.md"];
  const draft = {
    schemaVersion: 1, repositoryId, sourceSha, prepareWorkflowSha: workflowSha, lane, hasRelease: true,
    preparedTreeSha: tree, version: "1.2.3", tag, files,
  };
  const save = (fields = {}) => writeFile(join(draftDir, "plan.json"), JSON.stringify({ ...draft, ...fields }));
  await save();
  if (unified) await mkdir(join(draftDir, "unified"));
  await writeFile(join(draftDir, files[0]), "VERSION_NAME=1.2.3\n");
  await writeFile(join(draftDir, files[1]), "# Release notes\n");

  const repo = { id: repositoryId };
  const branch = "release/" + tag + "/" + sourceSha;
  const state = {
    main: { protected: true, commit: { sha: sourceSha } },
    ref: undefined,
    commit: {
      oid: head,
      tree: { oid: tree },
      parents: { nodes: [{ oid: sourceSha }] },
      signature: { isValid: true, wasSignedByGitHub: true },
    },
    pr: {
      number: 123, node_id: "PR_123", state: "open", draft: true,
      base: { ref: "main", repo }, head: { ref: branch, sha: head, repo },
    },
    pulls: [],
  };

  const writes = [];
  const api = async (path, { body } = {}) => {
    if (path.endsWith("/branches/main")) return state.main;
    if (path.endsWith("/git/ref/heads/" + branch)) {
      return state.ref && { object: { sha: state.ref } };
    }
    if (path.endsWith("/git/refs")) {
      writes.push("branch");
      assert.deepEqual(body, { ref: "refs/heads/" + branch, sha: sourceSha });
      state.ref = sourceSha;
      return {};
    }
    if (path === "/graphql") {
      if (body.query.includes("markPullRequestReadyForReview")) {
        writes.push("ready");
        assert.deepEqual(body.variables, { id: state.pr.node_id });
        state.pr.draft = false;
        return { data: { markPullRequestReadyForReview: { pullRequest: { isDraft: false } } } };
      }
      assert.match(body.query, /wasSignedByGitHub/);
      if (body.variables.oid) {
        assert.equal(body.variables.oid, state.ref);
        return { data: { repository: { object: state.commit } } };
      }
      writes.push("commit");
      const { expectedHeadOid, fileChanges } = body.variables.input;
      assert.equal(expectedHeadOid, sourceSha);
      assert.deepEqual(fileChanges.additions.map(({ path }) => path), files);
      assert.deepEqual(fileChanges.additions.map(({ contents }) => Buffer.from(contents, "base64").toString()),
        ["VERSION_NAME=1.2.3\n", "# Release notes\n"]);
      state.ref = head;
      return { data: { createCommitOnBranch: { commit: state.commit } } };
    }
    if (path.includes("/pulls?")) return state.pulls;
    if (path.endsWith("/pulls/123")) return state.pr;
    if (path.endsWith("/pulls")) {
      writes.push("pr");
      assert.equal(body.head, branch);
      assert.equal(body.base, "main");
      assert.equal(body.draft, true);
      assert.match(body.title, new RegExp(tag + "$"));
      assert.match(body.body, /never mark it ready by hand/);
      state.pulls.push(state.pr);
      return state.pr;
    }
    assert.fail("Unexpected API request " + path);
  };
  return { options: { api, draftDir, sourceSha, workflowSha, lane }, save, state, writes };
}

for (const lane of ["analytics", "unified"]) {
  test(lane + " prepares a signed release PR and reuses it on retry", async (t) => {
    const { options, writes } = await fixture(t, lane);
    const first = await prepareReleasePr(options);
    const second = await prepareReleasePr(options);
    assert.deepEqual(writes, ["branch", "commit", "pr"]);
    assert.deepEqual(first, second);
    assert.equal(first.releasePr, 123);
    assert.equal(first.prHeadSha, head);
    assert.equal(first.preparedTreeSha, tree);
  });
}

test("recovers a branch reserved before the signed commit was created", async (t) => {
  const { options, state, writes } = await fixture(t);
  state.ref = sourceSha;
  await prepareReleasePr(options);
  assert.deepEqual(writes, ["commit", "pr"]);
});

test("rejects a stale source and a draft with extra paths before any writes", async (t) => {
  const { options, save, state, writes } = await fixture(t);
  state.main.commit.sha = head;
  await assert.rejects(prepareReleasePr(options), /Protected main has moved/);
  await save({ files: ["gradle.properties", "CHANGELOG.md", ".github/workflows/release.yml"] });
  await assert.rejects(prepareReleasePr(options), /only the version and changelog files/);
  assert.deepEqual(writes, []);
});

test("does not open a PR for an unsigned, mismatched, or unrelated commit", async (t) => {
  const { options, state, writes } = await fixture(t);
  state.ref = head;
  state.commit.signature.wasSignedByGitHub = false;
  await assert.rejects(prepareReleasePr(options), /must be signed/);
  state.commit.signature.wasSignedByGitHub = true;
  state.commit.tree.oid = head;
  await assert.rejects(prepareReleasePr(options), /planned tree/);
  state.commit.tree.oid = tree;
  state.commit.parents.nodes[0].oid = head;
  await assert.rejects(prepareReleasePr(options), /different parent/);
  assert.deepEqual(writes, []);
});

test("refuses to adopt an existing closed or mismatched release PR", async (t) => {
  const { options, state, writes } = await fixture(t);
  state.ref = head;
  state.pulls.push({ ...state.pr, state: "closed" });
  await assert.rejects(prepareReleasePr(options), /Release PR is closed/);
  assert.deepEqual(writes, []);
});

test("marks a reused draft PR ready and leaves an already-ready PR alone", async (t) => {
  const { options, state, writes } = await fixture(t);
  state.ref = head;
  state.pulls.push(state.pr);
  const plan = await prepareReleasePr(options);
  assert.equal(state.pr.draft, true);
  assert.deepEqual(writes, []);

  const ready = { api: options.api, releasePr: plan.releasePr, prHeadSha: plan.prHeadSha };
  await markReleasePrReady(ready);
  assert.equal(state.pr.draft, false);
  assert.deepEqual(await prepareReleasePr(options), plan);
  await markReleasePrReady(ready);
  assert.deepEqual(writes, ["ready"]);
});

test("refuses to mark a release PR ready after its head changes", async (t) => {
  const { options, state, writes } = await fixture(t);
  state.pr.head.sha = sourceSha;
  await assert.rejects(
    markReleasePrReady({ api: options.api, releasePr: 123, prHeadSha: head }),
    /Release PR head changed/,
  );
  assert.deepEqual(writes, []);
});

test("refuses to mark a closed release PR ready", async (t) => {
  const { options, state, writes } = await fixture(t);
  state.pr.state = "closed";
  await assert.rejects(
    markReleasePrReady({ api: options.api, releasePr: 123, prHeadSha: head }),
    /Release PR is closed/,
  );
  assert.deepEqual(writes, []);
});
