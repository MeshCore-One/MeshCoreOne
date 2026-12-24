#!/usr/bin/env python3
"""Fast static Android/Compose/BLE/coroutine hazard checks for production Kotlin.

Enforces rules from AGENTS.md on production Kotlin sources (excluding tests,
testFixtures, core/testing, core/ui-testing, baselineProfile, sharedDeviceTests,
and generated/build outputs):

  1. button-spinner-color: reject CircularProgressIndicator with hardcoded
     MaterialTheme.colorScheme.{onPrimary,onSecondaryContainer,error} or omitted
     `color =` inside M3 button lambdas / button-helper composables.
  2. ble-mac-normalization: require normalizeBleHandle near `.deviceMacAddress`
     reads and forbid raw `getRemoteDevice` / `getRemoteLeDevice` outside
     BleRemoteDevice.kt.
  3. bare-collect-as-state: forbid `.collectAsState(`.
  4. forbidden-coroutine-scope: forbid `GlobalScope` and `runBlocking`.
  5. bluetooth-receiver-export: forbid `RECEIVER_NOT_EXPORTED` in functions or
     registrations handling Bluetooth `ACTION_STATE_CHANGED` / `ACTION_BOND_STATE_CHANGED`.
  6. raw-modal-bottom-sheet: forbid direct `ModalBottomSheet(` outside
     ShellChrome.kt (use `McModalBottomSheet(`).
  7. bottom-sheet-scaffold-insets: require `BottomSheetScaffold(` calls to
     apply `navigationBarsPadding` or `WindowInsets.navigationBars` in sheet content.
  8. orphaned-composition-local: reject production `Local*` `compositionLocalOf`
     declarations whose `.current` is never read in any production Kotlin file.
"""

from __future__ import annotations

import argparse
import os
import re
import sys
import time
from dataclasses import dataclass
from pathlib import Path

MULTIPLATFORM_ROOT = Path(__file__).resolve().parents[1]

PROD_KOTLIN_SOURCE_SEGMENTS = (
    "/src/main/",
    "/src/commonMain/",
    "/src/androidMain/",
    "/src/play/",
    "/src/sideload/",
    "/src/debug/",
    "/src/release/",
)
PROD_SOURCE_ROOT_DIRS = (
    "src/main/kotlin",
    "src/commonMain/kotlin",
    "src/androidMain/kotlin",
    "src/play/kotlin",
    "src/sideload/kotlin",
    "src/debug/kotlin",
    "src/release/kotlin",
)
EXCLUDED_PATH_FRAGMENTS = (
    "/build/",
    "/generated/",
    "/build-logic/",
    "/core/testing/",
    "/core/ui-testing/",
    "/baselineProfile/",
    "/sharedDeviceTests/",
)

CIRCULAR_PROGRESS_CALL_RE = re.compile(r"\bCircularProgressIndicator\s*\(")
HARDCODED_BUTTON_SPINNER_COLOR_RE = re.compile(
    r"\bcolor\s*=\s*MaterialTheme\.colorScheme\.(?:onPrimary|onSecondaryContainer|error)\b"
)
COLOR_ARG_RE = re.compile(r"\bcolor\s*=")
COLLECT_AS_STATE_RE = re.compile(r"\.collectAsState\s*\(")
FORBIDDEN_COROUTINE_RE = re.compile(r"\b(?:GlobalScope|runBlocking)\b")
GET_REMOTE_DEVICE_RE = re.compile(r"\bgetRemote(?:Le)?Device\s*\(")
BT_SYSTEM_ACTION_RE = re.compile(r"\b(?:ACTION_STATE_CHANGED|ACTION_BOND_STATE_CHANGED)\b")
FUN_DECL_RE = re.compile(r"\bfun\s+(?:<[^>]+>\s*)?(?:[\w.?<>]+\.)?(\w+)\s*\(")
CALL_BEFORE_LAMBDA_RE = re.compile(
    r"(?:([A-Za-z_]\w*)\s*=\s*)?([A-Za-z_]\w*)\s*(?:\([^;{}]*?\))?\s*$"
)

BLE_REMOTE_DEVICE_SUFFIX = "app-shell/src/main/kotlin/one/meshcore/transport/android/BleRemoteDevice.kt"
SHELL_CHROME_SUFFIX = "core/ui/src/main/kotlin/one/meshcore/ui/ShellChrome.kt"
RAW_MODAL_BOTTOM_SHEET_RE = re.compile(r"\bModalBottomSheet\s*\(")
BOTTOM_SHEET_SCAFFOLD_RE = re.compile(r"\bBottomSheetScaffold\s*\(")
COMPOSITION_LOCAL_DECL_RE = re.compile(
    r"\bval\s+(Local\w+)\b[^=;\n{}]*=\s*(?:static)?[cC]ompositionLocalOf\b"
)
ALLOWED_BUTTON_PROGRESS_DEFS = {"ButtonProgressIndicator", "FilledButtonProgress"}

