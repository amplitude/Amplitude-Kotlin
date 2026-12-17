import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { link, mkdir, mkdtemp, readFile, readdir, rename, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { stageMaven } from "./stage-maven.mjs";

function sha256(bytes) {
  return createHash("sha256").update(bytes).digest("hex");
}

async function fixture(t, lane = "unified") {
  const root = await mkdtemp(join(tmpdir(), "maven-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const repository = join(root, "repository");
  const output = join(root, "output");
  const version = "1.2.3";
  const release = { lane, version, releasePr: 42, sourceSha: "a".repeat(40) };
  const modules = lane === "analytics"
    ? { "analytics-core": "jar", "analytics-android": "aar", "streaming-analytics-android": "aar" }
    : { "unified-android": "aar" };
  const expected = new Map();
  for (const [artifact, extension] of Object.entries(modules)) {
    const base = join("com", "amplitude", artifact);
    await mkdir(join(repository, base, version), { recursive: true });
    await writeFile(join(repository, base, "maven-metadata-local.xml"), "local metadata");
    for (const suffix of ["-javadoc.jar", "-sources.jar", ".module", ".pom", "." + extension]) {
      const path = join(base, version, artifact + "-" + version + suffix);
      const contents = Buffer.from(path + "\0" + suffix);
      expected.set(path, contents);
      await writeFile(join(repository, path), contents);
    }
  }
  const directory = join(repository, "com/amplitude/unified-android", version);
  const binary = join(directory, "unified-android-" + version + ".aar");
  return { root, repository, output, release, expected, directory, binary };
}

for (const lane of ["analytics", "unified"]) {
  test("stages exactly the unsigned " + lane + " artifacts with reproducible digests", async (t) => {
    const { root, repository, output, release, expected } = await fixture(t, lane);
    const digest = await stageMaven(repository, output, release);
    const bytes = await readFile(join(output, "manifest.json"));
    assert.equal(sha256(bytes), digest);
    const manifest = JSON.parse(bytes);
    assert.equal(manifest.schemaVersion, 1);
    assert.deepEqual(manifest.release, release);
    assert.equal(manifest.files.length, expected.size);
    assert.deepEqual(new Set(manifest.files.map((file) => file.path)), new Set(expected.keys()));
    for (const { path, sha256: hash } of manifest.files) {
      assert.equal(hash, sha256(expected.get(path)));
      assert.deepEqual(await readFile(join(output, path)), expected.get(path));
    }
    const files = (await readdir(output, { recursive: true, withFileTypes: true })).filter((entry) => entry.isFile());
    assert.equal(files.length, expected.size + 1);
    assert.equal(await stageMaven(repository, join(root, "again"), release), digest);
  });
}

test("rejects wrong lanes, mismatched or malformed versions and invalid paths", async (t) => {
  const { repository, output, release } = await fixture(t);
  for (const lane of ["analytics", "other"]) {
    await assert.rejects(stageMaven(repository, output, { ...release, lane }));
  }
  for (const version of ["2.0.0", "../1.2.3", "1.2.3-SNAPSHOT", "1.2", "01.2.3", ["1.2.3"]]) {
    await assert.rejects(stageMaven(repository, output, { ...release, version }));
  }
  await assert.rejects(stageMaven(".", output, release), /absolute/);
  await assert.rejects(stageMaven(repository, "out", release), /absolute/);
  await assert.rejects(stageMaven(repository, join(repository, "stage"), release), /outside/);
  await mkdir(output);
  await assert.rejects(stageMaven(repository, output, release), { code: "EEXIST" });
});

test("rejects extra files anywhere, including signatures and misplaced metadata", async (t) => {
  const { repository, output, directory, binary, release } = await fixture(t);
  for (const extra of [join(repository, ".extra"), binary + ".asc", join(directory, "maven-metadata-local.xml")]) {
    await writeFile(extra, "extra");
    await assert.rejects(stageMaven(repository, output, release), /Unexpected Maven file/);
    await rm(extra);
  }
  await mkdir(join(repository, "com/amplitude/unexpected"));
  await assert.rejects(stageMaven(repository, output, release), /Unexpected Maven file/);
});

test("rejects a missing member of the Analytics lane", async (t) => {
  const { repository, output, release } = await fixture(t, "analytics");
  await rm(join(repository, "com/amplitude/streaming-analytics-android"), { recursive: true });
  await assert.rejects(stageMaven(repository, output, release), { code: "ENOENT" });
});

test("rejects missing, empty, linked and non-regular payloads", async (t) => {
  const { root, repository, output, binary, release } = await fixture(t);
  const other = join(root, "other");
  await rename(binary, other);
  await assert.rejects(stageMaven(repository, output, release), /Missing Maven files/);
  for (const create of [() => writeFile(binary, ""), () => symlink(other, binary), () => link(other, binary), () => mkdir(binary)]) {
    await create();
    await assert.rejects(stageMaven(repository, output, release), /Invalid Maven file/);
    await rm(binary, { recursive: true });
  }
});

test("rejects symlinks at every directory level and in ignored metadata", async (t) => {
  const { root, repository, output, directory, release } = await fixture(t);
  const other = join(root, "other");
  for (const path of [repository, join(repository, "com"), directory, join(directory, "..", "maven-metadata-local.xml")]) {
    await rename(path, other);
    await symlink(other, path);
    await assert.rejects(stageMaven(repository, output, release), /Expected Maven directory|Invalid Maven file/);
    await rm(path);
    await rename(other, path);
  }
});

test("CLI appends only the manifest digest to the workflow output", async (t) => {
  const { root, repository, output, release } = await fixture(t);
  const githubOutput = join(root, "github-output");
  await writeFile(githubOutput, "previous=1\n");
  const script = fileURLToPath(new URL("./stage-maven.mjs", import.meta.url));
  execFileSync(process.execPath, [script, repository, output], {
    env: { RELEASE: JSON.stringify(release), GITHUB_OUTPUT: githubOutput },
  });
  const manifest = await readFile(join(output, "manifest.json"));
  assert.equal(await readFile(githubOutput, "utf8"), "previous=1\nmanifest_sha256=" + sha256(manifest) + "\n");
});
