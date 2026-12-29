import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { load } from "js-yaml";

import { planRelease } from "./publisher.mjs";

const workflowSha = "b".repeat(40);

function repository(t) {
  const cwd = mkdtempSync(join(tmpdir(), "release-plan-"));
  t.after(() => rmSync(cwd, { force: true, recursive: true }));
  const git = (...args) => execFileSync("git", ["-c", "core.hooksPath=/dev/null", ...args], {
    cwd, encoding: "utf8", env: { ...process.env, GIT_COMMITTER_DATE: "2024-01-01T00:00:00Z" },
  }).trim();
  const commit = (path, contents, message) => {
    writeFileSync(join(cwd, path), contents);
    git("add", ".");
    git("commit", "--no-gpg-sign", "--date=2024-01-01T00:00:00Z", "-qm", message);
    return git("rev-parse", "HEAD");
  };

  git("init", "-q", "-b", "main");
  git("config", "user.name", "Test");
  git("config", "user.email", "test@example.com");
  mkdirSync(join(cwd, "unified"));
  mkdirSync(join(cwd, "android"));
  writeFileSync(join(cwd, "CHANGELOG.md"), "Analytics history\n");
  writeFileSync(join(cwd, "unified/CHANGELOG.md"), "Unified history\n");
  writeFileSync(join(cwd, "gradle.properties"), "VERSION_NAME=1.10.0\n");
  commit("unified/gradle.properties", "VERSION_NAME=2.1.0\n", "chore: initial");
  git("tag", "v1.9.0");
  git("tag", "v1.10.0");
  git("tag", "unified-v2.1.0");
  return { cwd, git, commit };
}

test("previews independent versions and notes without changing source or refs", async (t) => {
  const { cwd, git, commit } = repository(t);
  const previous = git("rev-parse", "HEAD");
  commit("android/file", "change", "feat: analytics feature");
  git("tag", "v2.0.0-beta.1");
  const sourceSha = commit("unified/release-trigger", "1", "fix: wrapper change");
  git("checkout", "--detach", "-q", sourceSha);
  const before = git("show-ref", "--head");

  const analytics = await planRelease({ cwd, workflowSha, sourceSha, lane: "analytics" });
  assert.equal(analytics.sourceSha, sourceSha);
  assert.equal(analytics.tag, "v1.11.0");
  assert.match(analytics.notes.split("\n")[0], /\(2024-01-01\)$/);
  assert.match(analytics.notes, /analytics feature/);
  assert.doesNotMatch(analytics.notes, /wrapper change/);

  for (const [releaseType, version] of [["patch", "2.1.1"], ["minor", "2.2.0"], ["major", "3.0.0"]]) {
    const plan = await planRelease({ cwd, workflowSha, sourceSha, lane: "unified", releaseType });
    assert.equal(plan.tag, "unified-v" + version);
    assert.match(plan.notes, /wrapper change/);
    assert.doesNotMatch(plan.notes, /analytics feature/);
  }
  assert.equal(git("status", "--porcelain"), "");
  assert.equal(git("show-ref", "--head"), before);
  await assert.rejects(planRelease({ cwd, workflowSha, sourceSha: previous, lane: "analytics" }), /exact source SHA/);
});

test("skips unrelated, opted-out and fully reverted changes", async (t) => {
  const { cwd, commit, git } = repository(t);
  commit("android/file", "change", "feat: internal [skip release]");
  commit("unified/release-trigger", "1", "fix: wrapper");
  git("revert", "--no-edit", "HEAD");
  const sourceSha = commit("README.md", "docs", "feat: unrelated");
  const plan = await planRelease({ cwd, workflowSha, sourceSha, lane: "analytics" });
  assert.equal(plan.hasRelease, false);
  const unified = await planRelease({ cwd, workflowSha, sourceSha, lane: "unified", releaseType: "major" });
  assert.equal(unified.hasRelease, false);
});

test("honors configured breaking notes and fails on conflicting or missing release evidence", async (t) => {
  const { cwd, git, commit } = repository(t);
  const sourceSha = commit("android/file", "change", "fix: change\n\nBREAKING: new API");
  const input = { cwd, workflowSha, sourceSha, lane: "analytics" };
  assert.equal((await planRelease(input)).tag, "v2.0.0");
  const other = commit("README.md", "docs", "chore: unrelated");
  git("tag", "v2.0.0", other);
  git("checkout", "--detach", "-q", sourceSha);
  await assert.rejects(planRelease(input), /already exists/);
  git("tag", "-d", "v1.10.0");
  await assert.rejects(planRelease(input), /VERSION_NAME/);
});