BUTTON_COMPOSABLE_RE = re.compile(
    r"^(?:Button|FilledTonalButton|OutlinedButton|ElevatedButton|TextButton|"
    r"IconButton|FilledIconButton|FilledTonalIconButton|OutlinedIconButton|"
    r"AppIconButton|[A-Z]\w*Button)$"
)
BUTTON_HELPER_FUN_RE = re.compile(r"(?:Button(?:Content|Label|Trailing)?|MapFavoriteTrailing)$")


@dataclass(frozen=True)
class HazardViolation:
    path: Path
    line: int
    rule: str
    message: str


def strip_kotlin_comments(src: str) -> str:
    """Replace // and nested /* */ comments with spaces while preserving newlines and strings."""
    out: list[str] = []
    i = 0
    n = len(src)
    while i < n:
        ch = src[i]
        if ch == "/" and i + 1 < n and src[i + 1] == "/":
            out.append("  ")
            i += 2
            while i < n and src[i] != "\n":
                out.append(" ")
                i += 1
            continue
        if ch == "/" and i + 1 < n and src[i + 1] == "*":
            out.append("  ")
            i += 2
            depth = 1
            while i < n and depth > 0:
                if src[i] == "/" and i + 1 < n and src[i + 1] == "*":
                    depth += 1
                    out.append("  ")
                    i += 2
                elif src[i] == "*" and i + 1 < n and src[i + 1] == "/":
                    depth -= 1
                    out.append("  ")
                    i += 2
                else:
                    out.append("\n" if src[i] == "\n" else " ")
                    i += 1
            continue
        if ch == '"' and i + 2 < n and src[i : i + 3] == '"""':
            out.append('"""')
            i += 3
            while i < n:
                if src[i : i + 3] == '"""':
                    out.append('"""')
                    i += 3
                    break
                out.append(src[i])
                i += 1
            continue
        if ch == '"':
            out.append(ch)
            i += 1
            while i < n:
                cur = src[i]
                out.append(cur)
                i += 1
                if cur == "\\" and i < n:
                    out.append(src[i])
                    i += 1
                elif cur == '"':
                    break
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def is_production_kotlin_file(path: Path, root: Path = MULTIPLATFORM_ROOT) -> bool:
    if path.suffix != ".kt":
        return False
    posix = path.resolve().as_posix()
    root_posix = root.resolve().as_posix().rstrip("/")
    if not posix.startswith(root_posix + "/"):
        return False
    rel = "/" + posix[len(root_posix) + 1 :]
    if any(frag in rel for frag in EXCLUDED_PATH_FRAGMENTS):
        return False
    allowed_roots = ("/core/", "/feature/", "/app-shell/", "/androidApp/")
    if not any(rel.startswith(prefix) for prefix in allowed_roots):
        return False
    return any(seg in rel for seg in PROD_KOTLIN_SOURCE_SEGMENTS)


def iter_production_kotlin_files(root: Path = MULTIPLATFORM_ROOT) -> list[Path]:
    """Enumerate production Kotlin files by walking src/<seg>/kotlin directly."""
    module_dirs: list[Path] = []
    for top in ("core", "feature"):
        top_dir = root / top
        if top_dir.is_dir():
            for child in sorted(top_dir.iterdir()):
                if child.is_dir() and not (top == "core" and child.name in ("testing", "ui-testing")):
                    module_dirs.append(child)
    for single in ("app-shell", "androidApp"):
        candidate = root / single
        if candidate.is_dir():
            module_dirs.append(candidate)

    files: list[Path] = []
    for mod in module_dirs:
        for seg in PROD_SOURCE_ROOT_DIRS:
            src_root = mod / seg
            if not src_root.is_dir():
                continue
            for dirpath, dirnames, filenames in os.walk(src_root):
                dirnames[:] = sorted(d for d in dirnames if d not in ("build", "generated"))
                for name in sorted(filenames):
                    if name.endswith(".kt"):
                        files.append(Path(dirpath) / name)
    return files


