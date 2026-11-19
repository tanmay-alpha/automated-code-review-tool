"""Rule-engine duplicate-code detection (``MAINTAINABILITY_DUPLICATE_CODE``)."""

from __future__ import annotations

import time

import pytest

from app.config import settings
from app.fallback_scanner import fallback_findings

DUPLICATE = "MAINTAINABILITY_DUPLICATE_CODE"

REPORT = [
    "def build_report(rows, owner):",
    '    report = new_report(owner, kind="weekly")',
    "    for row in rows:",
    "        if row.hidden:",
    "            continue",
    '        report["items"].append({"id": row.id, "label": row.label.strip()})',
    '    report["count"] = len(report["items"])',
    '    report["empty"] = not report["items"]',
    "    return report",
]
# The same logic with every local name and the string keys changed.
SUMMARY = [
    "def build_summary(entries, team):",
    '    summary = new_report(team, kind="daily")',
    "    for entry in entries:",
    "        if entry.hidden:",
    "            continue",
    '        summary["rows"].append({"key": entry.id, "title": entry.label.strip()})',
    '    summary["total"] = len(summary["rows"])',
    '    summary["blank"] = not summary["rows"]',
    "    return summary",
]


def _hunk(new_start: int, lines: list[str]) -> str:
    body = "\n".join(f"+{line}" for line in lines)
    return f"@@ -{new_start},0 +{new_start},{len(lines)} @@\n{body}\n"


def _file(path: str, *hunks: str) -> str:
    return f"diff --git a/{path} b/{path}\n" + "".join(hunks)


def _diff(path: str, lines: list[str]) -> str:
    return _file(path, _hunk(1, lines))


def _duplicates(diff: str) -> list[tuple[str, int | None, int | None, str | None]]:
    findings, _, _ = fallback_findings(diff)
    return [(f.filePath, f.lineStart, f.lineEnd, f.evidence) for f in findings if f.antiPattern == DUPLICATE]


def test_clone_across_hunks_of_one_file_is_reported_on_the_later_copy() -> None:
    diff = _file("app/reports.py", _hunk(3, REPORT), _hunk(40, REPORT))
    [(path, start, end, evidence)] = _duplicates(diff)
    # ``continue`` and ``return report`` are not statements the rule counts.
    assert (path, start, end) == ("app/reports.py", 40, 47)
    assert evidence == "app/reports.py:40-47 duplicates app/reports.py:3-10: def build_report(rows, owner):"


def test_renamed_identifier_clone_across_files() -> None:
    diff = _diff("app/reports.py", REPORT) + _diff("app/summaries.py", SUMMARY)
    [(path, start, end, evidence)] = _duplicates(diff)
    assert (path, start, end) == ("app/summaries.py", 1, 8)
    assert evidence is not None and "duplicates app/reports.py:1-8" in evidence


def test_clone_later_in_the_same_hunk_without_overlap() -> None:
    [(path, start, end, _)] = _duplicates(_diff("app/reports.py", [*REPORT, "", *SUMMARY]))
    assert (path, start, end) == ("app/reports.py", 11, 18)


def test_every_rule_language_is_checked() -> None:
    js = [
        "export function buildReport(rows, owner) {",
        '  const report = createReport(owner, "api");',
        "  for (const row of rows) {",
        "    if (row.hidden) {",
        "      continue;",
        "    }",
        "    report.items.push({ id: row.id, label: row.label.trim() });",
        "  }",
        "  report.count = countVisible(report.items);",
        "  report.empty = report.items.length === 0;",
        "  return report;",
        "}",
    ]
    java = [
        "public Report buildReport(List<Row> rows, String owner) {",
        "    Report report = new Report(owner);",
        "    for (Row row : rows) {",
        "        if (row.isHidden()) {",
        "            continue;",
        "        }",
        "        report.add(new Item(row.getId(), row.getLabel().trim()));",
        "    }",
        "    report.setCount(report.size());",
        "    report.setEmpty(report.size() == 0);",
        "    return report;",
        "}",
    ]
    for first, second, lines in (
        ("src/a.js", "src/b.js", js),
        ("src/a.ts", "src/b.ts", js),
        ("src/A.java", "src/B.java", java),
    ):
        renamed = [line.replace("report", "summary").replace("Report", "Summary") for line in lines]
        found = _duplicates(_diff(first, lines) + _diff(second, renamed))
        assert [path for path, *_ in found] == [second], first


def test_file_mode_reports_a_clone_inside_the_file() -> None:
    findings, _, _ = fallback_findings(
        "\n".join([*REPORT, "", *SUMMARY]), mode="file", language="python", file_path="app/reports.py"
    )
    assert [(f.antiPattern, f.lineStart, f.lineEnd) for f in findings] == [(DUPLICATE, 11, 18)]


def test_short_repeats_are_not_reported() -> None:
    short = REPORT[:4]  # four statements
    assert _duplicates(_diff("a.py", short) + _diff("b.py", short)) == []


def test_import_blocks_are_not_reported() -> None:
    imports = [
        "import json",
        "import logging",
        "import os",
        "from collections import defaultdict",
        "from dataclasses import dataclass",
        "from pathlib import Path",
        "from typing import Any",
    ]
    ts_imports = [
        'import { db } from "../db";',
        'import { logger } from "../logger";',
        'import type { Page } from "./types";',
        'import express from "express";',
        'import { z } from "zod";',
        'export * from "./models";',
        'const fs = require("fs");',
    ]
    assert _duplicates(_diff("a.py", imports) + _diff("b.py", imports)) == []
    assert _duplicates(_diff("a.ts", ts_imports) + _diff("b.ts", ts_imports)) == []


