#!/usr/bin/env python3
"""Verify compiled UniFFI exports (methods, callbacks, enums) are wired independently in Kotlin and Swift or allowlisted per platform."""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
ALLOWLIST_PATH = Path("scripts/ffi-wiring-allowlist.json")
META_OUT_DIR = Path("target/ffi-wiring-meta")
DEFAULT_SWIFT_ROOTS = (
    Path("MC1"),
    Path("MC1Widgets"),
    Path("MC1Services/Sources/MC1Services"),
    Path("MC1Services/Sources/MC1LegacyMigration"),
)
EXHAUSTIVE_ROUTERS = (
    "multiplatform/core/services/src/main/kotlin/one/meshcore/rust/RustHostServices.kt",
    "multiplatform/core/services/src/main/kotlin/one/meshcore/rust/bridge/RustEngineBridge.kt",
)
SWIFT_EXHAUSTIVE_ROUTERS = (
    "MC1Services/Sources/MC1Services/ServiceContainer.swift",
    "MC1Services/Sources/MC1Services/Rust/AppleRustEngineBridge.swift",
)
RUNTIME_SCOPE_RE = re.compile(
    r"\b(?:Mc1Runtime|RustRuntimeHost|"
    r"runBlockingIo|runBlockingWrite|runBlockingOn|runAsyncOp|"
    r"runCancellableIo|runCancellableOn|observeScope)\b"
)
_COMMENT_OR_STR_RE = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|//[^\n]*|/\*[\s\S]*?\*/')
_IMPORT_LINE_RE = re.compile(r"(?m)^\s*import\s+[^\n]*$")
_SWIFT_SKIP_DIRS = {
    ".build",
    "build",
    "GeneratedSources",
    "Generated",
    ".derivedData",
    "DerivedData",
    "target",
    "MC1TestSupport",
}
_SWIFT_FFI_REF_RE = re.compile(r"\b(?:MC1FFIBindings|MC1FFI)\b")
RUST_FFI_SRC_DIR = Path("crates/mc1-ffi/src")
SWIFT_RUST_BRIDGE_DIR = Path("MC1Services/Sources/MC1Services/Rust")
TEMPORARY_UNDERSCORE_PARAM_ALLOWLIST: set[tuple[str, str]] = set()
MUTATION_ENUMS = ("PureStoreMutation", "EngineStoreMutation")
TEMPORARY_EMPTY_CATCH_ALLOWLIST: set[tuple[str, str]] = set()
_RUST_COMMENT_OR_STR_RE = re.compile(
    r'r(#*)"[\s\S]*?"\1|"(?:\\.|[^"\\])*"|//[^\n]*|/\*[\s\S]*?\*/'
)
_UNIFFI_EXPORT_RE = re.compile(r"#\[uniffi::export(?:\([^)]*\))?\]")
_RUST_FN_HEADER_RE = re.compile(r"\b(?:pub(?:\([^)]*\))?\s+)?(?:async\s+)?fn\s+(\w+)\s*\(")
_SWIFT_EMPTY_CATCH_RE = re.compile(r"\bcatch(?:\s+(?:let\s+)?_)?\s*\{\s*\}")


def strip_imports(src: str) -> str:
    return _IMPORT_LINE_RE.sub("", src)


def strip_comments(src: str) -> str:
    return _COMMENT_OR_STR_RE.sub(
        lambda m: m.group(0) if m.group(0)[0] == '"' else "\n" * m.group(0).count("\n"),
        src,
    )


def camel_to_snake(name: str) -> str:
    return re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", name).lower()


def snake_to_camel(name: str) -> str:
    parts = name.split("_")
    return parts[0] + "".join(p[:1].upper() + p[1:] for p in parts[1:] if p)


def host_cdylib_path(repo_root: Path) -> Path:
    name = "libmc1_ffi.dylib" if sys.platform == "darwin" else ("mc1_ffi.dll" if sys.platform == "win32" else "libmc1_ffi.so")
    return repo_root / "target" / "debug" / name


def ensure_generated_bindings(
    repo_root: Path, bindings_override: Path | None
) -> tuple[Path, Path | None, Path | None]:
    if bindings_override is not None:
        kt_path = bindings_override.resolve()
        app_kt_path = kt_path.parents[1] / "mc1_app" / "mc1_app.kt"
        codecs_kt_path = kt_path.parents[1] / "mc1_codecs" / "mc1_codecs.kt"
        return (
            kt_path,
            (app_kt_path if app_kt_path.is_file() else None),
            (codecs_kt_path if codecs_kt_path.is_file() else None),
        )
    subprocess.run(
        ["cargo", "rustc", "-q", "-p", "mc1-ffi", "--lib", "--crate-type", "cdylib"],
        cwd=repo_root,
        check=True,
        stdout=subprocess.DEVNULL,
    )
    cdylib = host_cdylib_path(repo_root)
    out_dir = repo_root / META_OUT_DIR
    kt_path = out_dir / "uniffi" / "mc1_ffi" / "mc1_ffi.kt"
    app_kt_path = out_dir / "uniffi" / "mc1_app" / "mc1_app.kt"
    codecs_kt_path = out_dir / "uniffi" / "mc1_codecs" / "mc1_codecs.kt"
    cdylib_mtime = cdylib.stat().st_mtime_ns
    if (
        not kt_path.is_file()
        or not app_kt_path.is_file()
        or not codecs_kt_path.is_file()
        or kt_path.stat().st_mtime_ns < cdylib_mtime
        or app_kt_path.stat().st_mtime_ns < cdylib_mtime
        or codecs_kt_path.stat().st_mtime_ns < cdylib_mtime
    ):
        out_dir.mkdir(parents=True, exist_ok=True)
        subprocess.run(
            [
                "cargo", "run", "-q", "-p", "mc1-ffi", "--features", "bindgen-cli",
                "--bin", "uniffi-bindgen", "--", "generate", "--no-format",
                "--library", str(cdylib),
                "--language", "kotlin", "--out-dir", str(out_dir),
            ],
            cwd=repo_root,
            check=True,
            stdout=subprocess.DEVNULL,
        )
    return kt_path, app_kt_path, codecs_kt_path


