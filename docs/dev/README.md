# Development docs

Point-in-time working artifacts live under `docs/dev/` and are kept separate from the Tier 1 living reference docs in `docs/`.

| Folder | Holds | Filename pattern |
| --- | --- | --- |
| `docs/dev/specs/` | Design documents and architecture specs | `YYYY-MM-DD-<topic>-design.md` |
| `docs/dev/plans/` | Step-by-step implementation plans | `YYYY-MM-DD-<topic>.md` |
| `docs/dev/test-runs/` | Manual verification and end-to-end run reports | `YYYY-MM-DD-HHMM-<topic>.md` |
| `docs/dev/adrs/` | Architecture decision records | `NNNN-<topic>.md` |

## Rules

- **Not authoritative current state:** documents here capture decisions and plans at the time they were written.
  When behaviour changes, update the Tier 1 living docs in `docs/`, not old files in `docs/dev/`.
- **Superpowers path override:** save design specs to `docs/dev/specs/YYYY-MM-DD-<topic>-design.md` and implementation plans to `docs/dev/plans/YYYY-MM-DD-<topic>.md` (never `docs/superpowers/`).
- **No cross-references from code or living docs:** never cite specific dated or numbered files under `docs/dev/` in source comments or living `docs/`.
  Write the rule itself where the code lives.
