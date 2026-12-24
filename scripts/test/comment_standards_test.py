#!/usr/bin/env python3
"""Fixture and CLI test suite for comment-standards-check.py."""

from __future__ import annotations

import importlib.util
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.dont_write_bytecode = True

SCRIPT_PATH = Path(__file__).resolve().parent.parent / "comment-standards-check.py"


def load_scanner():
    """Load the hyphenated scanner script via importlib."""
    if not SCRIPT_PATH.exists():
        raise FileNotFoundError(f"Scanner script not found: {SCRIPT_PATH}")
    spec = importlib.util.spec_from_file_location("comment_standards_check", SCRIPT_PATH)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["comment_standards_check"] = module
    spec.loader.exec_module(module)
    return module


def run_cli(args: list[str], cwd: Path | None = None) -> subprocess.CompletedProcess[str]:
    """Run comment-standards-check.py as a subprocess and capture output."""
    return subprocess.run(
        [sys.executable, str(SCRIPT_PATH), *args],
        cwd=str(cwd) if cwd else None,
        capture_output=True,
        text=True,
        check=False,
    )


class ModuleConstraintsTest(unittest.TestCase):
    """Verify zero-dependency and no-ast/no-tokenize constraints."""

    def test_script_exists_and_avoids_ast_and_tokenize(self) -> None:
        self.assertTrue(SCRIPT_PATH.exists(), f"Missing {SCRIPT_PATH}")
        source = SCRIPT_PATH.read_text(encoding="utf-8")
        forbidden = re.compile(r"^\s*(?:import|from)\s+(?:ast|tokenize)\b", re.MULTILINE)
        self.assertIsNone(forbidden.search(source), "Scanner must not import ast or tokenize")
        self.assertNotIn("seaturtle", source.lower(), "Scanner must not hardcode seaturtle names")


class LanguageDetectionTest(unittest.TestCase):
    """Verify extension, filename, living-doc, skip, and shebang detection."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_scanner()

    def test_extensions(self) -> None:
        cases = {
            "src/Main.java": "java",
            "build.gradle": "groovy",
            "src/app.ts": "tsjs",
            "src/App.tsx": "tsjs",
            "src/app.js": "tsjs",
            "src/App.jsx": "tsjs",
            "src/mod.mjs": "tsjs",
            "src/mod.cjs": "tsjs",
            "scripts/tool.py": "python",
            "cmd/main.go": "go",
            "scripts/run.sh": "shell",
            "config/app.yaml": "yaml",
            ".github/workflows/ci.yml": "yaml",
            "src/application.properties": "properties",
        }
        for relpath, expected in cases.items():
            with self.subTest(relpath=relpath):
                self.assertEqual(self.mod.detect_language(relpath, ""), expected)

    def test_markdown_living_docs_only(self) -> None:
        self.assertEqual(self.mod.detect_language("CLAUDE.md", ""), "markdown")
        self.assertEqual(self.mod.detect_language("README.md", ""), "markdown")
        self.assertEqual(self.mod.detect_language("docs/architecture.md", ""), "markdown")
        self.assertEqual(self.mod.detect_language("docs/guides/setup.md", ""), "markdown")
        self.assertIsNone(self.mod.detect_language("docs/dev/plans/2026-01-01-demo.md", ""))
        self.assertIsNone(self.mod.detect_language("docs/dev/adrs/0001-auth.md", ""))
        self.assertIsNone(self.mod.detect_language("docs/dev/README.md", ""))
        self.assertIsNone(self.mod.detect_language("CHANGELOG.md", ""))
        self.assertIsNone(self.mod.detect_language("notes/todo.md", ""))

    def test_dockerfile_and_shebangs(self) -> None:
        self.assertEqual(self.mod.detect_language("Dockerfile", "FROM alpine"), "shell")
        self.assertEqual(self.mod.detect_language("docker/Dockerfile.prod", "FROM alpine"), "shell")
        self.assertEqual(self.mod.detect_language("scripts/deploy", "#!/bin/sh\n"), "shell")
        self.assertEqual(self.mod.detect_language("scripts/deploy", "#!/usr/bin/env bash\n"), "shell")
        self.assertEqual(self.mod.detect_language("scripts/deploy", "#!/usr/bin/env -S zsh\n"), "shell")
        self.assertEqual(self.mod.detect_language("scripts/check", "#!/usr/bin/env python3\n"), "python")
        self.assertEqual(self.mod.detect_language("scripts/check", "#!/usr/bin/python3.11\n"), "python")
        self.assertIsNone(self.mod.detect_language("scripts/plain", "not a shebang\n"))
        self.assertIsNone(self.mod.detect_language("Makefile", "all:\n"))

    def test_skipped_paths(self) -> None:
        self.assertIsNone(self.mod.detect_language("types/env.d.ts", ""))
        self.assertIsNone(self.mod.detect_language("vendor/pkg/a.go", ""))
        self.assertIsNone(self.mod.detect_language("sub/vendor/pkg/a.go", ""))
        self.assertIsNone(self.mod.detect_language("node_modules/pkg/index.js", ""))
        self.assertIsNone(self.mod.detect_language("web/node_modules/pkg/index.ts", ""))


class FileDiscoveryTest(unittest.TestCase):
    """Verify git and walk discovery plus symlink, binary, and generated skips."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_scanner()

    def _populate_fixture_tree(self, root: Path, outside_file: Path) -> None:
        (root / "src").mkdir(parents=True)
        (root / "src" / "app.py").write_text("# Clean python comment.\n", encoding="utf-8")
        (root / "src" / "types.d.ts").write_text("// ignored declaration\n", encoding="utf-8")
        (root / "Dockerfile.dev").write_text("FROM alpine\n# Clean\n", encoding="utf-8")
        (root / "scripts").mkdir()
        (root / "scripts" / "tool").write_text("#!/usr/bin/env python3\n# Clean\n", encoding="utf-8")
        (root / "scripts" / "helper").write_text("#!/usr/bin/env bash\n# Clean\n", encoding="utf-8")
        (root / "docs" / "dev" / "plans").mkdir(parents=True)
        (root / "docs" / "guide.md").write_text("# Guide\n", encoding="utf-8")
        (root / "docs" / "dev" / "plans" / "2026-01-01-x.md").write_text("Task 11\n", encoding="utf-8")
        (root / "vendor" / "lib").mkdir(parents=True)
        (root / "vendor" / "lib" / "v.go").write_text("package lib\n", encoding="utf-8")
        (root / "node_modules" / "pkg").mkdir(parents=True)
        (root / "node_modules" / "pkg" / "index.js").write_text("// ignored\n", encoding="utf-8")
        (root / "build").mkdir()
        (root / "build" / "out.js").write_text("// ignored build dir\n", encoding="utf-8")
        (root / "src" / "bin.py").write_bytes(b"# binary\x00data\n")
        (root / "src" / "badutf8.py").write_bytes(b"# invalid \xff\xfe bytes\n")
        (root / "src" / "gen_go.go").write_text(
            "// Code generated by protoc-gen-go. DO NOT EDIT.\npackage gen\n",
            encoding="utf-8",
        )
        (root / "src" / "gen_at.ts").write_text(
            "/* @generated */\nexport const x = 1;\n",
            encoding="utf-8",
        )
        (root / "src" / "late_marker.ts").write_text(
            "\n" * 24 + "// @generated appears after line 20 so file is kept\n",
            encoding="utf-8",
        )
        os.symlink(str(root / "src" / "does_not_exist.py"), str(root / "src" / "broken.py"))
        os.symlink(str(outside_file), str(root / "src" / "escape.py"))

    def test_non_git_walk_discovery(self) -> None:
        with tempfile.TemporaryDirectory() as outer:
            outside = Path(outer) / "outside.py"
            outside.write_text("# Task 11\n", encoding="utf-8")
            root = Path(outer) / "repo"
            root.mkdir()
            self._populate_fixture_tree(root, outside)

            found = self.mod.discover_files(root)
            rels = sorted(p.relative_to(root).as_posix() for p in found)
            self.assertEqual(
                rels,
                [
                    "Dockerfile.dev",
                    "docs/guide.md",
                    "scripts/helper",
                    "scripts/tool",
                    "src/app.py",
                    "src/late_marker.ts",
                ],
            )

    def test_git_discovery_before_first_commit_and_gitignore(self) -> None:
        with tempfile.TemporaryDirectory() as outer:
            outside = Path(outer) / "outside.py"
            outside.write_text("# Task 11\n", encoding="utf-8")
            root = Path(outer) / "repo"
            root.mkdir()
            subprocess.run(["git", "init", "-q"], cwd=str(root), check=True)
            (root / ".gitignore").write_text("ignored_dir/\nbuild/\n", encoding="utf-8")
            (root / "ignored_dir").mkdir()
            (root / "ignored_dir" / "skip.py").write_text("# Task 11\n", encoding="utf-8")
            self._populate_fixture_tree(root, outside)

            found = self.mod.discover_files(root)
            rels = sorted(p.relative_to(root).as_posix() for p in found)
            self.assertEqual(
                rels,
                [
                    "Dockerfile.dev",
                    "docs/guide.md",
                    "scripts/helper",
                    "scripts/tool",
                    "src/app.py",
                    "src/late_marker.ts",
                ],
            )


