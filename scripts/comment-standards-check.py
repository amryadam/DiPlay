#!/usr/bin/env python3
"""Zero-dependency code comment standards scanner.

Checks five comment-quality rules across source, configuration, and living-doc
files using Python 3.10+ stdlib only (no ast, no tokenize, no third-party deps).
"""

from __future__ import annotations

import argparse
from collections import defaultdict
from dataclasses import dataclass
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys

# ---------------------------------------------------------------------------
# Public data structures and constants
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class Violation:
    """One comment-standards rule violation."""

    rule: str
    path: str
    line: int
    detail: str


@dataclass(frozen=True)
class Comment:
    """Extracted comment with source location and syntax classification."""

    kind: str  # "line", "block", "doc", "hash", "properties"
    start_line: int
    end_line: int
    text: str
    standalone: bool
    is_markdown_doc: bool = False
    is_cgo: bool = False


IGNORED_WALK_DIRS = frozenset(
    {".git", "node_modules", "vendor", "build", "target", "dist", ".venv"}
)
SKIPPED_PATH_PARTS = frozenset({"vendor", "node_modules"})

EXTENSION_MAP: dict[str, str] = {
    ".java": "java",
    ".gradle": "groovy",
    ".ts": "tsjs",
    ".tsx": "tsjs",
    ".js": "tsjs",
    ".jsx": "tsjs",
    ".mjs": "tsjs",
    ".cjs": "tsjs",
    ".py": "python",
    ".go": "go",
    ".sh": "shell",
    ".yaml": "yaml",
    ".yml": "yaml",
    ".properties": "properties",
}

SHELL_SHEBANG_RE = re.compile(
    r"^#!\s*(?:/\S*/)?(?:env\s+(?:-\S+\s+)*)?(?:sh|bash|zsh|dash|ash|ksh)\b"
)
PYTHON_SHEBANG_RE = re.compile(
    r"^#!\s*(?:/\S*/)?(?:env\s+(?:-\S+\s+)*)?python[0-9.]*\b"
)
GENERATED_HEADER_RE = re.compile(r"Code generated .* DO NOT EDIT|@generated\b")

URL_RE = re.compile(r"https?://\S+")
LOCATOR_PATTERNS: tuple[re.Pattern[str], ...] = (
    re.compile(r"(?i)\bspec\s*\u00a7\d+"),
    re.compile(r"\bTasks?\s+\d+\b"),
    re.compile(r"\bSP\d{1,2}[a-z]?\b"),
    re.compile(r"(?i)\bgrilling\s+D\d+\b"),
    re.compile(r"\bD\d{1,2}\s*\u00a7\d+"),
    re.compile(r"\u00a7\d+\s+R\d+"),
    re.compile(r"\bADR[-\s#]+\d+\b"),
    re.compile(r"docs/dev/(?:adrs|specs|plans|test-runs)/\d"),
)

DIARY_PATTERNS: tuple[re.Pattern[str], ...] = (
    re.compile(r"(?i)measured,\s+not\s+reasoned"),
    re.compile(r"(?i)measured\s+instead\s+of\s+argued"),
    re.compile(r"(?i)was\s+written\s+first"),
    re.compile(r"(?i)dead\s+code\s+and\s+is\s+gone"),
)

ALL_CAPS_EMPHASIS: frozenset[str] = frozenset(
    {
        "NEVER",
        "ALWAYS",
        "MUST",
        "ONLY",
        "BEFORE",
        "AFTER",
        "NOT",
        "IS",
        "ARE",
        "WAS",
        "WERE",
        "WOULD",
        "SHOULD",
        "COULD",
        "CANNOT",
        "WILL",
        "DOES",
        "INSIDE",
        "OUTSIDE",
        "BOTH",
        "ALL",
        "EVERY",
        "EACH",
        "EITHER",
        "NEITHER",
        "IMPORTANT",
        "CRITICAL",
        "WARNING",
        "CAUTION",
        "DANGER",
        "REALLY",
        "VERY",
        "EXACTLY",
        "STRICTLY",
        "DELIBERATELY",
        "INTENTIONALLY",
        "EXPLICITLY",
        "REQUIRED",
        "FORBIDDEN",
        "WITHOUT",
        "UNTIL",
        "UNLESS",
        "INSTEAD",
        "ALSO",
        "STILL",
        "EVEN",
        "JUST",
        "FIRST",
        "LAST",
        "ONCE",
        "SAME",
        "OTHER",
        "ANOTHER",
        "ENTIRE",
        "WHOLE",
        "ALREADY",
        "AGAIN",
        "AND",
        "BUT",
        "BECAUSE",
        "WHERE",
        "WHICH",
        "WHEN",
        "WHILE",
        "LATER",
        "HERE",
        "THERE",
    }
)
ALL_CAPS_TOKEN_RE = re.compile(r"(?<![A-Za-z0-9_-])([A-Z]{2,})(?![A-Za-z0-9_-])")
BACKTICK_SPAN_RE = re.compile(r"`[^`]*`")
DOUBLE_QUOTED_RE = re.compile(r'"(?:\\.|[^"\\])*"')
SINGLE_QUOTED_RE = re.compile(r"(?<![A-Za-z0-9])'(?:\\.|[^'\\\n])*'(?![A-Za-z0-9])")

LICENSE_MARKER_RE = re.compile(
    r"(?i)Copyright|SPDX-License-Identifier|Licensed under|Permission is hereby granted"
)
DIRECTIVE_LINE_RE = re.compile(
    r"^(?:"
    r"//\s*(?:go:(?:build|generate|embed|noinline|nosplit|linkname)\b|nolint\b|"
    r"eslint-(?:disable|enable)\b|@ts-(?:check|nocheck|expect-error|ignore)\b|"
    r"prettier-ignore\b|(?:istanbul|v8|c8)\s+ignore\b)"
    r"|#\s*(?:shellcheck\b|noqa\b|type:|pragma:|fmt:|pylint:|syntax=)"
    r"|/\*\s*(?:eslint-(?:disable|enable)\b|prettier-ignore\b|(?:istanbul|v8|c8)\s+ignore\b)"
    r")"
)
CONTRACT_LABEL_RE = re.compile(
    r"^(?:Transaction|Locking|Lifecycle|Preconditions|Guarantees|"
    r"Side effects|Throws|Examples):",
    re.IGNORECASE,
)
DOCSTRING_SECTION_RE = re.compile(
    r"^(?:Args|Arguments|Parameters|Returns|Yields|Raises|"
    r"Attributes|Examples|Notes|Warnings):?\s*$"
)
NUMPY_UNDERLINE_RE = re.compile(r"^-{3,}\s*$")
LIST_ITEM_RE = re.compile(r"^(?:[-*+]|\d+[.)])\s+\S")
GFM_TABLE_ROW_RE = re.compile(r"^\|.*\|$")
DOC_TAG_RE = re.compile(r"^@[A-Za-z][A-Za-z0-9_-]*(?:\s|$)")

UNICODE_BOX_RE = re.compile(r"[\u2500-\u257F]")
ASCII_TABLE_PLUS_DIVIDER_RE = re.compile(
    r"^\s*\|?\s*-{2,}(?:\s*\+\s*-{2,})+\s*\|?\s*$"
)
ASCII_TABLE_PIPE_DIVIDER_RE = re.compile(r"^\s*\|[\s:]*-{2,}[\s:|-]*\|\s*$")
ASCII_TABLE_PIPE_ROW_RE = re.compile(r"[^|\s+-][^|]*\|[^|]*[^|\s+-]")

MAX_DIAGRAM_COLS = 68
PROSE_LIMITS: dict[str, tuple[int, int, int]] = {
    # (max_unstructured_doc, max_consecutive_prose, max_line_run)
    "tsjs": (12, 4, 5),
    "java": (18, 8, 8),
    "python": (18, 8, 8),
    "go": (18, 8, 8),
}

STRUCTURAL_HTML_TAGS = frozenset({"pre", "ul", "ol", "table"})
TRACKED_HTML_TAGS = frozenset(
    {"pre", "ul", "ol", "table", "thead", "tbody", "tr", "th", "td"}
)
JAVADOC_PRE_OPEN_RE = re.compile(r"<pre(?=[\s>])", re.IGNORECASE)
JAVADOC_PRE_CLOSE_RE = re.compile(r"</pre\s*>", re.IGNORECASE)
JAVADOC_STRUCTURAL_OPEN_RE = re.compile(r"<(?:pre|ul|ol|table)(?=[\s>])", re.IGNORECASE)
NUMPY_ENTRY_HEADER_RE = re.compile(r"^[A-Za-z_*][A-Za-z0-9_*, \[\]|.]*\s*:")


# ---------------------------------------------------------------------------
# Language detection and file discovery
# ---------------------------------------------------------------------------


def detect_language(relpath: str, first_line: str = "") -> str | None:
    """Return scanner language id for relpath and optional first line, or None."""
    norm = relpath.replace("\\", "/")
    while norm.startswith("./"):
        norm = norm[2:]
    if not norm:
        return None
    posix = PurePosixPath(norm)
    parts = posix.parts
    if any(part in SKIPPED_PATH_PARTS for part in parts):
        return None

    name = posix.name
    lower_name = name.lower()
    if lower_name.endswith((".d.ts", ".d.mts", ".d.cts")):
        return None

    if name == "Dockerfile" or name.startswith("Dockerfile."):
        return "shell"

    suffix = posix.suffix.lower()
    if suffix in EXTENSION_MAP:
        return EXTENSION_MAP[suffix]

    if suffix == ".md":
        if norm.startswith("docs/dev/") or "/docs/dev/" in norm:
            return None
        if name in ("CLAUDE.md", "README.md"):
            return "markdown"
        if norm.startswith("docs/"):
            return "markdown"
        return None

    if suffix == "" and first_line.startswith("#!"):
        if SHELL_SHEBANG_RE.match(first_line):
            return "shell"
        if PYTHON_SHEBANG_RE.match(first_line):
            return "python"

    return None


def _read_text_if_scannable(path: Path, raise_io_error: bool = False) -> str | None:
    """Read UTF-8 text if path is non-binary and non-generated; else None."""
    if path.is_dir():
        if raise_io_error:
            raise IsADirectoryError(f"Path is a directory: {path}")
        return None
    try:
        raw = path.read_bytes()
    except OSError:
        if raise_io_error:
            raise
        return None
    if b"\x00" in raw[:8192]:
        return None
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        return None
    head = "\n".join(text.splitlines()[:20])
    if GENERATED_HEADER_RE.search(head):
        return None
    return text


def _is_safe_regular_file(candidate: Path, root_resolved: Path) -> bool:
    """Reject broken symlinks, symlinks escaping root, and non-regular files."""
    if candidate.is_symlink():
        try:
            resolved = candidate.resolve(strict=True)
        except OSError:
            return False
        if not resolved.is_relative_to(root_resolved):
            return False
        return resolved.is_file()
    return candidate.is_file()


