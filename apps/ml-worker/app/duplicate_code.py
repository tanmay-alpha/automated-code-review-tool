"""Token-based clone detection over the added lines of one review request.

Every added line is lexed (comments dropped, string bodies emptied) and
normalized: identifiers become ``ID``, number and string literals ``NUM`` and
``STR``; language keywords and punctuation are kept. Lines that carry no logic
(blank, punctuation only, imports, decorators/annotations, declarations and
literal data with no call or operator, accessor declarations and their
one-name bodies) are skipped so idiomatic repetition cannot form a clone.

The remaining statements of each run of consecutive added lines are hashed in
windows of ``min_statements``. A window seen earlier in the request (another
file, another hunk, or earlier in the same run without overlapping) seeds a
block that is extended statement by statement while the normalized statements
stay equal and identifiers stay renamed consistently (a one-to-one mapping, so
two unrelated snippets that only share a shape do not match). A block is
reported on its later occurrence when it also reaches ``min_tokens`` tokens
and ``min_distinct_statements`` distinct statements; the second check rejects
runs of one repeated statement shape (mapping tables, assertion lists).

Cost is linear in the number of added statements: each window is hashed once,
at most :data:`_MAX_CANDIDATES` earlier occurrences are tried per window, and
windows inside an examined block are not re-seeded.
"""

from __future__ import annotations

import re
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Protocol

from app.code_lexer import LexedLine

_TOKEN_RE = re.compile(
    r"""(?P<str>[rRbBuUfF]{0,2}(?:\"\"\"|'''|["'`])(?:\{\})?(?:\"\"\"|'''|["'`])?)"""
    r"|(?P<num>\d[\w.]*|\.\d\w*)"
    r"|(?P<word>[A-Za-z_$][\w$]*)"
    r"|(?P<op>===|!==|>>>|\.\.\.|->|=>|::|\*\*|//|<<|>>|&&|\|\||\+\+|--|[-+*/%&|^<>=!]=|\S)"
)
_KEYWORDS = {
    "python": frozenset(
        "False None True and as assert async await break class continue def del elif else "
        "except finally for from global if import in is lambda nonlocal not or pass raise "
        "return try while with yield".split()
    ),
    "javascript": frozenset(
        "async await break case catch class const continue debugger default delete do else "
        "export extends false finally for function if import in instanceof let new null of "
        "return static super switch this throw true try typeof undefined var void while with "
        "yield".split()
    ),
    "java": frozenset(
        "abstract assert boolean break byte case catch char class continue default do double "
        "else enum extends false final finally float for if implements import instanceof int "
        "interface long native new null package private protected public record return short "
        "static super switch synchronized this throw throws transient true try var void "
        "volatile while yield".split()
    ),
}
_KEYWORDS["typescript"] = _KEYWORDS["javascript"] | frozenset(
    "abstract any as boolean declare enum implements interface keyof never number private "
    "protected public readonly string type unknown".split()
)
# Tokens of a line that only declares or holds data, with no call, operator or
# control flow: ``private final String name;``, ``sku: string;``,
# ``port: int = 5432``, ``"key": value,``, ``timeout=TIMEOUT,``.
_DATA_TOKENS = frozenset(
    (
        "abstract any boolean byte char const declare double final float int let long never "
        "null number private protected public readonly short static string transient undefined "
        "unknown var void volatile None True False true false this ID NUM STR "
        ": ; , < > [ ] ? . | & = { }"
    ).split()
)
_IMPORT_RE = re.compile(
    r"^\s*(?:import\b|package\b|from\s+[\w.]+\s+import\b|export\s+(?:\*|\{[^}]*\})\s*from\b"
    r"|(?:const|let|var)\s+[\w${},\s]+=\s*require\s*\()"
)
# ``public String getName() {``, ``isActive(id: string): boolean {``,
# ``get name(): string {``: a getter/setter/predicate declaration, not a call.
_ACCESSOR_DECLARATION_RE = re.compile(
    r"^\s*(?:[\w$<>\[\],.?]+\s+)*(?:(?:get|set|is)[A-Z_]\w*|(?:get|set)\s+\w+)"
    r"\s*\([^()]*\)\s*(?::\s*[^{=;]+)?\{\s*$"
)
_MAX_CANDIDATES = 4
_ID, _NUM, _STR = "ID", "NUM", "STR"
# Leading tokens of lines :data:`_IMPORT_RE` may match.
_IMPORT_LEADS = frozenset({"from", "export", "const", "let", "var"})
# Getter bodies; setter bodies (``this.name = name``) are data lines.
_ACCESSOR_RETURNS = frozenset(
    {("return", _ID), ("return", "this", ".", _ID), ("return", _ID, ".", _ID)}
)


class AddedSourceLine(Protocol):
    """A new-side line of a hunk, lexed in file order."""

    @property
    def number(self) -> int: ...

    @property
    def text(self) -> str: ...

    @property
    def added(self) -> bool: ...

    @property
    def lexed(self) -> LexedLine: ...


@dataclass(frozen=True)
class CloneThresholds:
    min_statements: int = 6
    min_tokens: int = 40
    min_distinct_statements: int = 4


@dataclass(frozen=True)
class ReviewedHunk:
    file_path: str
    language: str
    lines: Sequence[AddedSourceLine]


@dataclass(frozen=True)
class DuplicateBlock:
    hunk_index: int
    line_start: int
    line_end: int
    first_line: str
    original_file: str
    original_start: int
    original_end: int