class LocatorRuleTest(unittest.TestCase):
    """Verify Rule 1 (locator) positive and negative cases across languages."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_scanner()

    def test_all_refused_patterns_detected(self) -> None:
        bad_comments = [
            "// Follows spec \u00a74 for pagination.",
            "// Follows SPEC \u00a712 rules.",
            "// Added for Task 11 retries.",
            "// Covers Tasks 3 and 4.",
            "// Introduced in SP4.",
            "// Introduced in SP12a.",
            "// Decided in grilling D3.",
            "// Reference D2 \u00a75.",
            "// Matches \u00a74 R2.",
            "// Uses ADR-3 token format.",
            "// Uses ADR 12 token format.",
            "// Uses ADR #7 token format.",
            "// See docs/dev/adrs/0001-auth.md for context.",
            "// See docs/dev/specs/01-api.md for context.",
            "// See docs/dev/plans/2026-01-01-plan.md for context.",
            "// See docs/dev/test-runs/2026-01-01.md for context.",
        ]
        for snippet in bad_comments:
            with self.subTest(snippet=snippet):
                violations = self.mod.check_file("src/App.java", snippet, "java")
                self.assertTrue(
                    any(v.rule == "locator" for v in violations),
                    f"Expected locator violation for: {snippet}",
                )

    def test_allowed_patterns_and_masking(self) -> None:
        allowed_java = "\n".join(
            [
                "// Retries each task 3 times before failing.",
                "// Runs tasks 2 and 3 in sequence.",
                "// Complies with NIST SP800-63B password guidelines.",
                "// Design history lives under docs/dev/adrs/ and docs/dev/plans/.",
                "// Plan template: docs/dev/plans/YYYY-MM-DD-<topic>.md.",
                "// Reference URL: https://example.com/Task-11/ADR-3/SP4/docs/dev/plans/1",
                "/**",
                " * See {@link AuthPolicy#SP4} and {@linkplain SpecRef ADR-3}.",
                " */",
                "class App {}",
            ]
        )
        self.assertEqual(self.mod.check_file("src/App.java", allowed_java, "java"), [])

    def test_markdown_locator_and_escape_marker(self) -> None:
        md = "\n".join(
            [
                "# Architecture",
                "Allowed placeholder: docs/dev/plans/YYYY-MM-DD-<topic>.md.",
                "Allowed URL: https://example.com/ADR-3/SP4.",
                "Example refused form: Task 11 <!-- locator-example -->",
                "Real leak: see ADR-7 for details.",
            ]
        )
        violations = self.mod.check_file("docs/arch.md", md, "markdown")
        self.assertEqual(len(violations), 1)
        self.assertEqual(violations[0].rule, "locator")
        self.assertEqual(violations[0].line, 5)

    def test_locator_across_config_and_script_languages(self) -> None:
        cases = [
            ("build.gradle", "// Task 11\n", "groovy"),
            ("scripts/run.sh", "#!/bin/sh\n# ADR-3\n", "shell"),
            ("config.yaml", "key: value # SP2\n", "yaml"),
            ("app.properties", "# grilling D1\n! spec \u00a73\n", "properties"),
            ("cmd/main.go", "package main\n// D1 \u00a72\n", "go"),
            ("app.py", "# \u00a73 R1\n", "python"),
            ("app.ts", "// Task 9\n", "tsjs"),
        ]
        for relpath, content, lang in cases:
            with self.subTest(lang=lang):
                violations = self.mod.check_file(relpath, content, lang)
                self.assertTrue(
                    any(v.rule == "locator" for v in violations),
                    f"Expected locator violation for {lang}",
                )


class ProseWallRuleTest(unittest.TestCase):
    """Verify Rule 2 (prose-wall) limits, structure, directives, license, and cgo."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_scanner()

    def test_tsjs_limits_and_structure(self) -> None:
        five_line_para = "\n".join(["/**", *[f" * Line {i}." for i in range(1, 6)], " */"])
        self.assertTrue(
            any(v.rule == "prose-wall" for v in self.mod.check_file("a.ts", five_line_para, "tsjs"))
        )

        four_line_para = "\n".join(["/**", *[f" * Line {i}." for i in range(1, 5)], " */"])
        self.assertEqual(self.mod.check_file("a.ts", four_line_para, "tsjs"), [])

        thirteen_unstructured = "\n".join(
            [
                "/**",
                " * P1 line 1.",
                " * P1 line 2.",
                " * P1 line 3.",
                " * P1 line 4.",
                " *",
                " * P2 line 1.",
                " * P2 line 2.",
                " * P2 line 3.",
                " * P2 line 4.",
                " *",
                " * P3 line 1.",
                " * P3 line 2.",
                " * P3 line 3.",
                " * P3 line 4.",
                " *",
                " * P4 line 1.",
                " */",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "prose-wall"
                for v in self.mod.check_file("a.ts", thirteen_unstructured, "tsjs")
            )
        )

        structured_jsdoc = "\n".join(
            [
                "/**",
                " * Resolves config.",
                " *",
                " * Lifecycle: created once per request.",
                " *",
                " * | Step | Action |",
                " * | --- | --- |",
                " * | 1 | Read env |",
                " * | 2 | Validate |",
                " *",
                " * - Supports fallback",
                " * - Preserves order",
                " *   across nested calls",
                " *",
                " * @param input raw config",
                " *   continuing on next line",
                " */",
            ]
        )
        self.assertEqual(self.mod.check_file("a.ts", structured_jsdoc, "tsjs"), [])

        six_line_slash = "\n".join(f"// Narrative line {i}." for i in range(1, 7))
        self.assertTrue(
            any(v.rule == "prose-wall" for v in self.mod.check_file("a.ts", six_line_slash, "tsjs"))
        )

        five_line_with_directives = "\n".join(
            [
                "// @ts-check",
                "// eslint-disable-next-line no-console",
                *[f"// Narrative line {i}." for i in range(1, 6)],
            ]
        )
        self.assertEqual(self.mod.check_file("a.ts", five_line_with_directives, "tsjs"), [])

        seven_line_numbered = "\n".join(f"// {i}. Step number {i}." for i in range(1, 8))
        self.assertEqual(self.mod.check_file("a.ts", seven_line_numbered, "tsjs"), [])

    def test_java_limits_and_markdown_doc_comments(self) -> None:
        nine_prose = "\n".join(["/**", *[f" * Line {i}." for i in range(1, 10)], " */", "class A {}"])
        self.assertTrue(
            any(v.rule == "prose-wall" for v in self.mod.check_file("A.java", nine_prose, "java"))
        )

        nineteen_unstructured = "\n".join(
            [
                "/**",
                *[f" * Para one line {i}." for i in range(1, 8)],
                " *",
                *[f" * Para two line {i}." for i in range(1, 8)],
                " *",
                *[f" * Para three line {i}." for i in range(1, 6)],
                " */",
                "class A {}",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "prose-wall"
                for v in self.mod.check_file("A.java", nineteen_unstructured, "java")
            )
        )

        structured_java = "\n".join(
            [
                "/**",
                " * Summary line.",
                " *",
                " * Transaction: requires active read-write transaction.",
                " * <ul>",
                *[f" *   <li>Item {i}</li>" for i in range(1, 18)],
                " * </ul>",
                " */",
                "class A {}",
            ]
        )
        self.assertEqual(self.mod.check_file("A.java", structured_java, "java"), [])

        nine_triple_slash = "\n".join([*[f"/// Line {i}." for i in range(1, 10)], "class A {}"])
        self.assertTrue(
            any(
                v.rule == "prose-wall"
                for v in self.mod.check_file("A.java", nine_triple_slash, "java")
            )
        )

        nine_line_run = "\n".join([*[f"// Line {i}." for i in range(1, 10)], "class A {}"])
        self.assertTrue(
            any(v.rule == "prose-wall" for v in self.mod.check_file("A.java", nine_line_run, "java"))
        )

    def test_java_javadoc_prefix_tag_and_multiline_code_mask(self) -> None:
        prefix_prose = "\n".join(
            [
                "/**",
                " * Uses <prefix> and <predicate> and <old> and <ultra> and <tableName>.",
                *[f" * Narrative continuation line {i} explaining key scoping." for i in range(2, 11)],
                " */",
                "class A {}",
            ]
        )
        self.assertTrue(
            any(v.rule == "prose-wall" for v in self.mod.check_file("A.java", prefix_prose, "java"))
        )

        multiline_code_pre = "\n".join(
            [
                "/**",
                " * Inline example {@code",
                " * <pre>",
                " * <ul>",
                " * } followed by narrative prose.",
                *[f" * Narrative line {i} without real structure." for i in range(6, 15)],
                " */",
                "class A {}",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "prose-wall"
                for v in self.mod.check_file("A.java", multiline_code_pre, "java")
            )
        )

    def test_python_limits_google_numpy_sections_and_directives(self) -> None:
        nine_prose_doc = "\n".join(
            [
                "def run():",
                '    """',
                *[f"    Line {i} of prose." for i in range(1, 10)],
                '    """',
                "    pass",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "prose-wall"
                for v in self.mod.check_file("a.py", nine_prose_doc, "python")
            )
        )

        google_numpy_doc = "\n".join(
            [
                "def run(a, b):",
                '    """Run pipeline.',
                "",
                "    Args:",
                *[f"        arg{i}: description for arg {i}." for i in range(1, 12)],
                "",
                "    Returns:",
                "        Computed result object.",
                "",
                "    Examples:",
                "        >>> run(1, 2)",
                "        3",
                '    """',
                "    return a + b",
            ]
        )
        self.assertEqual(self.mod.check_file("a.py", google_numpy_doc, "python"), [])

        nine_hash_run = "\n".join(f"# Prose line {i}." for i in range(1, 10))
        self.assertTrue(
            any(
                v.rule == "prose-wall"
                for v in self.mod.check_file("a.py", nine_hash_run, "python")
            )
        )

        directives_plus_eight = "\n".join(
            [
                "# fmt: off",
                "# pylint: disable=too-many-arguments",
                "# noqa: E501",
                *[f"# Line {i}." for i in range(1, 9)],
            ]
        )
        self.assertEqual(self.mod.check_file("a.py", directives_plus_eight, "python"), [])

    def test_python_numpy_docstring_with_six_parameters(self) -> None:
        numpy_doc = "\n".join(
            [
                "def compute(a, b, c, d, e, f):",
                '    """Compute weighted score.',
                "",
                "    Parameters",
                "    ----------",
                "    a : int",
                "        First weight value.",
                "    b : float",
                "        Second weight value.",
                "    c : str",
                "        Label for logging.",
                "    d : bool",
                "        Whether to clamp results.",
                "    e : list[int]",
                "        Extra bucket offsets.",
                "    f : bytes",
                "        Optional salt payload.",
                "",
                "    Returns",
                "    -------",
                "    float",
                "        Final computed score.",
                '    """',
                "    return 0.0",
            ]
        )
        self.assertEqual(self.mod.check_file("a.py", numpy_doc, "python"), [])

        numpy_plus_prose_wall = "\n".join(
            [
                "def compute(a):",
                '    """Summary.',
                "",
                "    Parameters",
                "    ----------",
                "    a : int",
                "        Weight value.",
                "",
                *[f"    Unindented trailing prose line {i}." for i in range(1, 10)],
                '    """',
                "    return a",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "prose-wall"
                for v in self.mod.check_file("a.py", numpy_plus_prose_wall, "python")
            )
        )

    def test_go_limits_directives_and_cgo_exemption(self) -> None:
        nine_prose_doc = "\n".join(
            [
                "package demo",
                "",
                *[f"// Line {i} of doc prose." for i in range(1, 10)],
                "func Work() {}",
            ]
        )
        self.assertTrue(
            any(v.rule == "prose-wall" for v in self.mod.check_file("a.go", nine_prose_doc, "go"))
        )

        structured_go_doc = "\n".join(
            [
                "package demo",
                "",
                "// Work executes the state machine.",
                "//",
                "//   Idle -> Running -> Done",
                "//   Running -> Failed",
                "//",
                "// Preconditions: caller holds mutex.",
                "//",
                *[f"//   step {i} -> next" for i in range(1, 16)],
                "func Work() {}",
            ]
        )
        self.assertEqual(self.mod.check_file("a.go", structured_go_doc, "go"), [])

        cgo_file = "\n".join(
            [
                "package demo",
                "",
                "// #cgo CFLAGS: -Wall",
                "// #include <stdlib.h>",
                *[f"// int helper_{i}(int x) {{ return x + {i}; }}" for i in range(1, 12)],
                'import "C"',
                "",
                "//go:build linux",
                "//go:generate stringer -type=Mode",
                "//nolint:gochecknoglobals",
                "var x = C.int(1)",
            ]
        )
        self.assertEqual(self.mod.check_file("cgo.go", cgo_file, "go"), [])

    def test_license_header_exempt_from_prose_wall(self) -> None:
        license_py = "\n".join(
            [
                "# SPDX-License-Identifier: Apache-2.0",
                "# Copyright 2026 Example Corp.",
                *[f"# Licensed under terms line {i}." for i in range(1, 14)],
                "x = 1",
            ]
        )
        self.assertEqual(self.mod.check_file("a.py", license_py, "python"), [])

        license_ts = "\n".join(
            [
                "/*",
                " * Permission is hereby granted, free of charge, to any person",
                *[f" * clause line {i} of the standard license text." for i in range(1, 12)],
                " */",
                "export const x = 1;",
            ]
        )
        self.assertEqual(self.mod.check_file("a.ts", license_ts, "tsjs"), [])

    def test_prose_wall_not_checked_on_non_code_languages(self) -> None:
        long_shell = "\n".join(["#!/bin/sh", *[f"# Line {i}." for i in range(1, 15)]])
        self.assertEqual(self.mod.check_file("run.sh", long_shell, "shell"), [])