def _git_candidate_relpaths(root: Path) -> list[str] | None:
    """List repo files via git ls-files (tracked + untracked), or None if not git."""
    try:
        proc = subprocess.run(
            ["git", "-C", str(root), "ls-files", "-z", "-co", "--exclude-standard"],
            capture_output=True,
            check=False,
        )
    except OSError:
        return None
    if proc.returncode != 0:
        return None
    entries = [p.decode("utf-8", errors="surrogateescape") for p in proc.stdout.split(b"\x00") if p]
    return entries


def _walk_candidate_relpaths(root: Path) -> list[str]:
    """Walk root ignoring build/dependency directories without following dir symlinks."""
    relpaths: list[str] = []
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        dirnames[:] = sorted(d for d in dirnames if d not in IGNORED_WALK_DIRS)
        current = Path(dirpath)
        for fname in sorted(filenames):
            rel = (current / fname).relative_to(root).as_posix()
            relpaths.append(rel)
    return relpaths


def discover_files(root: Path) -> list[Path]:
    """Discover all scannable source, config, and living-doc files under root."""
    root_path = Path(root)
    root_resolved = root_path.resolve()
    candidates = _git_candidate_relpaths(root_path)
    if candidates is None:
        candidates = _walk_candidate_relpaths(root_path)

    discovered: list[Path] = []
    for rel in sorted(set(candidates)):
        posix_rel = rel.replace("\\", "/")
        parts = PurePosixPath(posix_rel).parts
        if any(part in SKIPPED_PATH_PARTS for part in parts):
            continue
        candidate = root_path / posix_rel
        if not _is_safe_regular_file(candidate, root_resolved):
            continue
        # Fast pre-filter for known unsupported extensions before reading disk.
        suffix = PurePosixPath(posix_rel).suffix.lower()
        name = PurePosixPath(posix_rel).name
        if (
            suffix != ""
            and suffix != ".md"
            and suffix not in EXTENSION_MAP
            and not name.startswith("Dockerfile.")
        ):
            continue
        text = _read_text_if_scannable(candidate)
        if text is None:
            continue
        first_line = text.splitlines()[0] if text else ""
        if detect_language(posix_rel, first_line) is not None:
            discovered.append(candidate)
    return discovered


# ---------------------------------------------------------------------------
# Shared lexical helpers
# ---------------------------------------------------------------------------


def _normalize_newlines(text: str) -> str:
    return text.replace("\r\n", "\n").replace("\r", "\n")


def _mask_inline_links(text: str) -> str:
    """Replace {@link ...} and {@linkplain ...} with spaces preserving newlines."""
    out: list[str] = []
    n = len(text)
    i = 0
    while i < n:
        if _starts_inline_tag(text, i, "{@link") or _starts_inline_tag(text, i, "{@linkplain"):
            depth = 1
            out.append(" ")
            i += 1
            while i < n and depth > 0:
                ch = text[i]
                if ch == "{":
                    depth += 1
                elif ch == "}":
                    depth -= 1
                out.append("\n" if ch == "\n" else " ")
                i += 1
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def _starts_inline_tag(text: str, idx: int, prefix: str) -> bool:
    if not text.startswith(prefix, idx):
        return False
    after = idx + len(prefix)
    if after >= len(text):
        return False
    return text[after].isspace() or text[after] == "}"


def _mask_regex(text: str, pattern: re.Pattern[str]) -> str:
    def _repl(match: re.Match[str]) -> str:
        return "".join("\n" if ch == "\n" else " " for ch in match.group(0))

    return pattern.sub(_repl, text)


def _is_license_header(start_line: int, text: str) -> bool:
    return start_line <= 40 and bool(LICENSE_MARKER_RE.search(text))


# ---------------------------------------------------------------------------
# Java lexer (with JLS unicode escapes, text blocks, and /// Markdown docs)
# ---------------------------------------------------------------------------


def _decode_java_unicode_escapes(source: str) -> tuple[str, list[int]]:
    """Decode JLS unicode escapes while mapping each output index to source line."""
    n = len(source)
    out: list[str] = []
    lines: list[int] = []
    line = 1
    backslashes = 0
    i = 0
    hex_chars = frozenset("0123456789abcdefABCDEF")

    while i < n:
        ch = source[i]
        if ch == "\\":
            if (backslashes & 1) == 0 and i + 1 < n and source[i + 1] == "u":
                u = i + 1
                while u < n and source[u] == "u":
                    u += 1
                if u + 4 <= n and all(c in hex_chars for c in source[u : u + 4]):
                    decoded = chr(int(source[u : u + 4], 16))
                    out.append(decoded)
                    lines.append(line)
                    i = u + 4
                    backslashes = 0
                    continue
            out.append("\\")
            lines.append(line)
            backslashes += 1
            i += 1
        else:
            backslashes = 0
            out.append(ch)
            lines.append(line)
            if ch == "\n":
                line += 1
            i += 1
    return "".join(out), lines


def _is_java_text_block_start(text: str, idx: int) -> bool:
    if not text.startswith('"""', idx):
        return False
    i = idx + 3
    n = len(text)
    while i < n and text[i] in (" ", "\t", "\f"):
        i += 1
    return i < n and text[i] == "\n"


def _extract_java_comments(source: str) -> list[Comment]:
    text, line_map = _decode_java_unicode_escapes(source)
    n = len(text)
    raw_comments: list[Comment] = []
    only_ws = True
    i = 0

    while i < n:
        ch = text[i]
        if ch == "\n":
            only_ws = True
            i += 1
            continue
        if ch in (" ", "\t", "\f"):
            i += 1
            continue

        if ch == "/" and i + 1 < n and text[i + 1] == "/":
            start = i
            start_line = line_map[i]
            i += 2
            while i < n and text[i] != "\n":
                i += 1
            raw = text[start:i]
            raw_comments.append(
                Comment(
                    kind="line",
                    start_line=start_line,
                    end_line=start_line,
                    text=raw,
                    standalone=only_ws,
                    is_markdown_doc=only_ws and raw.startswith("///"),
                )
            )
            only_ws = False
            continue

        if ch == "/" and i + 1 < n and text[i + 1] == "*":
            start = i
            start_line = line_map[i]
            i += 2
            while i + 1 < n and not (text[i] == "*" and text[i + 1] == "/"):
                i += 1
            end = i + 2 if i + 1 < n else n
            end_line = line_map[end - 1] if end > start else start_line
            raw = text[start:end]
            is_doc = raw.startswith("/**") and not raw.startswith("/***") and raw != "/**/"
            raw_comments.append(
                Comment(
                    kind="doc" if is_doc else "block",
                    start_line=start_line,
                    end_line=end_line,
                    text=raw,
                    standalone=only_ws,
                )
            )
            i = end
            only_ws = False
            continue

        only_ws = False

        if ch == '"' and _is_java_text_block_start(text, i):
            i += 3
            while i < n and text[i] != "\n":
                i += 1
            if i < n:
                i += 1
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text.startswith('"""', i):
                    i += 3
                    break
                else:
                    i += 1
            continue

        if ch == '"':
            i += 1
            while i < n and text[i] != "\n":
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text[i] == '"':
                    i += 1
                    break
                else:
                    i += 1
            continue

        if ch == "'":
            i += 1
            while i < n and text[i] != "\n":
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text[i] == "'":
                    i += 1
                    break
                else:
                    i += 1
            continue

        i += 1

    # Merge consecutive standalone Java 23+ /// lines into one Markdown doc comment.
    merged: list[Comment] = []
    idx = 0
    while idx < len(raw_comments):
        cur = raw_comments[idx]
        if cur.is_markdown_doc:
            end_idx = idx + 1
            while (
                end_idx < len(raw_comments)
                and raw_comments[end_idx].is_markdown_doc
                and raw_comments[end_idx].start_line == raw_comments[end_idx - 1].end_line + 1
            ):
                end_idx += 1
            group = raw_comments[idx:end_idx]
            merged.append(
                Comment(
                    kind="doc",
                    start_line=group[0].start_line,
                    end_line=group[-1].end_line,
                    text="\n".join(c.text for c in group),
                    standalone=True,
                    is_markdown_doc=True,
                )
            )
            idx = end_idx
        else:
            merged.append(cur)
            idx += 1
    return merged


# ---------------------------------------------------------------------------
# Groovy lexer (for .gradle)
# ---------------------------------------------------------------------------

GROOVY_MULTI_OPS: tuple[str, ...] = (
    ">>>=", ">>=", "<<=", ">>>", "...", "<=>", "===", "!==", "==~", "**=", "..<",
    "->", "::", "==", "!=", "<=", ">=", "&&", "||", "++", "--",
    "<<", ">>", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=",
    "=~", "?.", "*.", ".&", ".@", "?:", "..", "**",
)
GROOVY_SLASHY_KEYWORDS = frozenset(
    {"return", "assert", "case", "in", "throw", "yield", "println", "print"}
)
GROOVY_SLASHY_SYMBOLS = frozenset(
    {
        "(", "[", "{", ",", ";", ":", "?", "=", "==", "!=", "=~", "==~", "~", "!",
        "+", "-", "*", "/", "%", "&", "|", "^", "&&", "||", "<", "<=", ">", ">=",
        "->", "?:", "<<", ">>", ">>>", "+=", "-=", "*=", "/=", "%=", "..", "..<",
        "===", "!==",
    }
)


def _scan_groovy_double_string(source: str, start: int, line: int) -> tuple[int, int]:
    n = len(source)
    i = start + 1
    while i < n:
        ch = source[i]
        if ch == "\\" and i + 1 < n:
            if source[i + 1] == "\n":
                line += 1
            i += 2
        elif ch == "$" and i + 1 < n and source[i + 1] == "{":
            depth = 1
            i += 2
            while i < n and depth > 0:
                ic = source[i]
                if ic == "{":
                    depth += 1
                    i += 1
                elif ic == "}":
                    depth -= 1
                    i += 1
                elif ic == "'":
                    i += 1
                    while i < n and source[i] != "'":
                        if source[i] == "\\" and i + 1 < n:
                            i += 2
                        else:
                            if source[i] == "\n":
                                line += 1
                            i += 1
                    if i < n:
                        i += 1
                elif ic == '"':
                    i, line = _scan_groovy_double_string(source, i, line)
                else:
                    if ic == "\n":
                        line += 1
                    i += 1
        elif ch == '"':
            return i + 1, line
        elif ch == "\n":
            return i, line
        else:
            i += 1
    return i, line


