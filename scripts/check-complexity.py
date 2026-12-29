#!/usr/bin/env python3
"""Measure cognitive complexity across production Rust, Swift, and Kotlin code with moznion/cccc."""

from __future__ import annotations

import argparse
import difflib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]

REMEDIATION_RULE = (
    "Reduce cognitive complexity only by deleting speculative branches, replacing nested "
    "Option/boolean state with a flat domain enum, or extracting a pure stateless decision "
    "function — never by splitting an imperative method into single-caller pass-through helpers."
)

RUST_PROD_DIRS = (
    "crates/meshcore/src",
    "crates/mc1-codecs/src",
    "crates/mc1-store/src",
    "crates/mc1-app/src",
    "crates/mc1-ffi/src",
    "crates/mc1-cli/src",
)
RUST_EXCLUDED_PATHS = {
    "crates/mc1-app/src/radio_link_tests.rs",
}

SWIFT_PROD_DIRS = (
    "MC1Services/Sources/MC1Services",
    "MC1Services/Sources/MC1LegacyMigration",
    "MC1",
    "MC1Widgets",
    "Shared",
)
SWIFT_EXCLUDED_PREFIXES = (
    "MC1Services/Sources/MC1FFIBindings/GeneratedSources/",
    "MC1/Resources/Generated/",
)
SWIFT_EXCLUDED_PATHS = {
    "MC1/Resources/L10n.swift",
    "MC1/Resources/Generated/L10n.swift",
}

KOTLIN_SOURCE_SETS = {"main", "commonMain", "androidMain", "desktopMain"}
KOTLIN_EXCLUDED_PREFIXES = (
    "multiplatform/build-logic/",
    "multiplatform/baselineProfile/",
    "multiplatform/core/testing/",
    "multiplatform/core/ui-testing/",
    "multiplatform/sharedDeviceTests/",
)

_RUST_TEST_ATTR_RE = re.compile(
    r"^\s*#\[\s*(?:cfg\s*\([^]]*\btest\b[^]]*\)|(?:[A-Za-z0-9_]+::)*test\b)"
)
_RUST_ANY_ATTR_RE = re.compile(r"^\s*#\[")


@dataclass(frozen=True)
class FunctionMetric:
    stack: str
    path: str
    line: int
    name: str
    qual_name: str
    kind: str
    cognitive: int
    cyclomatic: int


def find_cccc_binary() -> str | None:
    found = shutil.which("cccc")
    if found:
        return found
    cargo_bin = Path.home() / ".cargo" / "bin" / "cccc"
    if cargo_bin.is_file() and os.access(cargo_bin, os.X_OK):
        return str(cargo_bin)
    return None


def classify_production_path(rel_path: str, *, include_android: bool = True) -> str | None:
    norm = rel_path.strip("/")
    if norm.endswith(".rs"):
        if norm in RUST_EXCLUDED_PATHS or norm.endswith("_tests.rs"):
            return None
        if any(norm.startswith(f"{prefix}/") for prefix in RUST_PROD_DIRS):
            return "rust"
        return None
    if norm.endswith(".swift"):
        if norm in SWIFT_EXCLUDED_PATHS or any(norm.startswith(p) for p in SWIFT_EXCLUDED_PREFIXES):
            return None
        if any(norm.startswith(f"{prefix}/") for prefix in SWIFT_PROD_DIRS):
            return "swift"
        return None
    if include_android and norm.endswith(".kt") and norm.startswith("multiplatform/"):
        if any(norm.startswith(p) for p in KOTLIN_EXCLUDED_PREFIXES):
            return None
        parts = norm.split("/")
        if "build" in parts or "generated" in parts or "src" not in parts:
            return None
        idx = parts.index("src")
        if idx + 1 < len(parts) and parts[idx + 1] in KOTLIN_SOURCE_SETS:
            return "kotlin"
    return None


def discover_kotlin_roots(repo_root: Path) -> list[str]:
    mp = repo_root / "multiplatform"
    if not mp.is_dir():
        return []
    roots: set[str] = set()
    for src_dir in mp.rglob("src"):
        if not src_dir.is_dir():
            continue
        rel_src = src_dir.relative_to(repo_root).as_posix()
        if "/build/" in f"/{rel_src}/" or any(rel_src.startswith(p.rstrip("/")) for p in KOTLIN_EXCLUDED_PREFIXES):
            continue
        for child in src_dir.iterdir():
            if child.is_dir() and child.name in KOTLIN_SOURCE_SETS:
                roots.add(child.relative_to(repo_root).as_posix())
    return sorted(roots)