def parse_kotlin_enums(kt_src: str) -> dict[str, list[tuple[str, list[str]]]]:
    enums: dict[str, list[tuple[str, list[str]]]] = {}
    lines = kt_src.splitlines()
    i = 0
    while i < len(lines):
        m = re.match(r"^(sealed|enum) class (\w+)\b", lines[i])
        if not m:
            i += 1
            continue
        kind, ename = m.group(1), m.group(2)
        depth = lines[i].count("{") - lines[i].count("}")
        i += 1
        variants: list[tuple[str, list[str]]] = []
        cur_v: str | None = None
        cur_types: list[str] = []
        while i < len(lines) and depth > 0:
            ln = lines[i]
            if depth == 1:
                if kind == "sealed":
                    vm = re.match(r"^\s*(?:data\s+class|data\s+object|object|class)\s+([A-Z]\w*)\b", ln)
                    if vm and vm.group(1) != "Companion":
                        if cur_v is not None:
                            variants.append((cur_v, cur_types))
                        cur_v, cur_types = vm.group(1), re.findall(r":\s*(?:uniffi\.\w+\.)?([A-Z]\w*)\b", ln)
                    elif cur_v is not None:
                        cur_types.extend(re.findall(r":\s*(?:uniffi\.\w+\.)?([A-Z]\w*)\b", ln))
                else:
                    vm = re.match(r"^\s*([A-Z][A-Z0-9_]*)(?:\([^)]*\))?\s*[,;]", ln)
                    if vm:
                        variants.append((vm.group(1), []))
            elif depth == 2 and cur_v is not None:
                cur_types.extend(re.findall(r":\s*(?:uniffi\.\w+\.)?([A-Z]\w*)\b", ln))
            depth += ln.count("{") - ln.count("}")
            i += 1
        if cur_v is not None:
            variants.append((cur_v, cur_types))
        enums[ename] = variants
    return enums


def parse_uniffi_surface(
    kt_src: str, app_kt_src: str = "", codecs_kt_src: str = ""
) -> dict[str, object]:
    callback_traits = set(re.findall(r"UniffiVTableCallbackInterface(\w+)", kt_src))
    rust_methods = {
        (sym.split("_", 1)[0], camel): sym
        for camel, sym in re.findall(
            r"override (?:suspend )?fun `(\w+)`.*?UniffiLib\.uniffi_mc1_ffi_fn_method_(\w+)\(",
            kt_src,
            re.S,
        )
    }

    objects: dict[str, list[tuple[str, str]]] = {}
    callbacks: dict[str, list[tuple[str, str]]] = {}
    for m in re.finditer(r"^public interface (\w+)\s*\{(.*?)^\}", kt_src, re.M | re.S):
        name, body = m.group(1), m.group(2)
        if name.startswith("FfiConverter"):
            continue
        fns = re.findall(r"fun `(\w+)`\(", body)
        if name in callback_traits:
            prefix = f"{name.lower()}_"
            callbacks[name] = [
                (rust_methods.get((name.lower(), fn), f"{prefix}{camel_to_snake(fn)}")[len(prefix) :], fn)
                for fn in fns
            ]
        elif name.endswith("Interface"):
            owner = name[: -len("Interface")]
            prefix = f"{owner.lower()}_"
            objects[owner] = [
                (rust_methods.get((owner.lower(), fn), f"{prefix}{camel_to_snake(fn)}")[len(prefix) :], fn)
                for fn in fns
            ]

    owner_by_lower = {o.lower(): o for o in objects}
    constructors = [
        (owner, sym[len(low) + 1 :])
        for sym in sorted(set(re.findall(r"UniffiLib\.uniffi_mc1_ffi_fn_constructor_(\w+)\(", kt_src)))
        for low, owner in owner_by_lower.items()
        if sym.startswith(f"{low}_")
    ]
    top_funcs = sorted(
        set(
            re.findall(
                r"fun `(\w+)`[^\{=]*?(?:\{|=\s*)[^}]*?UniffiLib\.uniffi_mc1_ffi_fn_func_(\w+)\(",
                kt_src,
                re.S,
            )
        )
    )

    ffi_enums = parse_kotlin_enums(kt_src)
    app_enums = parse_kotlin_enums(app_kt_src) if app_kt_src else {}
    codecs_enums = parse_kotlin_enums(codecs_kt_src) if codecs_kt_src else {}
    all_enums = {**codecs_enums, **app_enums, **ffi_enums}

    event_leaves: list[str] = []
    event_enums: set[str] = set()

    def walk_events(ename: str) -> None:
        if ename in event_enums or ename not in all_enums:
            return
        event_enums.add(ename)
        for vname, ftypes in all_enums[ename]:
            nested = [t for t in ftypes if t in all_enums and t != ename and t.endswith("Event")]
            if nested:
                for child in nested:
                    walk_events(child)
            else:
                event_leaves.append(f"{ename}.{vname}")

    walk_events("PushEvent")
    walk_events("TransportDirective")
    mutation_pairs = [
        (ename, v)
        for ename in MUTATION_ENUMS
        for v, _ in ffi_enums.get(ename, [])
    ]
    mutations = [v for _, v in mutation_pairs]
    commands = [
        f"{ename}.{vname}"
        for ename in sorted(all_enums)
        if ename not in event_enums
        and ename not in MUTATION_ENUMS
        and not ename.endswith("Exception")
        for vname, _ in all_enums[ename]
    ]
    all_kt_src = "\n".join((kt_src, app_kt_src, codecs_kt_src))
    enum_methods: dict[str, set[tuple[str, str]]] = {}
    for m in re.finditer(r"fun `(\w+)`\(([^)]*)\)", kt_src):
        mname, params = m.group(1), m.group(2)
        for pm in re.finditer(r"`?(\w+)`?\s*:\s*(?:uniffi\.\w+\.)?([A-Z]\w*)\??", params):
            enum_methods.setdefault(pm.group(2), set()).add((mname, pm.group(1)))
    enum_return_fns: dict[str, set[str]] = {}
    for m in re.finditer(
        r"fun `(\w+)`\([^)]*\)\s*:\s*(?:uniffi\.\w+\.)?([A-Z]\w*)\??\s*(?:\{|=)",
        kt_src,
    ):
        enum_return_fns.setdefault(m.group(2), set()).add(m.group(1))
    enum_fields: dict[str, set[tuple[str, str, str]]] = {}
    for m in re.finditer(
        r"data class ([A-Z]\w*)\s*\(([^)]*)\)",
        all_kt_src,
    ):
        owner_type = m.group(1)
        owner_case = owner_type[:1].lower() + owner_type[1:]
        for fm in re.finditer(r"\b(?:val|var)\s+`(\w+)`\s*:\s*(?:uniffi\.\w+\.)?([A-Z]\w*)\??", m.group(2)):
            enum_fields.setdefault(fm.group(2), set()).add((owner_type, owner_case, fm.group(1)))

    return {
        "objects": objects, "callbacks": callbacks, "constructors": constructors,
        "top_funcs": top_funcs, "event_leaves": event_leaves, "event_enums": event_enums,
        "mutations": mutations, "mutation_pairs": mutation_pairs, "commands": commands,
        "enum_methods": enum_methods, "enum_return_fns": enum_return_fns, "enum_fields": enum_fields,
    }