test("rejects refs, abbreviated SHAs and invalid lane or bump combinations", async (t) => {
  const { cwd, git } = repository(t);
  const sourceSha = git("rev-parse", "HEAD");
  for (const sha of ["main", sourceSha.slice(0, 8), "HEAD"]) {
    await assert.rejects(planRelease({ cwd, workflowSha, sourceSha: sha, lane: "analytics" }), /exact source SHA/);
  }
  for (const [lane, releaseType] of [["other", "auto"], ["analytics", "major"], ["unified", "auto"]]) {
    await assert.rejects(planRelease({ cwd, workflowSha, sourceSha, lane, releaseType }), /Analytics requires/);
  }
});

function workflow(name) {
  const file = new URL("../../.github/workflows/" + name + ".yml", import.meta.url);
  return load(readFileSync(file, "utf8"));
}

test("requires the exact protected main tip before starting either lane", () => {
  const { jobs } = workflow("publisher-plan");
  const sha = "a".repeat(40);
  const branch = { name: "main", protected: true, commit: { sha } };
  const validate = (payload, inputs = {}) => {
    const { status } = spawnSync("bash", [
      "-eo", "pipefail", "-c", "curl() { cat; }\n" + jobs.validate.steps[0].run,
    ], {
      input: JSON.stringify(payload),
      env: { PATH: process.env.PATH, LANE: "analytics", RELEASE_TYPE: "auto",
        SOURCE_SHA: sha, WORKFLOW_SHA: "b".repeat(40), ...inputs },
    });
    return status === 0;
  };
  assert.ok(validate(branch));
  assert.ok(validate(branch, { LANE: "unified", RELEASE_TYPE: "minor" }));
  assert.ok(!validate({ ...branch, protected: false }));
  assert.ok(!validate({ ...branch, name: "beta" }));
  assert.ok(!validate(branch, { SOURCE_SHA: "c".repeat(40) }));
  assert.ok(!validate(branch, { WORKFLOW_SHA: "main" }));
  assert.ok(!validate(branch, { LANE: "unified" }));
  assert.equal(jobs.test.needs, "validate");
  assert.equal(jobs.plan.needs, "test");
  assert.equal(jobs.unified.needs, "plan");
  assert.equal(jobs.unified.steps.at(-1).env.VERSION, "${{ needs.plan.outputs.version }}");
});

test("checks out the approved source throughout release CI without persisting credentials", () => {
  const { jobs, permissions } = workflow("publisher-plan");
  const ci = workflow("pull-request-test");
  assert.deepEqual(permissions, {});
  assert.equal(jobs.plan.steps[0].with.ref, "${{ job.workflow_sha }}");
  assert.equal(jobs.plan.steps.find(({ id }) => id === "preview").env.WORKFLOW_SHA, "${{ job.workflow_sha }}");
  assert.equal(ci.on.workflow_call.inputs.source_sha.default, "");
  assert.equal(jobs.test.with.source_sha, "${{ inputs.source_sha }}");
  for (const job of [jobs.unified, jobs.plan, ci.jobs.build, ci.jobs["test-and-lint"]]) {
    const checkout = job.steps.find((step) => step.uses?.startsWith("actions/checkout") && step.with.path !== "tooling");
    assert.match(checkout.with.repository, /amplitude\/Amplitude-Kotlin/);
    assert.equal(checkout.with.ref, "${{ inputs.source_sha }}");
    assert.equal(checkout.with["persist-credentials"], false);
  }
});

test("keeps credentials out of the preview and uses the draft only after its checks pass", () => {
  const plan = workflow("publisher-plan");
  const prepare = workflow("publisher-prepare");
  assert.deepEqual(prepare.permissions, {});
  assert.equal(plan.on.workflow_call.inputs.export_draft.default, false);
  assert.match(plan.jobs.plan.steps.find(({ id }) => id === "draft").if, /inputs.export_draft &&/);
  assert.equal(prepare.jobs.draft.with.export_draft, true);
  assert.equal(prepare.jobs.prepare.needs, "draft");
  assert.deepEqual(prepare.jobs.prepare.permissions, { "id-token": "write" });
  const download = prepare.jobs.prepare.steps.find((step) => step.uses?.startsWith("actions/download-artifact"));
  assert.equal(download.with["artifact-ids"], "${{ needs.draft.outputs.draft_artifact_id }}");
  assert.equal(download.with["merge-multiple"], true);
});

