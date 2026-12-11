// Release config for com.amplitude:unified-android, run from this directory by release-unified.yml.
module.exports = {
  "branches": ["main"],
  "tagFormat": "unified-v${version}",
  "plugins": [
    ["../tools/semantic-release/path-commits.mjs", {
      "releasePaths": ["unified/"],
      "releaseTypeEnv": "UNIFIED_RELEASE_TYPE",
      "preset": "angular",
      "parserOpts": {
        "noteKeywords": ["BREAKING CHANGE", "BREAKING CHANGES", "BREAKING"]
      }
    }],
    ["@semantic-release/changelog", {
      "changelogFile": "CHANGELOG.md"
    }],
    "@semantic-release/github",
    "../tools/semantic-release/gradle-version.mjs",
    ["@semantic-release/git", {
      "assets": ["gradle.properties", "CHANGELOG.md"],
      "message": "chore(release): unified ${nextRelease.version} [skip ci]\n\n${nextRelease.notes}"
    }],
    ["@semantic-release/exec", {
      "publishCmd": "../gradlew :unified:publishAllPublicationsToMavenCentral -Pamplitude.unified.release=true --no-configuration-cache",
    }],
  ],
}
