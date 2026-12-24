# Development

Local toolchain setup, the sequential `feature -> dev -> main` workflow, guardrail layers, and the limits of enforcement on GitHub Free private repositories.

## Prerequisites

Verify these tools are installed before working in `DiPlay`:

| Tool | Minimum version / requirement | Purpose |
| --- | --- | --- |
| `git` | 2.38 or newer | Worktrees and `--path-format=absolute --git-common-dir` |
| `gh` | Authenticated with `repo` and `workflow` scopes | Pull requests, labels, releases, and workflow runs |
| `python3` | 3.10 or newer | `scripts/comment-standards-check.py` and release notes |
| `jq` | Current stable | `scripts/guard`, `scripts/after-the-fact`, `scripts/github-settings.sh` |
| `shellcheck` | Current stable | Local and CI linting of shell scripts and hooks |

## First-clone setup

Git does not clone local repository configuration.
Run `install-hooks` once after cloning:

```bash
bash scripts/install-hooks
```

`scripts/install-hooks` is safe to run again and configures three local settings across the main checkout and all linked worktrees:

```bash
git config --local core.hooksPath "<main-checkout>/.githooks"
git config --local branch.dev.mergeoptions "--no-ff"
git config --local pull.ff "only"
```

Setting `pull.ff` to `only` ensures `git pull` on a stale `dev` fast-forwards cleanly instead of creating a merge commit because of `branch.dev.mergeoptions`.
`install-hooks` also restores execute permissions on every file under `.githooks/`.

For AI agent sessions, `.claude/settings.json` registers two hooks automatically:

- `SessionStart`: runs `bash "$CLAUDE_PROJECT_DIR/scripts/install-hooks" --quiet`.
- `PreToolUse` (`Bash`): runs `bash "$CLAUDE_PROJECT_DIR/scripts/guard"` before any Bash command executes.

## Sequential branching workflow

```text
worktree (feature/fix/chore/docs)
  --[--no-ff merge or PR]--> dev
    --[merge-commit PR]--> main --[owner v* tag]--> monjaro-release.yml

hotfix/* (from newest v* tag, or main if none)
  --[merge-commit PR]--> main --[owner v* tag on hotfix tip]
                           |
                           +--[--no-ff back-merge]--> dev
```

The main checkout stays on `dev`.
Git refuses to check out `dev` in a second worktree, so work happens in linked worktrees and integrations into `dev` happen in the main checkout.

### Allowed branch names

Every work branch must match `^(feature|fix|chore|docs|hotfix)/([0-9]+-)?[a-z0-9]+(-[a-z0-9]+)*$`.

| Prefix | Cut from | Merged into | Purpose |
| --- | --- | --- | --- |
| `feature/` | `origin/dev` | `dev` (`--no-ff`) | New behaviour |
| `fix/` | `origin/dev` | `dev` (`--no-ff`) | Bug fix or revert |
| `chore/` | `origin/dev` | `dev` (`--no-ff`) | Refactor, CI, tooling, deps |
| `docs/` | `origin/dev` | `dev` (`--no-ff`) | Reference docs |
| `hotfix/` | Newest stable `v*` tag (or `origin/main` before first tag) | `main` (merge-commit PR), then `main` back-merged into `dev` (`--no-ff`) | Urgent production fix |

### 1. Start a work branch in a worktree

Never edit files directly on `dev` or `main`.
Create a linked worktree off `origin/dev`:

```bash
git fetch origin
git worktree add ../DiPlay-<slug> -b <type>/<issue>-<slug> origin/dev
```

Commit small, focused changes inside the worktree.
Include `Refs #<issue>` in commit bodies, and `Closes #<issue>` on the final commit when closing an issue.

### 2. Integrate into `dev`

From the main checkout on `dev`, fast-forward `dev` to `origin/dev` first, then merge with `--no-ff` and push:

```bash
git fetch origin
git merge --ff-only origin/dev
git merge --no-ff <branch> -m "Merge branch '<branch>' into dev"
git push origin dev
```

Never fast-forward a work branch into `dev`, never squash-merge, and never rebase-merge.
If `scripts/verify` exists and is executable, `.githooks/pre-push` runs it automatically before allowing `git push origin dev`.

### 3. Clean up the worktree and branch

Once merged into `dev`, remove the worktree and delete the local (and any remote) work branch:

```bash
git worktree remove ../DiPlay-<slug>
git branch -d <branch>
git push origin --delete <branch>   # only if the branch was pushed to origin
```

To archive an abandoned unmerged branch before deleting it, push a ref under `refs/archive/<branch>` first.

### 4. Promote `dev` to `main`

Open a pull request from `dev` into `main`, wait for the `checks` job in `flow.yml` to succeed, and merge using **Create a merge commit** only:

```bash
gh pr merge <number> --merge
```

Agents promote `dev -> main` only when explicitly asked by the user.
Never pass `-d` or `--delete-branch` to `gh pr merge`: doing so on a `dev -> main` pull request deletes `dev`.
Merged work-branch PRs (`feature/*`, `fix/*`, `chore/*`, `docs/*`, `hotfix/*`) are cleaned up automatically by `.github/workflows/cleanup-merged-branch.yml` without deleting `dev` or `main`.