def _find_swift_case_colon(lines: list[str], start: int) -> tuple[int, str] | None:
    """Find the top-level `:` terminating a Swift `case` header starting at `start`."""
    depth = 0
    in_str = False
    escaped = False
    for j in range(start, len(lines)):
        if j > start and depth == 0 and re.match(r"^(?:case\b|default\b|\})", lines[j].strip()):
            return None
        line = lines[j]
        for idx, ch in enumerate(line):
            if in_str:
                if escaped:
                    escaped = False
                elif ch == "\\":
                    escaped = True
                elif ch == '"':
                    in_str = False
                continue
            if ch == '"':
                in_str = True
            elif ch in "([{":
                depth += 1
            elif ch in ")]}" and depth > 0:
                depth -= 1
            elif ch == ":" and depth == 0:
                return j, line[idx + 1 :].strip()
    return None


def strip_swift_noop_event_branches(source: str) -> str:
    """Strip Swift switch cases whose entire body is a single `break` or `continue`."""
    lines = source.splitlines()
    out: list[str] = []
    i = 0
    while i < len(lines):
        stripped = lines[i].strip()
        if stripped.startswith("case "):
            found = _find_swift_case_colon(lines, i)
            if found is not None:
                j, trailing = found
                if trailing in {"break", "continue"}:
                    i = j + 1
                    continue
                if not trailing and j + 1 < len(lines) and lines[j + 1].strip() in {"break", "continue"}:
                    k = j + 2
                    while k < len(lines) and not lines[k].strip():
                        k += 1
                    if k >= len(lines) or re.match(r"^(?:case\b|default\b|\})", lines[k].strip()):
                        i = j + 2
                        continue
        out.append(lines[i])
        i += 1
    return "\n".join(out)


def strip_unit_event_branches(source: str, event_enums: set[str]) -> str:
    enum_alt = "|".join(re.escape(e) for e in sorted(event_enums))
    ref = rf"(?:is\s+)?(?:{enum_alt})\.[A-Z]\w*"
    single_re = re.compile(rf"^{ref}(?:\s*,\s*{ref})*\s*->\s*(?:Unit|\{{\s*\}})\s*$")
    item_re = re.compile(rf"^{ref}\s*,?$")
    out: list[str] = []
    pending: list[str] = []
    for line in source.splitlines():
        s = line.strip()
        if single_re.match(s):
            out.extend(pending)
            pending.clear()
        elif item_re.match(s):
            pending.append(line)
        elif pending and re.match(r"^->\s*(?:Unit|\{\s*\})\s*$", s):
            pending.clear()
        else:
            out.extend(pending)
            pending.clear()
            out.append(line)
    out.extend(pending)
    return "\n".join(out)