class DiaryRuleTest(unittest.TestCase):
    """Verify Rule 3 (diary) across java, tsjs, python, go and non-code exclusions."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_scanner()

    def test_all_diary_phrases_and_multiline_wrap(self) -> None:
        phrases = [
            "// Measured, not reasoned against production traffic.",
            "// Measured instead of argued during benchmarking.",
            "// This path was written first before the refactor.",
            "// Old retry loop is dead code and is gone now.",
            "// Measured,\n// not reasoned across a line wrap.",
        ]
        for snippet in phrases:
            with self.subTest(snippet=snippet):
                violations = self.mod.check_file("a.java", snippet, "java")
                self.assertTrue(any(v.rule == "diary" for v in violations))

        self.assertTrue(
            any(
                v.rule == "diary"
                for v in self.mod.check_file("a.py", "# was written first\n", "python")
            )
        )
        self.assertTrue(
            any(
                v.rule == "diary"
                for v in self.mod.check_file("a.go", "package p\n// dead code and is gone\n", "go")
            )
        )
        self.assertTrue(
            any(
                v.rule == "diary"
                for v in self.mod.check_file("a.ts", "// measured instead of argued\n", "tsjs")
            )
        )
        self.assertEqual(
            self.mod.check_file("a.sh", "#!/bin/sh\n# measured, not reasoned\n", "shell"),
            [],
        )


class DocStructureRuleTest(unittest.TestCase):
    """Verify Rule 4 (doc-structure) across java, tsjs, python, go."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_scanner()

    def test_diagram_width_and_tab_expansion(self) -> None:
        ok_68 = "\n".join(["/**", " * ```", f" * {'a' * 68}", " * ```", " */"])
        self.assertEqual(self.mod.check_file("a.ts", ok_68, "tsjs"), [])

        bad_69 = "\n".join(["/**", " * ```", f" * {'a' * 69}", " * ```", " */"])
        self.assertTrue(
            any(v.rule == "doc-structure" for v in self.mod.check_file("a.ts", bad_69, "tsjs"))
        )

        tab_68 = "\n".join(["/**", " * ```", f" * \t{'a' * 60}", " * ```", " */"])
        self.assertEqual(self.mod.check_file("a.ts", tab_68, "tsjs"), [])

        tab_69 = "\n".join(["/**", " * ```", f" * \t{'a' * 61}", " * ```", " */"])
        self.assertTrue(
            any(v.rule == "doc-structure" for v in self.mod.check_file("a.ts", tab_69, "tsjs"))
        )

    def test_unicode_box_glyphs_rejected(self) -> None:
        box = "\u250c\u2500\u2500\u2510"
        ts_src = f"/**\n * ```\n * {box}\n * ```\n */"
        py_src = f'"""\n```\n{box}\n```\n"""\n'
        go_src = f"package p\n\n// Diagram:\n//\n//   {box}\nfunc F() {{}}\n"
        java_md = f"/// ```\n/// {box}\n/// ```\nclass A {{}}\n"

        for rel, src, lang in [
            ("a.ts", ts_src, "tsjs"),
            ("a.py", py_src, "python"),
            ("a.go", go_src, "go"),
            ("A.java", java_md, "java"),
        ]:
            with self.subTest(lang=lang):
                self.assertTrue(
                    any(v.rule == "doc-structure" for v in self.mod.check_file(rel, src, lang))
                )

    def test_ascii_tables_vs_side_by_side_boxes_and_go_exemption(self) -> None:
        ascii_table_ts = "\n".join(
            [
                "/**",
                " * ```text",
                " * Col A | Col B",
                " * ------+------",
                " * 1     | 2",
                " * ```",
                " */",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "doc-structure"
                for v in self.mod.check_file("a.ts", ascii_table_ts, "tsjs")
            )
        )

        side_by_side_boxes = "\n".join(
            [
                "/**",
                " * ```text",
                " * +-------+-------+",
                " * | Box A | Box B |",
                " * +-------+-------+",
                " * ```",
                " */",
            ]
        )
        self.assertEqual(self.mod.check_file("a.ts", side_by_side_boxes, "tsjs"), [])

        go_ascii_table = "\n".join(
            [
                "package p",
                "",
                "// Mapping:",
                "//",
                "//   Col A | Col B",
                "//   ------+------",
                "//   1     | 2",
                "func F() {}",
            ]
        )
        self.assertEqual(self.mod.check_file("a.go", go_ascii_table, "go"), [])

        go_wide_diagram = "\n".join(
            [
                "package p",
                "",
                "// Flow:",
                "//",
                f"//   {'a' * 67}",
                "func F() {}",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "doc-structure"
                for v in self.mod.check_file("a.go", go_wide_diagram, "go")
            )
        )

    def test_java_javadoc_html_balance_and_pre_code_wrapping(self) -> None:
        valid_java = "\n".join(
            [
                "/**",
                " * Flow diagram:",
                " * <pre>{@code",
                " * Client -> Server & DB",
                " * }</pre>",
                " * <table><thead><tr><th>A</th></tr></thead>",
                " * <tbody><tr><td>1</td></tr></tbody></table>",
                " */",
                "class A {}",
            ]
        )
        self.assertEqual(self.mod.check_file("A.java", valid_java, "java"), [])

        raw_angle_in_pre = "\n".join(
            [
                "/**",
                " * <pre>",
                " * Client -> Server",
                " * </pre>",
                " */",
                "class A {}",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "doc-structure"
                for v in self.mod.check_file("A.java", raw_angle_in_pre, "java")
            )
        )

        unclosed_ul = "\n".join(["/**", " * <ul><li>Item", " */", "class A {}"])
        self.assertTrue(
            any(
                v.rule == "doc-structure"
                for v in self.mod.check_file("A.java", unclosed_ul, "java")
            )
        )

        mismatched_tag = "\n".join(["/**", " * <ul></ol>", " */", "class A {}"])
        self.assertTrue(
            any(
                v.rule == "doc-structure"
                for v in self.mod.check_file("A.java", mismatched_tag, "java")
            )
        )

        java_md_wide = "\n".join(["/// ```", f"/// {'x' * 69}", "/// ```", "class A {}"])
        self.assertTrue(
            any(
                v.rule == "doc-structure"
                for v in self.mod.check_file("A.java", java_md_wide, "java")
            )
        )

    def test_python_indented_method_docstring_width(self) -> None:
        py_ok = "\n".join(
            [
                "class Service:",
                "    def run(self):",
                '        """Run workflow.',
                "",
                "        ```",
                f"        {'a' * 68}",
                "        ```",
                '        """',
                "        return 1",
            ]
        )
        self.assertEqual(self.mod.check_file("svc.py", py_ok, "python"), [])

        py_wide = "\n".join(
            [
                "class Service:",
                "    def run(self):",
                '        """Run workflow.',
                "",
                "        ```",
                f"        {'a' * 69}",
                "        ```",
                '        """',
                "        return 1",
            ]
        )
        self.assertTrue(
            any(
                v.rule == "doc-structure"
                for v in self.mod.check_file("svc.py", py_wide, "python")
            )
        )