def _scan_rust_item_end_line(lines: list[str], start_idx: int) -> int:
    n = len(lines)
    idx = start_idx
    while idx < n:
        stripped = lines[idx].strip()
        if not stripped or stripped.startswith("//") or _RUST_ANY_ATTR_RE.match(lines[idx]):
            idx += 1
            continue
        break
    if idx >= n:
        return n

    brace_depth = 0
    saw_open_brace = False
    block_comment_depth = 0
    in_string = False
    raw_hashes: int | None = None

    for line_idx in range(idx, n):
        line = lines[line_idx]
        i = 0
        length = len(line)
        while i < length:
            ch = line[i]
            if block_comment_depth > 0:
                if line[i : i + 2] == "/*":
                    block_comment_depth += 1
                    i += 2
                elif line[i : i + 2] == "*/":
                    block_comment_depth -= 1
                    i += 2
                else:
                    i += 1
                continue
            if raw_hashes is not None:
                if ch == '"' and line[i + 1 : i + 1 + raw_hashes] == "#" * raw_hashes:
                    i += 1 + raw_hashes
                    raw_hashes = None
                else:
                    i += 1
                continue
            if in_string:
                if ch == "\\":
                    i += 2
                elif ch == '"':
                    in_string = False
                    i += 1
                else:
                    i += 1
                continue
            if line[i : i + 2] == "//":
                break
            if line[i : i + 2] == "/*":
                block_comment_depth = 1
                i += 2
                continue
            if ch in ("r", "b"):
                raw_start = i + 1 if ch == "r" else (i + 2 if line[i : i + 2] == "br" else -1)
                if raw_start != -1:
                    hashes = 0
                    while raw_start + hashes < length and line[raw_start + hashes] == "#":
                        hashes += 1
                    if raw_start + hashes < length and line[raw_start + hashes] == '"':
                        raw_hashes = hashes
                        i = raw_start + hashes + 1
                        continue
            if ch == '"':
                in_string = True
                i += 1
                continue
            if ch == "'":
                if i + 2 < length and line[i + 1] != "\\" and line[i + 2] == "'":
                    i += 3
                    continue
                if i + 2 < length and line[i + 1] == "\\":
                    end_q = line.find("'", i + 2)
                    if end_q != -1:
                        i = end_q + 1
                        continue
                i += 1
                continue
            if ch == "{":
                brace_depth += 1
                saw_open_brace = True
            elif ch == "}" and brace_depth > 0:
                brace_depth -= 1
                if saw_open_brace and brace_depth == 0:
                    return line_idx + 1
            elif ch == ";" and not saw_open_brace:
                return line_idx + 1
            i += 1
    return n


def rust_test_line_ranges(source: str) -> list[tuple[int, int]]:
    lines = source.splitlines()
    ranges: list[tuple[int, int]] = []
    idx = 0
    n = len(lines)
    while idx < n:
        if _RUST_TEST_ATTR_RE.match(lines[idx]):
            start_line = idx + 1
            end_line = _scan_rust_item_end_line(lines, idx + 1)
            ranges.append((start_line, end_line))
            idx = max(idx + 1, end_line)
        else:
            idx += 1
    return ranges


def _in_ranges(line: int, ranges: list[tuple[int, int]]) -> bool:
    return any(lo <= line <= hi for lo, hi in ranges)


def _flatten_functions(
    raw_fns: list[dict[str, object]],
    *,
    stack: str,
    rel_path: str,
    excluded_ranges: list[tuple[int, int]],
    prefix: str = "",
) -> list[FunctionMetric]:
    out: list[FunctionMetric] = []
    for fn in raw_fns:
        line = int(fn["line"])  # type: ignore[arg-type]
        name = str(fn["name"])
        kind = str(fn.get("kind", "function"))
        qual = f"{prefix} > {name}" if prefix else name
        if not (excluded_ranges and _in_ranges(line, excluded_ranges)) and not qual.startswith("tests::"):
            out.append(
                FunctionMetric(
                    stack=stack,
                    path=rel_path,
                    line=line,
                    name=name,
                    qual_name=qual,
                    kind=kind,
                    cognitive=int(fn["cognitive"]),  # type: ignore[arg-type]
                    cyclomatic=int(fn["cyclomatic"]),  # type: ignore[arg-type]
                )
            )
        children = fn.get("children")
        if isinstance(children, list) and children:
            out.extend(
                _flatten_functions(
                    children,
                    stack=stack,
                    rel_path=rel_path,
                    excluded_ranges=excluded_ranges,
                    prefix=qual,
                )
            )
    return out


