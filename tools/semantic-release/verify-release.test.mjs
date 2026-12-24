import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { parsePlan, verifyRelease } from "./verify-release.mjs";

const sdk = "amplitude/Amplitude-Kotlin";
const caller = "example/caller";
const repositoryId = 448411338;
const sourceSha = "a".repeat(40);
const prHeadSha = "b".repeat(40);
const preparedTreeSha = "c".repeat(40);
const mergeSha = "d".repeat(40);
const pin = "e".repeat(40);
const later = "f".repeat(40);
const at = (minute) => "2026-01-01T12:0" + minute + ":00Z";

function fixture(lane = "analytics") {
  const env = {
    GITHUB_REPOSITORY: caller, GITHUB_REPOSITORY_ID: "11", GITHUB_RUN_ID: "12", GITHUB_SHA: later,
    LANE: lane, WORKFLOW_SHA: pin, MERGE_SHA: mergeSha, PREPARE_RUN_ID: "13", RELEASE_PR: "14",
    PREPARE_WORKFLOW_ID: "15", REVIEWER_IDS: "16, 17",
  };
  const run = {
    id: 13, repository: { id: 11 }, head_repository: { id: 11 }, workflow_id: 15, event: "workflow_dispatch",
    actor: { type: "User", id: 18 }, triggering_actor: { id: 18 }, head_branch: "main", head_sha: sourceSha,
    status: "completed", conclusion: "success", run_attempt: 1, run_started_at: at(1), updated_at: at(3),
    referenced_workflows: [{ sha: pin, path: sdk + "/.github/workflows/publisher-prepare.yml@" + pin }],
  };
  const artifact = {
    name: "release-plan-448411338-14", id: 19, expired: false, created_at: at(2),
    workflow_run: { repository_id: 11, head_repository_id: 11, head_branch: "main", id: 13, head_sha: sourceSha },
  };
  const listing = { artifacts: [artifact], total_count: 1 };
  const prefix = lane === "analytics" ? "v" : "unified-v";
  const files = ["gradle.properties", "CHANGELOG.md"].map((file) => lane === "analytics" ? file : "unified/" + file);
  const plan = {
    schemaVersion: 1, repositoryId, sourceSha, preparedTreeSha, prHeadSha, prepareWorkflowSha: pin,
    releasePr: 14, lane, files, hasRelease: true, type: "minor", version: "1.2.0", tag: prefix + "1.2.0",
    previousTag: prefix + "1.1.0", notes: "## 1.2.0\n\nFeature\n",
  };
  const pr = {
    number: 14, state: "closed", merged: true, merged_at: at(5), merge_commit_sha: mergeSha, user: { id: 20 },
    base: { repo: { id: repositoryId }, ref: "main" },
    head: { repo: { id: repositoryId }, ref: "release/" + plan.tag + "/" + sourceSha, sha: prHeadSha },
  };
  const main = { name: "main", protected: true, commit: { sha: mergeSha } };
  const compare = { status: "ahead", merge_base_commit: { sha: mergeSha } };
  const commit = {
    sha: mergeSha, commit: { tree: { sha: preparedTreeSha } }, parents: [{ sha: sourceSha }],
    files: files.map((filename) => ({ filename, status: "modified" })).reverse(),
  };
  const review = { commit_id: prHeadSha, submitted_at: at(4), state: "APPROVED", user: { type: "User", id: 16 } };
  const reviews = [review];
  const edits = ["VERSION_NAME=1.2.0\nother=true\n", "## 1.2.0\n\nFeature\n\nHistory\n"];
  const original = ["VERSION_NAME=1.1.0\nother=true\n", "History\n"];
  function api(repo, path) {
    if (repo === caller) {
      if (path === "/actions/runs/13/attempts/1") return run;
      if (path === "/actions/runs/13/artifacts?name=release-plan-448411338-14") return listing;
    }
    assert.equal(repo, sdk);
    if (path === "/pulls/14") return pr;
    if (path === "/pulls/14/reviews?per_page=100") return reviews;
    if (path === "/branches/main") return main;
    if (path === "/compare/" + mergeSha + "..." + later + "?per_page=1") return compare;
    if (path === "/commits/" + mergeSha) return commit;
    for (const [index, file] of files.entries()) {
      for (const [ref, contents] of [[sourceSha, original], [mergeSha, edits]]) {
        if (path === "/contents/" + file + "?ref=" + ref) {
          return { encoding: "base64", content: Buffer.from(contents[index]).toString("base64") };
        }
      }
    }
    assert.fail("Unexpected read " + path);
  }
  const verify = () => verifyRelease(env, api, (entry) => {
    assert.equal(entry, artifact);
    return plan;
  });
  return { verify, env, api, run, listing, artifact, plan, pr, main, compare, commit, edits, reviews, review };
}

for (const lane of ["analytics", "unified"]) {
  test("returns only verified " + lane + " evidence even after main advances", async () => {
    const { verify, main, plan, review } = fixture(lane);
    review.submitted_at = at(0); // A reused signed head can already have a review.
    const release = await verify();
    assert.deepEqual(release, {
      repositoryId, lane, sourceSha, preparedTreeSha, prHeadSha, mergeSha, workflowSha: pin, releasePr: 14,
      prepareRunId: 13, callerId: 11, callerSha: later, runId: 12, version: "1.2.0", tag: plan.tag, notes: plan.notes.trim(),
    });
    main.commit.sha = later;
    assert.deepEqual(await verify(), release);
  });
}