def load_kotlin_prod_files(repo_root: Path) -> list[tuple[str, str]]:
    mp = repo_root / "multiplatform"
    if not mp.is_dir():
        return []
    files: list[tuple[str, str]] = []
    for kt in sorted(mp.rglob("*.kt")):
        parts = kt.relative_to(repo_root).parts
        if "build" in parts or "generated" in parts or "src" not in parts:
            continue
        idx = parts.index("src")
        if idx + 1 < len(parts) and parts[idx + 1] in {"main", "androidMain", "commonMain", "desktopMain"}:
            files.append((kt.relative_to(repo_root).as_posix(), strip_comments(kt.read_text(encoding="utf-8", errors="ignore"))))
    return files


def swift_case_name(variant: str) -> str:
    if variant.isupper() or "_" in variant:
        return snake_to_camel(variant.lower())
    return variant[:1].lower() + variant[1:]


def load_swift_prod_files(repo_root: Path, swift_roots: list[Path]) -> list[tuple[str, str]]:
    files: list[tuple[str, str]] = []
    seen: set[Path] = set()
    for raw_root in swift_roots:
        root = raw_root if raw_root.is_absolute() else (repo_root / raw_root)
        root = root.resolve()
        if not root.exists():
            continue
        candidates = [root] if root.is_file() and root.suffix == ".swift" else (sorted(root.rglob("*.swift")) if root.is_dir() else [])
        for sw in candidates:
            if sw in seen:
                continue
            rel_to_root = sw.relative_to(root).parts if sw != root else ()
            if any(part in _SWIFT_SKIP_DIRS for part in rel_to_root):
                continue
            seen.add(sw)
            label = sw.relative_to(repo_root).as_posix() if sw.is_relative_to(repo_root) else sw.as_posix()
            files.append((label, strip_comments(sw.read_text(encoding="utf-8", errors="ignore"))))
    return files


def _swift_variant_wired(
    enum_name: str,
    variant: str,
    swift_no_imports: list[tuple[str, str]],
    swift_all_text: str,
    *,
    is_event: bool = False,
) -> bool:
    case = swift_case_name(variant)
    if re.search(rf"\b{re.escape(enum_name)}\.{re.escape(case)}\b", swift_all_text):
        return True
    enum_re = re.compile(rf"\b{re.escape(enum_name)}\b")
    case_re = (
        re.compile(rf"\bcase\b[^\n{{]*?\.{re.escape(case)}\b")
        if is_event
        else re.compile(rf"(?<!\w)\.{re.escape(case)}\b")
    )
    return any(enum_re.search(body) and case_re.search(body) for _, body in swift_no_imports)


def _collect_swift_enum_wrappers(swift_ffi_text: str) -> dict[str, set[tuple[str, str | None]]]:
    wrappers: dict[str, set[tuple[str, str | None]]] = {}
    for m in re.finditer(
        r"\bfunc\s+(\w+)\s*\(\s*(?:(_)|(\w+))\s+\w+\s*:\s*(?:MC1FFIBindings\.)?([A-Z]\w*)\??",
        swift_ffi_text,
    ):
        fn_name, is_unlabeled, label, type_name = m.group(1), m.group(2), m.group(3), m.group(4)
        wrappers.setdefault(type_name, set()).add((fn_name, None if is_unlabeled else label))
    return wrappers


def _swift_command_wired(
    enum_name: str,
    variant: str,
    swift_no_imports: list[tuple[str, str]],
    swift_all_text: str,
    swift_ffi_files: list[tuple[str, str, str]],
    swift_ffi_text: str,
    enum_methods: dict[str, set[tuple[str, str]]],
    enum_return_fns: dict[str, set[str]],
    enum_fields: dict[str, set[tuple[str, str, str]]],
    swift_wrappers: dict[str, set[tuple[str, str | None]]],
) -> bool:
    if _swift_variant_wired(enum_name, variant, swift_no_imports, swift_all_text):
        return True
    case = swift_case_name(variant)
    for mname, pname in enum_methods.get(enum_name, set()):
        if re.search(
            rf"\b{re.escape(mname)}\s*\([^)]*\b{re.escape(pname)}\s*:\s*\.{re.escape(case)}\b",
            swift_ffi_text,
            re.S,
        ):
            return True
    for fn_name in enum_return_fns.get(enum_name, set()):
        fn_re = re.compile(rf"\b{re.escape(fn_name)}\s*\(")
        case_re = re.compile(rf"(?<!\w)\.{re.escape(case)}\b")
        if any(fn_re.search(body) and case_re.search(body) for _, _, body in swift_ffi_files):
            return True
    for fn_name, label in swift_wrappers.get(enum_name, set()):
        if label is None:
            pat = rf"\b{re.escape(fn_name)}\s*\(\s*\.{re.escape(case)}\b"
        else:
            pat = rf"\b{re.escape(fn_name)}\s*\([^)]*\b{re.escape(label)}\s*:\s*\.{re.escape(case)}\b"
        if re.search(pat, swift_ffi_text, re.S):
            return True
    for owner_type, owner_case, field_name in enum_fields.get(enum_name, set()):
        if re.search(
            rf"\b{re.escape(owner_case)}\s*\([^)]*\b{re.escape(field_name)}\s*:\s*\.{re.escape(case)}\b",
            swift_ffi_text,
            re.S,
        ):
            return True
        owner_re = re.compile(rf"\b{re.escape(owner_type)}\b")
        cmp_re = re.compile(rf"\.{re.escape(field_name)}\s*(?:==|!=)\s*\.{re.escape(case)}\b")
        if cmp_re.search(swift_ffi_text) or any(
            owner_re.search(body) and cmp_re.search(body) for _, body in swift_no_imports
        ):
            return True
    return False


