import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { load } from "js-yaml";

const file = new URL("../../.github/workflows/publisher-publish.yml", import.meta.url);
const workflow = load(await readFile(file, "utf8"));
const { verify, build } = workflow.jobs;
const gradle = build.steps.find((step) => step.run?.includes("./gradlew"));

test("only verification can read prepare evidence, and the unsigned build consumes its result", () => {
  assert.deepEqual(Object.keys(workflow.on), ["workflow_call"]);
  assert.deepEqual(workflow.permissions, {});
  assert.deepEqual(verify.permissions, { actions: "read", contents: "read" });
  assert.equal(build.needs, "verify");
  assert.deepEqual(build.permissions, { contents: "read" });
  assert.equal(verify.steps.find((step) => step.id === "verify").env.GH_TOKEN, "${{ github.token }}");
  assert.equal(verify.outputs.release, "${{ steps.verify.outputs.release }}");
  assert.doesNotMatch(JSON.stringify(workflow), /secrets|id-token|:"write"/);
  assert.doesNotMatch(JSON.stringify(build), /github\.token|GH_TOKEN|environment|signingInMemory|SONATYPE/);
  assert.equal(gradle.env.LANE, "${{ fromJSON(needs.verify.outputs.release).lane }}");
});

test("a failed build cannot reuse verification on a later run attempt", () => {
  const guard = verify.steps[0];
  assert.match(guard.if, /github\.run_attempt != '1'/);
  assert.match(guard.if, /!github\.ref_protected/);
  assert.equal(guard.run, "exit 1");
  for (const attempt of ["1", "2", ""]) {
    const result = spawnSync("bash", ["-c", build.steps[0].run], { env: { GITHUB_RUN_ATTEMPT: attempt } });
    assert.equal(result.status, attempt === "1" ? 0 : 1);
  }
});

test("each job pins actions and tooling separately from the verified release commit", () => {
  for (const job of [verify, build]) {
    assert.equal(job["runs-on"], "ubuntu-latest");
    for (const step of job.steps.filter((step) => step.uses)) {
      assert.match(step.uses, /@[0-9a-f]{40}$/);
      assert.ok(!step.with?.cache);
      if (!step.uses.startsWith("actions/checkout@")) continue;
      assert.equal(step.with.repository, "amplitude/Amplitude-Kotlin");
      assert.equal(step.with["persist-credentials"], false);
    }
    const tooling = job.steps.find((step) => step.with?.path === "tooling");
    assert.equal(tooling.with.ref, "${{ job.workflow_sha }}");
  }
  const source = build.steps.find((step) => step.with?.path === "source");
  assert.equal(source.with.ref, "${{ fromJSON(needs.verify.outputs.release).mergeSha }}");
  assert.equal(gradle["working-directory"], source.with.path);
});

for (const [lane, modules] of [
  ["analytics", ["analytics-core", "android", "streaming-analytics-android"]],
  ["unified", ["unified"]],
  ["unknown", []],
]) {
  test("Gradle stages only the permitted modules for " + lane, async (t) => {
    const cwd = await mkdtemp(join(tmpdir(), "gradle stub-"));
    t.after(() => rm(cwd, { recursive: true, force: true }));
    await writeFile(join(cwd, "gradlew"), '#!/bin/sh\nprintf "%s\\n" "$@"\n', { mode: 0o755 });
    const result = spawnSync(gradle.shell, ["-eo", "pipefail", "-c", gradle.run], {
      cwd, encoding: "utf8", env: { PATH: process.env.PATH, LANE: lane, RUNNER_TEMP: cwd },
    });
    if (!modules.length) {
      assert.equal(result.status, 1);
      assert.equal(result.stdout, "");
      return;
    }
    assert.equal(result.status, 0, result.stderr);
    assert.deepEqual(result.stdout.trim().split("\n"), [
      ...modules.map((module) => ":" + module + ":publishToMavenLocal"),
      "-PsignAllPublications=false",
      "-Dmaven.repo.local=" + join(cwd, "maven"),
      "--no-configuration-cache",
    ]);
  });
}

test("exports the staged manifest digest and the uploaded unsigned artifact ID", () => {
  const stage = build.steps.find((step) => step.id === "stage");
  const upload = build.steps.find((step) => step.id === "upload");
  assert.ok(build.steps.indexOf(gradle) < build.steps.indexOf(stage));
  assert.ok(build.steps.indexOf(stage) < build.steps.indexOf(upload));
  assert.equal(stage.env.RELEASE, "${{ needs.verify.outputs.release }}");
  assert.equal(stage.run, 'node tooling/tools/semantic-release/stage-maven.mjs "$RUNNER_TEMP/maven" "$RUNNER_TEMP/unsigned"');
  assert.match(upload.uses, /^actions\/upload-artifact@/);
  assert.equal(upload.with.path, "${{ runner.temp }}/unsigned/");
  assert.equal(upload.with["if-no-files-found"], "error");
  assert.equal(build.outputs.artifact_id, "${{ steps.upload.outputs.artifact-id }}");
  assert.equal(build.outputs.manifest_sha256, "${{ steps.stage.outputs.manifest_sha256 }}");
  assert.deepEqual(workflow.on.workflow_call.outputs, {
    release: { value: "${{ jobs.verify.outputs.release }}" },
    artifact_id: { value: "${{ jobs.build.outputs.artifact_id }}" },
    manifest_sha256: { value: "${{ jobs.build.outputs.manifest_sha256 }}" },
  });
});
