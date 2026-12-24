# DiPlay documentation

Start with [CLAUDE.md](../CLAUDE.md) at the repository root for the short agent guide.

Each living reference document below has one job and one edit trigger.
A document that contradicts the code is a defect; update it in the same commit as the change that made it wrong.

| Document | Covers | Edit it when |
| --- | --- | --- |
| [architecture.md](architecture.md) | system overview, module boundaries, runtime topology, request/data flow, and source tree | a module, boundary, dependency direction, runtime component, or tree layout changes |
| [standards.md](standards.md) | engineering posture, stack conventions, code comments standard, and automated scanner checks | a coding convention, comment rule, or automated check changes |
| [TESTING.md](TESTING.md) | upstream's car test steps, our definition of done, `scripts/verify`, and manual test-run reports | a test tier, runner, `scripts/verify` rule, or definition of done changes |
| [development.md](development.md) | local prerequisites, hook setup, `feature -> dev -> main` workflow, worktrees, hotfixes, reverts, guardrails, and GitHub Free limits | the local toolchain, setup steps, branching rules, or guardrails change |
| [release.md](release.md) | version numbers, owner-only tags, hotfix releases, and how the car receives an update | the release process or tag rules change |
| [issues.md](issues.md) | the four issue types, title rules, labels, lifecycle, and `scripts/labels.sh` | a label, issue form field, or lifecycle rule changes |

The other files in this folder come from upstream.
[MONJARO.md](../MONJARO.md) lists our own changes.

## Features

One document per feature or module with real code lives under `docs/features/`.
Each feature document opens with `## Invariants` and is created in the commit that gives the module its first real code.
Read the relevant feature document before modifying a module's internals.

## Development docs

Point-in-time working documents (`specs/`, `plans/`, `test-runs/`, `adrs/`) live under [docs/dev/](dev/README.md) and are separate from living reference docs.
Never cite or link specific dated or numbered development files from source comments or living documentation.