def check_category(
    platform: str,
    label: str,
    all_items: list[str],
    wired: set[str],
    allow: dict[str, str],
) -> list[str]:
    errs: list[str] = []
    item_set = set(all_items)
    for item in all_items:
        if item not in wired and not (isinstance(allow.get(item), str) and allow[item].strip()):
            errs.append(f"[{platform}] {item}: not wired in {platform} host code and not allowlisted")
    for item, reason in sorted(allow.items()):
        if item not in item_set:
            errs.append(f"[{platform}] allowlist stale {label}: {item} no longer exists")
        elif item in wired:
            errs.append(f"[{platform}] allowlist stale {label}: {item} is now wired in {platform} host code — remove from allowlist")
        elif not isinstance(reason, str) or not reason.strip():
            errs.append(f"[{platform}] allowlist {label} {item}: empty reason")
    return errs


def _merged_allowlist(allow: dict[str, object], platform: str, key: str) -> dict[str, str]:
    merged: dict[str, str] = {}
    common = allow.get("common", {})
    if isinstance(common, dict):
        section = common.get(key, {})
        if isinstance(section, dict):
            merged.update(section)
    plat = allow.get(platform, {})
    if isinstance(plat, dict):
        section = plat.get(key, {})
        if isinstance(section, dict):
            merged.update(section)
    return merged