@dataclass(frozen=True)
class _Statement:
    shape: int  # interned normalized token sequence
    identifiers: tuple[str, ...]
    tokens: int
    number: int
    text: str


@dataclass(frozen=True)
class _Run:
    hunk_index: int
    file_path: str
    statements: tuple[_Statement, ...]


def _normalize(code: str, keywords: frozenset[str]) -> tuple[tuple[str, ...], tuple[str, ...]]:
    shape: list[str] = []
    identifiers: list[str] = []
    for match in _TOKEN_RE.finditer(code):
        kind = match.lastgroup
        token = match.group()
        if kind == "str":
            shape.append(_STR)
        elif kind == "num":
            shape.append(_NUM)
        elif kind == "word" and token not in keywords:
            shape.append(_ID)
            identifiers.append(token)
        else:
            shape.append(token)
    return tuple(shape), tuple(identifiers)


def _is_boilerplate(code: str, shape: tuple[str, ...]) -> bool:
    """Lines that carry no logic of their own, so repeating them is idiomatic."""
    if _ID not in shape and _NUM not in shape:
        # Punctuation, keyword-only lines (``} else {``, ``return;``) and
        # string-only lines (docstrings).
        return True
    lead = shape[0]
    if lead in ("@", "import", "package") or (lead in _IMPORT_LEADS and _IMPORT_RE.match(code)):
        return True
    if shape[-1] == "{" and "(" in shape and _ACCESSOR_DECLARATION_RE.match(code):
        return True
    if all(token in _DATA_TOKENS for token in shape):
        return True
    # ``return name``, ``return this.name``, ``return self.name``
    return (shape[:-1] if shape[-1] == ";" else shape) in _ACCESSOR_RETURNS


def _runs(hunks: Sequence[ReviewedHunk], shapes: dict[tuple[str, ...], int]) -> list[_Run]:
    """Split each hunk's added lines into runs broken by context lines."""
    runs: list[_Run] = []
    for hunk_index, hunk in enumerate(hunks):
        keywords = _KEYWORDS[hunk.language]
        current: list[_Statement] = []
        for line in [*hunk.lines, None]:
            if line is None or not line.added:
                if current:
                    runs.append(_Run(hunk_index, hunk.file_path, tuple(current)))
                current = []
                continue
            shape, identifiers = _normalize(line.lexed.code, keywords)
            if not shape or _is_boilerplate(line.lexed.code, shape):
                continue
            # The language is part of the interned shape: clones never cross languages.
            shape_id = shapes.setdefault((hunk.language, *shape), len(shapes))
            current.append(_Statement(shape_id, identifiers, len(shape), line.number, line.text))
    return runs


def _consistent(
    a: _Statement, b: _Statement, forward: dict[str, str], backward: dict[str, str]
) -> bool:
    """Extend a one-to-one identifier renaming; False (and no change) on conflict."""
    pending: list[tuple[str, str]] = []
    for left, right in zip(a.identifiers, b.identifiers):
        mapped_right = forward.get(left)
        mapped_left = backward.get(right)
        if mapped_right is None and mapped_left is None:
            pending.append((left, right))
            forward[left], backward[right] = right, left
        elif mapped_right != right or mapped_left != left:
            for undo_left, undo_right in pending:
                del forward[undo_left], backward[undo_right]
            return False
    return True


def _match_length(
    original: _Run, start: int, copy: _Run, copy_start: int, thresholds: CloneThresholds
) -> int:
    """Statements matched from the two starts; 0 when the seed window fails."""
    same_run = original is copy
    forward: dict[str, str] = {}
    backward: dict[str, str] = {}
    length = 0
    while (
        copy_start + length < len(copy.statements)
        and (not same_run or start + length < copy_start)
    ):
        a = original.statements[start + length]
        b = copy.statements[copy_start + length]
        if a.shape != b.shape or not _consistent(a, b, forward, backward):
            break
        length += 1
    return length if length >= thresholds.min_statements else 0


def find_duplicate_blocks(
    hunks: Sequence[ReviewedHunk], thresholds: CloneThresholds | None = None
) -> list[DuplicateBlock]:
    """Duplicated added blocks, each reported once on its later occurrence."""
    limits = thresholds or CloneThresholds()
    window = limits.min_statements
    shapes: dict[tuple[str, ...], int] = {}
    runs = _runs(hunks, shapes)
    seen: dict[tuple[int, ...], list[tuple[int, int]]] = {}
    blocks: list[DuplicateBlock] = []

    for run_index, run in enumerate(runs):
        statements = run.statements
        covered_until = 0
        for start in range(len(statements) - window + 1):
            key = tuple(statement.shape for statement in statements[start : start + window])
            earlier = seen.setdefault(key, [])
            if start >= covered_until:
                for original_index, original_start in earlier:
                    original = runs[original_index]
                    length = _match_length(original, original_start, run, start, limits)
                    if not length:
                        continue
                    copied = statements[start : start + length]
                    covered_until = start + length
                    if (
                        sum(statement.tokens for statement in copied) >= limits.min_tokens
                        and len({statement.shape for statement in copied})
                        >= limits.min_distinct_statements
                    ):
                        source = original.statements[original_start : original_start + length]
                        blocks.append(
                            DuplicateBlock(
                                hunk_index=run.hunk_index,
                                line_start=copied[0].number,
                                line_end=copied[-1].number,
                                first_line=copied[0].text,
                                original_file=original.file_path,
                                original_start=source[0].number,
                                original_end=source[-1].number,
                            )
                        )
                    break
            if len(earlier) < _MAX_CANDIDATES:
                earlier.append((run_index, start))
    return blocks