def run_cccc(cccc_bin: str, cwd: Path, targets: list[str], *, include_android: bool) -> dict[str, object]:
    if not targets:
        return {"files": []}
    langs = ["rust", "swift"] + (["kotlin"] if include_android else [])
    cmd = [
        cccc_bin,
        "--no-config",
        "--no-cache",
        "--format",
        "json",
        "--lang",
        ",".join(langs),
        "--exclude",
        "MC1Services/Sources/MC1FFIBindings/GeneratedSources/**",
        "--exclude",
        "MC1/Resources/Generated/**",
        "--exclude",
        "MC1/Resources/L10n.swift",
        "--exclude",
        "crates/mc1-app/src/radio_link_tests.rs",
        "--exclude",
        "**/*_tests.rs",
        "--exclude",
        "**/build/**",
        "--exclude",
        "**/generated/**",
        *targets,
    ]
    proc = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise RuntimeError(proc.stderr.strip() or f"cccc exited with status {proc.returncode}")
    return json.loads(proc.stdout)


def collect_metrics_from_report(
    report: dict[str, object],
    source_root: Path,
    *,
    include_android: bool,
    allowed_stacks: set[str] | None = None,
    source_overrides: dict[str, str] | None = None,
) -> tuple[list[FunctionMetric], dict[str, int]]:
    metrics: list[FunctionMetric] = []
    file_counts = {"rust": 0, "swift": 0, "kotlin": 0}
    for fobj in report.get("files", []):  # type: ignore[union-attr]
        raw_path = Path(str(fobj["path"])).as_posix()
        stack = classify_production_path(raw_path, include_android=include_android)
        if stack is None or (allowed_stacks is not None and stack not in allowed_stacks):
            continue
        file_counts[stack] += 1
        excluded_ranges: list[tuple[int, int]] = []
        if stack == "rust":
            if source_overrides is not None and raw_path in source_overrides:
                src = source_overrides[raw_path]
            else:
                src = (source_root / raw_path).read_text(encoding="utf-8", errors="ignore")
            excluded_ranges = rust_test_line_ranges(src)
        raw_fns = fobj.get("functions", [])
        if isinstance(raw_fns, list):
            metrics.extend(
                _flatten_functions(
                    raw_fns,
                    stack=stack,
                    rel_path=raw_path,
                    excluded_ranges=excluded_ranges,
                )
            )
    return metrics, file_counts


def scan_repository(
    cccc_bin: str,
    repo_root: Path,
    *,
    include_android: bool,
    allowed_stacks: set[str] | None,
) -> tuple[list[FunctionMetric], dict[str, int]]:
    targets: list[str] = []
    if allowed_stacks is None or "rust" in allowed_stacks:
        targets.extend(d for d in RUST_PROD_DIRS if (repo_root / d).exists())
    if allowed_stacks is None or "swift" in allowed_stacks:
        targets.extend(d for d in SWIFT_PROD_DIRS if (repo_root / d).exists())
    if include_android and (allowed_stacks is None or "kotlin" in allowed_stacks):
        targets.extend(discover_kotlin_roots(repo_root))
    report = run_cccc(cccc_bin, repo_root, targets, include_android=include_android)
    return collect_metrics_from_report(
        report,
        repo_root,
        include_android=include_android,
        allowed_stacks=allowed_stacks,
    )


