import assert from "node:assert/strict";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { prepare } from "./gradle-version.mjs";

async function releaseDirectory(t) {
  const cwd = await mkdtemp(join(tmpdir(), "gradle-version-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

test("updates only the Gradle version property in the release directory", async (t) => {
  const root = await releaseDirectory(t);
  const unified = join(root, "unified");
  await mkdir(unified);

  const rootProperties = join(root, "gradle.properties");
  const unifiedProperties = join(unified, "gradle.properties");
  const rootContents = "# VERSION_NAME=example\nVERSION_NAME=1.37.2\nGROUP=com.amplitude\n";
  const unifiedContents = "VERSION_NAME=1.1.0\r\nOTHER_VERSION_NAME=example\r\n";
  await writeFile(rootProperties, rootContents);
  await writeFile(unifiedProperties, unifiedContents);

  await prepare({}, { cwd: unified, nextRelease: { version: "1.1.1" } });
  assert.equal(await readFile(rootProperties, "utf8"), rootContents);
  assert.equal(await readFile(unifiedProperties, "utf8"), unifiedContents.replace("1.1.0", "1.1.1"));

  await prepare({}, { cwd: root, nextRelease: { version: "1.38.0-beta.1" } });
  assert.equal(await readFile(rootProperties, "utf8"), rootContents.replace("1.37.2", "1.38.0-beta.1"));
});

test("fails without writing if the Gradle version property is missing, duplicated, or unchanged", async (t) => {
  const cwd = await releaseDirectory(t);
  const path = join(cwd, "gradle.properties");
  const context = { cwd, nextRelease: { version: "1.1.1" } };

  for (const contents of ["# VERSION_NAME=example\n", "VERSION_NAME=1.0.0\nVERSION_NAME=1.1.0\n"]) {
    await writeFile(path, contents);
    await assert.rejects(prepare({}, context), /Expected exactly one VERSION_NAME/);
    assert.equal(await readFile(path, "utf8"), contents);
  }

  const contents = "VERSION_NAME=1.1.1\n";
  await writeFile(path, contents);
  await assert.rejects(prepare({}, context), /VERSION_NAME .* already equals 1\.1\.1/);
  assert.equal(await readFile(path, "utf8"), contents);
});