### 5. Hotfix workflow

Use `hotfix/*` only when production needs an urgent fix while `dev` or `main` holds unreleased work:

1. Cut the branch from the newest stable `v*` tag (or `origin/main` if no `v*` tag exists yet):

```bash
git fetch origin --tags
git worktree add ../DiPlay-hotfix-<slug> -b hotfix/<issue>-<slug> <newest-stable-tag>
```

2. Never merge or cherry-pick `dev` into a `hotfix/*` branch; `scripts/flow-check` and `.githooks/pre-merge-commit` reject it.
3. Push `hotfix/<issue>-<slug>`, open a pull request into `main`, wait for `checks`, and merge with `gh pr merge <number> --merge`.
4. The repository owner tags the hotfix branch's last commit (never `main`, which may contain unreleased work) as described in [docs/release.md](release.md).
5. Back-merge `origin/main` into `dev` with `--no-ff` from the main checkout so `dev` receives the fix:

```bash
git fetch origin
git merge --ff-only origin/dev
git merge --no-ff origin/main -m "Merge branch 'origin/main' into dev"
git push origin dev
```

### 6. Reverting changes

Never run `git revert` directly on `dev` or `main`:

- Cut `fix/revert-<slug>` from `origin/dev`, run `git revert -m 1 <merge-sha>`, and integrate it normally.
- On a `hotfix/revert-<slug>` branch, revert the feature's own merge commit, never a `dev -> main` promotion merge; back-merging `main` into `dev` would otherwise remove every feature in that promotion from `dev`.
- To re-land a reverted branch later, revert the revert commit; merging the original branch again does nothing because Git already considers it merged.

### 7. Restoring a deleted `dev`

If someone accidentally deletes `dev` on GitHub after a `dev -> main` promotion PR, `dev`'s last commit is the second parent of that promotion merge commit:

```bash
git push origin <promotion-merge-sha>^2:refs/heads/dev
```

### 8. `.github/flow-exceptions`

Because `dev` is never rewritten, `.github/flow-exceptions` is the recorded escape hatch if a direct non-merge commit accidentally reaches remote `dev`.
Add one line containing the full 40-character commit SHA and a plain reason, only with explicit owner approval, through a normal work branch.
It is a visible audit record, not access control.

## Guardrail layers

| Layer | File(s) | What it enforces |
| --- | --- | --- |
| Agent guard | `.claude/settings.json`, `scripts/guard` | Blocks `push-main`, `direct-commit`, `merge-main`, `no-ff`, `squash-merge`, `pr-merge`, `pr-delete-branch`, `force-push`, `delete-main-dev`, `version-tag`, `no-verify`, `hooks-path`, and mutating `gh-api-write` calls on this repo |
| Local git hooks | `.githooks/*` | Blocks direct commits on `main`/`dev`, merges into `main`, `dev` merges into `hotfix/*`, non-merge pushes to `dev`, rewrites, and `flow-check` failures; warns when a work branch starts from `main` behind `dev` |
| PR and branch gate | `.github/workflows/flow.yml`, `scripts/flow-check` | Checks branch names, PR targets, `dev` merge commits, `hotfix/*` base, absence of `dev` in `hotfix/*`, non-empty alarm files, comment standards, `shellcheck`, and compile/lint |
| Repo settings | `scripts/github-settings.sh` | Sets `default_branch=main`, `allow_merge_commit=true`, `allow_squash_merge=false`, `allow_rebase_merge=false`, `delete_branch_on_merge=false` |
| Safe branch cleanup | `.github/workflows/cleanup-merged-branch.yml` | Deletes merged work branches (`feature/*`, `fix/*`, `chore/*`, `docs/*`, `hotfix/*`) only if unchanged and unused as a base; never touches `dev` or `main` |
| Rulesets (when plan allows) | Applied by repo configuration | Protects `main`, `dev`, and `v*` tags on GitHub |
| Post-push alarm | `.github/workflows/after-the-fact.yml`, `scripts/after-the-fact` | Opens or updates a `priority:p0` issue if any commit reaches `main` outside a checked PR from `dev` or `hotfix/*` |

## Limits on GitHub Free private repositories

- **No server-side push or tag rejection without Rulesets:** on a private GitHub Free repository where GitHub Rulesets are unavailable, GitHub itself cannot block a direct push to `main` or `dev`, a force-push, a direct merge, or creating/deleting a `v*` tag.
  Local `.githooks/*`, `scripts/guard`, `flow.yml`, and `after-the-fact.yml` catch mistakes, not a determined push bypassing local hooks.
- **Alarm blind spot on workflow deletion:** GitHub executes the workflow file present in the pushed commit itself.
  A direct push to `main` that deletes or blanks `.github/workflows/after-the-fact.yml` triggers no alarm at the instant of that push; the first run after `after-the-fact.yml` is restored walks back to the removal commit and reports the missing range.
- **Zero tests in CI:** `flow.yml` runs static checks and compilation only (never unit or integration tests).
  Running tests remains a local discipline unless the repository provides an executable `scripts/verify`, which `.githooks/pre-push` executes on pushes to `dev`.