def _extract_groovy_comments(source: str) -> list[Comment]:
    n = len(source)
    comments: list[Comment] = []
    last_token: str | None = None
    line = 1
    only_ws = True
    i = 0

    if source.startswith("#!"):
        while i < n and source[i] != "\n":
            i += 1

    while i < n:
        ch = source[i]
        if ch == "\n":
            line += 1
            only_ws = True
            i += 1
            continue
        if ch in (" ", "\t", "\f"):
            i += 1
            continue

        if ch == "/" and i + 1 < n and source[i + 1] == "/":
            start = i
            i += 2
            while i < n and source[i] != "\n":
                i += 1
            comments.append(Comment("line", line, line, source[start:i], only_ws))
            only_ws = False
            continue

        if ch == "/" and i + 1 < n and source[i + 1] == "*":
            start = i
            start_line = line
            i += 2
            while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                if source[i] == "\n":
                    line += 1
                i += 1
            end = i + 2 if i + 1 < n else n
            comments.append(Comment("block", start_line, line, source[start:end], only_ws))
            i = end
            only_ws = False
            continue

        only_ws = False

        if source.startswith('"""', i) or source.startswith("'''", i):
            delim = source[i : i + 3]
            i += 3
            while i < n:
                if source[i] == "\\" and i + 1 < n:
                    if source[i + 1] == "\n":
                        line += 1
                    i += 2
                elif source.startswith(delim, i):
                    i += 3
                    break
                else:
                    if source[i] == "\n":
                        line += 1
                    i += 1
            last_token = "STR"
            continue

        if ch == "'":
            i += 1
            while i < n and source[i] != "\n":
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                elif source[i] == "'":
                    i += 1
                    break
                else:
                    i += 1
            last_token = "STR"
            continue

        if ch == '"':
            i, line = _scan_groovy_double_string(source, i, line)
            last_token = "STR"
            continue

        if ch == "$" and i + 1 < n and source[i + 1] == "/":
            i += 2
            while i + 1 < n:
                if source[i] == "$" and source[i + 1] in ("$", "/"):
                    i += 2
                elif source[i] == "/" and source[i + 1] == "$":
                    i += 2
                    break
                else:
                    if source[i] == "\n":
                        line += 1
                    i += 1
            last_token = "STR"
            continue

        if (
            ch == "/"
            and (i + 1 >= n or source[i + 1] != "=")
            and (
                last_token is None
                or last_token in GROOVY_SLASHY_SYMBOLS
                or last_token in GROOVY_SLASHY_KEYWORDS
            )
        ):
            j = i + 1
            found_end = -1
            while j < n:
                if source[j] == "\\" and j + 1 < n and source[j + 1] == "/":
                    j += 2
                elif source[j] == "/":
                    found_end = j + 1
                    break
                else:
                    j += 1
            if found_end > i:
                line += source[i:found_end].count("\n")
                i = found_end
                last_token = "STR"
                continue

        if ch.isalpha() or ch in ("_", "$"):
            start = i
            i += 1
            while i < n and (source[i].isalnum() or source[i] in ("_", "$")):
                i += 1
            last_token = source[start:i]
            continue

        if ch.isdigit():
            while i < n and (source[i].isalnum() or source[i] in ("_", ".")):
                i += 1
            last_token = "NUM"
            continue

        matched_op = None
        for op in GROOVY_MULTI_OPS:
            if source.startswith(op, i):
                matched_op = op
                break
        if matched_op is not None:
            last_token = matched_op
            i += len(matched_op)
        else:
            last_token = ch
            i += 1

    return comments


# ---------------------------------------------------------------------------
# TypeScript / JavaScript / TSX / JSX lexer
# ---------------------------------------------------------------------------

TS_MULTI_OPS: tuple[str, ...] = (
    ">>>=", "&&=", "||=", "??=", "**=", "<<=", ">>=", "===", "!==", "...", ">>>",
    "=>", "==", "!=", "<=", ">=", "&&", "||", "??", "++", "--", "**",
    "<<", ">>", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "?.",
)
TS_EXPR_START_KEYWORDS = frozenset(
    {
        "return", "throw", "case", "in", "instanceof", "typeof", "void",
        "delete", "new", "yield", "await", "of", "else", "do", "export", "default",
    }
)
TS_EXPR_START_SYMBOLS = frozenset(
    {
        "(", "[", "{", ",", ";", ":", "?", "=", "+=", "-=", "*=", "/=", "%=",
        "**=", "<<=", ">>=", ">>>=", "&=", "|=", "^=", "&&=", "||=", "??=",
        "==", "!=", "===", "!==", "<", "<=", ">", ">=", "+", "-", "*", "/",
        "%", "**", "&", "|", "^", "~", "!", "&&", "||", "??", "=>", "...",
        "<<", ">>", ">>>",
    }
)
TS_COND_KEYWORDS = frozenset({"if", "while", "for", "with"})


def _can_start_expr(last_token: str | None, paren_allows_expr: bool) -> bool:
    if last_token is None:
        return True
    if last_token == ")":
        return paren_allows_expr
    return last_token in TS_EXPR_START_SYMBOLS or last_token in TS_EXPR_START_KEYWORDS


def _scan_js_regex(source: str, start: int) -> int:
    """Return end index after regex literal and flags, or -1 if not a regex."""
    n = len(source)
    i = start + 1
    in_class = False
    while i < n:
        ch = source[i]
        if ch == "\n":
            return -1
        if ch == "\\":
            if i + 1 >= n or source[i + 1] == "\n":
                return -1
            i += 2
            continue
        if ch == "[":
            in_class = True
            i += 1
            continue
        if ch == "]" and in_class:
            in_class = False
            i += 1
            continue
        if ch == "/" and not in_class:
            i += 1
            while i < n and source[i].isalpha():
                i += 1
            return i
        i += 1
    return -1


def _try_parse_jsx_tag_name(source: str, idx: int) -> tuple[str, int] | None:
    """Parse JSX tag name after '<' or '</', returning (name, next_idx) or None."""
    n = len(source)
    if idx >= n:
        return None
    if not (source[idx].isalpha() or source[idx] in ("_", "$")):
        return None
    start = idx
    i = idx + 1
    while i < n and (source[i].isalnum() or source[i] in ("_", "$", ".", "-", ":")):
        i += 1
    return source[start:i], i


def _looks_like_ts_generic_not_jsx(source: str, after_name: int) -> bool:
    """Distinguish TS `<T,>` / `<T extends Foo>(...)` from JSX opening tags."""
    n = len(source)
    if after_name < n and source[after_name] == ",":
        return True
    j = after_name
    while j < n and source[j] in (" ", "\t", "\n"):
        j += 1
    if source.startswith("extends", j):
        after_ext = j + 7
        if after_ext < n and not (source[after_ext].isalnum() or source[after_ext] in ("_", "$", "=")):
            return True
    return False


def _extract_tsjs_comments(source: str, allow_jsx: bool) -> list[Comment]:
    n = len(source)
    comments: list[Comment] = []
    line = 1
    only_ws = True
    last_token: str | None = None
    paren_stack: list[bool] = []
    paren_allows_expr = False

    # Nesting stacks for template `${...}` and JSX tags/expressions.
    # Each frame is (kind, brace_depth_or_meta).
    expr_stack: list[list[object]] = []
    jsx_tags: list[tuple[str, str]] = []  # (tag_name, return_mode)
    mode = "code"  # "code", "template", "jsx_tag", "jsx_children"
    pending_jsx_tag: tuple[str, str] | None = None

    i = 0
    if source.startswith("#!"):
        while i < n and source[i] != "\n":
            i += 1

    while i < n:
        # 1. Template literal scanning mode
        if mode == "template":
            ch = source[i]
            if ch == "\\" and i + 1 < n:
                if source[i + 1] == "\n":
                    line += 1
                i += 2
                continue
            if ch == "`":
                i += 1
                mode = "code"
                last_token = "STR"
                only_ws = False
                continue
            if ch == "$" and i + 1 < n and source[i + 1] == "{":
                i += 2
                expr_stack.append(["template", 0])
                mode = "code"
                last_token = "{"
                only_ws = False
                continue
            if ch == "\n":
                line += 1
                only_ws = True
            i += 1
            continue

        # 2. JSX opening tag attribute scanning mode
        if mode == "jsx_tag":
            ch = source[i]
            if ch == "\n":
                line += 1
                only_ws = True
                i += 1
                continue
            if ch in ('"', "'"):
                quote = ch
                i += 1
                while i < n and source[i] != quote:
                    if source[i] == "\n":
                        line += 1
                    i += 1
                if i < n:
                    i += 1
                continue
            if ch == "{":
                i += 1
                expr_stack.append(["jsx_attr", 0, pending_jsx_tag])
                mode = "code"
                last_token = "{"
                continue
            if ch == "/" and i + 1 < n and source[i + 1] == ">":
                i += 2
                assert pending_jsx_tag is not None
                return_mode = pending_jsx_tag[1]
                pending_jsx_tag = None
                mode = return_mode
                last_token = ")"
                paren_allows_expr = False
                continue
            if ch == ">":
                i += 1
                assert pending_jsx_tag is not None
                jsx_tags.append(pending_jsx_tag)
                pending_jsx_tag = None
                mode = "jsx_children"
                continue
            i += 1
            continue

        # 3. JSX children text mode
        if mode == "jsx_children":
            ch = source[i]
            if ch == "\n":
                line += 1
                only_ws = True
                i += 1
                continue
            if ch == "{":
                i += 1
                expr_stack.append(["jsx_child", 0])
                mode = "code"
                last_token = "{"
                only_ws = False
                continue
            if ch == "<":
                # Closing tag </...> or fragment </>
                if i + 1 < n and source[i + 1] == "/":
                    j = i + 2
                    while j < n and source[j] != ">":
                        if source[j] == "\n":
                            line += 1
                        j += 1
                    i = j + 1 if j < n else n
                    if jsx_tags:
                        _, return_mode = jsx_tags.pop()
                        mode = return_mode
                        last_token = ")"
                        paren_allows_expr = False
                    else:
                        mode = "code"
                    continue
                # Nested fragment <>
                if i + 1 < n and source[i + 1] == ">":
                    jsx_tags.append(("", "jsx_children"))
                    i += 2
                    continue
                # Nested opening tag <Tag ...>
                parsed = _try_parse_jsx_tag_name(source, i + 1)
                if parsed is not None:
                    tag_name, next_idx = parsed
                    pending_jsx_tag = (tag_name, "jsx_children")
                    mode = "jsx_tag"
                    i = next_idx
                    continue
            i += 1
            continue

        # 4. Normal JS/TS code mode
        ch = source[i]
        if ch == "\n":
            line += 1
            only_ws = True
            i += 1
            continue
        if ch in (" ", "\t", "\f"):
            i += 1
            continue

        # Line comment
        if ch == "/" and i + 1 < n and source[i + 1] == "/":
            start = i
            i += 2
            while i < n and source[i] != "\n":
                i += 1
            comments.append(Comment("line", line, line, source[start:i], only_ws))
            only_ws = False
            continue

        # Block or JSDoc comment
        if ch == "/" and i + 1 < n and source[i + 1] == "*":
            start = i
            start_line = line
            i += 2
            while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                if source[i] == "\n":
                    line += 1
                i += 1
            end = i + 2 if i + 1 < n else n
            raw = source[start:end]
            is_doc = raw.startswith("/**") and not raw.startswith("/***") and raw != "/**/"
            comments.append(
                Comment("doc" if is_doc else "block", start_line, line, raw, only_ws)
            )
            i = end
            only_ws = False
            continue

        only_ws = False

        # Template literal start
        if ch == "`":
            i += 1
            mode = "template"
            continue

        # Quoted strings
        if ch in ('"', "'"):
            quote = ch
            i += 1
            while i < n and source[i] != "\n":
                if source[i] == "\\" and i + 1 < n:
                    if source[i + 1] == "\n":
                        line += 1
                    i += 2
                elif source[i] == quote:
                    i += 1
                    break
                else:
                    i += 1
            last_token = "STR"
            paren_allows_expr = False
            continue

        # Regex literal vs division operator
        if ch == "/" and (i + 1 >= n or source[i + 1] != "=") and _can_start_expr(
            last_token, paren_allows_expr
        ):
            regex_end = _scan_js_regex(source, i)
            if regex_end > i:
                i = regex_end
                last_token = "REGEX"
                paren_allows_expr = False
                continue

        # JSX opening tag or fragment in .tsx / .jsx
        if allow_jsx and ch == "<" and _can_start_expr(last_token, paren_allows_expr):
            if i + 1 < n and source[i + 1] == ">":
                jsx_tags.append(("", "code"))
                mode = "jsx_children"
                i += 2
                continue
            parsed = _try_parse_jsx_tag_name(source, i + 1)
            if parsed is not None:
                tag_name, next_idx = parsed
                if (
                    next_idx < n
                    and source[next_idx] in (" ", "\t", "\n", ">", "/")
                    and not _looks_like_ts_generic_not_jsx(source, next_idx)
                ):
                    pending_jsx_tag = (tag_name, "code")
                    mode = "jsx_tag"
                    i = next_idx
                    continue

        # Braces interacting with template `${...}` or JSX `{...}`
        if ch == "{":
            if expr_stack:
                expr_stack[-1][1] = int(expr_stack[-1][1]) + 1
            last_token = "{"
            paren_allows_expr = False
            i += 1
            continue

        if ch == "}":
            if expr_stack:
                depth = int(expr_stack[-1][1])
                if depth == 0:
                    frame = expr_stack.pop()
                    kind = str(frame[0])
                    i += 1
                    if kind == "template":
                        mode = "template"
                    elif kind == "jsx_attr":
                        pending_jsx_tag = frame[2]  # type: ignore[assignment]
                        mode = "jsx_tag"
                    elif kind == "jsx_child":
                        mode = "jsx_children"
                    continue
                expr_stack[-1][1] = depth - 1
            last_token = "}"
            paren_allows_expr = False
            i += 1
            continue

        # Parentheses tracking for `if (cond) /re/` vs `(a + b) / c`
        if ch == "(":
            paren_stack.append(last_token in TS_COND_KEYWORDS)
            last_token = "("
            paren_allows_expr = False
            i += 1
            continue

        if ch == ")":
            paren_allows_expr = paren_stack.pop() if paren_stack else False
            last_token = ")"
            i += 1
            continue

        # Identifiers / keywords
        if ch.isalpha() or ch in ("_", "$"):
            start = i
            i += 1
            while i < n and (source[i].isalnum() or source[i] in ("_", "$")):
                i += 1
            last_token = source[start:i]
            paren_allows_expr = False
            continue

        # Numbers
        if ch.isdigit():
            while i < n and (source[i].isalnum() or source[i] in ("_", ".")):
                i += 1
            last_token = "NUM"
            paren_allows_expr = False
            continue

        # Operators / punctuators
        matched_op = None
        for op in TS_MULTI_OPS:
            if source.startswith(op, i):
                matched_op = op
                break
        if matched_op is not None:
            last_token = matched_op
            i += len(matched_op)
        else:
            last_token = ch
            i += 1
        paren_allows_expr = False

    return comments