const invalid = {
  "untrusted request": {
    "env.LANE": "other", "env.MERGE_SHA": "main", "env.WORKFLOW_SHA": "0".repeat(40),
    "env.RELEASE_PR": "014", "env.PREPARE_RUN_ID": "1e3", "env.PREPARE_WORKFLOW_ID": "",
    "env.REVIEWER_IDS": "", "env.GITHUB_RUN_ID": "9007199254740992",
  },
  "unauthorized prepare": {
    "run.id": 21, "run.repository.id": 21, "run.head_repository.id": 21, "run.actor.type": "Bot",
    "run.triggering_actor.id": 21, "run.event": "push", "run.workflow_id": 21, "run.head_branch": "topic",
    "run.run_attempt": 2, "run.conclusion": "failure", "run.status": "pending",
    "run.referenced_workflows.0.sha": later, "run.referenced_workflows.0.path": sdk + "/other@" + pin,
  },
  "wrong artifact": {
    "listing.total_count": 2, "artifact.name": "other", "artifact.expired": true, "artifact.created_at": at(4),
    "artifact.workflow_run.id": 21, "artifact.workflow_run.head_sha": later, "artifact.workflow_run.repository_id": 21,
    "run.run_started_at": at(3),
  },
  "unrelated plan": {
    "plan.repositoryId": 21, "plan.schemaVersion": 2, "plan.releasePr": 21, "plan.lane": "unified",
    "plan.prepareWorkflowSha": later, "plan.hasRelease": false, "plan.tag": "unified-v1.2.0",
    "plan.version": "1.2.0-beta", "plan.files": ["other"], "plan.previousTag": "v1.0.0", "plan.notes": "unrelated",
  },
  "different merge": {
    "pr.head.sha": later, "pr.head.ref": "other", "pr.base.ref": "beta", "pr.base.repo.id": 21,
    "pr.head.repo.id": 21, "pr.merged": false, "pr.merge_commit_sha": later, "pr.merged_at": at(1),
    "main.protected": false, "commit.commit.tree.sha": later, "commit.parents.0.sha": later,
    "commit.parents.1": { sha: later }, "commit.files.0.status": "renamed", "commit.files.0.filename": "build.gradle.kts",
    "edits.0": "VERSION_NAME=1.2.0\nother=false\n", "edits.1": "History\n",
  },
  "missing independent approval": {
    "review.commit_id": later, "review.submitted_at": at(6), "review.state": "DISMISSED",
    "review.user.type": "Bot", "review.user.id": 21, "pr.user.id": 16, "env.REVIEWER_IDS": "116",
  },
};
for (const [reason, cases] of Object.entries(invalid)) {
  test("rejects " + reason, async () => {
    for (const [path, value] of Object.entries(cases)) {
      const context = fixture();
      const keys = path.split(".");
      const field = keys.pop();
      keys.reduce((object, key) => object[key], context)[field] = value;
      await assert.rejects(context.verify(), undefined, path);
    }
  });
}

test("rejects a detached merge and later blocking reviews", async () => {
  const { verify, main, compare, review, reviews } = fixture();
  main.commit.sha = later;
  compare.merge_base_commit.sha = sourceSha;
  await assert.rejects(verify(), /not on main/);
  main.commit.sha = mergeSha;
  review.submitted_at = "invalid";
  await assert.rejects(verify(), /approval/);
  review.submitted_at = at(3);
  reviews.push({ ...review, state: "CHANGES_REQUESTED", submitted_at: at(4) });
  await assert.rejects(verify(), /approval/);
  reviews.push({ ...review, submitted_at: at(4) });
  await verify();
  reviews.push(...Array(97).fill(review));
  await assert.rejects(verify(), /incomplete/);
});

test("rejects approval by the user who prepared the release", async () => {
  const { verify, review, env } = fixture();
  review.user.id = 18;
  env.REVIEWER_IDS = "16, 18";
  await assert.rejects(verify(), /approval/);
  review.user.id = 16;
  await verify();
});

test("counts blocking reviews from the prepare actor without counting their approval", async () => {
  const { verify, review, reviews, env } = fixture();
  env.REVIEWER_IDS = "16, 17, 18";
  reviews.push({ ...review, user: { type: "User", id: 18 }, state: "CHANGES_REQUESTED", submitted_at: at(4) });
  await assert.rejects(verify(), /approval/);
  reviews.push({ ...review, user: { type: "User", id: 18 }, submitted_at: at(4) });
  await verify();
});

test("accepts only a digest-matched, bounded single-file plan archive", async (t) => {
  const { plan } = fixture();
  const cwd = mkdtempSync(join(tmpdir(), "plan-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  function archive(...files) {
    const bytes = execFileSync("zip", ["-q", "-", ...files], { cwd });
    const digest = "sha256:" + createHash("sha256").update(bytes).digest("hex");
    return (expected = digest) => parsePlan({ digest: expected }, bytes, cwd);
  }
  writeFileSync(join(cwd, "release-plan.json"), JSON.stringify(plan));
  const parse = archive("release-plan.json");
  assert.throws(() => parse("sha256:wrong"), /equal/);
  assert.deepEqual(parse(), plan);
  rmSync(join(cwd, "plan.zip"));
  writeFileSync(join(cwd, "extra"), "unexpected");
  assert.throws(archive("release-plan.json", "extra"), /equal/);
  rmSync(join(cwd, "plan.zip"));
  writeFileSync(join(cwd, "release-plan.json"), JSON.stringify({ ...plan, notes: "a".repeat(300000) }));
  assert.throws(archive("release-plan.json"), /ENOBUFS/);
});