def test_repeated_accessors_fields_and_constructors_are_not_reported() -> None:
    bean = ["public class Bean {"]
    for kind, name in (("String", "id"), ("long", "total"), ("boolean", "active"), ("Instant", "seen")):
        cap = name[0].upper() + name[1:]
        getter = "is" if kind == "boolean" else "get"
        bean += [
            f"    private {kind} {name};",
            f"    public {kind} {getter}{cap}() {{",
            f"        return {name};",
            "    }",
            f"    public void set{cap}({kind} {name}) {{",
            f"        this.{name} = {name};",
            "    }",
        ]
    bean.append("}")
    other = [line.replace("Bean", "View") for line in bean]
    assert _duplicates(_diff("src/Bean.java", bean) + _diff("src/View.java", other)) == []
    init = ["class Request:", "    def __init__(self, a, b, c, d, e, f, g):"] + [
        f"        self.{name} = {name}" for name in "abcdefg"
    ]
    assert _duplicates(_diff("a.py", init) + _diff("b.py", init)) == []
    fields = ["export interface Item {"] + [f"  field{i}: string;" for i in range(10)] + ["}"]
    assert _duplicates(_diff("a.ts", fields) + _diff("b.ts", fields)) == []


def test_declarations_and_literal_data_are_not_reported() -> None:
    settings_class = [
        "class DatabaseSettings:",
        '    host: str = "localhost"',
        "    port: int = 5432",
        "    user: str | None = None",
        "    replicas: list[str] = []",
        "    timeout: float = 2.5",
        "    pool: dict[str, int] = {}",
        "    debug: bool = False",
        "    ssl: bool = True",
    ]
    config = [
        "export const config = {",
        '  host: "localhost",',
        "  port: 5432,",
        "  replicas: [],",
        "  retry: { attempts: 3, backoff: true },",
        "  user: null,",
        "  timeoutMs: TIMEOUT_MS,",
        '  region: "eu-west-1",',
        "};",
    ]
    for path, lines in (("a.py", settings_class), ("a.ts", config)):
        other = path.replace("a.", "b.")
        assert _duplicates(_diff(path, lines) + _diff(other, lines)) == [], path


def test_runs_of_one_statement_shape_are_not_reported() -> None:
    checks = [f"    assert parse(value_{i}) == expected_{i}" for i in range(12)]
    mapping = [f'    dto.set_{i}(row.get("{i}"))' for i in range(12)]
    for lines in (checks, mapping):
        assert _duplicates(_diff("app/a.py", lines) + _diff("app/b.py", lines)) == []


def test_test_files_are_not_checked() -> None:
    tests = ["def test_report():", *REPORT[1:]]
    assert _duplicates(_diff("tests/test_a.py", tests) + _diff("tests/test_b.py", tests)) == []


def test_comment_only_duplication_is_not_reported() -> None:
    comments = [f"# {line}" for line in REPORT]
    findings, _, _ = fallback_findings(_diff("a.py", comments) + _diff("b.py", comments))
    assert DUPLICATE not in {f.antiPattern for f in findings}


def test_inconsistent_renaming_is_not_a_clone() -> None:
    # Same shape, but the loop walks ``owner`` instead of ``rows``: different logic.
    changed = [line.replace("in rows", "in owner") for line in REPORT]
    assert changed != REPORT
    assert _duplicates(_diff("a.py", REPORT) + _diff("b.py", changed)) == []


def test_context_lines_split_a_copy() -> None:
    # Two halves separated by an unchanged line are not one added block.
    split = (
        "diff --git a/b.py b/b.py\n@@ -1,1 +1,10 @@\n"
        + "".join(f"+{line}\n" for line in REPORT[:4])
        + " unchanged = True\n"
        + "".join(f"+{line}\n" for line in REPORT[4:])
    )
    assert _duplicates(_diff("a.py", REPORT) + split) == []


def test_evidence_is_redacted() -> None:
    secret = "Zx9vQ2mL7pR4tY8wK3nB"
    lines = [f'    client = connect(api_key="{secret}")', *REPORT[1:]]
    found = _duplicates(_diff("a.py", lines) + _diff("b.py", lines))
    [(_, _, _, evidence)] = found
    assert evidence is not None and secret not in evidence and "<REDACTED_SECRET>" in evidence


def test_thresholds_are_configurable(monkeypatch: pytest.MonkeyPatch) -> None:
    short = REPORT[:4]
    monkeypatch.setattr(settings, "DUPLICATE_MIN_STATEMENTS", 3)
    monkeypatch.setattr(settings, "DUPLICATE_MIN_TOKENS", 20)
    assert [path for path, *_ in _duplicates(_diff("a.py", short) + _diff("b.py", short))] == ["b.py"]
    monkeypatch.setattr(settings, "DUPLICATE_MIN_TOKENS", 500)
    assert _duplicates(_diff("a.py", REPORT) + _diff("b.py", REPORT)) == []


def test_large_repetitive_input_is_bounded() -> None:
    block = "\n".join(REPORT)
    started = time.perf_counter()
    findings, _, _ = fallback_findings(
        ("\n".join([block] * 400))[:200_000], mode="file", language="python", file_path="a.py"
    )
    elapsed = time.perf_counter() - started
    # Each copy after the first is one finding, not one per window.
    assert len([f for f in findings if f.antiPattern == DUPLICATE]) <= 399
    assert elapsed < 5.0
    started = time.perf_counter()
    fallback_findings(("x = 1\n" * 40_000)[:200_000], mode="file", language="python")
    assert time.perf_counter() - started < 5.0