def _line_number(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def _extract_balanced_delimiters(text: str, open_idx: int, open_ch: str, close_ch: str) -> tuple[str, int]:
    """Return contents inside balanced delimiters starting at open_idx and ending index."""
    depth = 1
    i = open_idx + 1
    n = len(text)
    while i < n and depth > 0:
        ch = text[i]
        if ch == '"' and i + 2 < n and text[i : i + 3] == '"""':
            i += 3
            while i < n:
                if text[i : i + 3] == '"""':
                    i += 3
                    break
                i += 1
            continue
        if ch == '"':
            i += 1
            while i < n:
                if text[i] == "\\":
                    i += 2
                    continue
                if text[i] == '"':
                    i += 1
                    break
                i += 1
            continue
        if ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return text[open_idx + 1 : i], i
        i += 1
    return text[open_idx + 1 :], n


def _extract_balanced_parens(text: str, open_paren_idx: int) -> tuple[str, int]:
    """Return contents inside balanced (...) starting at open_paren_idx and ending index."""
    return _extract_balanced_delimiters(text, open_paren_idx, "(", ")")


def _is_button_context(stripped: str, pos: int) -> bool:
    """Walk backward from pos using brace depth to detect button lambdas or button helper functions."""
    # Check nearest enclosing fun name first.
    fun_matches = list(FUN_DECL_RE.finditer(stripped, 0, pos))
    if fun_matches:
        last_fun = fun_matches[-1]
        fun_name = last_fun.group(1)
        if fun_name in ALLOWED_BUTTON_PROGRESS_DEFS:
            return False
        # Confirm we are still inside that fun body if it has a brace block before next top-level def.
        between = stripped[last_fun.end() : pos]
        if BUTTON_HELPER_FUN_RE.search(fun_name) and _net_brace_balance(between) > 0:
            return True

    # Walk backward from pos tracking enclosing `{` blocks and inspecting what precedes each `{`.
    depth = 0
    i = pos - 1
    while i >= 0:
        ch = stripped[i]
        if ch == "}":
            depth += 1
        elif ch == "{":
            if depth > 0:
                depth -= 1
            else:
                header = _extract_lambda_header(stripped, i)
                # Named trailing/content slot inside a button call (`trailing = { ... }`) or direct `Button(...) { ... }`
                if _header_is_button_call(stripped, i, header):
                    return True
        i -= 1
    return False


def _net_brace_balance(snippet: str) -> int:
    bal = 0
    for ch in snippet:
        if ch == "{":
            bal += 1
        elif ch == "}":
            bal -= 1
    return bal


def _extract_lambda_header(text: str, brace_idx: int) -> str:
    start = max(0, brace_idx - 400)
    snippet = text[start:brace_idx]
    # Trim trailing whitespace and parameter arrow `->` only wouldn't precede `{`, whitespace does.
    return snippet.rstrip()


def _header_is_button_call(text: str, brace_idx: int, header: str) -> bool:
    m = CALL_BEFORE_LAMBDA_RE.search(header)
    if m:
        callee = m.group(2)
        if BUTTON_COMPOSABLE_RE.match(callee):
            return True
    # Also handle named lambda arguments inside a button call, e.g. `MapSheetActionButton(..., trailing = if (...) { { CircularProgressIndicator(...) } } else null)`
    # Search backward through enclosing parentheses to see if `{` is directly inside a Button call's arguments.
    pdepth = 0
    i = brace_idx - 1
    while i >= 0:
        ch = text[i]
        if ch == "}":
            # Stop if we hit a previous sibling block outside parens
            if pdepth == 0:
                break
        elif ch == ")":
            pdepth += 1
        elif ch == "(":
            if pdepth > 0:
                pdepth -= 1
            else:
                prefix = text[max(0, i - 80) : i].rstrip()
                name_m = re.search(r"([A-Za-z_]\w*)$", prefix)
                if name_m and BUTTON_COMPOSABLE_RE.match(name_m.group(1)):
                    return True
                break
        i -= 1
    return False


def _scan_button_spinners(path: Path, stripped: str) -> list[HazardViolation]:
    if "CircularProgressIndicator" not in stripped:
        return []
    violations: list[HazardViolation] = []
    for match in CIRCULAR_PROGRESS_CALL_RE.finditer(stripped):
        open_paren = match.end() - 1
        args, _ = _extract_balanced_parens(stripped, open_paren)
        line = _line_number(stripped, match.start())
        hard = HARDCODED_BUTTON_SPINNER_COLOR_RE.search(args)
        if hard:
            token = hard.group(0)
            violations.append(
                HazardViolation(
                    path,
                    line,
                    "button-spinner-color",
                    f"Hardcoded spinner color `{token}` breaks disabled M3 button contrast; use FilledButtonProgress() or ButtonProgressIndicator().",
                )
            )
            continue
        if not COLOR_ARG_RE.search(args) and _is_button_context(stripped, match.start()):
            violations.append(
                HazardViolation(
                    path,
                    line,
                    "button-spinner-color",
                    "CircularProgressIndicator inside a button omits `color =` (defaults to primary instead of disabled content color); use FilledButtonProgress() or ButtonProgressIndicator().",
                )
            )
    return violations


def _scan_ble_mac_normalization(path: Path, stripped: str, rel_posix: str) -> list[HazardViolation]:
    if not (rel_posix.startswith("androidApp/") or rel_posix.startswith("app-shell/")):
        return []
    violations: list[HazardViolation] = []
    lines = stripped.splitlines()
    for idx, line_text in enumerate(lines):
        if ".deviceMacAddress" in line_text:
            window: list[str] = [line_text]
            j = idx + 1
            while j < len(lines) and len(window) < 6:
                if lines[j].strip():
                    window.append(lines[j])
                j += 1
            if "normalizeBleHandle" not in "\n".join(window):
                violations.append(
                    HazardViolation(
                        path,
                        idx + 1,
                        "ble-mac-normalization",
                        "`.deviceMacAddress` read without `normalizeBleHandle` nearby (API 33+ returns lowercase MACs).",
                    )
                )

    if rel_posix != BLE_REMOTE_DEVICE_SUFFIX and "getRemote" in stripped:
        for match in GET_REMOTE_DEVICE_RE.finditer(stripped):
            violations.append(
                HazardViolation(
                    path,
                    _line_number(stripped, match.start()) + 0,
                    "ble-mac-normalization",
                    "Call `adapter.getNormalizedRemoteDevice(...)` instead of raw `getRemoteDevice`/`getRemoteLeDevice`.",
                )
            )
    return violations


def _scan_bluetooth_receiver_export(path: Path, stripped: str) -> list[HazardViolation]:
    if "RECEIVER_NOT_EXPORTED" not in stripped:
        return []
    violations: list[HazardViolation] = []
    fun_spans = [(m.start(), m.end()) for m in FUN_DECL_RE.finditer(stripped)]
    for match in re.finditer(r"\bRECEIVER_NOT_EXPORTED\b", stripped):
        pos = match.start()
        scope_start = 0
        for fstart, _ in fun_spans:
            if fstart <= pos:
                scope_start = fstart
            else:
                break
        next_fun = len(stripped)
        for fstart, _ in fun_spans:
            if fstart > pos:
                next_fun = fstart
                break
        enclosing = stripped[scope_start:next_fun]
        if BT_SYSTEM_ACTION_RE.search(enclosing):
            violations.append(
                HazardViolation(
                    path,
                    _line_number(stripped, pos),
                    "bluetooth-receiver-export",
                    "Bluetooth system broadcast receivers must use RECEIVER_EXPORTED on API 33+, not RECEIVER_NOT_EXPORTED.",
                )
            )
    return violations


def scan_kotlin_source(path: Path, content: str, root: Path = MULTIPLATFORM_ROOT) -> list[HazardViolation]:
    stripped = strip_kotlin_comments(content)
    try:
        rel_posix = path.resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        rel_posix = path.as_posix().lstrip("/")

    violations: list[HazardViolation] = []
    violations.extend(_scan_button_spinners(path, stripped))
    violations.extend(_scan_ble_mac_normalization(path, stripped, rel_posix))
    for match in COLLECT_AS_STATE_RE.finditer(stripped):
        violations.append(
            HazardViolation(
                path,
                _line_number(stripped, match.start()),
                "bare-collect-as-state",
                "Use `collectAsStateWithLifecycle(` instead of bare `collectAsState(`.",
            )
        )
    for match in FORBIDDEN_COROUTINE_RE.finditer(stripped):
        violations.append(
            HazardViolation(
                path,
                _line_number(stripped, match.start()),
                "forbidden-coroutine-scope",
                f"Do not use `{match.group(0)}` in production code.",
            )
        )
    violations.extend(_scan_bluetooth_receiver_export(path, stripped))
    if rel_posix != SHELL_CHROME_SUFFIX and "ModalBottomSheet" in stripped:
        for match in RAW_MODAL_BOTTOM_SHEET_RE.finditer(stripped):
            violations.append(
                HazardViolation(
                    path,
                    _line_number(stripped, match.start()),
                    "raw-modal-bottom-sheet",
                    "Use `McModalBottomSheet(` instead of raw `ModalBottomSheet(`.",
                )
            )
    if "BottomSheetScaffold" in stripped:
        for match in BOTTOM_SHEET_SCAFFOLD_RE.finditer(stripped):
            open_paren = match.end() - 1
            args, _ = _extract_balanced_parens(stripped, open_paren)
            sheet_match = re.search(r"\bsheetContent\s*=\s*\{", args)
            target_scope = args
            if sheet_match:
                target_scope, _ = _extract_balanced_delimiters(args, sheet_match.end() - 1, "{", "}")
            if "navigationBarsPadding" not in target_scope and "WindowInsets.navigationBars" not in target_scope:
                violations.append(
                    HazardViolation(
                        path,
                        _line_number(stripped, match.start()),
                        "bottom-sheet-scaffold-insets",
                        "`BottomSheetScaffold` `sheetContent` must apply `navigationBarsPadding()` or `WindowInsets.navigationBars`.",
                    )
                )
    return violations


def _scan_orphaned_composition_locals(
    decl_sources: list[tuple[Path, str]],
    all_prod_sources: list[tuple[Path, str]],
) -> list[HazardViolation]:
    all_stripped = [stripped for _, stripped in all_prod_sources]
    violations: list[HazardViolation] = []
    for path, stripped in decl_sources:
        for match in COMPOSITION_LOCAL_DECL_RE.finditer(stripped):
            local_name = match.group(1)
            read_pat = re.compile(rf"\b{re.escape(local_name)}\.current\b")
            if not any(read_pat.search(other) for other in all_stripped):
                violations.append(
                    HazardViolation(
                        path,
                        _line_number(stripped, match.start()),
                        "orphaned-composition-local",
                        f"`{local_name}` is declared in production code but `{local_name}.current` is never read in production.",
                    )
                )
    return violations


def run_scan(files: list[Path] | None = None, root: Path = MULTIPLATFORM_ROOT) -> tuple[int, list[HazardViolation]]:
    all_prod = iter_production_kotlin_files(root)
    if files is None:
        targets = all_prod
    else:
        targets = [p for p in files if is_production_kotlin_file(p, root)]

    stripped_by_path: dict[Path, str] = {}
    violations: list[HazardViolation] = []
    for path in targets:
        try:
            text = path.read_text(encoding="utf-8")
        except OSError:
            continue
        stripped_by_path[path] = strip_kotlin_comments(text)
        violations.extend(scan_kotlin_source(path, text, root))

    decl_sources = [(p, stripped_by_path[p]) for p in targets if p in stripped_by_path]
    if any(COMPOSITION_LOCAL_DECL_RE.search(s) for _, s in decl_sources):
        all_prod_sources: list[tuple[Path, str]] = list(decl_sources)
        seen = set(stripped_by_path)
        for path in all_prod:
            if path in seen:
                continue
            try:
                text = path.read_text(encoding="utf-8")
            except OSError:
                continue
            all_prod_sources.append((path, strip_kotlin_comments(text)))
        violations.extend(_scan_orphaned_composition_locals(decl_sources, all_prod_sources))
    return len(targets), violations


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Static Android/Compose/BLE hazard check.")
    parser.add_argument("paths", nargs="*", help="Optional .kt paths to check (defaults to all production Kotlin).")
    parser.add_argument("--root", type=Path, default=MULTIPLATFORM_ROOT, help="Multiplatform root directory.")
    parser.add_argument("--timing", action="store_true", help="Print scan timing.")
    args = parser.parse_args(argv)

    t0 = time.monotonic()
    root = args.root.resolve()
    explicit_files = [
        (p if p.is_absolute() else (Path.cwd() / p)).resolve()
        for p in (Path(raw) for raw in args.paths)
    ] if args.paths else None

    scanned, violations = run_scan(explicit_files, root=root)
    elapsed_ms = (time.monotonic() - t0) * 1000.0
    for v in violations:
        try:
            rel = v.path.resolve().relative_to(root).as_posix()
        except ValueError:
            rel = v.path.as_posix()
        print(f"{rel}:{v.line}: [{v.rule}] {v.message}", file=sys.stderr)

    if violations:
        print(f"android-hazards FAILED: {len(violations)} violation(s) across {scanned} files", file=sys.stderr)
        return 1
    suffix = f" ({elapsed_ms:.0f} ms)" if args.timing else ""
    print(f"android-hazards ok: {scanned} production Kotlin files{suffix}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
