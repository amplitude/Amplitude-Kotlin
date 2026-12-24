import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { constants, createReadStream, createWriteStream } from "node:fs";
import { appendFile, lstat, mkdir, readdir, writeFile } from "node:fs/promises";
import { dirname, isAbsolute, join, resolve, sep } from "node:path";
import { pipeline } from "node:stream/promises";
import { fileURLToPath } from "node:url";

const analytics = ["analytics-core", "analytics-android", "streaming-analytics-android"];

async function payloadPaths(repository, { lane, version }) {
  assert(["analytics", "unified"].includes(lane), "Invalid lane");
  assert(typeof version === "string" && /^(0|[1-9]\d*)(\.(0|[1-9]\d*)){2}$/.test(version), "Invalid version");
  const paths = [];
  const metadata = new Set();
  const directories = new Set(["", "com", "com/amplitude"]);
  for (const artifact of lane === "analytics" ? analytics : ["unified-android"]) {
    const base = "com/amplitude/" + artifact;
    directories.add(base);
    directories.add(join(base, version));
    metadata.add(join(base, "maven-metadata-local.xml"));
    const binary = artifact === "analytics-core" ? ".jar" : ".aar";
    for (const suffix of [binary, "-sources.jar", "-javadoc.jar", ".module", ".pom"]) {
      paths.push(join(base, version, artifact + "-" + version + suffix));
    }
  }

  const missing = new Set(paths);
  for (const directory of directories) {
    const absolute = join(repository, directory);
    assert((await lstat(absolute)).isDirectory(), "Expected Maven directory: " + directory);
    for (const name of await readdir(absolute)) {
      const path = join(directory, name);
      if (directories.has(path)) continue;
      assert(missing.delete(path) || metadata.has(path), "Unexpected Maven file: " + path);
      const file = await lstat(join(repository, path));
      assert(file.isFile() && file.size > 0 && file.nlink === 1, "Invalid Maven file: " + path);
    }
  }
  assert(!missing.size, "Missing Maven files: " + [...missing].join(", "));
  return paths;
}

export async function stageMaven(repository, output, release) {
  assert(isAbsolute(repository) && isAbsolute(output), "Use absolute Maven and staging directories");
  assert(!resolve(output).startsWith(resolve(repository) + sep), "Keep staging outside the Maven repository");
  const paths = await payloadPaths(repository, release);
  await mkdir(output);
  const files = [];
  for (const path of paths) {
    const target = join(output, path);
    await mkdir(dirname(target), { recursive: true });
    const source = createReadStream(join(repository, path), { flags: constants.O_RDONLY | constants.O_NOFOLLOW });
    const hash = createHash("sha256");
    source.on("data", (chunk) => hash.update(chunk));
    await pipeline(source, createWriteStream(target, { flags: "wx" }));
    files.push({ path, sha256: hash.digest("hex") });
  }
  const manifest = JSON.stringify({ schemaVersion: 1, release, files }) + "\n";
  await writeFile(join(output, "manifest.json"), manifest, { flag: "wx" });
  return createHash("sha256").update(manifest).digest("hex");
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [, , repository, output] = process.argv;
  const digest = await stageMaven(repository, output, JSON.parse(process.env.RELEASE));
  await appendFile(process.env.GITHUB_OUTPUT, "manifest_sha256=" + digest + "\n");
}