def _git_changed_production_files(
    repo_root: Path,
    base_ref: str,
    *,
    include_android: bool,
    allowed_stacks: set[str] | None,
) -> list[tuple[str, str | None]]:
    diff_proc = subprocess.run(
        ["git", "diff", "--name-status", "-M", "--diff-filter=ACMR", base_ref],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=True,
    )
    mapping: dict[str, str | None] = {}
    for raw_line in diff_proc.stdout.splitlines():
        if not raw_line.strip():
            continue
        parts = raw_line.split("\t")
        status = parts[0]
        if status.startswith("R") and len(parts) >= 3:
            old_path, new_path = parts[1], parts[2]
            mapping[new_path] = old_path
        elif status.startswith("A") and len(parts) >= 2:
            mapping[parts[1]] = None
        elif len(parts) >= 2:
            mapping[parts[1]] = parts[1]

    untracked_proc = subprocess.run(
        ["git", "ls-files", "-o", "--exclude-standard"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=True,
    )
    for rel_path in untracked_proc.stdout.splitlines():
        rel = rel_path.strip()
        if rel and rel not in mapping:
            mapping[rel] = None

    selected: list[tuple[str, str | None]] = []
    for new_path in sorted(mapping):
        if not (repo_root / new_path).is_file():
            continue
        stack = classify_production_path(new_path, include_android=include_android)
        if stack is None or (allowed_stacks is not None and stack not in allowed_stacks):
            continue
        selected.append((new_path, mapping[new_path]))
    return selected


def _git_read_blob(repo_root: Path, base_ref: str, rel_path: str) -> str | None:
    proc = subprocess.run(
        ["git", "show", f"{base_ref}:{rel_path}"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    return proc.stdout if proc.returncode == 0 else None


def _match_before_functions(
    before_src: str,
    after_src: str,
    before_fns: list[FunctionMetric],
    after_fns: list[FunctionMetric],
) -> dict[int, FunctionMetric]:
    if not before_fns or not after_fns:
        return {}

    before_lines = before_src.splitlines()
    after_lines = after_src.splitlines()
    matcher = difflib.SequenceMatcher(a=before_lines, b=after_lines, autojunk=False)
    after_to_before_line: dict[int, int] = {}
    for tag, i1, i2, j1, j2 in matcher.get_opcodes():
        if tag == "equal":
            for offset in range(j2 - j1):
                after_to_before_line[j1 + 1 + offset] = i1 + 1 + offset

    before_by_key_line: dict[tuple[str, str, int], int] = {
        (fn.qual_name, fn.kind, fn.line): idx for idx, fn in enumerate(before_fns)
    }
    used_before: set[int] = set()
    matched: dict[int, FunctionMetric] = {}

    for a_idx, afn in enumerate(after_fns):
        mapped_line = after_to_before_line.get(afn.line)
        if mapped_line is not None:
            b_idx = before_by_key_line.get((afn.qual_name, afn.kind, mapped_line))
            if b_idx is not None and b_idx not in used_before:
                used_before.add(b_idx)
                matched[a_idx] = before_fns[b_idx]

    remaining_before_by_key: dict[tuple[str, str], list[int]] = {}
    for b_idx, bfn in enumerate(before_fns):
        if b_idx not in used_before:
            remaining_before_by_key.setdefault((bfn.qual_name, bfn.kind), []).append(b_idx)

    for a_idx, afn in enumerate(after_fns):
        if a_idx in matched:
            continue
        candidates = [
            b_idx
            for b_idx in remaining_before_by_key.get((afn.qual_name, afn.kind), [])
            if b_idx not in used_before
        ]
        if candidates:
            best_b = min(candidates, key=lambda b_idx: abs(before_fns[b_idx].line - afn.line))
            used_before.add(best_b)
            matched[a_idx] = before_fns[best_b]

    return matched


def run_diff_mode(
    cccc_bin: str,
    repo_root: Path,
    base_ref: str,
    *,
    threshold: int,
    include_android: bool,
    allowed_stacks: set[str] | None,
    as_json: bool,
) -> int:
    changed = _git_changed_production_files(
        repo_root,
        base_ref,
        include_android=include_android,
        allowed_stacks=allowed_stacks,
    )
    if not changed:
        if as_json:
            print(json.dumps({"base_ref": base_ref, "checked_files": 0, "warnings": []}, indent=2))
        else:
            print("check-complexity: ok (0 changed production files)")
        return 0

    after_paths = [new_p for new_p, _ in changed]
    after_report = run_cccc(cccc_bin, repo_root, after_paths, include_android=include_android)
    after_metrics, _ = collect_metrics_from_report(
        after_report,
        repo_root,
        include_android=include_android,
        allowed_stacks=allowed_stacks,
    )
    after_by_path: dict[str, list[FunctionMetric]] = {}
    for fn in after_metrics:
        after_by_path.setdefault(fn.path, []).append(fn)

    tmp_parent = repo_root / "tmp"
    tmp_parent.mkdir(parents=True, exist_ok=True)
    before_sources: dict[str, str] = {}
    before_by_path: dict[str, list[FunctionMetric]] = {}
    with tempfile.TemporaryDirectory(dir=tmp_parent, prefix="cccc-base-") as tmp_dir:
        tmp_root = Path(tmp_dir)
        staged_rel_paths: list[str] = []
        for new_path, old_path in changed:
            if old_path is None:
                continue
            blob = _git_read_blob(repo_root, base_ref, old_path)
            if blob is None:
                continue
            before_sources[new_path] = blob
            dst = tmp_root / new_path
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_text(blob, encoding="utf-8")
            staged_rel_paths.append(new_path)
        if staged_rel_paths:
            before_report = run_cccc(cccc_bin, tmp_root, staged_rel_paths, include_android=include_android)
            before_metrics, _ = collect_metrics_from_report(
                before_report,
                tmp_root,
                include_android=include_android,
                allowed_stacks=allowed_stacks,
                source_overrides=before_sources,
            )
            for fn in before_metrics:
                before_by_path.setdefault(fn.path, []).append(fn)

    warnings: list[dict[str, object]] = []
    for new_path, _ in changed:
        afns = after_by_path.get(new_path, [])
        if not afns:
            continue
        bfns = before_by_path.get(new_path, [])
        before_src = before_sources.get(new_path)
        after_src = (repo_root / new_path).read_text(encoding="utf-8", errors="ignore")
        matched = (
            _match_before_functions(before_src, after_src, bfns, afns)
            if before_src is not None
            else {}
        )
        for a_idx, afn in enumerate(afns):
            bfn = matched.get(a_idx)
            is_new = bfn is None
            delta = None if bfn is None else (afn.cognitive - bfn.cognitive)
            over_ceiling = afn.cognitive > threshold and (is_new or (delta is not None and delta > 0))
            spiked = delta is not None and delta >= 10 and afn.cognitive >= 15
            if over_ceiling or spiked:
                warnings.append(
                    {
                        "stack": afn.stack,
                        "path": afn.path,
                        "line": afn.line,
                        "function": afn.qual_name,
                        "kind": afn.kind,
                        "before_cognitive": None if bfn is None else bfn.cognitive,
                        "after_cognitive": afn.cognitive,
                        "delta": delta,
                        "cyclomatic": afn.cyclomatic,
                    }
                )

    warnings.sort(key=lambda w: (-int(w["after_cognitive"]), str(w["path"]), int(w["line"])))  # type: ignore[arg-type]

    if as_json:
        print(
            json.dumps(
                {
                    "base_ref": base_ref,
                    "checked_files": len(changed),
                    "remediation": REMEDIATION_RULE if warnings else None,
                    "warnings": warnings,
                },
                indent=2,
            )
        )
        return 0

    if not warnings:
        print(f"check-complexity: ok ({len(changed)} changed production file(s) checked vs {base_ref})")
        return 0

    for w in warnings:
        if w["before_cognitive"] is None:
            detail = f"cognitive {w['after_cognitive']} (new)"
        else:
            sign = "+" if int(w["delta"]) >= 0 else ""  # type: ignore[arg-type]
            detail = f"cognitive {w['before_cognitive']} -> {w['after_cognitive']} ({sign}{w['delta']})"
        print(
            f"WARN [complexity] {w['path']}:{w['line']} {w['function']}: "
            f"{detail}, cyclomatic {w['cyclomatic']}"
        )
    print(f"Note: {REMEDIATION_RULE}")
    return 0


def run_report_mode(
    cccc_bin: str,
    repo_root: Path,
    *,
    threshold: int,
    top_n: int | None,
    include_android: bool,
    allowed_stacks: set[str] | None,
    as_json: bool,
) -> int:
    metrics, file_counts = scan_repository(
        cccc_bin,
        repo_root,
        include_android=include_android,
        allowed_stacks=allowed_stacks,
    )
    ordered_stacks = [
        s
        for s in ("rust", "swift", "kotlin")
        if (s != "kotlin" or include_android) and (allowed_stacks is None or s in allowed_stacks)
    ]
    stack_summaries: dict[str, dict[str, int]] = {}
    for s in ordered_stacks:
        s_fns = [m for m in metrics if m.stack == s]
        stack_summaries[s] = {
            "files": file_counts.get(s, 0),
            "functions": len(s_fns),
            "max_cognitive": max((m.cognitive for m in s_fns), default=0),
            "over_threshold": sum(1 for m in s_fns if m.cognitive > threshold),
        }

    ranked = sorted(metrics, key=lambda m: (-m.cognitive, -m.cyclomatic, m.path, m.line, m.qual_name))
    displayed = ranked[:top_n] if top_n is not None else [m for m in ranked if m.cognitive > threshold]

    if as_json:
        print(
            json.dumps(
                {
                    "threshold": threshold,
                    "stacks": stack_summaries,
                    "hotspots": [
                        {
                            "stack": m.stack,
                            "path": m.path,
                            "line": m.line,
                            "function": m.qual_name,
                            "kind": m.kind,
                            "cognitive": m.cognitive,
                            "cyclomatic": m.cyclomatic,
                        }
                        for m in displayed
                    ],
                },
                indent=2,
            )
        )
        return 0

    print(f"Cognitive Complexity Report (moznion/cccc, threshold > {threshold})")
    for s in ordered_stacks:
        st = stack_summaries[s]
        print(
            f"  {s:<6}  files={st['files']:<4}  functions={st['functions']:<6}  "
            f"max_cog={st['max_cognitive']:<3}  cog>{threshold}={st['over_threshold']}"
        )
    print()
    if not displayed:
        print(f"No production functions with cognitive > {threshold}.")
        return 0

    print(f"{'COG':>4}  {'CYC':>4}  {'STACK':<6}  {'LOCATION':<72}  FUNCTION")
    print(f"{'---':>4}  {'---':>4}  {'-----':<6}  {'--------':<72}  --------")
    for m in displayed:
        loc = f"{m.path}:{m.line}"
        print(f"{m.cognitive:>4}  {m.cyclomatic:>4}  {m.stack:<6}  {loc:<72}  {m.qual_name}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO_ROOT, help="Repository root directory.")
    parser.add_argument("--report", action="store_true", help="Print repository hotspot report (default).")
    parser.add_argument(
        "--diff",
        nargs="?",
        const="HEAD",
        default=None,
        metavar="BASE_REF",
        help="Warn on touched functions with cognitive > 30 (and delta > 0 or new) or delta >= 10 (to >= 15).",
    )
    parser.add_argument("--threshold", type=int, default=30, help="Cognitive complexity threshold (default: 30).")
    parser.add_argument("--top", type=int, default=None, metavar="N", help="Show top N functions by cognitive score.")
    parser.add_argument("--json", action="store_true", help="Output structured JSON.")
    parser.add_argument(
        "--include-android",
        action="store_true",
        default=False,
        help="Include Android/Multiplatform Kotlin production sources (enabled by default unless --no-android).",
    )
    parser.add_argument("--no-android", action="store_true", help="Exclude Android/Multiplatform Kotlin sources.")
    parser.add_argument(
        "--stack",
        action="append",
        choices=("rust", "swift", "kotlin"),
        default=None,
        help="Restrict scan to one or more stacks.",
    )
    parser.add_argument(
        "--require-tool",
        action="store_true",
        help="Exit non-zero when cccc is not installed instead of skipping with an install hint.",
    )
    args = parser.parse_args(argv)

    cccc_bin = find_cccc_binary()
    if cccc_bin is None:
        print(
            "check-complexity: 'cccc' not found on PATH; install moznion/cccc from "
            "https://github.com/moznion/cccc/releases or via "
            "'cargo install --locked --git https://github.com/moznion/cccc'",
            file=sys.stderr,
        )
        return 1 if args.require_tool else 0

    repo_root = args.root.resolve()
    include_android = not args.no_android or args.include_android
    allowed_stacks = set(args.stack) if args.stack else None

    if args.diff is not None:
        return run_diff_mode(
            cccc_bin,
            repo_root,
            args.diff,
            threshold=args.threshold,
            include_android=include_android,
            allowed_stacks=allowed_stacks,
            as_json=args.json,
        )
    return run_report_mode(
        cccc_bin,
        repo_root,
        threshold=args.threshold,
        top_n=args.top,
        include_android=include_android,
        allowed_stacks=allowed_stacks,
        as_json=args.json,
    )


if __name__ == "__main__":
    raise SystemExit(main())
