# Engineering standards

Posture, stack conventions, the Code Comments Standard, and automated checks for `DiPlay` (`generic`).

## Posture

- Target the current stable toolchain for `generic`; avoid defending obsolete compatibility floors.
- Delete unused code rather than deprecating it, and migrate call sites directly instead of adding compatibility shims or fallback wrappers unless a task explicitly requires one.
- Keep configuration explicit and validated at startup rather than reading ad hoc environment variables across modules.

<!-- STACK_STANDARDS_START -->
## Stack conventions (Android, Kotlin)

- **Toolchain and fast CI check:** keep build and lint steps deterministic and fast.
  `.github/workflows/flow.yml` runs `shellcheck` across tracked shell scripts and `.githooks/`, and runs `scripts/lint.sh` if present, without running test suites on CI.
- **Boundaries and config:** keep module interfaces explicit, validate configuration at startup, and never put keys or authentication files in the source tree.
- **Local verification:** `.githooks/pre-push` runs `scripts/verify` before a push to `dev`; run the unit tests from [TESTING.md](TESTING.md) yourself.

### Comment syntax and limits

- **Summary first:** open every module, type, or function doc comment with 1–2 plain-English sentences stating its current contract.
- **ASCII diagrams and contract labels:** keep ASCII flow or state diagrams to plain ASCII (`->`, `+--`, `|--`, `|`, `-`) at most 68 columns wide, and attach labeled contract lines (`Preconditions:`, `Guarantees:`, `Side effects:`, `Throws:`, `Examples:`) on non-trivial functions.
- **Landmarks and bans:** mark multi-step orchestrating functions (~25+ lines) with numbered phase comments (`// 1. ...` or `# 1. ...`), and obey all bans on locators, refactor history, debugging diaries, and ALL-CAPS emphasis words.
<!-- STACK_STANDARDS_END -->

## Comments

Every code comment must be self-contained: a reader with only the code in front of them understands the contract without opening another document or wading through walls of prose.

### 1. Summary first, plain English

Open every doc comment with 1–2 direct sentences stating what the type, function, or module does or enforces right now.
Lead with the contract, not backstory, literary framing, or refactor history.

### 2. ASCII diagrams for flow, pipelines, state machines, and locking

Use ASCII diagrams whenever explaining a request or filter pipeline, lifecycle state machine, transaction sequence, lock hierarchy, or concurrency race.
Use plain ASCII box and arrow characters (`->`, `+--`, `|--`, `|`, `-`) — never Unicode box-drawing glyphs (`U+2500`–`U+257F`, such as `┌`, `─`, `│`).
Keep every content line inside a diagram strictly at most 68 columns (after stripping any comment prefix and one leading space, with tabs expanded to 8-column stops) so diagrams render cleanly without soft-wrapping.

```text
Request  -> auth -> validate -> handler -> serialize
         <- problem mapper    <- domain error
```

### 3. Decision and truth tables for branching rules