# ---------------------------------------------------------------------------
# Python lexer (no ast, no tokenize; distinguishes docstrings from strings)
# ---------------------------------------------------------------------------

PY_STRING_PREFIXES = frozenset(
    {
        "", "r", "u", "b", "f", "t",
        "rb", "br", "rf", "fr", "rt", "tr",
    }
)


def _scan_py_string(
    source: str, start: int, quote_idx: int, prefix: str, line: int
) -> tuple[int, int]:
    """Scan a Python single/double/triple-quoted string (incl. f-strings)."""
    n = len(source)
    q = source[quote_idx]
    triple = source.startswith(q * 3, quote_idx)
    delim = q * 3 if triple else q
    i = quote_idx + len(delim)
    is_fstr = "f" in prefix.lower() or "t" in prefix.lower()

    while i < n:
        ch = source[i]
        if ch == "\\" and i + 1 < n:
            if source[i + 1] == "\n":
                line += 1
            i += 2
            continue
        if is_fstr and ch == "{":
            if i + 1 < n and source[i + 1] == "{":
                i += 2
                continue
            i, line = _skip_py_fstring_expr(source, i + 1, line)
            continue
        if source.startswith(delim, i):
            return i + len(delim), line
        if ch == "\n":
            line += 1
            if not triple:
                return i, line
        i += 1
    return i, line


def _skip_py_fstring_expr(source: str, idx: int, line: int) -> tuple[int, int]:
    """Advance past `{ ... }` inside an f-string, handling format specs and nested fields."""
    n = len(source)
    brace_depth = 1
    bracket_depth = 0
    in_format_spec = False
    i = idx
    while i < n and brace_depth > 0:
        ch = source[i]
        if ch == "\n":
            line += 1
            i += 1
            continue
        if in_format_spec:
            if ch == "{":
                i, line = _skip_py_fstring_expr(source, i + 1, line)
            elif ch == "}":
                brace_depth -= 1
                i += 1
            else:
                i += 1
            continue
        if ch == "#":
            while i < n and source[i] != "\n":
                i += 1
        elif ch in ("(", "["):
            bracket_depth += 1
            i += 1
        elif ch in (")", "]"):
            bracket_depth = max(0, bracket_depth - 1)
            i += 1
        elif ch == ":" and brace_depth == 1 and bracket_depth == 0 and (
            i + 1 >= n or source[i + 1] != "="
        ):
            in_format_spec = True
            i += 1
        elif ch == "{":
            brace_depth += 1
            i += 1
        elif ch == "}":
            brace_depth -= 1
            i += 1
        elif ch in ('"', "'"):
            i, line = _scan_py_string(source, i, i, "", line)
        elif ch.isalpha():
            p_start = i
            while i < n and source[i].isalpha() and i - p_start < 2:
                i += 1
            pref = source[p_start:i]
            if pref.lower() in PY_STRING_PREFIXES and i < n and source[i] in ('"', "'"):
                i, line = _scan_py_string(source, p_start, i, pref, line)
        else:
            i += 1
    return i, line


def _is_py_stmt_end(source: str, idx: int) -> bool:
    """Return True if only spaces/tabs precede newline, comment, ';', or EOF."""
    n = len(source)
    j = idx
    while j < n and source[j] in (" ", "\t", "\f"):
        j += 1
    return j >= n or source[j] in ("\n", "#", ";")


def _extract_python_comments(source: str) -> list[Comment]:
    n = len(source)
    comments: list[Comment] = []
    line = 1
    only_ws = True
    line_indent = 0
    paren_depth = 0
    in_def_header = False
    header_indent = 0
    # expect_doc is "module", ("suite", indent, header_line), or None
    expect_doc: str | tuple[str, int, int] | None = "module"
    i = 0

    if source.startswith("#!"):
        while i < n and source[i] != "\n":
            i += 1

    while i < n:
        ch = source[i]
        if ch == "\n":
            line += 1
            only_ws = True
            line_indent = 0
            i += 1
            continue
        if ch in (" ", "\t", "\f"):
            if only_ws:
                line_indent += 8 - (line_indent % 8) if ch == "\t" else 1
            i += 1
            continue
        if ch == "\\" and i + 1 < n and source[i + 1] == "\n":
            line += 1
            i += 2
            continue

        # Hash comment
        if ch == "#":
            start = i
            while i < n and source[i] != "\n":
                i += 1
            comments.append(Comment("hash", line, line, source[start:i], only_ws))
            only_ws = False
            continue

        tok_indent = line_indent
        only_ws = False

        # String literal (possibly prefixed)
        prefix = ""
        quote_idx = -1
        if ch in ('"', "'"):
            quote_idx = i
        elif ch.isalpha():
            j = i
            while j < n and source[j].isalpha() and j - i < 2:
                j += 1
            cand_prefix = source[i:j]
            if cand_prefix.lower() in PY_STRING_PREFIXES and j < n and source[j] in ('"', "'"):
                prefix = cand_prefix
                quote_idx = j

        if quote_idx >= 0:
            str_start = i
            str_start_line = line
            end, line = _scan_py_string(source, str_start, quote_idx, prefix, line)
            raw = source[str_start:end]

            is_docstring = False
            if paren_depth == 0 and prefix.lower() in ("", "r", "u") and _is_py_stmt_end(source, end):
                if expect_doc == "module":
                    is_docstring = True
                elif isinstance(expect_doc, tuple) and expect_doc[0] == "suite":
                    _, hdr_indent, hdr_line = expect_doc
                    if str_start_line == hdr_line or tok_indent > hdr_indent:
                        is_docstring = True
            if is_docstring:
                comments.append(Comment("doc", str_start_line, line, raw, True))
            if paren_depth == 0:
                expect_doc = None
            i = end
            continue

        # Brackets / parentheses
        if ch in ("(", "[", "{"):
            paren_depth += 1
            if paren_depth == 1:
                expect_doc = None
            i += 1
            continue
        if ch in (")", "]", "}"):
            paren_depth = max(0, paren_depth - 1)
            i += 1
            continue

        # Header-ending colon for def / class
        if ch == ":":
            if paren_depth == 0 and in_def_header:
                in_def_header = False
                expect_doc = ("suite", header_indent, line)
            elif paren_depth == 0:
                expect_doc = None
            i += 1
            continue

        # Identifier / keyword
        if ch.isalpha() or ch == "_":
            start = i
            i += 1
            while i < n and (source[i].isalnum() or source[i] == "_"):
                i += 1
            ident = source[start:i]
            if paren_depth == 0:
                expect_doc = None
                if ident in ("def", "class"):
                    in_def_header = True
                    header_indent = tok_indent
            continue

        if paren_depth == 0:
            expect_doc = None
        i += 1

    return comments


# ---------------------------------------------------------------------------
# Go lexer (with raw strings, runes, doc comments, and cgo preamble detection)
# ---------------------------------------------------------------------------

GO_DECL_RE = re.compile(r"^\s*(?:package|func|type|var|const)\b")
GO_CGO_IMPORT_RE = re.compile(r'^\s*import\s+"C"(?:\s|$|//|/\*)')
GO_DIRECTIVE_RE = re.compile(r"^//(?:go:|nolint\b)")


