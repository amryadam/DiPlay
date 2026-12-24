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
| `main` | An exact copy of upstream; never commit here |
| `monjaro` | This app: upstream plus our changes |
| `sync/<version>` | One upstream release being merged and tested |

## Our changes

Add a row here with every new change.
`git log main..monjaro` lists the exact commits.

| Change | Why | Where |
|---|---|---|
| KX11 support | Android 9 ECARX unit needs its own defaults, displays and wheel keys | `Monjaro*.kt`, `CarPlayHostActivity.kt` |
| Start with the car | The firmware never sends the normal boot broadcast to apps | Ported from upstream pull request [#1443](https://github.com/shihabal3amri/DiPlay/pull/1443) |
| Call and voice fixes | Calls rang twice, and voice broke up after a Wi-Fi gap | `AndroidMediaSink.kt`, `MicrophoneUplink.kt` |
| Wi-Fi beside the hotspot | The car must stay able to join the iPhone's hotspot during CarPlay | `CarPlayHostActivity.kt` |
| Map and turns on the driver screen | Shows CarPlay's map and turn arrows through Mspeed | `MonjaroClusterMap*.kt`, `MonjaroTurnBroadcasts.kt` |
| Geely branding | The car was shown as a BYD | `AirPlayPersistence.kt` |
| Reopen when the iPhone returns | Disconnect also blocked a driver who had left and come back | `PhoneWakeHold.kt` |
| Hotspot finder | Android searches too rarely to notice the iPhone's hotspot | `MonjaroHotspotFinder.kt` |
| Automatic updates | Updates come from this repository, signed with our key | `update/`, `monjaro-release.yml` |

## Merge an upstream release

A weekly check opens an issue for each new upstream release.
Merge, never rebase, so published history does not change.

```sh
git fetch upstream --tags
git push origin v0.2.24^{commit}:refs/heads/main  # main stays a copy of upstream
git switch -c sync/0.2.24 monjaro
git merge v0.2.24                                 # resolve conflicts, keep upstream's style
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintDebug
# test in the car, then:
git switch monjaro
git merge --no-ff sync/0.2.24
```

Check these after every merge:

- Drop a change of ours when upstream now does the same.
- Keep upstream's `versionCode` and `versionName` in `mobile/build.gradle.kts` as they are.

## Publish a version

The number after `monjaro.` goes up by one each time and never goes back to 1 for the same upstream version.

```sh
git switch monjaro
git tag v0.2.23-monjaro.1
git push origin monjaro v0.2.23-monjaro.1
```

GitHub tests, builds, signs and publishes it.
The car finds it within about six hours of use, downloads it and shows **Update ready**.

A version with a problem is replaced by publishing a newer one.
Deleting a release does not undo it in a car that already installed it.

## First-time GitHub setup

- In a fork, open the Actions tab and enable workflows, and enable `Watch upstream releases`.
  GitHub keeps both off in a new fork, without an error.
- Make `monjaro` the default branch, because scheduled checks run only from there.
- Turn on Issues, which GitHub turns off in forks.
- Turn off the workflow `Publish download site`, which is for upstream's website.
- Allow only the owner to create tags like `v*-monjaro.*`, because a tag starts a signed build.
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