for (const lane of ["analytics", "unified"]) {
  test(lane + " draft matches the exact version and changelog tree", async (t) => {
    const { cwd, git, commit } = repository(t);
    const draftDir = mkdtempSync(join(tmpdir(), "release-edits-"));
    t.after(() => rmSync(draftDir, { force: true, recursive: true }));
    const unified = lane === "unified";
    const directory = unified ? "unified/" : "";
    const version = unified ? "2.1.1" : "1.10.1";
    const history = unified ? "Unified history" : "Analytics history";
    const sourceSha = commit(unified ? "unified/file" : "android/file", "change", "fix: release me");
    const sourceTree = git("write-tree");
    const plan = await planRelease({ cwd, lane, sourceSha, workflowSha, draftDir, releaseType: unified ? "patch" : "auto" });
    assert.equal(plan.schemaVersion, 1);
    assert.equal(plan.repositoryId, 448411338);
    assert.equal(plan.prepareWorkflowSha, workflowSha);
    assert.equal(plan.version, version);
    assert.deepEqual(plan.files, [directory + "gradle.properties", directory + "CHANGELOG.md"]);
    assert.equal(git("write-tree"), sourceTree);
    assert.equal(git("status", "--porcelain"), "");
    assert.equal(readFileSync(join(draftDir, directory, "gradle.properties"), "utf8"), "VERSION_NAME=" + version + "\n");
    assert.equal(readFileSync(join(draftDir, directory, "CHANGELOG.md"), "utf8"), plan.notes.trim() + "\n\n" + history + "\n");
    writeFileSync(join(cwd, directory, "gradle.properties"), "VERSION_NAME=" + version + "\n");
    writeFileSync(join(cwd, directory, "CHANGELOG.md"), plan.notes.trim() + "\n\n" + history + "\n");
    git("add", ".");
    assert.equal(git("write-tree"), plan.preparedTreeSha);
  });
}

test("rejects a shallow source even if the latest release tag is reachable", async (t) => {
  const { cwd, git, commit } = repository(t);
  commit("README", "older change", "docs: initial");
  git("tag", "-f", "v1.10.0");
  const sourceSha = commit("android/file", "change", "fix: patch");
  const shallow = mkdtempSync(join(tmpdir(), "shallow-plan-"));
  t.after(() => rmSync(shallow, { force: true, recursive: true }));
  git("clone", "--quiet", "--depth=2", "--no-local", cwd, shallow);
  await assert.rejects(planRelease({ cwd: shallow, lane: "analytics", sourceSha, workflowSha }), /full source history/);
});

test("rejects symlinks and mutable workflow references", async (t) => {
  const { cwd, git, commit } = repository(t);
  const target = join(cwd, "other");
  writeFileSync(target, "untouched");
  rmSync(join(cwd, "CHANGELOG.md"));
  symlinkSync(target, join(cwd, "CHANGELOG.md"));
  const sourceSha = commit("android/file", "change", "fix: patch");
  const input = { cwd, lane: "analytics", sourceSha, workflowSha };
  await assert.rejects(planRelease({ ...input, workflowSha: "main" }), /full workflow SHA/);
  await assert.rejects(planRelease(input), /regular version and changelog/);
  assert.equal(readFileSync(target, "utf8"), "untouched");
  assert.equal(git("status", "--porcelain"), "");
});


test("requires a receipt status from the trusted app on the release PR head", () => {
  const ci = workflow("pull-request-test");
  const prepare = workflow("publisher-prepare").jobs.prepare;
  assert.match(prepare.if, /github.run_attempt == '1'/);
  const status = prepare.steps.at(-1);
  assert.equal(status.env.PR_HEAD, "${{ steps.release.outputs.pr_head }}");
  assert.match(status.run, /context=kotlin-release-prepared/);
  assert.match(prepare.steps.at(-2).uses, /^actions\/upload-artifact@/);
  const gate = ci.jobs.build.steps.find((step) => step.name?.startsWith("Require the trusted prepare receipt"));
  assert.equal(gate.env.PR_HEAD, "${{ github.event.pull_request.head.sha }}");
  const env = { PATH: process.env.PATH, PR_HEAD: "a".repeat(40), PREPARE_BOT_ID: "2" };
  const check = (id, state) => spawnSync("bash", ["-eo", "pipefail", "-c", 'response=$(cat); gh() { printf "%s" "$response"; }; sleep() { :; };\n' + gate.run], {
    env, input: JSON.stringify([{ context: "kotlin-release-prepared", creator: { id }, state }]),
  }).status;
  assert.equal(check(2, "success"), 0);
  assert.equal(check(3, "success"), 1);
  assert.equal(check(2, "pending"), 1);
});

test("the prepare token policy trusts only the prepare job's environment", () => {
  const file = new URL("../../.github/chainguard/sdk-publisher-amplitude-kotlin-prepare.sts.yaml", import.meta.url);
  const policy = load(readFileSync(file, "utf8"));
  const { environment } = workflow("publisher-prepare").jobs.prepare;
  assert.ok(policy.subject.endsWith(":environment:" + environment));
  assert.deepEqual(policy.permissions, { contents: "write", pull_requests: "write", statuses: "write" });
});