def _extract_go_comments(source: str) -> list[Comment]:
    n = len(source)
    raw_comments: list[Comment] = []
    line = 1
    only_ws = True
    i = 0

    while i < n:
        ch = source[i]
        if ch == "\n":
            line += 1
            only_ws = True
            i += 1
            continue
        if ch in (" ", "\t", "\f"):
            i += 1
            continue

        if ch == "/" and i + 1 < n and source[i + 1] == "/":
            start = i
            i += 2
            while i < n and source[i] != "\n":
                i += 1
            raw_comments.append(Comment("line", line, line, source[start:i], only_ws))
            only_ws = False
            continue

        if ch == "/" and i + 1 < n and source[i + 1] == "*":
            start = i
            start_line = line
            i += 2
            while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                if source[i] == "\n":
                    line += 1
                i += 1
            end = i + 2 if i + 1 < n else n
            raw_comments.append(Comment("block", start_line, line, source[start:end], only_ws))
            i = end
            only_ws = False
            continue

        only_ws = False

        if ch == "`":
            i += 1
            while i < n and source[i] != "`":
                if source[i] == "\n":
                    line += 1
                i += 1
            if i < n:
                i += 1
            continue

        if ch in ('"', "'"):
            quote = ch
            i += 1
            while i < n and source[i] != "\n":
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                elif source[i] == quote:
                    i += 1
                    break
                else:
                    i += 1
            continue

        i += 1

    src_lines = source.split("\n")
    result: list[Comment] = []
    idx = 0
    while idx < len(raw_comments):
        cur = raw_comments[idx]
        if cur.kind == "block":
            next_line_idx = cur.end_line  # 1-based end_line -> 0-based next line
            is_cgo = next_line_idx < len(src_lines) and bool(
                GO_CGO_IMPORT_RE.match(src_lines[next_line_idx])
            )
            result.append(
                Comment(cur.kind, cur.start_line, cur.end_line, cur.text, cur.standalone, is_cgo=is_cgo)
            )
            idx += 1
            continue

        if not cur.standalone:
            result.append(cur)
            idx += 1
            continue

        end_idx = idx + 1
        while (
            end_idx < len(raw_comments)
            and raw_comments[end_idx].kind == "line"
            and raw_comments[end_idx].standalone
            and raw_comments[end_idx].start_line == raw_comments[end_idx - 1].end_line + 1
        ):
            end_idx += 1
        group = raw_comments[idx:end_idx]

        # Check what immediately follows this contiguous // block (with no blank lines).
        after_idx = group[-1].end_line  # 0-based index of line after group
        if after_idx < len(src_lines) and GO_CGO_IMPORT_RE.match(src_lines[after_idx]):
            for item in group:
                result.append(
                    Comment(item.kind, item.start_line, item.end_line, item.text, True, is_cgo=True)
                )
            idx = end_idx
            continue

        # Strip leading/trailing //go: directives so doc lines stay contiguous.
        doc_start = 0
        while doc_start < len(group) and GO_DIRECTIVE_RE.match(group[doc_start].text):
            doc_start += 1
        doc_end = len(group)
        while doc_end > doc_start and GO_DIRECTIVE_RE.match(group[doc_end - 1].text):
            doc_end -= 1
        doc_slice = group[doc_start:doc_end]
        if doc_slice and after_idx < len(src_lines) and GO_DECL_RE.match(src_lines[after_idx]):
            result.extend(group[:doc_start])
            result.append(
                Comment(
                    kind="doc",
                    start_line=doc_slice[0].start_line,
                    end_line=doc_slice[-1].end_line,
                    text="\n".join(c.text for c in doc_slice),
                    standalone=True,
                )
            )
            result.extend(group[doc_end:])
        else:
            result.extend(group)
        idx = end_idx

    return result


# ---------------------------------------------------------------------------
# Shell lexer (here-docs, quotes, $#, ${x#y}, Dockerfile)
# ---------------------------------------------------------------------------

HEREDOC_OP_RE = re.compile(
    r"<<(-?)\s*(?:'([^']+)'|\"([^\"]+)\"|\\([^\s;|&<>()]+)|([^\s;|&<>()'\"\\]+))"
)


def _extract_shell_comments(source: str) -> list[Comment]:
    lines = source.split("\n")
    comments: list[Comment] = []
    in_quote: str | None = None  # "'", '"', "`", "$'"
    heredocs: list[tuple[str, bool]] = []  # (delimiter, strip_tabs)
    param_depth = 0

    for idx, line in enumerate(lines):
        line_num = idx + 1
        if idx == 0 and line.startswith("#!"):
            continue

        if heredocs:
            delim, strip_tabs = heredocs[0]
            candidate = line.lstrip("\t") if strip_tabs else line
            if candidate == delim:
                heredocs.pop(0)
            continue

        i = 0
        n = len(line)
        while i < n:
            ch = line[i]
            if in_quote == "'":
                if ch == "'":
                    in_quote = None
                i += 1
                continue
            if in_quote == "$'":
                if ch == "\\" and i + 1 < n:
                    i += 2
                elif ch == "'":
                    in_quote = None
                    i += 1
                else:
                    i += 1
                continue
            if in_quote in ('"', "`"):
                if ch == "\\" and i + 1 < n:
                    i += 2
                elif ch == in_quote:
                    in_quote = None
                    i += 1
                else:
                    i += 1
                continue

            if ch == "\\" and i + 1 < n:
                i += 2
                continue
            if ch == "$" and i + 1 < n and line[i + 1] == "'":
                in_quote = "$'"
                i += 2
                continue
            if ch == "$" and i + 1 < n and line[i + 1] == "{":
                param_depth += 1
                i += 2
                continue
            if ch == "}" and param_depth > 0:
                param_depth -= 1
                i += 1
                continue
            if ch in ("'", '"', "`"):
                in_quote = ch
                i += 1
                continue
            if ch == "<" and i + 1 < n and line[i + 1] == "<" and (i + 2 >= n or line[i + 2] != "<"):
                match = HEREDOC_OP_RE.match(line, i)
                if match:
                    strip_tabs = match.group(1) == "-"
                    delim = next(g for g in match.groups()[1:] if g is not None)
                    heredocs.append((delim, strip_tabs))
                    i = match.end()
                    continue
            if ch == "#" and param_depth == 0:
                prev = line[i - 1] if i > 0 else " "
                if i == 0 or prev in (" ", "\t", ";", "&", "|", "(", ")"):
                    comments.append(Comment("hash", line_num, line_num, line[i:], i == 0 or line[:i].strip() == ""))
                    break
            i += 1

    return comments


# ---------------------------------------------------------------------------
# YAML lexer (fixes interior apostrophe bug; handles quotes & block scalars)
# ---------------------------------------------------------------------------


def _parse_yaml_block_header(line: str, start: int) -> tuple[int, int] | None:
    """Parse YAML `|` / `>` header, returning (explicit_indent, comment_start) or None."""
    n = len(line)
    i = start
    seen_chomp = False
    explicit_indent = 0
    while i < n:
        ch = line[i]
        if ch in ("+", "-") and not seen_chomp:
            seen_chomp = True
            i += 1
        elif "1" <= ch <= "9" and explicit_indent == 0:
            explicit_indent = int(ch)
            i += 1
        else:
            break
    ws_start = i
    while i < n and line[i] in (" ", "\t"):
        i += 1
    if i == n:
        return explicit_indent, -1
    if line[i] == "#" and i > ws_start:
        return explicit_indent, i
    return None


def _extract_yaml_comments(source: str) -> list[Comment]:
    lines = source.split("\n")
    comments: list[Comment] = []
    in_block_scalar = False
    block_header_indent = 0
    block_content_indent = -1
    in_single = False
    in_double = False

    for idx, line in enumerate(lines):
        line_num = idx + 1
        if in_block_scalar:
            if not line.strip():
                continue
            indent = len(line) - len(line.lstrip(" "))
            if block_content_indent < 0:
                if indent > block_header_indent:
                    block_content_indent = indent
                    continue
                in_block_scalar = False
            elif indent >= block_content_indent:
                continue
            else:
                in_block_scalar = False

        n = len(line)
        can_start_quote = not in_single and not in_double
        i = 0
        while i < n:
            ch = line[i]
            if in_single:
                if ch == "'":
                    if i + 1 < n and line[i + 1] == "'":
                        i += 2
                        continue
                    in_single = False
                    can_start_quote = False
                i += 1
                continue
            if in_double:
                if ch == "\\" and i + 1 < n:
                    i += 2
                    continue
                if ch == '"':
                    in_double = False
                    can_start_quote = False
                i += 1
                continue

            if ch in (" ", "\t"):
                i += 1
                continue

            if ch == "#" and (i == 0 or line[i - 1] in (" ", "\t")):
                comments.append(Comment("hash", line_num, line_num, line[i:], line[:i].strip() == ""))
                break

            if can_start_quote and ch == "'":
                in_single = True
                can_start_quote = False
                i += 1
                continue

            if can_start_quote and ch == '"':
                in_double = True
                can_start_quote = False
                i += 1
                continue

            if can_start_quote and ch in ("|", ">"):
                header = _parse_yaml_block_header(line, i + 1)
                if header is not None:
                    explicit_indent, comment_start = header
                    if comment_start >= 0:
                        comments.append(
                            Comment("hash", line_num, line_num, line[comment_start:], False)
                        )
                    in_block_scalar = True
                    block_header_indent = len(line) - len(line.lstrip(" "))
                    block_content_indent = (
                        block_header_indent + explicit_indent if explicit_indent > 0 else -1
                    )
                    break

            # YAML tags (`!tag`) and anchors (`&name`) can precede a quoted scalar.
            if can_start_quote and ch in ("!", "&"):
                while i < n and line[i] not in (" ", "\t"):
                    i += 1
                can_start_quote = True
                continue

            if ch in (",", "[", "{"):
                can_start_quote = True
                i += 1
                continue

            if ch in (":", "-", "?") and (i + 1 == n or line[i + 1] in (" ", "\t")):
                if ch == ":" or can_start_quote:
                    can_start_quote = True
                    i += 1
                    continue

            can_start_quote = False
            i += 1

    return comments


# ---------------------------------------------------------------------------
# Properties lexer (respects backslash continuations)
# ---------------------------------------------------------------------------


def _ends_with_odd_backslashes(line: str) -> bool:
    count = 0
    i = len(line) - 1
    while i >= 0 and line[i] == "\\":
        count += 1
        i -= 1
    return (count & 1) == 1


def _extract_properties_comments(source: str) -> list[Comment]:
    comments: list[Comment] = []
    in_continuation = False
    for idx, line in enumerate(source.split("\n")):
        line_num = idx + 1
        if in_continuation:
            in_continuation = _ends_with_odd_backslashes(line)
            continue
        stripped = line.lstrip(" \t\f")
        if not stripped:
            continue
        if stripped[0] in ("#", "!"):
            comments.append(Comment("properties", line_num, line_num, stripped, True))
        else:
            in_continuation = _ends_with_odd_backslashes(line)
    return comments


