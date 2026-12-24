# Releases

How a version is numbered, published and received by the car.

## Version numbers

A tag looks like `v0.2.23-monjaro.5`: the upstream version, then our own build number.
The build number goes up by one each time, from 1 to 999, and starts again at 1 only for a new upstream version.
The car compares both parts and installs only a higher one.

- **Owner-only tagging:** agents never create, move, delete, or push `v*` tags (`scripts/guard` blocks all of those).
- **Fixed tags:** a published tag never moves to another commit.
- **Upstream's tags stay upstream:** never push them here.

## Publish a version

After a `dev -> main` pull request is merged, the owner tags `origin/main`:

```bash
git fetch origin
git tag v0.2.23-monjaro.N origin/main
git push origin v0.2.23-monjaro.N
```

For a hotfix, merge its pull request into `main`, tag `origin/main`, then back-merge `origin/main` into `dev` as described in [development.md](development.md).

## What GitHub does

`.github/workflows/monjaro-release.yml` runs on such a tag:

1. Refuses a tag that is not on `main` or does not match the version in `mobile/build.gradle.kts`.
2. Runs the unit tests and lint.
3. Builds and signs the app with the repository secrets listed in [MONJARO.md](../MONJARO.md).
4. Refuses an app that is not signed with our key.
5. Publishes the app and its checksums as a GitHub release.

The tests, lint and signed build run side by side.
They reuse results that the last `Android checks` run on `main` stored, so tag a version after that run has finished.
A tag can read this cache but never changes it.

## What the car does

DiPlay checks for a version two minutes after it opens, and then about every six hours.
It downloads the new version, checks it and shows **Update ready**.
The driver confirms the installation.

Replace a version that has a problem by publishing a newer one.