def inspect_wiring(
    repo_root: Path,
    bindings_override: Path | None = None,
    swift_roots: list[Path] | None = None,
) -> tuple[dict[str, dict[str, list[str]]], list[str]]:
    kt_path, app_kt_path, codecs_kt_path = ensure_generated_bindings(repo_root, bindings_override)
    kt_gen = kt_path.read_text(encoding="utf-8")
    app_kt_gen = app_kt_path.read_text(encoding="utf-8") if app_kt_path is not None else ""
    codecs_kt_gen = codecs_kt_path.read_text(encoding="utf-8") if codecs_kt_path is not None else ""
    surf = parse_uniffi_surface(kt_gen, app_kt_gen, codecs_kt_gen)
    prod = load_kotlin_prod_files(repo_root)
    if not prod:
        return {}, ["no production Kotlin files found under multiplatform/"]
    effective_swift_roots = (
        [p for p in DEFAULT_SWIFT_ROOTS if (repo_root / p).exists()]
        if swift_roots is None
        else swift_roots
    )
    swift_prod = load_swift_prod_files(repo_root, effective_swift_roots) if effective_swift_roots else []
    if swift_roots and not swift_prod:
        return {}, ["no Swift source files found under --swift-roots"]

    all_methods: list[str] = []
    for owner, ctor in surf["constructors"]:  # type: ignore[union-attr]
        all_methods.append(f"{owner}.{ctor}")
    for owner, methods in sorted(surf["objects"].items()):  # type: ignore[union-attr]
        for snake, _ in methods:
            all_methods.append(f"{owner}.{snake}")
    for trait, methods in sorted(surf["callbacks"].items()):  # type: ignore[union-attr]
        for snake, _ in methods:
            all_methods.append(f"{trait}.{snake}")
    for _, snake in surf["top_funcs"]:  # type: ignore[union-attr]
        all_methods.append(f"top_level.{snake}")

    # Kotlin coverage
    prod_no_imports = [(p, strip_imports(t)) for p, t in prod]
    all_text = "\n".join(t for _, t in prod_no_imports)
    ffi_files = [(p, t, strip_imports(t)) for p, t in prod if "uniffi.mc1_ffi" in t]
    event_enums: set[str] = surf["event_enums"]  # type: ignore[assignment]
    event_text = "\n".join(
        strip_unit_event_branches(t, event_enums) if p.endswith(EXHAUSTIVE_ROUTERS) else t for p, t in prod_no_imports
    )

    kt_enum_aliases: dict[str, list[tuple[str, str]]] = {}
    kt_func_aliases: dict[str, list[tuple[str, str]]] = {}
    for _, raw in prod:
        body = strip_imports(raw)
        for am in re.finditer(r"^\s*import\s+uniffi\.\w+\.([A-Z]\w*)\s+as\s+([A-Z]\w*)\b", raw, re.M):
            kt_enum_aliases.setdefault(am.group(1), []).append((am.group(2), body))
        for am in re.finditer(r"^\s*import\s+uniffi\.mc1_ffi\.([a-z]\w*)\s+as\s+(\w+)\b", raw, re.M):
            kt_func_aliases.setdefault(am.group(1), []).append((am.group(2), body))

    def _kt_command_wired(cmd: str) -> bool:
        if re.search(rf"\b{re.escape(cmd)}\b", all_text):
            return True
        ename, vname = cmd.split(".", 1)
        return any(
            re.search(rf"\b{re.escape(alias)}\.{re.escape(vname)}\b", body)
            for alias, body in kt_enum_aliases.get(ename, ())
        )

    kt_commands = {c for c in surf["commands"] if _kt_command_wired(c)}  # type: ignore[union-attr]
    kt_events = {e for e in surf["event_leaves"] if re.search(rf"\b{re.escape(e)}\b", event_text)}  # type: ignore[union-attr]
    kt_mutations = {
        m
        for ename, m in surf["mutation_pairs"]  # type: ignore[union-attr]
        if re.search(rf"\b{re.escape(ename)}\.{re.escape(m)}\b", all_text)
    }
    kt_methods: set[str] = set()

    for owner, ctor in surf["constructors"]:  # type: ignore[union-attr]
        pat = rf"\b{re.escape(owner)}\s*\(" if ctor == "new" else rf"\b{re.escape(owner)}\.{re.escape(snake_to_camel(ctor))}\s*\("
        if any(re.search(pat, body) for _, _, body in ffi_files):
            kt_methods.add(f"{owner}.{ctor}")

    for owner, methods in sorted(surf["objects"].items()):  # type: ignore[union-attr]
        scoped = "\n".join(
            t for _, t in prod_no_imports if (RUNTIME_SCOPE_RE.search(t) if owner == "Mc1Runtime" else re.search(rf"\b{re.escape(owner)}\b", t))
        )
        for snake, camel in methods:
            if re.search(rf"(?:\.|::){re.escape(camel)}\s*\(|::{re.escape(camel)}\b", scoped):
                kt_methods.add(f"{owner}.{snake}")

    for trait, methods in sorted(surf["callbacks"].items()):  # type: ignore[union-attr]
        impl_texts = [body for _, _, body in ffi_files if re.search(rf":\s*{re.escape(trait)}\b", body)]
        for snake, camel in methods:
            if any(re.search(rf"\boverride\s+(?:suspend\s+)?fun\s+{re.escape(camel)}\s*\(", body) for body in impl_texts):
                kt_methods.add(f"{trait}.{snake}")

    for camel, snake in surf["top_funcs"]:  # type: ignore[union-attr]
        imp_re = re.compile(rf"import\s+uniffi\.mc1_ffi\.(?:{re.escape(camel)}\b(?!\s+as\b)|\*)")
        qual_re = re.compile(rf"\buniffi\.mc1_ffi\.{re.escape(camel)}\s*\(")
        call_re = re.compile(rf"\b{re.escape(camel)}\s*\(|::{re.escape(camel)}\b")
        aliased = any(
            re.search(rf"\b{re.escape(alias)}\s*\(|::{re.escape(alias)}\b", body)
            for alias, body in kt_func_aliases.get(camel, ())
        )
        if aliased or any((imp_re.search(raw) and call_re.search(body)) or qual_re.search(body) for _, raw, body in ffi_files):
            kt_methods.add(f"top_level.{snake}")

    allow_file = repo_root / ALLOWLIST_PATH
    allow = json.loads(allow_file.read_text(encoding="utf-8")) if allow_file.is_file() else {}

    errors = (
        check_category("kotlin", "command", surf["commands"], kt_commands, _merged_allowlist(allow, "kotlin", "unwired_commands"))  # type: ignore[arg-type]
        + check_category("kotlin", "event", surf["event_leaves"], kt_events, _merged_allowlist(allow, "kotlin", "unwired_events"))  # type: ignore[arg-type]
        + check_category("kotlin", "mutation", surf["mutations"], kt_mutations, _merged_allowlist(allow, "kotlin", "unwired_mutations"))  # type: ignore[arg-type]
        + check_category("kotlin", "method", all_methods, kt_methods, _merged_allowlist(allow, "kotlin", "unwired_methods"))
    )
    unwired: dict[str, dict[str, list[str]]] = {
        "kotlin": {
            "unwired_commands": [c for c in surf["commands"] if c not in kt_commands],  # type: ignore[union-attr]
            "unwired_events": [e for e in surf["event_leaves"] if e not in kt_events],  # type: ignore[union-attr]
            "unwired_mutations": [m for m in surf["mutations"] if m not in kt_mutations],  # type: ignore[union-attr]
            "unwired_methods": [m for m in all_methods if m not in kt_methods],
        }
    }

    # Swift coverage (independent of Kotlin)
    if swift_prod:
        swift_no_imports = [(p, strip_imports(t)) for p, t in swift_prod]
        swift_all_text = "\n".join(t for _, t in swift_no_imports)
        swift_ffi_files = [(p, t, strip_imports(t)) for p, t in swift_prod if _SWIFT_FFI_REF_RE.search(t)]
        swift_ffi_text = "\n".join(body for _, _, body in swift_ffi_files)
        swift_event_no_imports = [
            (p, strip_swift_noop_event_branches(t) if p.endswith(SWIFT_EXHAUSTIVE_ROUTERS) else t)
            for p, t in swift_no_imports
        ]
        swift_event_all = "\n".join(t for _, t in swift_event_no_imports)
        enum_methods: dict[str, set[tuple[str, str]]] = surf["enum_methods"]  # type: ignore[assignment]
        enum_return_fns: dict[str, set[str]] = surf["enum_return_fns"]  # type: ignore[assignment]
        enum_fields: dict[str, set[tuple[str, str, str]]] = surf["enum_fields"]  # type: ignore[assignment]
        swift_wrappers = _collect_swift_enum_wrappers(swift_ffi_text)

        sw_commands = {
            c for c in surf["commands"]  # type: ignore[union-attr]
            if _swift_command_wired(
                *c.split(".", 1),
                swift_no_imports,
                swift_all_text,
                swift_ffi_files,
                swift_ffi_text,
                enum_methods,
                enum_return_fns,
                enum_fields,
                swift_wrappers,
            )
        }
        sw_events = {
            e for e in surf["event_leaves"]  # type: ignore[union-attr]
            if _swift_variant_wired(*e.split(".", 1), swift_event_no_imports, swift_event_all, is_event=True)
        }
        sw_mutations = {
            m
            for ename, m in surf["mutation_pairs"]  # type: ignore[union-attr]
            if _swift_command_wired(
                ename,
                m,
                swift_no_imports,
                swift_all_text,
                swift_ffi_files,
                swift_ffi_text,
                enum_methods,
                enum_return_fns,
                enum_fields,
                swift_wrappers,
            )
        }
        sw_methods: set[str] = set()

        for owner, ctor in surf["constructors"]:  # type: ignore[union-attr]
            pat = rf"\b{re.escape(owner)}\s*\(" if ctor == "new" else rf"\b{re.escape(owner)}\.{re.escape(snake_to_camel(ctor))}\s*\("
            if any(re.search(pat, body) for _, _, body in swift_ffi_files):
                sw_methods.add(f"{owner}.{ctor}")

        for owner, methods in sorted(surf["objects"].items()):  # type: ignore[union-attr]
            swift_scoped = "\n".join(
                t for _, t in swift_no_imports if (RUNTIME_SCOPE_RE.search(t) if owner == "Mc1Runtime" else re.search(rf"\b{re.escape(owner)}\b", t))
            )
            for snake, camel in methods:
                if swift_scoped and re.search(rf"\.{re.escape(camel)}\s*\(", swift_scoped):
                    sw_methods.add(f"{owner}.{snake}")

        for trait, methods in sorted(surf["callbacks"].items()):  # type: ignore[union-attr]
            swift_impl_re = re.compile(rf"\b(?:class|struct|actor|enum|extension)\s+\w+[^{{]*:\s*[^{{]*\b{re.escape(trait)}\b")
            swift_impl_texts = [body for _, _, body in swift_ffi_files if swift_impl_re.search(body)]
            for snake, camel in methods:
                if any(re.search(rf"\bfunc\s+{re.escape(camel)}\s*\(", body) for body in swift_impl_texts):
                    sw_methods.add(f"{trait}.{snake}")

        for camel, snake in surf["top_funcs"]:  # type: ignore[union-attr]
            swift_call_re = re.compile(rf"\b{re.escape(camel)}\s*\(")
            if any(swift_call_re.search(body) for _, _, body in swift_ffi_files):
                sw_methods.add(f"top_level.{snake}")

        errors += (
            check_category("swift", "command", surf["commands"], sw_commands, _merged_allowlist(allow, "swift", "unwired_commands"))  # type: ignore[arg-type]
            + check_category("swift", "event", surf["event_leaves"], sw_events, _merged_allowlist(allow, "swift", "unwired_events"))  # type: ignore[arg-type]
            + check_category("swift", "mutation", surf["mutations"], sw_mutations, _merged_allowlist(allow, "swift", "unwired_mutations"))  # type: ignore[arg-type]
            + check_category("swift", "method", all_methods, sw_methods, _merged_allowlist(allow, "swift", "unwired_methods"))
        )
        unwired["swift"] = {
            "unwired_commands": [c for c in surf["commands"] if c not in sw_commands],  # type: ignore[union-attr]
            "unwired_events": [e for e in surf["event_leaves"] if e not in sw_events],  # type: ignore[union-attr]
            "unwired_mutations": [m for m in surf["mutations"] if m not in sw_mutations],  # type: ignore[union-attr]
            "unwired_methods": [m for m in all_methods if m not in sw_methods],
        }

    errors += check_uniffi_export_underscore_params(repo_root)
    errors += check_swift_rust_bridge_empty_catches(repo_root)
    return unwired, errors