class AllCapsRuleTest(unittest.TestCase):
    """Verify Rule 5 (all-caps) applies ONLY to tsjs with proper masking."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_scanner()

    def test_flagged_words_in_tsjs(self) -> None:
        words = [
            "NEVER",
            "ALWAYS",
            "MUST",
            "ONLY",
            "BEFORE",
            "AFTER",
            "NOT",
            "IS",
            "WOULD",
            "INSIDE",
            "BOTH",
            "ALL",
            "EVERY",
            "IMPORTANT",
            "CRITICAL",
            "WARNING",
        ]
        for word in words:
            with self.subTest(word=word):
                violations = self.mod.check_file("a.ts", f"// This {word} happens.\n", "tsjs")
                self.assertTrue(any(v.rule == "all-caps" for v in violations))

    def test_masking_and_non_tsjs_exemption(self) -> None:
        allowed_ts = "\n".join(
            [
                "/**",
                " * Allows `NEVER`, \"MUST\", 'ONLY', {@link NEVER},",
                " * https://example.com/ALWAYS/CRITICAL,",
                " * IS_ENABLED, NOT_FOUND, IDN-AUT-0007, X-AUTHZ-VERSION,",
                " * and acronyms like API, HTTP, JSON, URL, SQL, JWT, UTC.",
                " *",
                " * ```text",
                " * NEVER flagged inside fenced code blocks",
                " * ```",
                " */",
            ]
        )
        self.assertEqual(self.mod.check_file("a.ts", allowed_ts, "tsjs"), [])

        self.assertEqual(
            self.mod.check_file("A.java", "// NEVER do this.\nclass A {}\n", "java"),
            [],
        )
        self.assertEqual(
            self.mod.check_file("a.py", "# MUST NOT fail in python.\n", "python"),
            [],
        )
        self.assertEqual(
            self.mod.check_file("a.go", "package p\n// ALWAYS allowed in go.\n", "go"),
            [],
        )

    def test_tsjs_mit_license_header_exempt_from_all_caps(self) -> None:
        block_license = "\n".join(
            [
                "/*",
                " * Copyright 2026 Example Corp.",
                ' * Permission is hereby granted, free of charge, to any person.',
                ' * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,',
                " * INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,",
                " * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. ALL RIGHTS.",
                " */",
                "export const ok = 1;",
            ]
        )
        self.assertEqual(self.mod.check_file("a.ts", block_license, "tsjs"), [])

        line_license = "\n".join(
            [
                "// SPDX-License-Identifier: MIT",
                "// Copyright 2026 Example Corp.",
                "// WITHOUT WARRANTY OF ANY KIND, INCLUDING BUT NOT LIMITED TO ALL.",
                "",
                "// This NEVER passes outside the license header.",
                "export const ok = 1;",
            ]
        )
        violations = self.mod.check_file("a.ts", line_license, "tsjs")
        self.assertEqual([(v.rule, v.line) for v in violations], [("all-caps", 5)])


class LexingTrapsTest(unittest.TestCase):
    """Verify tricky syntax constructs do not cause false positives or misses."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_scanner()

    def test_tsjs_regex_nested_templates_and_jsx(self) -> None:
        ts_tricky = "\n".join(
            [
                "const r1 = /[/*]/g;",
                'const r2 = /"/;',
                "const r3 = /https?:\\/\\//;",
                "const div = a / b;",
                "const nested = `outer ${`inner ${x} // not a comment`} /* not a comment */`;",
                'const str = "// Task 11 NEVER";',
            ]
        )
        self.assertEqual(self.mod.check_file("a.ts", ts_tricky, "tsjs"), [])

        ts_real_after_div = "const div = a / b; // Task 11\n"
        v_div = self.mod.check_file("a.ts", ts_real_after_div, "tsjs")
        self.assertEqual([(v.rule, v.line) for v in v_div], [("locator", 1)])

        ts_comment_in_template_expr = "const s = `a ${/* Task 11 */ x} b`;\n"
        v_tpl = self.mod.check_file("a.ts", ts_comment_in_template_expr, "tsjs")
        self.assertEqual([(v.rule, v.line) for v in v_tpl], [("locator", 1)])

        tsx_tricky = "\n".join(
            [
                "export function View() {",
                "  return (",
                "    <>",
                "      <div>Don't break http://example.com</div>",
                "      <p>a // b Task 11 NEVER</p>",
                "      <Input label=\"Don't\" />",
                "    </>",
                "  );",
                "}",
            ]
        )
        self.assertEqual(self.mod.check_file("View.tsx", tsx_tricky, "tsjs"), [])

        tsx_real = "\n".join(
            [
                "export function View() {",
                "  return <div>Don't {/* Task 11 */}</div>; // ADR-3",
                "}",
            ]
        )
        v_tsx = self.mod.check_file("View.tsx", tsx_real, "tsjs")
        self.assertEqual(len(v_tsx), 2)
        self.assertTrue(all(v.rule == "locator" and v.line == 2 for v in v_tsx))

    def test_java_text_blocks_unicode_escapes_and_chars(self) -> None:
        java_safe = "\n".join(
            [
                "class A {",
                '    String block = """',
                "        // Task 11",
                "        /* ADR-3 */",
                '        """;',
                "    char slash = '/';",
                '    String s = "// Task 11";',
                '    String escaped = "\\\\u002f\\\\u002f Task 11";',
                "}",
            ]
        )
        self.assertEqual(self.mod.check_file("A.java", java_safe, "java"), [])

        java_unicode = "class A {}\n\\u002f\\u002f Task 11\n"
        v_uni = self.mod.check_file("A.java", java_unicode, "java")
        self.assertEqual([(v.rule, v.line) for v in v_uni], [("locator", 2)])

    def test_python_docstrings_vs_ordinary_triple_strings(self) -> None:
        py_non_docstrings = "\n".join(
            [
                'DATA = """',
                "Task 11 inside assigned string.",
                *[f"Line {i} of multiline payload." for i in range(1, 15)],
                '"""',
                "def build(x: str = '''Task 11'''):",
                '    msg = f"value {x} # Task 11"',
                '    raw = r"""# Task 11"""',
                '    raw_bytes = b"""Task 11"""',
                '    return """',
                "    ADR-3 inside returned string.",
                '    """',
            ]
        )
        self.assertEqual(self.mod.check_file("a.py", py_non_docstrings, "python"), [])

        py_real_docstrings = "\n".join(
            [
                '"""Module doc referencing Task 11."""',
                "",
                "class Box:",
                '    """Class doc referencing ADR-3."""',
                "",
                "    async def fetch(self, mapping: dict[str, int]) -> list[str]:",
                '        """Method doc referencing SP4."""',
                "        return []",
            ]
        )
        v_py = self.mod.check_file("a.py", py_real_docstrings, "python")
        self.assertEqual([(v.rule, v.line) for v in v_py], [
            ("locator", 1),
            ("locator", 4),
            ("locator", 7),
        ])

    def test_python_fstring_format_spec_hash_and_fill(self) -> None:
        py_fstrings = "\n".join(
            [
                'a = f"{n:#x}"',
                'b = f"{s:#>10}"',
                'c = f"{n:#b}" + f"{n:#o}"',
                'd = f"{s:\'>10}"',
                'e = f"{mapping[\'k\']:#x}"',
                'g = f"{val:{width}:#x}"',
                "# Task 11",
            ]
        )
        violations = self.mod.check_file("fmt.py", py_fstrings, "python")
        self.assertEqual([(v.rule, v.line) for v in violations], [("locator", 7)])

    def test_go_raw_strings_and_runes(self) -> None:
        go_safe = "\n".join(
            [
                "package main",
                "const raw = `",
                "// Task 11",
                "/* ADR-3 */",
                "`",
                "const ch = '/'",
            ]
        )
        self.assertEqual(self.mod.check_file("main.go", go_safe, "go"), [])

    def test_shell_heredocs_and_parameter_expansions(self) -> None:
        sh_safe = "\n".join(
            [
                "#!/bin/sh",
                "echo $# ${foo#bar} ${foo##*/} ${#arr[@]}",
                'x="multi line',
                "# Task 11 inside double quotes",
                'end"',
                "cat <<'EOF'",
                "It's fine here",
                "# Task 11 inside single-quoted heredoc",
                "EOF",
                "cat <<-END",
                "\t# ADR-3 inside tab-indented heredoc",
                "\tEND",
            ]
        )
        self.assertEqual(self.mod.check_file("run.sh", sh_safe, "shell"), [])

        sh_comment_on_heredoc_line = "\n".join(
            [
                "#!/bin/sh",
                "cat <<EOF # Task 11",
                "# ignored inside body",
                "EOF",
            ]
        )
        v_sh = self.mod.check_file("run.sh", sh_comment_on_heredoc_line, "shell")
        self.assertEqual([(v.rule, v.line) for v in v_sh], [("locator", 2)])

    def test_yaml_interior_apostrophe_bug_fix_and_block_scalars(self) -> None:
        yaml_tricky = "\n".join(
            [
                "name: it's # Task 11",
                'msg: say "hi" # ADR-3',
                "single: 'it''s # not a comment'",
                'double: "value # not a comment"',
                "items: ['# not a comment', \"# not a comment\"] # SP2",
                "script: |",
                "  # Task 11 inside block scalar",
                "  echo ok",
                "after: value # grilling D2",
            ]
        )
        v_yaml = self.mod.check_file("app.yaml", yaml_tricky, "yaml")
        self.assertEqual(
            [(v.rule, v.line) for v in v_yaml],
            [("locator", 1), ("locator", 2), ("locator", 5), ("locator", 9)],
        )

    def test_groovy_and_properties_traps(self) -> None:
        groovy = "\n".join(
            [
                "def pattern = /Task 11/",
                'def gstr = "// ADR-3"',
                "// SP5",
            ]
        )
        v_groovy = self.mod.check_file("build.gradle", groovy, "groovy")
        self.assertEqual([(v.rule, v.line) for v in v_groovy], [("locator", 3)])

        props = "\n".join(
            [
                "key = first line \\",
                "# Task 11 on continuation line is value text",
                "# ADR-4 real comment",
            ]
        )
        v_props = self.mod.check_file("app.properties", props, "properties")
        self.assertEqual([(v.rule, v.line) for v in v_props], [("locator", 3)])


