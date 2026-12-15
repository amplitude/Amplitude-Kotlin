import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { load } from "js-yaml";

import { planRelease } from "./publisher.mjs";

function repository(t) {
  const cwd = mkdtempSync(join(tmpdir(), "release-plan-"));
  t.after(() => rmSync(cwd, { force: true, recursive: true }));
  const git = (...args) => execFileSync("git", ["-c", "core.hooksPath=/dev/null", ...args], {
    cwd, encoding: "utf8",
  }).trim();
  const commit = (path, contents, message) => {
    writeFileSync(join(cwd, path), contents);
    git("add", ".");
    git("commit", "--no-gpg-sign", "-qm", message);
    return git("rev-parse", "HEAD");
  };

  git("init", "-q", "-b", "main");
  git("config", "user.name", "Test");
  git("config", "user.email", "test@example.com");
  mkdirSync(join(cwd, "unified"));
  mkdirSync(join(cwd, "android"));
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

  const analytics = await planRelease({ cwd, sourceSha, lane: "analytics" });
  assert.equal(analytics.sourceSha, sourceSha);
  assert.equal(analytics.tag, "v1.11.0");
  assert.match(analytics.notes, /analytics feature/);
  assert.doesNotMatch(analytics.notes, /wrapper change/);

  for (const [releaseType, version] of [["patch", "2.1.1"], ["minor", "2.2.0"], ["major", "3.0.0"]]) {
    const plan = await planRelease({ cwd, sourceSha, lane: "unified", releaseType });
    assert.equal(plan.tag, "unified-v" + version);
    assert.match(plan.notes, /wrapper change/);
    assert.doesNotMatch(plan.notes, /analytics feature/);
  }
  assert.equal(git("status", "--porcelain"), "");
  assert.equal(git("show-ref", "--head"), before);
  await assert.rejects(planRelease({ cwd, sourceSha: previous, lane: "analytics" }), /exact source SHA/);
});

test("skips unrelated, opted-out and fully reverted changes", async (t) => {
  const { cwd, commit, git } = repository(t);
  commit("android/file", "change", "feat: internal [skip release]");
  commit("unified/release-trigger", "1", "fix: wrapper");
  git("revert", "--no-edit", "HEAD");
  const sourceSha = commit("README.md", "docs", "feat: unrelated");
  const plan = await planRelease({ cwd, sourceSha, lane: "analytics" });
  assert.equal(plan.hasRelease, false);
  const unified = await planRelease({ cwd, sourceSha, lane: "unified", releaseType: "major" });
  assert.equal(unified.hasRelease, false);
});

test("honors configured breaking notes and fails on conflicting or missing release evidence", async (t) => {
  const { cwd, git, commit } = repository(t);
  const sourceSha = commit("android/file", "change", "fix: change\n\nBREAKING: new API");
  const input = { cwd, sourceSha, lane: "analytics" };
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
    await assert.rejects(planRelease({ cwd, sourceSha: sha, lane: "analytics" }), /exact source SHA/);
  }
  for (const [lane, releaseType] of [["other", "auto"], ["analytics", "major"], ["unified", "auto"]]) {
    await assert.rejects(planRelease({ cwd, sourceSha, lane, releaseType }), /Analytics requires/);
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
  assert.equal(jobs.unified.needs, "validate");
});

test("checks out the approved source throughout release CI without persisting credentials", () => {
  const { jobs, permissions } = workflow("publisher-plan");
  const ci = workflow("pull-request-test");
  assert.deepEqual(permissions, {});
  assert.equal(ci.on.workflow_call.inputs.source_sha.default, "");
  assert.equal(jobs.test.with.source_sha, "${{ inputs.source_sha }}");
  for (const job of [jobs.unified, jobs.plan, ci.jobs.build, ci.jobs["test-and-lint"]]) {
    const checkout = job.steps.find((step) => step.uses?.startsWith("actions/checkout") && step.with.path !== "tooling");
    assert.match(checkout.with.repository, /amplitude\/Amplitude-Kotlin/);
    assert.equal(checkout.with.ref, "${{ inputs.source_sha }}");
    assert.equal(checkout.with["persist-credentials"], false);
  }
});