def _strip_rust_comments_and_strings(src: str) -> str:
    def _repl(m: re.Match[str]) -> str:
        text = m.group(0)
        lines = "\n" * text.count("\n")
        return f'""{lines}' if text.startswith(('"', "r")) else lines

    return _RUST_COMMENT_OR_STR_RE.sub(_repl, src)


def _find_matching_delim(src: str, open_idx: int, open_ch: str, close_ch: str) -> int | None:
    depth = 0
    for idx in range(open_idx, len(src)):
        ch = src[idx]
        if ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return idx
    return None


def _split_top_level_commas(text: str) -> list[str]:
    parts: list[str] = []
    depth = 0
    start = 0
    for idx, ch in enumerate(text):
        if ch in "([{<":
            depth += 1
        elif ch in ")]}>" and depth > 0:
            depth -= 1
        elif ch == "," and depth == 0:
            parts.append(text[start:idx])
            start = idx + 1
    parts.append(text[start:])
    return parts


def _extract_leading_underscore_params(fn_name: str, params_src: str) -> list[tuple[str, str]]:
    hits: list[tuple[str, str]] = []
    for raw_param in _split_top_level_commas(params_src):
        param = raw_param.strip()
        if not param or ":" not in param:
            continue
        name_part = param.split(":", 1)[0].strip()
        name_part = re.sub(r"^(?:#\[[^\]]*\]\s*)+", "", name_part).strip()
        name_part = re.sub(r"^mut\s+", "", name_part).strip()
        if re.match(r"^_[a-z][A-Za-z0-9_]*$", name_part):
            hits.append((fn_name, name_part))
    return hits


