# Issues

How to open, label, triage, and close an issue in `amryadam/DiPlay`.
The forms under `.github/ISSUE_TEMPLATE/` prompt for the fields below, and `scripts/labels.sh` creates every label listed here.

## Invariants

- One issue is one change.
  If a title needs "and", split it into two issues.
- Every open issue carries exactly one `type:*` label and at least one `area:*` label.
- An issue without a `priority:*` label is not triaged yet and keeps `status:needs-triage` until prioritized.
- An issue somebody is actively working on has an assignee; there is no in-progress label.
- Never paste a secret, password, token, or sensitive user data into an issue; redact logs first.

## Types

Choose the matching issue form under `.github/ISSUE_TEMPLATE/`; blank issues are disabled.

| Type | Use it for | Example title |
| --- | --- | --- |
| `type:bug` | Behaviour that differs from the docs, spec, or contract | `Request handler returns 500 when token is expired` |
| `type:feature` | New behaviour a user or client can observe | `Add CSV export endpoint for audit events` |
| `type:task` | Work with no new behaviour: refactor, dependency bump, CI, infra, tests | `Upgrade container base image to latest LTS` |
| `type:docs` | A reference document under `docs/` that is wrong or missing | `development.md omits hotfix back-merge step` |

While this repository is private, report security issues as ordinary issues labeled `priority:p0` so only collaborators can read them, and keep details out of public channels.
If the repository becomes public, move security reports to GitHub private vulnerability reporting and update this section.

## Title

- Use the imperative mood for `feature`, `task`, and `docs` ("Add", "Remove", "Upgrade" — not "Added" or "Adding").
- State the symptom and trigger for `bug` (what goes wrong and when).
- Keep titles to 60 characters or fewer with no trailing period and no `[bug]` or `feat:` prefix (the label carries the type).

## Body

| Form | Required fields |
| --- | --- |
| Bug | `Summary`, `Steps to reproduce`, `Expected`, `Actual`, `Environment` (`Logs` optional, redacted) |
| Feature | `Problem`, `Proposed behaviour`, `Acceptance criteria` (`Out of scope`, `Spec` optional) |
| Task | `What`, `Why`, `Done when` |
| Docs | `Document`, `What is wrong or missing` |

## Labels

| Group | Label | Meaning |
| --- | --- | --- |
| type | `type:bug` | Something does not work as documented |
| type | `type:feature` | New behaviour a user or client can see |
| type | `type:task` | Work with no new behaviour |
| type | `type:docs` | A reference document is wrong or missing |
| priority | `priority:p0` | Broken now; drop other work |
| priority | `priority:p1` | Next, before any new feature |
| priority | `priority:p2` | Soon; planned, not urgent |
| priority | `priority:p3` | Someday; keep it, do not plan it |
| status | `status:needs-triage` | New; nobody has set a priority yet |
| status | `status:blocked` | Waiting on another issue or a decision; explain in a comment |
| resolution | `resolution:duplicate` | Closed; another issue covers it |
| resolution | `resolution:wontfix` | Closed; it will not be done, and a comment says why |
| area | `area:*` | Repository-specific subsystem labels configured in `scripts/labels.sh` |

When a new module or subsystem gains its feature document under `docs/features/`, add its `area:*` label to `scripts/labels.sh` and document it in this table in the same commit.

## Lifecycle

1. **Open** using a form under `.github/ISSUE_TEMPLATE/`, which applies `type:*` and `status:needs-triage`.
2. **Triage** by adding one `priority:*` label and the relevant `area:*` labels, then removing `status:needs-triage`.
3. **Start** by assigning yourself and cutting a work branch in a git worktree off `origin/dev` named `<type>/<issue-number>-<short-name>` (`fix/` for bugs, `feature/`, `chore/`, or `docs/` for the others).
4. **Reference** with `Refs #<issue-number>` in commit bodies on the work branch.
5. **Close** with `Closes #<issue-number>` in the final commit body or promotion PR into `main` (because `main` is the default branch, merging into `main` closes the issue automatically), or close manually once merged into `dev`/`main` as appropriate.

To close an issue without code changes, apply `resolution:duplicate` (linking the other issue) or `resolution:wontfix` (explaining why), then close.

## Labels script

`scripts/labels.sh` creates or updates every label with `gh label create --force` and removes GitHub default labels this scheme replaces unless an issue still references them:

```bash
bash scripts/labels.sh
```
