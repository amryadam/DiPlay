# Automatic updates for the Monjaro fork

## Contents

- [Intent](#intent)
- [Goals and limits](#goals-and-limits)
- [Approaches](#approaches)
- [Decisions](#decisions)
- [Following the original project](#following-the-original-project)
- [What the driver sees](#what-the-driver-sees)
- [Left to the builder](#left-to-the-builder)

## Intent

GitHub builds and signs the app.
DiPlay in the car finds the new build, downloads it and offers to install it, so updates no longer need a cable.

## Goals and limits

| Kind | Item |
|---|---|
| Goal | A new version tag produces a tested, signed release without manual build steps |
| Goal | The car finds and downloads that release by itself |
| Goal | Settings survive the update |
| Non-goal | Silent installation: Android 9 does not allow it for a normal app |
| Non-goal | Creating the GitHub project and its secrets; that is guided separately |
| Anti-goal | An update prompt over CarPlay, or an installation that starts by itself |
| Anti-goal | Signing keys or CarPlay authentication files in the source tree |

## Approaches

| Approach | Trade-off | Result |
|---|---|---|
| Reuse DiPlay's updater with a public GitHub project | Small change, no password in the car; code and app are visible to everyone | **Picked by the owner** |
| Same updater with a private project | Needs an access key in the car, and updates stop when it expires | Rejected |

## Decisions

### Version numbers

```text
tag          v0.2.23-monjaro.5
versionName  0.2.23-monjaro.5
versionCode  42005              # upstream code 42 * 1000 + build number 5
```

A build without a build number keeps `0.2.23` and `42`.
`0.2.23-monjaro.1` is newer than `0.2.23`, and `0.2.24` is newer than any `0.2.23-monjaro.N`.

### Build inputs

```yaml
DIPLAY_UPDATE_REPOSITORY: owner/name   # empty: updates stay off in that build
DIPLAY_BUILD_NUMBER: "5"               # 1 to 999, taken from the tag
```

### Checking and downloading

- Check two minutes after DiPlay opens, and then about every 6 hours.
- Retry 5 minutes after a failed attempt, because the car often gets internet late.
- Download over any working internet, about 20 MB, once per release.
- Check the saved file again before installing, because a car can cut the power at any moment.
- A setting turns automatic downloads off; it is on by default.

### Before offering to install

The downloaded file must pass all of these, or it is deleted:

- its SHA-256 matches the release's `SHA256SUMS.txt`;
- its package name is this app's;
- its version code is higher than the installed one;
- it is signed with the same key as the installed app.

### GitHub build

- Runs on tags like `v0.2.23-monjaro.5`.
- Runs the unit tests and lint before the signed build.
- Publishes the APK and `SHA256SUMS.txt` as a release.
- Reads the signing key, its passwords and the two CarPlay authentication files from GitHub secrets.

## Following the original project

The original project is `shihabal3amri/DiPlay`, called upstream here.

| Branch | Holds |
|---|---|
| `main` | The released app; versions are tagged here |
| `dev` | Finished work that waits for the next version |
| `chore/upstream-<version>` | A short-lived branch where one upstream release is merged and tested |

- Upstream is a Git remote, not a branch of our repository.
- Upstream releases are merged, not rebased, so published history never changes.
- `MONJARO.md` lists every change of ours, why it exists and where it lives.
- `git log upstream/main..main` is the exact list of our commits.
- A weekly GitHub check opens an issue when upstream publishes a release, and says whether it merges cleanly.
- The check never merges by itself: our KX11 fixes need a review and a car test.
- New code goes into its own files where possible, so upstream merges stay small.

## What the driver sees

```text
Home:      [ Update ready ]        # opens Settings → About
About:     Installed version: 0.2.23-monjaro.4
           Latest available version: v0.2.23-monjaro.5
           ( Install v0.2.23-monjaro.5 )
Android:   Do you want to install an update?  → Install → Open
```

## Left to the builder

- Where the verified download is kept, as long as Android may clear it safely.
- The wording of the new texts in each language.
- To test in the car: Android's installer opens, and a download does not disturb wireless CarPlay.
