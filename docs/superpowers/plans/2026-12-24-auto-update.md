# Automatic Updates Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** DiPlay finds, downloads and offers our own GitHub builds, and our changes stay easy to merge with upstream.

**Architecture:** The existing updater stays. The build decides which repository it checks and its build number. The background worker gains a verified download that the About page adopts as ready to install.

**Tech Stack:** Kotlin, Android 9, WorkManager, Robolectric, GitHub Actions.

**Spec:** [Automatic updates for the Monjaro fork](../specs/2026-12-24-auto-update-design.md)

## Contents

- [Global Constraints](#global-constraints)
- [Review Focus](#review-focus)
- [App](#app): tasks 1 to 4
- [GitHub](#github): tasks 5 and 6
- [Verification](#verification): task 7

## Global Constraints

- Version name `0.2.23-monjaro.N`, version code `upstream code * 1000 + N`, N from 1 to 999.
- Without `DIPLAY_UPDATE_REPOSITORY`, updates stay off; without `DIPLAY_BUILD_NUMBER`, version stays `0.2.23` / `42`.
- Check at most every 6 hours; first check 2 minutes after opening; retry 5 minutes after a failure.
- Nothing installs without the driver's tap, and nothing is shown over CarPlay.
- No keys, passwords, authentication files or personal details in the source tree.
- New texts exist in all 14 languages.
- New code goes into its own files where possible.

## Review Focus

- The connection drops during a background download: no partial file is offered, and the next check retries (task 2).
- Android clears the cache after "Update ready": About offers Download again instead of a dead Install button (task 4).
- A newer release appears after one is ready: the older file is removed and the newer one is downloaded (task 2).
- The driver turned automatic downloads off: the check still announces the release, without a download (task 3).
- A release is signed with another key: it is deleted and never offered as ready (task 2).

## App

### Task 1: Version numbers and update source

**Files:**
- Modify: `common/build.gradle.kts`, `mobile/build.gradle.kts`
- Modify: `common/src/main/java/com/shilapi/xcertplay/update/UpdateVersion.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/update/UpdateClient.kt`
- Test: `common/src/test/java/com/shilapi/xcertplay/update/UpdateVersionTest.kt`

**Interfaces:**
- Produces:

```kotlin
UpdateVersion.monjaroBuild(value: String): Int       // 0 when there is none
UpdateClient.UPDATES_AVAILABLE: Boolean              // true when the build names a repository
UpdateClient.RELEASES_URL: String
BuildConfig.UPDATE_REPOSITORY: String                // com.shilapi.xcertplay.host
```

- [ ] **Step 1: Write the failing test**

```kotlin
@Test fun monjaroBuildsCompareAfterTheUpstreamVersion() {
    assertTrue(UpdateVersion.isNewer("v0.2.23-monjaro.1", "0.2.23"))
    assertTrue(UpdateVersion.isNewer("v0.2.23-monjaro.10", "0.2.23-monjaro.9"))
    assertFalse(UpdateVersion.isNewer("v0.2.23-monjaro.5", "0.2.23-monjaro.5"))
    assertFalse(UpdateVersion.isNewer("v0.2.23", "0.2.23-monjaro.5"))
    assertTrue(UpdateVersion.isNewer("v0.2.24-monjaro.1", "0.2.23-monjaro.9"))
    assertFalse(UpdateVersion.isNewer("v0.2.23-monjaro.99999999999", "0.2.23"))
}
```

- [ ] **Step 2: Run it and see it fail**: `./gradlew :common:testDebugUnitTest --tests '*UpdateVersionTest'`
- [ ] **Step 3: Implement** the interfaces; reject a malformed repository or build number in Gradle. Keep upstream's `versionCode` and `versionName` lines untouched and override them after `defaultConfig`.
- [ ] **Step 4: Run `*UpdateVersionTest` and `*UpdatesDisabledTest`**: both pass.
- [ ] **Step 5: Commit** "Number Monjaro builds and set their update source"

### Task 2: Verified background download

**Files:**
- Create: `common/src/main/java/com/shilapi/xcertplay/update/UpdateApkCheck.kt`
- Create: `common/src/main/java/com/shilapi/xcertplay/update/ReadyUpdate.kt`
- Test: `common/src/test/java/com/shilapi/xcertplay/update/UpdateApkCheckTest.kt`
- Test: `common/src/test/java/com/shilapi/xcertplay/update/ReadyUpdateTest.kt`

**Interfaces:**
- Produces:

```kotlin
UpdateApkCheck.problem(context: Context, apk: File): String?   // null when it can be installed
ReadyUpdate.fetch(
    context: Context,
    release: UpdateRelease,
    openConnection: (URL) -> HttpURLConnection,
    updatesAvailable: Boolean = UpdateClient.UPDATES_AVAILABLE,
    check: (File) -> String? = { UpdateApkCheck.problem(context, it) },
): File                                                         // throws IOException, leaves nothing behind
ReadyUpdate.find(context: Context, release: UpdateRelease): File?
ReadyUpdate.discard(context: Context)
```

Files live in `cacheDir/update/ready/<tag>/`; a file gets its final name only after every check passed.

- [ ] **Step 1: Write the failing tests**

```kotlin
// UpdateApkCheckTest
@Test fun acceptsANewerBuildWithTheSameKey()
@Test fun refusesAnotherPackageAnotherKeyAndAnOlderOrEqualVersionCode()
@Test fun refusesAFileThatIsNotAnApp()
// ReadyUpdateTest: a local HTTP server serves the APK and SHA256SUMS.txt
@Test fun aVerifiedDownloadIsFound()
@Test fun aWrongChecksumLeavesNothingBehind()
@Test fun aRefusedAppLeavesNothingBehind()
@Test fun aBrokenConnectionLeavesNothingBehind()
@Test fun aSecondFetchOfTheSameReleaseDownloadsNothing()
@Test fun aNewerReleaseReplacesTheOlderFile()
@Test fun aClearedCacheIsNotFound()
```

- [ ] **Step 2: Run them and see them fail**
- [ ] **Step 3: Implement both files**
- [ ] **Step 4: Run them**: all pass.
- [ ] **Step 5: Commit** "Download and verify updates in the background"

### Task 3: Background worker

**Files:**
- Modify: `common/src/main/java/com/shilapi/xcertplay/update/BackgroundUpdateWorker.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/update/UpdateAvailability.kt`
- Test: `common/src/test/java/com/shilapi/xcertplay/update/UpdateAvailabilityTest.kt`, `BackgroundUpdatePolicyTest.kt`

**Interfaces:**
- Consumes: `ReadyUpdate.fetch`, `ReadyUpdate.find`
- Produces:

```kotlin
UpdateAvailability.autoDownloadEnabled(context: Context): Boolean      // default true
UpdateAvailability.saveAutoDownloadEnabled(context: Context, enabled: Boolean)
UpdateAvailability.CHECK_INTERVAL_MILLIS == 6L * 60 * 60 * 1000
BackgroundUpdatePolicy.downloadDue(enabled: Boolean, release: UpdateRelease?, ready: File?): Boolean
```

- [ ] **Step 1: Write the failing tests** for the default, the saved choice, the 6-hour limit and `downloadDue` (false when off, without a release, or when already ready).
- [ ] **Step 2: Implement**: a due download runs even when the 6-hour check is not due, so a failed download is retried; periodic work every 6 hours; backoff 5 minutes. Periodic work enqueued by an older build must take the new interval.
- [ ] **Step 3: Run the update tests**: all pass.
- [ ] **Step 4: Commit** "Check every six hours and download by itself"

### Task 4: Update ready on Home and in About

**Files:**
- Modify: `common/src/main/java/com/shilapi/xcertplay/DiPlayActivity.kt`
- Create: `common/src/main/res/values*/strings_monjaro_update.xml` (14 files)
- Test: `common/src/test/java/com/shilapi/xcertplay/ReadyUpdateUiTest.kt`

**Interfaces:**
- Consumes: tasks 2 and 3
- Produces: strings `update_ready_home`, `settings_update_auto_download`, `settings_update_auto_download_description`

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun homeSaysUpdateReadyAndOpensInstall()
@Test fun aClearedDownloadGoesBackToTheDownloadButton()
@Test fun aManualDownloadSignedWithAnotherKeyIsNotInstallable()
@Test fun aboutTurnsAutomaticDownloadsOff()
```

- [ ] **Step 2: Implement**: adopt a found file as the READY stage on create, on resume and when the notice is tapped; run `UpdateApkCheck` on manual downloads too.
- [ ] **Step 3: Run** `*ReadyUpdateUiTest`, `*ManualUpdateUiTest`, `*UpdateHomeAvailabilityTest`, `*UpdatePromptDialogTest`: all pass.
- [ ] **Step 4: Commit** "Show when an update is ready to install"

## GitHub

### Task 5: Signed release build

**Files:**
- Create: `.github/workflows/monjaro-release.yml`

**Interfaces:**
- Consumes: `DIPLAY_UPDATE_REPOSITORY`, `DIPLAY_BUILD_NUMBER`, and the signing variables `mobile/build.gradle.kts` already reads
- Produces: a release with `DiPlay-<version>.apk` and `SHA256SUMS.txt`

```yaml
# GitHub secrets
MONJARO_KEYSTORE_BASE64:
MONJARO_KEYSTORE_PASSWORD:
MONJARO_KEY_PASSWORD:
MONJARO_KEY_ALIAS:
MONJARO_IDENTITY_BASE64:      # offline-mfi/identity.pk8
MONJARO_CERTIFICATE_BASE64:   # offline-mfi/certificate.p7b
```

- [ ] **Step 1: Write the workflow**: tags `v*-monjaro.*`; the tag's upstream part must equal `versionName`; tests and lint run in a step without secrets or update variables; secrets are written under `$RUNNER_TEMP`; only the publishing job may write contents.
- [ ] **Step 2: Check it** with `actionlint`, and run the tag parsing locally with a good and a bad tag.
- [ ] **Step 3: Commit** "Build and publish Monjaro releases on GitHub"

### Task 6: Tracking our changes

**Files:**
- Create: `MONJARO.md`, `.github/workflows/upstream-release.yml`

- [ ] **Step 1: Write `MONJARO.md`**: every change with its reason, main files and whether upstream could take it; the sync steps as commands; how to publish a version.
- [ ] **Step 2: Write the weekly check**: compare the newest upstream release tag with `monjaro`, do a trial merge, open one issue per release with the clashing files.
- [ ] **Step 3: Check it** with `actionlint`, and run its script locally against upstream.
- [ ] **Step 4: Commit** "Track our changes and watch upstream releases"

## Verification

### Task 7: Whole branch

- [ ] **Step 1:** Run all unit tests and `:mobile:lintDebug`: no failures.
- [ ] **Step 2:** Build a signed APK with a build number and repository; confirm version name, version code, signer and that updates are on.
- [ ] **Step 3:** Independent review of the whole branch; fix what it finds.
- [ ] **Step 4:** In the car: the installer opens, an update keeps the settings, and a download does not disturb CarPlay.