Use structured tables (or lists where the language's doc renderer does not support tables) for decision matrices, precedence layers, and state-by-route behaviour instead of multi-paragraph conditionals.
Reserve diagram blocks for flow diagrams, pipelines, lock orders, state machines, and snippets; ASCII `---+---` tables inside code or `<pre>` diagram blocks are rejected where structured tables exist.

### 4. Structured contract headers

On non-trivial services, handlers, filters, repositories, and helpers, place short labeled lines right below the summary when applicable:

```text
Transaction: opens write tx | requires caller tx | outside tx
Locking: row lock acquired before state mutation
Lifecycle: initialized once at startup before serving traffic
Preconditions: caller validates tenant and auth context
Guarantees: atomic state transition before returning
Side effects: mutates session state and emits audit event
Throws: domain validation error when input violates invariant
```

### 5. Coordinator-level overview, not repeated helper essays

Place the module or feature architecture diagram once on the coordinator type, service, or package doc.
Private helpers document only local, non-obvious invariants instead of repeating the surrounding subsystem's architecture.

### 6. Numbered step landmarks in orchestrating methods

In multi-step orchestrating methods (~25+ lines with distinct phases), place brief numbered phase markers (`// 1. ...`, `// 2. ...`, or `# 1. ...` in Python/shell) in the method body so readers can trace execution order directly in the code.

### 7. Concrete input -> output examples for transforms and parsers

For normalizers, formatters, URL/domain matchers, and parsers, show 1–3 concrete `input -> output` examples instead of prose edge-case paragraphs:

```text
Examples: " a@b.com " -> "a@b.com", "   " -> null, null -> null.
```

### 8. Proportional length and explicit bans

| Code complexity | Target comment size |
| --- | --- |
| Self-evident getters, trivial types, 1-line pass-throughs | 0–2 lines (remove noise rather than padding) |
| Small helpers with one non-obvious invariant | 1–5 lines (plus 1-line `Examples:` if transform) |
| Complex coordinators, services, filters, repositories | Concise summary + `<= 68`-col ASCII diagram or structured table + contract labels |

Explicitly banned across all source comments and across every living document under `docs/` (and `CLAUDE.md` / `README.md`):

- **Spec, task, and ADR locators:** never point at another document instead of stating the rule itself — locators such as `spec §4`, `Task 11`, `D16 §3`, `SP4b`, `grilling D7`, `§3 R5`, `ADR-3`, or links to specific dated/numbered files under `docs/dev/` (e.g. `docs/dev/plans/001`) are forbidden. <!-- locator-example -->
  Write the rule or concept the decision protects, never the ticket, task, or design doc that introduced it.
  Naming `docs/dev/` folders or template patterns (such as `docs/dev/plans/YYYY-MM-DD-<topic>.md`) remains allowed, and any documentation line that must quote a banned locator example ends with `<!-- locator-example -->`.
- **Refactor and git history:** do not narrate history (*"Split out of FooService"*, *"added in..."*, *"replaced the placeholder"*); describe the code as it is now.
- **Debugging diaries and deleted-code postmortems:** never write *"Measured, not reasoned"*, *"Measured instead of argued"*, *"was written first"*, *"dead code and is gone"*, or paste test stdout tables into comments.
- **ALL-CAPS emphasis on ordinary words:** never capitalize ordinary prose words (`never`, `always`, `must`, `only`, `before`, `after`, `not`, `would`, `inside`, `both`, `all`, `important`, `warning`) for emphasis.
  Real acronyms, HTTP methods, SQL clauses, and constants (`SQL`, `UTC`, `HTTP`, `JWT`, `UUID`, `GET`, `POST`) remain uppercase.
- **Stale symbol references:** never keep backticked or doc-linked parameter, field, or method names that no longer exist.
- **Zero unrelated code edits during comment rewrites:** do not add, remove, or reorder imports, code statements, or bindings during comment-only commits.

## Automated checks

`python3 scripts/comment-standards-check.py` is a zero-dependency Python 3 scanner that enforces the mechanical comment rules locally and in `.github/workflows/flow.yml`:

```bash
python3 scripts/test/comment_standards_test.py   # run scanner fixture suite
python3 scripts/comment-standards-check.py         # scan all tracked/unignored files
python3 scripts/comment-standards-check.py FILE... # scan specific files
```

Rules have names rather than numbers:

| Rule | Checked surfaces | Mechanical check |
| --- | --- | --- |
| `locator` | Comments in all scanned files, plus living docs (`CLAUDE.md`, `README.md`, `docs/**/*.md` excluding `docs/dev/**`) | Refuses spec, task, ADR, and specific `docs/dev/` file locators |
| `prose-wall` | Doc comments, block comments, and runs of `//` or `#` lines in Java, TS/JS, Python, and Go | Rejects long prose runs lacking diagrams, tables, lists, contract labels, `@param` tags, or docstring sections |
| `diary` | Comments in Java, TS/JS, Python, and Go | Rejects debugging-diary and deleted-code postmortem cliches |
| `doc-structure` | Doc comments in Java, TS/JS, Python, and Go | Enforces `<= 68`-col diagram width, bans Unicode box glyphs (`U+2500..U+257F`), bans ASCII tables inside diagram blocks (except Go), and checks Javadoc HTML tag balance |
| `all-caps` | Comments in TS/JS | Flags uppercase emphasis words (held in review for Java, Python, Go, and shell where SQL/env constants overlap) |

When onboarding an existing repository with pre-existing violations, `python3 scripts/comment-standards-check.py --write-baseline` writes `scripts/comment-standards-baseline.txt` (`<relpath> <rule> <count>`).
Counts form a monotonic shrinking ratchet: `--write-baseline` lowers counts as files are cleaned up and never raises an existing count, and `flow.yml` fails pull requests that increase or add baseline entries compared to the target branch.