# ---------------------------------------------------------------------------
# Comment line extraction / stripping helpers
# ---------------------------------------------------------------------------


def _strip_block_or_doc_lines(comment: Comment, language: str) -> list[tuple[int, str]]:
    """Return list of (1-based line, content_preserving_indent) for a doc/block comment."""
    if language == "python" and comment.kind == "doc":
        raw = comment.text
        q_idx = 0
        while q_idx < len(raw) and raw[q_idx].isalpha():
            q_idx += 1
        q = raw[q_idx]
        delim_len = 3 if raw.startswith(q * 3, q_idx) else 1
        inner = raw[q_idx + delim_len : len(raw) - delim_len if raw.endswith(q * delim_len) else len(raw)]
        raw_lines = inner.split("\n")
        # PEP 257 dedent: measure minimum indent across non-empty lines after line 0.
        indents = [
            len(ln) - len(ln.lstrip(" "))
            for ln in raw_lines[1:]
            if ln.strip()
        ]
        min_indent = min(indents) if indents else 0
        out: list[tuple[int, str]] = []
        for offset, ln in enumerate(raw_lines):
            if offset == 0:
                cleaned = ln.strip()
            else:
                cleaned = ln[min_indent:].rstrip() if len(ln) >= min_indent else ln.rstrip()
            out.append((comment.start_line + offset, cleaned))
        return out

    if language == "java" and comment.is_markdown_doc:
        out = []
        for offset, ln in enumerate(comment.text.split("\n")):
            body = ln[3:] if ln.startswith("///") else ln
            if body.startswith(" "):
                body = body[1:]
            out.append((comment.start_line + offset, body.rstrip()))
        return out

    if language == "go" and comment.kind == "doc":
        out = []
        for offset, ln in enumerate(comment.text.split("\n")):
            body = ln[2:] if ln.startswith("//") else ln
            if body.startswith(" "):
                body = body[1:]
            out.append((comment.start_line + offset, body.rstrip()))
        return out

    # C-style /* ... */ or /** ... */
    inner = comment.text
    if inner.startswith("/**"):
        inner = inner[3:]
    elif inner.startswith("/*"):
        inner = inner[2:]
    if inner.endswith("*/"):
        inner = inner[:-2]
    raw_lines = inner.split("\n")
    out = []
    for offset, ln in enumerate(raw_lines):
        if offset == 0:
            body = ln[1:] if ln.startswith(" ") else ln
        else:
            p = 0
            while p < len(ln) and ln[p] in (" ", "\t"):
                p += 1
            if p < len(ln) and ln[p] == "*":
                p += 1
                if p < len(ln) and ln[p] == " ":
                    p += 1
                body = ln[p:]
            else:
                body = ln[p:]
        out.append((comment.start_line + offset, body.rstrip()))
    return out


# ---------------------------------------------------------------------------
# Rule 1: Forbidden locators
# ---------------------------------------------------------------------------


def _check_locator_text(relpath: str, text: str, start_line: int, violations: list[Violation]) -> None:
    masked = _mask_regex(_mask_inline_links(text), URL_RE)
    for pattern in LOCATOR_PATTERNS:
        for match in pattern.finditer(masked):
            line = start_line + masked[: match.start()].count("\n")
            violations.append(Violation("locator", relpath, line, f"Forbidden locator: {match.group(0)}"))


def _check_markdown_locators(relpath: str, content: str, violations: list[Violation]) -> None:
    for idx, line in enumerate(content.split("\n")):
        if line.rstrip().endswith("<!-- locator-example -->"):
            continue
        _check_locator_text(relpath, line, idx + 1, violations)


# ---------------------------------------------------------------------------
# Rule 2: Prose walls
# ---------------------------------------------------------------------------


def _mask_inline_code(text: str) -> str:
    """Replace {@code ...} and {@literal ...} spans with spaces preserving newlines."""
    out: list[str] = []
    n = len(text)
    i = 0
    while i < n:
        if _starts_inline_tag(text, i, "{@code") or _starts_inline_tag(text, i, "{@literal"):
            depth = 1
            out.append(" ")
            i += 1
            while i < n and depth > 0:
                ch = text[i]
                if ch == "{":
                    depth += 1
                elif ch == "}":
                    depth -= 1
                out.append("\n" if ch == "\n" else " ")
                i += 1
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def _check_doc_prose_wall(
    relpath: str, comment: Comment, language: str, violations: list[Violation]
) -> None:
    if _is_license_header(comment.start_line, comment.text):
        return
    if comment.is_cgo or DIRECTIVE_LINE_RE.match(comment.text.strip()):
        return

    max_unstructured, max_consec, _ = PROSE_LIMITS[language]
    lines = _strip_block_or_doc_lines(comment, language)
    is_javadoc_html = language == "java" and not comment.is_markdown_doc
    masked_javadoc_lines: list[str] | None = None
    if is_javadoc_html:
        full_masked = _mask_inline_code("\n".join(raw_line for _, raw_line in lines))
        masked_javadoc_lines = full_masked.split("\n")

    has_structure = False
    total_narrative = 0
    consec = 0
    consec_start = comment.start_line

    in_fence = False
    in_pre = False
    in_tag = False
    in_list = False
    in_section = False
    in_numpy_section = False

    def flush_consec() -> None:
        nonlocal consec
        if consec > max_consec:
            violations.append(
                Violation(
                    "prose-wall",
                    relpath,
                    consec_start,
                    f"Unstructured prose run of {consec} consecutive lines (max {max_consec})",
                )
            )
        consec = 0

    for idx, (line_num, raw_line) in enumerate(lines):
        trimmed = raw_line.strip()

        if not is_javadoc_html and trimmed.startswith("```"):
            flush_consec()
            in_fence = not in_fence
            in_tag = False
            in_list = False
            in_section = False
            in_numpy_section = False
            has_structure = True
            continue
        if in_fence:
            continue

        if is_javadoc_html:
            assert masked_javadoc_lines is not None
            masked_line = masked_javadoc_lines[idx]
            if JAVADOC_PRE_OPEN_RE.search(masked_line):
                flush_consec()
                in_pre = True
                has_structure = True
            if in_pre:
                if JAVADOC_PRE_CLOSE_RE.search(masked_line):
                    in_pre = False
                continue
            if JAVADOC_STRUCTURAL_OPEN_RE.search(masked_line):
                flush_consec()
                has_structure = True
                in_tag = False
                in_list = False
                continue
            if masked_line.strip().startswith("<"):
                flush_consec()
                continue

        if not trimmed:
            flush_consec()
            in_tag = False
            in_list = False
            continue

        # Go indented diagram block lines
        if language == "go" and (raw_line.startswith("\t") or raw_line.startswith("  ")):
            flush_consec()
            has_structure = True
            in_list = False
            continue

        # Javadoc/JSDoc @tags and indented continuations
        if DOC_TAG_RE.match(trimmed):
            flush_consec()
            in_tag = True
            in_list = False
            in_section = False
            in_numpy_section = False
            continue
        if in_tag:
            continue

        # Python Google/NumPy docstring sections and doctests
        if language == "python":
            if trimmed.startswith(">>>"):
                flush_consec()
                has_structure = True
                in_section = True
                continue
            if DOCSTRING_SECTION_RE.match(trimmed):
                flush_consec()
                has_structure = True
                in_section = True
                in_numpy_section = False
                continue
            if in_section:
                if NUMPY_UNDERLINE_RE.match(trimmed):
                    in_numpy_section = True
                    continue
                if raw_line.startswith((" ", "\t")):
                    continue
                if in_numpy_section:
                    next_indented = (
                        idx + 1 < len(lines)
                        and bool(lines[idx + 1][1].strip())
                        and lines[idx + 1][1].startswith((" ", "\t"))
                    )
                    if NUMPY_ENTRY_HEADER_RE.match(trimmed) or next_indented:
                        continue
                in_section = False
                in_numpy_section = False

        # GFM tables
        if GFM_TABLE_ROW_RE.match(trimmed):
            flush_consec()
            has_structure = True
            in_list = False
            continue

        # Bullet / numbered lists and their indented continuations
        if LIST_ITEM_RE.match(trimmed):
            flush_consec()
            has_structure = True
            in_list = True
            continue
        if in_list and raw_line.startswith((" ", "\t")):
            continue
        in_list = False

        # Markdown headings break paragraphs
        if re.match(r"^#{1,6}\s+", trimmed):
            flush_consec()
            continue

        # Contract labels
        if CONTRACT_LABEL_RE.match(trimmed):
            flush_consec()
            has_structure = True
            in_list = True
            continue

        if consec == 0:
            consec_start = line_num
        consec += 1
        total_narrative += 1

    flush_consec()

    if comment.kind == "doc" and not has_structure and total_narrative > max_unstructured:
        violations.append(
            Violation(
                "prose-wall",
                relpath,
                comment.start_line,
                f"Unstructured doc comment has {total_narrative} lines (max {max_unstructured})",
            )
        )


def _check_line_run_prose_wall(
    relpath: str, run: list[Comment], language: str, violations: list[Violation]
) -> None:
    if not run:
        return
    if any(c.is_cgo for c in run):
        return
    joined = "\n".join(c.text for c in run)
    if _is_license_header(run[0].start_line, joined):
        return

    _, max_consec, max_run = PROSE_LIMITS[language]
    prefix_len = 1 if language == "python" else 2
    stripped_lines = [(c.start_line, c.text[prefix_len:].strip()) for c in run]

    structured = any(
        LIST_ITEM_RE.match(text) or CONTRACT_LABEL_RE.match(text)
        for _, text in stripped_lines
    )
    if structured:
        # Still guard against huge unstructured paragraphs inside a structured run.
        consec = 0
        consec_start = run[0].start_line
        for line_num, text in stripped_lines:
            if not text or LIST_ITEM_RE.match(text) or CONTRACT_LABEL_RE.match(text):
                if consec > max_run:
                    violations.append(
                        Violation(
                            "prose-wall",
                            relpath,
                            consec_start,
                            f"Line-comment prose run of {consec} lines (max {max_run})",
                        )
                    )
                consec = 0
            else:
                if consec == 0:
                    consec_start = line_num
                consec += 1
        if consec > max_run:
            violations.append(
                Violation(
                    "prose-wall",
                    relpath,
                    consec_start,
                    f"Line-comment prose run of {consec} lines (max {max_run})",
                )
            )
        return

    non_empty = [(ln, txt) for ln, txt in stripped_lines if txt]
    if len(non_empty) > max_run:
        violations.append(
            Violation(
                "prose-wall",
                relpath,
                run[0].start_line,
                f"Unstructured line-comment run of {len(non_empty)} lines (max {max_run})",
            )
        )
    elif max_consec < max_run:
        # For tsjs, 5-line contiguous // runs are explicitly allowed.
        return