def check_uniffi_export_underscore_params(repo_root: Path) -> list[str]:
    ffi_src = repo_root / RUST_FFI_SRC_DIR
    if not ffi_src.is_dir():
        return []
    seen_allowlisted: set[tuple[str, str]] = set()
    errs: list[str] = []
    for rs in sorted(ffi_src.rglob("*.rs")):
        rel = rs.relative_to(repo_root).as_posix()
        src = _strip_rust_comments_and_strings(rs.read_text(encoding="utf-8", errors="ignore"))
        for em in _UNIFFI_EXPORT_RE.finditer(src):
            pos = em.end()
            while True:
                ws = re.match(r"\s+", src[pos:])
                if ws:
                    pos += ws.end()
                if src[pos : pos + 2] == "#[":
                    end_attr = _find_matching_delim(src, pos + 1, "[", "]")
                    if end_attr is None:
                        break
                    pos = end_attr + 1
                    continue
                break
            fn_m = _RUST_FN_HEADER_RE.match(src, pos)
            if fn_m:
                end_paren = _find_matching_delim(src, fn_m.end() - 1, "(", ")")
                if end_paren is not None:
                    line = src[: fn_m.start()].count("\n") + 1
                    for fn_name, param_name in _extract_leading_underscore_params(
                        fn_m.group(1), src[fn_m.end() : end_paren]
                    ):
                        key = (fn_name, param_name)
                        if key in TEMPORARY_UNDERSCORE_PARAM_ALLOWLIST:
                            seen_allowlisted.add(key)
                        else:
                            errs.append(
                                f"[rust] {rel}:{line}: #[uniffi::export] fn `{fn_name}` has ignored leading-underscore parameter `{param_name}`"
                            )
                continue
            block_m = re.match(r"(?:pub(?:\([^)]*\))?\s+)?(?:impl|trait)\b[^{]*\{", src[pos:])
            if block_m:
                open_brace = pos + block_m.end() - 1
                close_brace = _find_matching_delim(src, open_brace, "{", "}")
                if close_brace is None:
                    continue
                is_trait = re.match(r"(?:pub(?:\([^)]*\))?\s+)?trait\b", src[pos:]) is not None
                block_body = src[open_brace + 1 : close_brace]
                scan_re = (
                    _RUST_FN_HEADER_RE
                    if is_trait
                    else re.compile(r"\bpub\s+(?:async\s+)?fn\s+(\w+)\s*\(")
                )
                for m in scan_re.finditer(block_body):
                    abs_open = open_brace + 1 + m.end() - 1
                    end_paren = _find_matching_delim(src, abs_open, "(", ")")
                    if end_paren is None:
                        continue
                    line = src[: open_brace + 1 + m.start()].count("\n") + 1
                    for fn_name, param_name in _extract_leading_underscore_params(
                        m.group(1), src[abs_open + 1 : end_paren]
                    ):
                        key = (fn_name, param_name)
                        if key in TEMPORARY_UNDERSCORE_PARAM_ALLOWLIST:
                            seen_allowlisted.add(key)
                        else:
                            errs.append(
                                f"[rust] {rel}:{line}: #[uniffi::export] fn `{fn_name}` has ignored leading-underscore parameter `{param_name}`"
                            )
    for key in sorted(TEMPORARY_UNDERSCORE_PARAM_ALLOWLIST - seen_allowlisted):
        errs.append(
            f"[rust] stale TEMPORARY_UNDERSCORE_PARAM_ALLOWLIST entry: {key[0]}({key[1]}) no longer exists — remove it"
        )
    return errs


def check_swift_rust_bridge_empty_catches(repo_root: Path) -> list[str]:
    bridge_dir = repo_root / SWIFT_RUST_BRIDGE_DIR
    if not bridge_dir.is_dir():
        return []
    seen_allowlisted: set[tuple[str, str]] = set()
    errs: list[str] = []
    for sw in sorted(bridge_dir.rglob("*.swift")):
        rel = sw.relative_to(repo_root).as_posix()
        src = strip_comments(sw.read_text(encoding="utf-8", errors="ignore"))
        for m in _SWIFT_EMPTY_CATCH_RE.finditer(src):
            line = src[: m.start()].count("\n") + 1
            snippet = " ".join(m.group(0).split())
            key = (rel, snippet)
            if key in TEMPORARY_EMPTY_CATCH_ALLOWLIST:
                seen_allowlisted.add(key)
            else:
                errs.append(
                    f"[swift] {rel}:{line}: empty `{snippet}` swallows errors silently under {SWIFT_RUST_BRIDGE_DIR.as_posix()}/"
                )
    for key in sorted(TEMPORARY_EMPTY_CATCH_ALLOWLIST - seen_allowlisted):
        errs.append(
            f"[swift] stale TEMPORARY_EMPTY_CATCH_ALLOWLIST entry: {key[0]} ({key[1]}) no longer exists — remove it"
        )
    return errs


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO_ROOT, help="Repository root directory.")
    parser.add_argument("--bindings", type=Path, default=None, help="Pre-generated mc1_ffi.kt path.")
    parser.add_argument(
        "--swift-roots",
        nargs="+",
        type=Path,
        default=list(DEFAULT_SWIFT_ROOTS),
        help="Swift source root directories or files to scan alongside Kotlin (defaults to MC1/, MC1Widgets/, MC1Services/Sources/MC1Services/, and MC1Services/Sources/MC1LegacyMigration/).",
    )
    parser.add_argument("--dump-unwired", action="store_true", help="Print unwired FFI symbols as JSON.")
    args = parser.parse_args(argv)
    unwired, errors = inspect_wiring(args.root.resolve(), args.bindings, args.swift_roots)
    if args.dump_unwired:
        print(json.dumps(unwired, indent=2))
        return 0
    if errors:
        for err in errors:
            print(f"FAIL [ffi-wiring] {err}", file=sys.stderr)
        print(f"check-ffi-wiring: {len(errors)} issue(s) found", file=sys.stderr)
        return 1
    print("check-ffi-wiring: ok")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