class CliAndBaselineTest(unittest.TestCase):
    """End-to-end CLI exit codes, output formatting, and monotonic baseline ratchet."""

    def test_clean_repo_and_zero_files_exit_codes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            empty = run_cli(["--root", str(root)])
            self.assertEqual(empty.returncode, 2, empty.stdout + empty.stderr)

            (root / "app.py").write_text("# Clean comment.\n", encoding="utf-8")
            ok = run_cli(["--root", str(root)])
            self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)
            self.assertIn("Scanned 1 files: 0 new violations", ok.stdout)

    def test_usage_and_io_errors_exit_2(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "app.py").write_text("# Clean.\n", encoding="utf-8")
            bad_flag = run_cli(["--root", str(root), "--unknown-flag"])
            self.assertEqual(bad_flag.returncode, 2)
            self.assertTrue(bad_flag.stderr.strip())

            missing_root = run_cli(["--root", str(root / "nope")])
            self.assertEqual(missing_root.returncode, 2)
            self.assertIn("root directory not found", missing_root.stderr)

            missing_file = run_cli(["--root", str(root), "missing.py"])
            self.assertEqual(missing_file.returncode, 2)
            self.assertIn("File not found", missing_file.stderr)

            baseline_with_file = run_cli(["--root", str(root), "--write-baseline", "app.py"])
            self.assertEqual(baseline_with_file.returncode, 2)
            self.assertIn("--write-baseline", baseline_with_file.stderr)

            subdir = root / "subdir"
            subdir.mkdir()
            dir_arg = run_cli(["--root", str(root), "subdir"])
            self.assertEqual(dir_arg.returncode, 2)
            self.assertIn("Not a regular file", dir_arg.stderr)

            # Blocking `scripts` with a regular file forces OSError on --write-baseline.
            (root / "bad.py").write_text("# Task 11\n", encoding="utf-8")
            (root / "scripts").write_text("not a directory\n", encoding="utf-8")
            write_err = run_cli(["--root", str(root), "--write-baseline"])
            self.assertEqual(write_err.returncode, 2)
            self.assertIn("Error writing baseline", write_err.stderr)

            if hasattr(os, "geteuid") and os.geteuid() != 0:
                unreadable = root / "secret.py"
                unreadable.write_text("# Clean.\n", encoding="utf-8")
                unreadable.chmod(0o000)
                try:
                    unreadable_res = run_cli(["--root", str(root), "secret.py"])
                    self.assertEqual(unreadable_res.returncode, 2)
                    self.assertIn("Error reading", unreadable_res.stderr)
                finally:
                    unreadable.chmod(0o644)

    def test_monotonic_baseline_ratchet(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            baseline = root / "scripts" / "comment-standards-baseline.txt"
            src_a = root / "a.py"
            src_b = root / "b.py"
            src_a.write_text("# Task 11\n# ADR-3\n", encoding="utf-8")
            src_b.write_text("# Clean.\n", encoding="utf-8")

            # 1. Normal run fails with exact output format.
            fail1 = run_cli(["--root", str(root)])
            self.assertEqual(fail1.returncode, 1)
            self.assertIn("a.py:1 [locator]", fail1.stdout)
            self.assertIn("a.py:2 [locator]", fail1.stdout)

            # 2. Initial --write-baseline records current counts.
            init_bl = run_cli(["--root", str(root), "--write-baseline"])
            self.assertEqual(init_bl.returncode, 0, init_bl.stdout + init_bl.stderr)
            self.assertTrue(baseline.exists())
            self.assertEqual(baseline.read_text(encoding="utf-8"), "a.py locator 2\n")

            # 3. Normal run now passes with 0 new violations.
            pass1 = run_cli(["--root", str(root)])
            self.assertEqual(pass1.returncode, 0, pass1.stdout + pass1.stderr)
            self.assertIn("Scanned 2 files: 0 new violations", pass1.stdout)

            # 4. Adding a 3rd violation fails both normal run and --write-baseline (never raises).
            src_a.write_text("# Task 11\n# ADR-3\n# SP4\n", encoding="utf-8")
            fail_raise = run_cli(["--root", str(root)])
            self.assertEqual(fail_raise.returncode, 1)
            refuse_raise = run_cli(["--root", str(root), "--write-baseline"])
            self.assertEqual(refuse_raise.returncode, 1)
            self.assertEqual(baseline.read_text(encoding="utf-8"), "a.py locator 2\n")

            # 5. Adding a violation in a new file is also refused by --write-baseline.
            src_a.write_text("# Task 11\n# ADR-3\n", encoding="utf-8")
            src_b.write_text("# SP4\n", encoding="utf-8")
            refuse_new = run_cli(["--root", str(root), "--write-baseline"])
            self.assertEqual(refuse_new.returncode, 1)
            self.assertEqual(baseline.read_text(encoding="utf-8"), "a.py locator 2\n")

            # 6. Fixing 1 violation causes baseline drift on normal run.
            src_b.write_text("# Clean.\n", encoding="utf-8")
            src_a.write_text("# Task 11\n", encoding="utf-8")
            drift = run_cli(["--root", str(root)])
            self.assertEqual(drift.returncode, 1)
            self.assertIn("--write-baseline", drift.stdout + drift.stderr)

            # 7. --write-baseline lowers count from 2 to 1.
            lower = run_cli(["--root", str(root), "--write-baseline"])
            self.assertEqual(lower.returncode, 0, lower.stdout + lower.stderr)
            self.assertEqual(baseline.read_text(encoding="utf-8"), "a.py locator 1\n")

            # 8. Partial file scan passes on clean b.py without complaining about a.py.
            partial = run_cli(["--root", str(root), "b.py"])
            self.assertEqual(partial.returncode, 0, partial.stdout + partial.stderr)

            # 9. Fixing last violation causes drift, and --write-baseline deletes the file.
            src_a.write_text("# Clean.\n", encoding="utf-8")
            drift_zero = run_cli(["--root", str(root)])
            self.assertEqual(drift_zero.returncode, 1)
            remove_bl = run_cli(["--root", str(root), "--write-baseline"])
            self.assertEqual(remove_bl.returncode, 0, remove_bl.stdout + remove_bl.stderr)
            self.assertFalse(baseline.exists())

            final_ok = run_cli(["--root", str(root)])
            self.assertEqual(final_ok.returncode, 0, final_ok.stdout + final_ok.stderr)


if __name__ == "__main__":
    unittest.main()
