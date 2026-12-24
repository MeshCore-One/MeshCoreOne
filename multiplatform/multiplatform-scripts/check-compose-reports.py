#!/usr/bin/env python3
"""Inspect Compose compiler class stability reports emitted under build/compose_compiler/."""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

MULTIPLATFORM_ROOT = Path(__file__).resolve().parents[1]
UNSTABLE_CLASS_RE = re.compile(r"^\s*unstable\s+class\s+([^\s{]+)")
STABLE_CLASS_RE = re.compile(r"^\s*(?:stable|runtime)\s+class\s+([^\s{]+)")
IGNORED_UNSTABLE_PREFIXES = (
    "one.meshcore.transport.android.",
    "one.meshcore.security.",
)


def _is_ignored_non_ui_class(class_name: str) -> bool:
    if class_name.endswith("MetroFactory") or "$MetroFactory" in class_name:
        return True
    return any(class_name.startswith(prefix) for prefix in IGNORED_UNSTABLE_PREFIXES)


def load_required_stable_file(path: Path) -> tuple[str, ...]:
    names: list[str] = []
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        stripped = raw_line.split("#", 1)[0].strip()
        if stripped:
            names.append(stripped)
    return tuple(names)


def scan_compose_reports(
    root: Path = MULTIPLATFORM_ROOT,
    required_stable: tuple[str, ...] = (),
    required_modules: tuple[str, ...] = (),
) -> tuple[int, list[str], list[str], list[str]]:
    missing_modules: list[str] = []
    if required_modules:
        class_files: list[Path] = []
        for module in required_modules:
            normalized = module.strip("/")
            report_dir = root / normalized / "build" / "compose_compiler"
            found = sorted(report_dir.glob("*-classes.txt"))
            if not found:
                missing_modules.append(normalized)
            else:
                class_files.extend(found)
    else:
        class_files = sorted(root.rglob("build/compose_compiler/*-classes.txt"))

    unstable: list[str] = []
    stable_seen: set[str] = set()
    for path in class_files:
        text = path.read_text(encoding="utf-8", errors="ignore")
        for line in text.splitlines():
            m = UNSTABLE_CLASS_RE.match(line)
            if m:
                cls_name = m.group(1)
                if not _is_ignored_non_ui_class(cls_name):
                    unstable.append(f"{path.relative_to(root)}: {cls_name}")
            else:
                sm = STABLE_CLASS_RE.match(line)
                if sm:
                    stable_seen.add(sm.group(1))
    missing_stable = [name for name in required_stable if name not in stable_seen]
    return len(class_files), unstable, missing_stable, missing_modules


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=MULTIPLATFORM_ROOT)
    parser.add_argument("--max-unstable", type=int, default=None)
    parser.add_argument("--require-stable", nargs="*", default=[])
    parser.add_argument("--require-stable-file", type=Path, default=None)
    parser.add_argument("--require-modules", nargs="*", default=[])
    args = parser.parse_args(argv)

    required_stable = list(args.require_stable)
    if args.require_stable_file is not None:
        required_stable.extend(load_required_stable_file(args.require_stable_file))

    count, unstable, missing_stable, missing_modules = scan_compose_reports(
        args.root,
        tuple(required_stable),
        tuple(args.require_modules),
    )
    if count == 0:
        print(f"No compose_compiler *-classes.txt reports found under {args.root}", file=sys.stderr)
        return 1
    if missing_modules:
        for mod in missing_modules:
            print(f"Required module missing compose_compiler *-classes.txt report: {mod}", file=sys.stderr)
        return 1
    print(f"compose reports scanned: {count} *-classes.txt files, {len(unstable)} unstable class entries")
    if missing_stable:
        for name in missing_stable:
            print(f"Required stable class not marked stable: {name}", file=sys.stderr)
        return 1
    if args.max_unstable is not None and len(unstable) > args.max_unstable:
        for item in unstable:
            print(f"UNSTABLE: {item}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
