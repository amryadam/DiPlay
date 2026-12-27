# DiPlay for the Geely Monjaro (KX11)

This is DiPlay with changes for the Geely Monjaro (KX11).
The original project, called upstream here, is [shihabal3amri/DiPlay](https://github.com/shihabal3amri/DiPlay).
Both are licensed under GPL-3.0.

## Contents

- [Branches](#branches)
- [Our changes](#our-changes)
- [Merge an upstream release](#merge-an-upstream-release)
- [Publish a version](#publish-a-version)
- [First-time GitHub setup](#first-time-github-setup)

## Branches

| Branch | Holds |
|---|---|
| `main` | The released app; versions are tagged here |
| `dev` | Finished work that waits for the next version |
| `feature/`, `fix/`, `chore/`, `docs/` | One change each, merged into `dev` |

Upstream is not a branch of this repository.
It is the Git remote `upstream`:

```sh
git remote add upstream https://github.com/shihabal3amri/DiPlay
git fetch upstream --no-tags
```

Fetch it without tags, and never push its tags here.

## Our changes

Add a row here with every new change.
`git log upstream/main..main` lists the exact commits.

| Change | Why | Where |
|---|---|---|
| KX11 support | Android 9 ECARX unit needs its own defaults, displays and wheel keys | `Monjaro*.kt`, `CarPlayHostActivity.kt` |
| Start with the car | The firmware never sends the normal boot broadcast to apps | Ported from upstream pull request [#1443](https://github.com/shihabal3amri/DiPlay/pull/1443) |
| Car's phone during CarPlay | The car's own contacts need its Bluetooth phone, which makes CarPlay calls ring twice | `CarCallLinkDrop.kt` |
| Call and voice fixes | Calls rang twice, and voice broke up after a Wi-Fi gap | `AndroidMediaSink.kt`, `MicrophoneUplink.kt` |
| Wi-Fi beside the hotspot | The car must stay able to join the iPhone's hotspot during CarPlay | `CarPlayHostActivity.kt` |
| Map and turns on the driver screen | Shows CarPlay's map, by itself on every connection, and turn arrows through Mspeed | `MonjaroClusterMap*.kt`, `MonjaroTurnBroadcasts.kt` |
| Geely branding | The car was shown as a BYD | `AirPlayPersistence.kt` |
| Reopen when the iPhone returns | Disconnect also blocked a driver who had left and come back | `PhoneWakeHold.kt` |
| Hotspot finder | Android searches too rarely to notice the iPhone's hotspot | `MonjaroHotspotFinder.kt` |
| Automatic updates | Updates come from this repository, signed with our key | `update/`, `monjaro-release.yml` |

## Merge an upstream release

A weekly check opens an issue for each new upstream release.
Merge, never rebase, so published history does not change.

```sh
git fetch upstream refs/tags/v0.2.24
git worktree add ../DiPlay-upstream -b chore/upstream-0-2-24 origin/dev
cd ../DiPlay-upstream
git merge FETCH_HEAD    # resolve conflicts, keep upstream's style
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintDebug
```

Test the result in the car, then merge the branch into `dev` like any other change.

Check these after every merge:

- Drop a change of ours when upstream now does the same.
- Keep `.github/workflows/pages.yml` deleted; it publishes upstream's website.
- Keep upstream's `versionCode` and `versionName` in `mobile/build.gradle.kts` as they are.

## Publish a version

The number after `monjaro.` goes up by one each time and never goes back to 1 for the same upstream version.

Merge `dev` into `main` with a pull request first.
Only the repository owner tags a version:

```sh
git fetch origin
git tag v0.2.23-monjaro.2 origin/main
git push origin v0.2.23-monjaro.2
```

GitHub tests, builds, signs and publishes it.
The car finds it within about six hours of use, downloads it and shows **Update ready**.
A download that breaks off continues where it stopped, also after the next start of DiPlay.
The first time, DiPlay asks for the permission to install apps, because the car's own installer shows an empty page instead.

A version with a problem is replaced by publishing a newer one.
Deleting a release does not undo it in a car that already installed it.

## First-time GitHub setup

- Add these repository secrets:

```yaml
MONJARO_KEYSTORE_BASE64:     # the signing keystore, in base64
MONJARO_KEYSTORE_PASSWORD:
MONJARO_KEY_PASSWORD:
MONJARO_KEY_ALIAS:
MONJARO_IDENTITY_BASE64:     # offline-mfi/identity.pk8, in base64
MONJARO_CERTIFICATE_BASE64:  # offline-mfi/certificate.p7b, in base64
```

The two CarPlay files end up inside the public app, where anyone can extract them.
Upstream's app contains such files too, and its README says so.
They stay out of the source code all the same.

Keep a private copy of the signing keystore.
Without it, a new version cannot be installed over the old one.
