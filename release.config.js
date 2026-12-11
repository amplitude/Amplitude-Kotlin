module.exports = {
  "branches": [
    {name: 'beta', prerelease: true},
    "main"
  ],
  "tagFormat": ["v${version}"],
  "plugins": [
    ["./tools/semantic-release/path-commits.mjs", {
      "releasePaths": [
        "analytics-core/",
        "android/",
        "build.gradle.kts",
        "buildSrc/",
        "gradle/",
        "gradle.properties",
        "streaming-analytics-android/"
      ],
      "preset": "angular",
      "parserOpts": {
        "noteKeywords": ["BREAKING CHANGE", "BREAKING CHANGES", "BREAKING"]
      }
    }],
    ["@semantic-release/changelog", {
      "changelogFile": "CHANGELOG.md"
    }],
    "@semantic-release/github",
    "./tools/semantic-release/gradle-version.mjs",
    ["@semantic-release/git", {
      "assets": ["gradle.properties", "CHANGELOG.md"],
      "message": "chore(release): ${nextRelease.version} [skip ci]\n\n${nextRelease.notes}"
    }],
    ["@semantic-release/exec", {
      "publishCmd": "./gradlew publishAllPublicationsToMavenCentral --no-configuration-cache",
    }],
  ],
}
