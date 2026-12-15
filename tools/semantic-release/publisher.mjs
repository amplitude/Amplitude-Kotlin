import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import semver from "semver";

import analytics from "../../release.config.js";
import unified from "../../unified/release.config.js";
import { analyzeCommits, generateNotes } from "./path-commits.mjs";

function git(cwd, ...args) {
  return execFileSync("git", args, { cwd, encoding: "utf8" }).trimEnd();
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

// Invoke only the analysis and notes hooks. Even a semantic-release dry run checks push access.
export async function planRelease({ cwd, sourceSha, lane, releaseType = "auto" }) {
  if (!/^[0-9a-f]{40}$/.test(sourceSha) || git(cwd, "rev-parse", "HEAD") !== sourceSha) {
    throw new Error("Expected HEAD to match the exact source SHA");
  }
  const isAnalytics = lane === "analytics" && releaseType === "auto";
  const isUnified = lane === "unified" && ["patch", "minor", "major"].includes(releaseType);
  if (!isAnalytics && !isUnified) {
    throw new Error("Analytics requires auto and Unified requires patch, minor or major");
  }

  const config = isUnified ? unified : analytics;
  const prefix = String(config.tagFormat).replace("${version}", "");
  const [, rules] = config.plugins.find((plugin) => Array.isArray(plugin) && plugin[0].endsWith("path-commits.mjs"));
  const previous = lastRelease(cwd, prefix, isUnified ? "unified/gradle.properties" : "gradle.properties");
  const commits = commitsSince(cwd, previous.gitHead);
  const context = {
    cwd,
    env: { ...process.env, UNIFIED_RELEASE_TYPE: releaseType },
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
  const plan = { lane, sourceSha, previousTag: previous.gitTag, hasRelease: Boolean(type) };
  if (!type) return plan;

  const version = semver.inc(previous.version, type);
  const tag = prefix + version;
  if (git(cwd, "tag", "--list", tag)) throw new Error("Release tag already exists: " + tag);
  const notes = await generateNotes(rules, {
    ...context,
    nextRelease: { version, gitTag: tag, gitHead: sourceSha },
  });
  return { ...plan, type, version, tag, notes };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [, , lane, sourceSha, releaseType] = process.argv;
  const plan = await planRelease({ cwd: process.cwd(), lane, sourceSha, releaseType });
  console.log(JSON.stringify(plan));
}