def _check_prose_walls(
    relpath: str, comments: list[Comment], language: str, violations: list[Violation]
) -> None:
    run: list[Comment] = []

    def flush_run() -> None:
        nonlocal run
        if run:
            _check_line_run_prose_wall(relpath, run, language, violations)
            run = []

    for comment in comments:
        if comment.kind in ("doc", "block"):
            flush_run()
            _check_doc_prose_wall(relpath, comment, language, violations)
        elif comment.kind in ("line", "hash"):
            if comment.is_cgo or DIRECTIVE_LINE_RE.match(comment.text.strip()) or not comment.standalone:
                flush_run()
                continue
            if run and comment.start_line != run[-1].end_line + 1:
                flush_run()
            run.append(comment)
        else:
            flush_run()
    flush_run()


# ---------------------------------------------------------------------------
# Rule 3: Debugging-diary and deleted-code postmortem cliches
# ---------------------------------------------------------------------------


def _match_diary_text(relpath: str, text: str, start_line: int, violations: list[Violation]) -> None:
    for pattern in DIARY_PATTERNS:
        for match in pattern.finditer(text):
            line = start_line + text[: match.start()].count("\n")
            snippet = re.sub(r"\s+", " ", match.group(0))
            violations.append(
                Violation("diary", relpath, line, f'Debugging-diary phrase: "{snippet}"')
            )


def _check_diary(
    relpath: str, comments: list[Comment], language: str, violations: list[Violation]
) -> None:
    prefix_len = 1 if language == "python" else 2
    idx = 0
    while idx < len(comments):
        cur = comments[idx]
        if cur.kind in ("doc", "block"):
            lines = _strip_block_or_doc_lines(cur, language)
            _match_diary_text(relpath, "\n".join(t for _, t in lines), cur.start_line, violations)
            idx += 1
        elif cur.kind in ("line", "hash") and cur.standalone:
            end_idx = idx + 1
            while (
                end_idx < len(comments)
                and comments[end_idx].kind == cur.kind
                and comments[end_idx].standalone
                and comments[end_idx].start_line == comments[end_idx - 1].end_line + 1
            ):
                end_idx += 1
            joined = "\n".join(c.text[prefix_len:].strip() for c in comments[idx:end_idx])
            _match_diary_text(relpath, joined, cur.start_line, violations)
            idx = end_idx
        elif cur.kind in ("line", "hash"):
            _match_diary_text(relpath, cur.text[prefix_len:].strip(), cur.start_line, violations)
            idx += 1
        else:
            idx += 1


# ---------------------------------------------------------------------------
# Rule 4: Doc-comment structure (diagram width, box glyphs, ASCII tables, HTML)
# ---------------------------------------------------------------------------


def _check_diagram_block(
    relpath: str,
    block_lines: list[tuple[int, str]],
    check_ascii_table: bool,
    violations: list[Violation],
) -> None:
    has_pipe_row = False
    divider_lines: list[int] = []

    for line_num, raw in block_lines:
        expanded = raw.rstrip().expandtabs(8)
        if len(expanded) > MAX_DIAGRAM_COLS:
            violations.append(
                Violation(
                    "doc-structure",
                    relpath,
                    line_num,
                    f"Diagram line exceeds {MAX_DIAGRAM_COLS} columns ({len(expanded)})",
                )
            )
        if check_ascii_table:
            if ASCII_TABLE_PLUS_DIVIDER_RE.match(expanded) or ASCII_TABLE_PIPE_DIVIDER_RE.match(
                expanded
            ):
                divider_lines.append(line_num)
            elif ASCII_TABLE_PIPE_ROW_RE.search(expanded):
                has_pipe_row = True

    if check_ascii_table and has_pipe_row and divider_lines:
        for line_num in divider_lines:
            violations.append(
                Violation(
                    "doc-structure",
                    relpath,
                    line_num,
                    "ASCII table in diagram block; use native table instead",
                )
            )


def _parse_tracked_html_tag(text: str, start: int) -> tuple[str, bool, int] | None:
    n = len(text)
    if start >= n or text[start] != "<":
        return None
    i = start + 1
    closing = False
    if i < n and text[i] == "/":
        closing = True
        i += 1
    name_start = i
    while i < n and text[i].isalpha():
        i += 1
    if i == name_start:
        return None
    name = text[name_start:i].lower()
    if name not in TRACKED_HTML_TAGS or i >= n:
        return None
    if closing:
        while i < n and text[i].isspace():
            i += 1
        if i < n and text[i] == ">":
            return name, True, i + 1
        return None
    if text[i] != ">" and not text[i].isspace():
        return None
    while i < n and text[i] != ">":
        i += 1
    if i < n and text[i] == ">":
        return name, False, i + 1
    return None


def _strip_wrapping_code_tag(pre_body: str) -> str:
    stripped = pre_body.lstrip()
    lead_len = len(pre_body) - len(stripped)
    if _starts_inline_tag(pre_body, lead_len, "{@code"):
        prefix = "{@code"
    elif _starts_inline_tag(pre_body, lead_len, "{@literal"):
        prefix = "{@literal"
    else:
        return pre_body

    depth = 1
    i = lead_len + 1
    n = len(pre_body)
    while i < n and depth > 0:
        if pre_body[i] == "{":
            depth += 1
        elif pre_body[i] == "}":
            depth -= 1
        i += 1
    if depth != 0 or pre_body[i:].strip():
        return pre_body

    inner_start = lead_len + len(prefix)
    if inner_start < i - 1 and pre_body[inner_start] == " ":
        inner_start += 1
    return pre_body[:lead_len] + pre_body[inner_start : i - 1] + pre_body[i:]


def _check_javadoc_html(relpath: str, comment: Comment, violations: list[Violation]) -> None:
    lines = _strip_block_or_doc_lines(comment, "java")
    for line_num, text in lines:
        if UNICODE_BOX_RE.search(text):
            violations.append(
                Violation("doc-structure", relpath, line_num, "Unicode box-drawing glyph in Javadoc")
            )

    content = "\n".join(text for _, text in lines)
    stack: list[tuple[str, int]] = []
    line_num = comment.start_line
    last_raw_line = -1
    pre_start = -1
    pre_start_line = -1
    n = len(content)
    i = 0

    def pop_tag(name: str, cur_line: int) -> None:
        if not stack:
            violations.append(
                Violation("doc-structure", relpath, cur_line, f"Unexpected closing </{name}> tag")
            )
            return
        if stack[-1][0] == name:
            stack.pop()
            return
        violations.append(
            Violation(
                "doc-structure",
                relpath,
                cur_line,
                f"Mismatched closing </{name}> tag (expected </{stack[-1][0]}>)",
            )
        )
        if any(tag == name for tag, _ in stack):
            while stack:
                popped_name, popped_line = stack.pop()
                if popped_name == name:
                    break
                violations.append(
                    Violation("doc-structure", relpath, popped_line, f"Unclosed <{popped_name}> tag")
                )

    while i < n:
        if _starts_inline_tag(content, i, "{@code") or _starts_inline_tag(content, i, "{@literal"):
            tag_line = line_num
            depth = 1
            i += 1
            while i < n and depth > 0:
                if content[i] == "{":
                    depth += 1
                elif content[i] == "}":
                    depth -= 1
                elif content[i] == "\n":
                    line_num += 1
                i += 1
            if depth > 0:
                violations.append(
                    Violation("doc-structure", relpath, tag_line, "Unclosed {@code} or {@literal} tag")
                )
            continue

        ch = content[i]
        in_pre = any(tag == "pre" for tag, _ in stack)

        if in_pre:
            if ch == "<":
                parsed = _parse_tracked_html_tag(content, i)
                if parsed is not None and parsed[0] == "pre":
                    _, closing, end_idx = parsed
                    if closing:
                        pop_tag("pre", line_num)
                        if not any(tag == "pre" for tag, _ in stack) and pre_start >= 0:
                            body = _strip_wrapping_code_tag(content[pre_start:i])
                            pre_lines = [
                                (pre_start_line + off, ln)
                                for off, ln in enumerate(body.split("\n"))
                            ]
                            _check_diagram_block(relpath, pre_lines, True, violations)
                            pre_start = -1
                    else:
                        violations.append(
                            Violation("doc-structure", relpath, line_num, "Nested <pre> tag inside <pre>")
                        )
                        stack.append(("pre", line_num))
                    line_num += content[i:end_idx].count("\n")
                    i = end_idx
                    continue
            if ch in ("<", ">", "&"):
                if last_raw_line != line_num:
                    violations.append(
                        Violation(
                            "doc-structure",
                            relpath,
                            line_num,
                            f"Raw '{ch}' inside <pre> outside {{@code ...}}",
                        )
                    )
                    last_raw_line = line_num
                i += 1
                continue
        elif ch == "<":
            parsed = _parse_tracked_html_tag(content, i)
            if parsed is not None:
                name, closing, end_idx = parsed
                if closing:
                    pop_tag(name, line_num)
                else:
                    stack.append((name, line_num))
                    if name == "pre":
                        pre_start = end_idx
                        pre_start_line = line_num + content[i:end_idx].count("\n")
                line_num += content[i:end_idx].count("\n")
                i = end_idx
                continue

        if ch == "\n":
            line_num += 1
        i += 1

    while stack:
        open_name, open_line = stack.pop()
        violations.append(
            Violation("doc-structure", relpath, open_line, f"Unclosed <{open_name}> tag")
        )


def _check_fenced_doc_structure(
    relpath: str, comment: Comment, language: str, violations: list[Violation]
) -> None:
    lines = _strip_block_or_doc_lines(comment, language)
    in_fence = False
    fence_lines: list[tuple[int, str]] = []

    for line_num, text in lines:
        if UNICODE_BOX_RE.search(text):
            violations.append(
                Violation("doc-structure", relpath, line_num, "Unicode box-drawing glyph in doc comment")
            )
        if text.strip().startswith("```"):
            if in_fence:
                _check_diagram_block(relpath, fence_lines, True, violations)
                fence_lines = []
                in_fence = False
            else:
                in_fence = True
            continue
        if in_fence:
            fence_lines.append((line_num, text))

    if fence_lines:
        _check_diagram_block(relpath, fence_lines, True, violations)


def _check_go_doc_structure(relpath: str, comment: Comment, violations: list[Violation]) -> None:
    lines = _strip_block_or_doc_lines(comment, "go")
    indented: list[tuple[int, str]] = []

    for line_num, text in lines:
        if UNICODE_BOX_RE.search(text):
            violations.append(
                Violation("doc-structure", relpath, line_num, "Unicode box-drawing glyph in Go doc comment")
            )
        if text.startswith("\t") or text.startswith("  "):
            indented.append((line_num, text))
        elif indented:
            _check_diagram_block(relpath, indented, False, violations)
            indented = []

    if indented:
        _check_diagram_block(relpath, indented, False, violations)


