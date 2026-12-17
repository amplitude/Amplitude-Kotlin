import { execFileSync } from "node:child_process";
import { copyFile, mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { prepare as updateChangelog } from "@semantic-release/changelog";
import semver from "semver";

import analytics from "../../release.config.js";
import unified from "../../unified/release.config.js";
import { prepare as updateVersion } from "./gradle-version.mjs";
import { analyzeCommits, generateNotes } from "./path-commits.mjs";

const gitEnv = {
  PATH: process.env.PATH,
  GIT_CONFIG_GLOBAL: "/dev/null",
  GIT_CONFIG_NOSYSTEM: "1",
  GIT_ALLOW_PROTOCOL: "file",
  GIT_OPTIONAL_LOCKS: "0",
};

function git(cwd, ...args) {
  return execFileSync("git", args, { cwd, env: gitEnv, encoding: "utf8" }).trimEnd();
}

function lastRelease(cwd, prefix, propertiesPath) {
  const versions = git(cwd, "tag", "--merged", "HEAD", "--list", prefix + "*")
    .split("\n")
    .map((tag) => tag.slice(prefix.length))
    .filter((version) => semver.valid(version) === version && !semver.prerelease(version));
  const [version] = versions.sort(semver.rcompare);
  const properties = git(cwd, "show", "HEAD:" + propertiesPath);
  const versionLines = properties.match(/^VERSION_NAME=.*$/gm) ?? [];
  if (!version || versionLines.length !== 1 || versionLines[0] !== "VERSION_NAME=" + version) {
    throw new Error("Expected VERSION_NAME to match the latest reachable stable " + prefix + " tag");
  }
  const gitTag = prefix + version;
  return { version, gitTag, gitHead: git(cwd, "rev-parse", "refs/tags/" + gitTag + "^{commit}") };
}

function commitsSince(cwd, sha) {
  const log = git(cwd, "log", "--no-show-signature", "-z", "--format=%H%x00%B", sha + "..HEAD");
  const fields = log.split("\0");
  const commits = [];
  for (let i = 0; i + 1 < fields.length; i += 2) {
    commits.push({ hash: fields[i], message: fields[i + 1] });
  }
  return commits;
}

// Read the full source tree into a disposable index. Only the two release files need a checkout.
async function previewEdits(cwd, sourceSha, directory, nextRelease, changelog, draftDir) {
  const files = ["gradle.properties", "CHANGELOG.md"].map((file) => join(directory, file));
  const scratch = await mkdtemp(join(tmpdir(), "kotlin-preview-"));
  try {
    git(cwd, "clone", "--quiet", "--shared", "--no-checkout", "--", cwd, scratch);
    git(scratch, "read-tree", sourceSha);
    const entries = git(scratch, "ls-files", "--stage", "--", ...files).split("\n");
    if (entries.length !== files.length || !entries.every((entry) => entry.startsWith("100644 "))) {
      throw new Error("Expected regular version and changelog files");
    }
    git(scratch, "checkout-index", "--", ...files);
    const context = { cwd: join(scratch, directory), nextRelease, logger: { log() {} } };
    await updateVersion({}, context);
    await updateChangelog(changelog, context);
    git(scratch, "add", "--", ...files);
    if (draftDir) {
      for (const path of files) {
        const target = join(draftDir, path);
        await mkdir(dirname(target), { recursive: true });
        await copyFile(join(scratch, path), target);
      }
    }
    return { files, preparedTreeSha: git(scratch, "write-tree") };
  } finally {
    await rm(scratch, { recursive: true, force: true });
  }
}

// Invoke the release hooks directly. Even a semantic-release dry run checks push access.
export async function planRelease({ cwd, sourceSha, workflowSha, lane, releaseType = "auto", draftDir }) {
  const fullSha = /^[0-9a-f]{40}$/;
  if (!fullSha.test(workflowSha)) throw new Error("Expected a full workflow SHA");
  if (!fullSha.test(sourceSha) || git(cwd, "rev-parse", "HEAD") !== sourceSha) {
    throw new Error("Expected HEAD to match the exact source SHA");
  }
  // A shallow unrelated branch (e.g. gh-pages) doesn't affect the release history.
  if (git(cwd, "rev-parse", "--is-shallow-repository") === "true") {
    const roots = git(cwd, "log", "--max-parents=0", "--format=raw", "HEAD");
    if (/^parent /m.test(roots)) throw new Error("Planning requires full source history");
  }
  const isAnalytics = lane === "analytics" && releaseType === "auto";
  const isUnified = lane === "unified" && ["patch", "minor", "major"].includes(releaseType);
  if (!isAnalytics && !isUnified) {
    throw new Error("Analytics requires auto and Unified requires patch, minor or major");
  }

  const config = isUnified ? unified : analytics;
  const prefix = String(config.tagFormat).replace("${version}", "");
  const [, rules] = config.plugins.find((plugin) => Array.isArray(plugin) && plugin[0].endsWith("path-commits.mjs"));
  const [, changelog] = config.plugins.find(([name]) => name === "@semantic-release/changelog");
  if (changelog.changelogFile !== "CHANGELOG.md") throw new Error("Unexpected changelog path");
  const directory = isUnified ? "unified" : "";
  const previous = lastRelease(cwd, prefix, join(directory, "gradle.properties"));
  const commits = commitsSince(cwd, previous.gitHead);
  const context = {
    cwd,
    env: { ...gitEnv, UNIFIED_RELEASE_TYPE: releaseType },
    options: { repositoryUrl: "https://github.com/amplitude/Amplitude-Kotlin" },
    logger: { log() {} },
    lastRelease: previous,
    commits,
  };
  // semantic-release excludes skipped commits during analysis only.
  const type = await analyzeCommits(rules, {
    ...context,
    commits: commits.filter(({ message }) => !/\[skip\s+release]|\[release\s+skip]/i.test(message)),
  });
  const plan = {
    schemaVersion: 1,
    repositoryId: 448411338,
    lane,
    sourceSha,
    prepareWorkflowSha: workflowSha,
    previousTag: previous.gitTag,
    hasRelease: Boolean(type),
  };
  if (!type) return plan;

  const version = semver.inc(previous.version, type);
  const tag = prefix + version;
  if (git(cwd, "tag", "--list", tag)) throw new Error("Release tag already exists: " + tag);
  const nextRelease = { version, gitTag: tag, gitHead: sourceSha };
  const date = new Date(Number(git(cwd, "show", "-s", "--format=%ct", sourceSha)) * 1000).toISOString().slice(0, 10);
  const notes = (await generateNotes(rules, { ...context, nextRelease }))
    .replace(/^(#+ [^\n]*?) \(\d{4}-\d{2}-\d{2}\)/, "$1 (" + date + ")");
  const edits = await previewEdits(cwd, sourceSha, directory, { ...nextRelease, notes }, changelog, draftDir);
  return { ...plan, ...edits, type, version, tag, notes };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [, , lane, sourceSha, releaseType, workflowSha, draftDir] = process.argv;
  const plan = await planRelease({ cwd: process.cwd(), lane, sourceSha, releaseType, workflowSha, draftDir });
  if (plan.hasRelease && draftDir) await writeFile(join(draftDir, "plan.json"), JSON.stringify(plan));
  console.log(JSON.stringify(plan));
}
