import { readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";

export async function prepare(_pluginConfig, { cwd, nextRelease }) {
  const path = join(cwd, "gradle.properties");
  const contents = await readFile(path, "utf8");
  const versionProperty = /^VERSION_NAME=.*$/gm;
  const matches = contents.match(versionProperty);
  if (matches?.length !== 1) {
    throw new Error(`Expected exactly one VERSION_NAME property in ${path}`);
  }

  const replacement = `VERSION_NAME=${nextRelease.version}`;
  if (matches[0] === replacement) {
    throw new Error(`VERSION_NAME in ${path} already equals ${nextRelease.version}`);
  }

  await writeFile(path, contents.replace(versionProperty, () => replacement));
}