def _check_doc_structure(
    relpath: str, comments: list[Comment], language: str, violations: list[Violation]
) -> None:
    for comment in comments:
        if comment.kind != "doc" or comment.is_cgo:
            continue
        if language == "java" and not comment.is_markdown_doc:
            _check_javadoc_html(relpath, comment, violations)
        elif language == "go":
            _check_go_doc_structure(relpath, comment, violations)
        else:
            _check_fenced_doc_structure(relpath, comment, language, violations)


# ---------------------------------------------------------------------------
# Rule 5: ALL-CAPS emphasis (tsjs ONLY)
# ---------------------------------------------------------------------------


def _mask_for_all_caps(text: str) -> str:
    masked = _mask_regex(text, URL_RE)
    masked = _mask_regex(masked, BACKTICK_SPAN_RE)
    masked = _mask_inline_links(masked)
    masked = _mask_regex(masked, DOUBLE_QUOTED_RE)
    masked = _mask_regex(masked, SINGLE_QUOTED_RE)
    return masked


def _license_comment_indices(comments: list[Comment]) -> set[int]:
    """Return indices of comments belonging to top-of-file license headers."""
    indices: set[int] = set()
    i = 0
    n = len(comments)
    while i < n:
        cur = comments[i]
        if cur.kind in ("doc", "block"):
            if _is_license_header(cur.start_line, cur.text):
                indices.add(i)
            i += 1
        elif cur.kind in ("line", "hash") and cur.standalone:
            j = i + 1
            while (
                j < n
                and comments[j].kind == cur.kind
                and comments[j].standalone
                and comments[j].start_line == comments[j - 1].end_line + 1
            ):
                j += 1
            joined = "\n".join(c.text for c in comments[i:j])
            if _is_license_header(cur.start_line, joined):
                indices.update(range(i, j))
            i = j
        else:
            i += 1
    return indices


def _check_all_caps_tsjs(
    relpath: str, comments: list[Comment], violations: list[Violation]
) -> None:
    license_indices = _license_comment_indices(comments)
    for idx, comment in enumerate(comments):
        if idx in license_indices or DIRECTIVE_LINE_RE.match(comment.text.strip()):
            continue
        if comment.kind == "line":
            lines = [(comment.start_line, comment.text[2:].lstrip())]
        else:
            lines = _strip_block_or_doc_lines(comment, "tsjs")

        in_fence = False
        for line_num, raw in lines:
            trimmed = raw.strip()
            if trimmed.startswith("```"):
                in_fence = not in_fence
                continue
            if in_fence:
                continue
            masked = _mask_for_all_caps(raw)
            for match in ALL_CAPS_TOKEN_RE.finditer(masked):
                word = match.group(1)
                if word in ALL_CAPS_EMPHASIS:
                    violations.append(
                        Violation(
                            "all-caps",
                            relpath,
                            line_num,
                            f'Avoid ALL-CAPS emphasis "{word}"; rewrite in plain prose',
                        )
                    )


# ---------------------------------------------------------------------------
# Top-level check_file entrypoint
# ---------------------------------------------------------------------------


def check_file(relpath: str, content: str, language: str) -> list[Violation]:
    """Run all applicable comment-standards rules on a single file."""
    norm_content = _normalize_newlines(content)
    violations: list[Violation] = []

    if language == "markdown":
        _check_markdown_locators(relpath, norm_content, violations)
        violations.sort(key=lambda v: (v.line, v.rule, v.detail))
        return violations

    if language == "java":
        comments = _extract_java_comments(norm_content)
    elif language == "groovy":
        comments = _extract_groovy_comments(norm_content)
    elif language == "tsjs":
        allow_jsx = relpath.lower().endswith((".tsx", ".jsx"))
        comments = _extract_tsjs_comments(norm_content, allow_jsx=allow_jsx)
    elif language == "python":
        comments = _extract_python_comments(norm_content)
    elif language == "go":
        comments = _extract_go_comments(norm_content)
    elif language == "shell":
        comments = _extract_shell_comments(norm_content)
    elif language == "yaml":
        comments = _extract_yaml_comments(norm_content)
    elif language == "properties":
        comments = _extract_properties_comments(norm_content)
    else:
        raise ValueError(f"Unsupported language: {language}")

    # Rule 1 (locator) applies to comments in every scanned language.
    for comment in comments:
        _check_locator_text(relpath, comment.text, comment.start_line, violations)

    if language in ("java", "tsjs", "python", "go"):
        _check_prose_walls(relpath, comments, language, violations)
        _check_diary(relpath, comments, language, violations)
        _check_doc_structure(relpath, comments, language, violations)

    if language == "tsjs":
        _check_all_caps_tsjs(relpath, comments, violations)

    violations.sort(key=lambda v: (v.line, v.rule, v.detail))
    return violations


# ---------------------------------------------------------------------------
# Baseline ratchet and CLI
# ---------------------------------------------------------------------------


def _load_baseline(path: Path) -> dict[tuple[str, str], int]:
    counts: dict[tuple[str, str], int] = {}
    if not path.exists():
        return counts
    for idx, raw_line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw_line.strip()
        if not line:
            continue
        parts = line.rsplit(" ", 2)
        if len(parts) != 3:
            raise ValueError(f"Malformed baseline line {idx}: {raw_line!r}")
        rel, rule, count_str = parts
        count = int(count_str)
        if count <= 0:
            raise ValueError(f"Non-positive baseline count on line {idx}: {raw_line!r}")
        counts[(rel, rule)] = count
    return counts


def _write_baseline(path: Path, counts: dict[tuple[str, str], int]) -> None:
    nonzero = {k: v for k, v in counts.items() if v > 0}
    if not nonzero:
        if path.exists():
            path.unlink()
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    lines = [f"{rel} {rule} {cnt}\n" for (rel, rule), cnt in sorted(nonzero.items())]
    path.write_text("".join(lines), encoding="utf-8")


def _resolve_cli_file(root: Path, root_resolved: Path, raw_arg: str) -> tuple[Path, str]:
    arg_path = Path(raw_arg)
    candidate = arg_path if arg_path.is_absolute() else (root / arg_path)
    if not candidate.exists():
        raise FileNotFoundError(f"File not found: {raw_arg}")
    if candidate.is_dir():
        raise IsADirectoryError(f"Not a regular file: {raw_arg}")
    resolved = candidate.resolve(strict=True)
    if resolved.is_relative_to(root_resolved):
        rel = resolved.relative_to(root_resolved).as_posix()
    else:
        rel = arg_path.as_posix()
    return candidate, rel


def _build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="comment-standards-check.py",
        description="Enforce code comment standards with optional monotonic baseline.",
    )
    parser.add_argument(
        "--root",
        default=".",
        help="Repository or project root directory (default: current directory).",
    )
    parser.add_argument(
        "--write-baseline",
        action="store_true",
        help="Write or shrink scripts/comment-standards-baseline.txt (never raises counts).",
    )
    parser.add_argument(
        "files",
        nargs="*",
        metavar="FILE",
        help="Optional specific files to scan instead of full repository discovery.",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = _build_arg_parser()
    args = parser.parse_args(argv)

    root = Path(args.root)
    if not root.exists() or not root.is_dir():
        print(f"Error: root directory not found: {root}", file=sys.stderr)
        return 2
    root_resolved = root.resolve()

    if args.write_baseline and args.files:
        print("Error: --write-baseline cannot be used with explicit FILE arguments.", file=sys.stderr)
        return 2

    baseline_path = root / "scripts" / "comment-standards-baseline.txt"
    try:
        baseline_exists = baseline_path.exists()
        baseline_counts = _load_baseline(baseline_path) if baseline_exists else {}
    except (OSError, ValueError) as exc:
        print(f"Error reading baseline {baseline_path}: {exc}", file=sys.stderr)
        return 2

    targets: list[tuple[Path, str]] = []
    if args.files:
        for raw_arg in args.files:
            try:
                targets.append(_resolve_cli_file(root, root_resolved, raw_arg))
            except OSError as exc:
                print(f"Error: {exc}", file=sys.stderr)
                return 2
    else:
        for path in discover_files(root):
            rel = path.relative_to(root).as_posix()
            targets.append((path, rel))
        if not targets:
            print(f"Error: full scan found 0 scannable files under {root}", file=sys.stderr)
            return 2

    scanned_count = 0
    scanned_rels: set[str] = set()
    by_key: dict[tuple[str, str], list[Violation]] = defaultdict(list)

    for path, rel in targets:
        try:
            text = _read_text_if_scannable(path, raise_io_error=bool(args.files))
        except OSError as exc:
            print(f"Error reading {path}: {exc}", file=sys.stderr)
            return 2
        if text is None:
            continue
        first_line = text.splitlines()[0] if text else ""
        language = detect_language(rel, first_line)
        if language is None:
            continue
        scanned_count += 1
        scanned_rels.add(rel)
        for violation in check_file(rel, text, language):
            by_key[(violation.path, violation.rule)].append(violation)

    current_counts = {key: len(items) for key, items in by_key.items()}

    if args.write_baseline:
        if baseline_exists:
            raised: list[Violation] = []
            for key in sorted(current_counts):
                if current_counts[key] > baseline_counts.get(key, 0):
                    raised.extend(by_key[key])
            if raised:
                for v in raised:
                    print(f"{v.path}:{v.line} [{v.rule}] {v.detail}")
                print(
                    "Refusing to raise or add entries in scripts/comment-standards-baseline.txt.",
                    file=sys.stderr,
                )
                return 1
            try:
                _write_baseline(baseline_path, current_counts)
            except OSError as exc:
                print(f"Error writing baseline {baseline_path}: {exc}", file=sys.stderr)
                return 2
            if not current_counts:
                print(f"Baseline removed: 0 violations across {scanned_count} files")
            else:
                print(
                    f"Baseline updated: {len(current_counts)} entries across {scanned_count} files"
                )
            return 0

        try:
            _write_baseline(baseline_path, current_counts)
        except OSError as exc:
            print(f"Error writing baseline {baseline_path}: {exc}", file=sys.stderr)
            return 2
        if not current_counts:
            print(f"Scanned {scanned_count} files: 0 new violations")
        else:
            print(f"Baseline written: {len(current_counts)} entries across {scanned_count} files")
        return 0

    # Normal check mode
    failed = False
    for key in sorted(current_counts):
        allowed = baseline_counts.get(key, 0)
        if current_counts[key] > allowed:
            failed = True
            for v in by_key[key]:
                print(f"{v.path}:{v.line} [{v.rule}] {v.detail}")

    # Report baseline drift whenever recorded counts dropped or files were cleaned/deleted.
    for key in sorted(baseline_counts):
        rel, rule = key
        if args.files and rel not in scanned_rels:
            continue
        recorded = baseline_counts[key]
        actual = current_counts.get(key, 0)
        if actual < recorded:
            failed = True
            print(
                f"Baseline drift: {rel} [{rule}] dropped from {recorded} to {actual}. "
                "Run: python3 scripts/comment-standards-check.py --write-baseline"
            )

    if failed:
        return 1

    print(f"Scanned {scanned_count} files: 0 new violations")
    return 0


if __name__ == "__main__":
    sys.exit(main())
