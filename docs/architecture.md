# Architecture

How this fork is built up.
Update this document in the same commit whenever modules, data flows, or top-level directories change.

## System overview

DiPlay is an Android app that runs in the car and shows CarPlay from an iPhone.
This fork adds what the Geely Monjaro (KX11, Android 9) needs and publishes its own signed versions.

## Modules

| Module | Holds |
| --- | --- |
| `mobile` | The app that is installed in the car |
| `common` | Screens, settings, services and updates; our code is in `Monjaro*.kt` and `update/` |
| `shared` | CarPlay protocol, audio, video and networking |
| `automotive`, `samples` | Upstream's other apps, which we do not publish |

## Flow in the car

```text
iPhone --Wi-Fi--> shared (session, audio, video)
                    |
                    +--> common (CarPlay screen, settings)
                    |
                    +--> MonjaroClusterMap --> driver display
                    |
                    +--> MonjaroTurnBroadcasts --> Mspeed / HUD
```

## Flow of an update

```text
owner tags main --> monjaro-release.yml --> GitHub release
                                              |
DiPlay checks <-------------------------------+
  |
  +--> download --> checksum and key check --> "Update ready"
```

## Source tree

| Path | Purpose |
| --- | --- |
| `MONJARO.md` | Our changes, and how to merge an upstream release |
| `CLAUDE.md` | Agent guide, non-negotiables, and definition of done |
| `docs/` | Upstream's documents and our living reference documents |
| `docs/dev/` | Point-in-time specs, plans, test-run reports, and ADRs |
| `.githooks/` | Local Git hooks |
| `.github/` | Issue forms and workflows |
| `scripts/` | Guardrails, version and upstream checks, and upstream's build scripts |
