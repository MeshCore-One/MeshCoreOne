#!/usr/bin/env python3
"""Verify compiled UniFFI exports (methods, callbacks, enums) are wired in Kotlin or allowlisted."""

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
EXHAUSTIVE_ROUTERS = (
    "multiplatform/core/services/src/main/kotlin/one/meshcore/rust/RustHostServices.kt",
    "multiplatform/core/services/src/main/kotlin/one/meshcore/rust/bridge/RustEngineBridge.kt",
)
RUNTIME_SCOPE_RE = re.compile(
    r"\b(?:Mc1Runtime|RustRuntimeHost|"
    r"runBlockingIo|runBlockingWrite|runBlockingOn|runAsyncOp|"
    r"runCancellableIo|runCancellableOn|observeScope)\b"
)
_COMMENT_OR_STR_RE = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|//[^\n]*|/\*[\s\S]*?\*/')
_IMPORT_LINE_RE = re.compile(r"(?m)^\s*import\s+[^\n]*$")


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


def ensure_generated_bindings(repo_root: Path, bindings_override: Path | None) -> tuple[Path, Path | None]:
    if bindings_override is not None:
        kt_path = bindings_override.resolve()
        app_kt_path = kt_path.parents[1] / "mc1_app" / "mc1_app.kt"
        return kt_path, (app_kt_path if app_kt_path.is_file() else None)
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
    cdylib_mtime = cdylib.stat().st_mtime_ns
    if (
        not kt_path.is_file()
        or not app_kt_path.is_file()
        or kt_path.stat().st_mtime_ns < cdylib_mtime
        or app_kt_path.stat().st_mtime_ns < cdylib_mtime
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
    return kt_path, app_kt_path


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
                    vm = re.match(r"^\s*([A-Z][A-Z0-9_]*)\s*[,;]", ln)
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


def parse_uniffi_surface(kt_src: str, app_kt_src: str = "") -> dict[str, object]:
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
    all_enums = {**app_enums, **ffi_enums}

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
    mutations = [v for v, _ in ffi_enums.get("FfiStoreMutation", [])]
    commands = [
        f"{ename}.{vname}"
        for ename in sorted(ffi_enums)
        if ename not in event_enums and ename not in {"FfiStoreMutation", "FfiException"}
        for vname, _ in ffi_enums[ename]
    ]
    return {
        "objects": objects, "callbacks": callbacks, "constructors": constructors,
        "top_funcs": top_funcs, "event_leaves": event_leaves, "event_enums": event_enums,
        "mutations": mutations, "commands": commands,
    }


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


def check_category(label: str, all_items: list[str], wired: set[str], allow: dict[str, str]) -> list[str]:
    errs: list[str] = []
    item_set = set(all_items)
    for item in all_items:
        if item not in wired and not (isinstance(allow.get(item), str) and allow[item].strip()):
            errs.append(f"{item}: not wired in production Kotlin and not allowlisted")
    for item, reason in sorted(allow.items()):
        if item not in item_set:
            errs.append(f"allowlist stale {label}: {item} no longer exists")
        elif item in wired:
            errs.append(f"allowlist stale {label}: {item} is now wired in Kotlin — remove from allowlist")
        elif not isinstance(reason, str) or not reason.strip():
            errs.append(f"allowlist {label} {item}: empty reason")
    return errs


def inspect_wiring(repo_root: Path, bindings_override: Path | None = None) -> tuple[dict[str, list[str]], list[str]]:
    kt_path, app_kt_path = ensure_generated_bindings(repo_root, bindings_override)
    kt_gen = kt_path.read_text(encoding="utf-8")
    app_kt_gen = app_kt_path.read_text(encoding="utf-8") if app_kt_path is not None else ""
    surf = parse_uniffi_surface(kt_gen, app_kt_gen)
    prod = load_kotlin_prod_files(repo_root)
    if not prod:
        return {}, ["no production Kotlin files found under multiplatform/"]

    prod_no_imports = [(p, strip_imports(t)) for p, t in prod]
    all_text = "\n".join(t for _, t in prod_no_imports)
    ffi_files = [(p, t, strip_imports(t)) for p, t in prod if "uniffi.mc1_ffi" in t]
    event_enums: set[str] = surf["event_enums"]  # type: ignore[assignment]
    event_text = "\n".join(
        strip_unit_event_branches(t, event_enums) if p.endswith(EXHAUSTIVE_ROUTERS) else t for p, t in prod_no_imports
    )

    wired_commands = {c for c in surf["commands"] if re.search(rf"\b{re.escape(c)}\b", all_text)}  # type: ignore[union-attr]
    wired_events = {e for e in surf["event_leaves"] if re.search(rf"\b{re.escape(e)}\b", event_text)}  # type: ignore[union-attr]
    wired_mutations = {m for m in surf["mutations"] if re.search(rf"\bFfiStoreMutation\.{re.escape(m)}\b", all_text)}  # type: ignore[union-attr]

    all_methods: list[str] = []
    wired_methods: set[str] = set()

    for owner, ctor in surf["constructors"]:  # type: ignore[union-attr]
        key = f"{owner}.{ctor}"
        all_methods.append(key)
        pat = rf"\b{re.escape(owner)}\s*\(" if ctor == "new" else rf"\b{re.escape(owner)}\.{re.escape(snake_to_camel(ctor))}\s*\("
        if any(re.search(pat, body) for _, _, body in ffi_files):
            wired_methods.add(key)

    for owner, methods in sorted(surf["objects"].items()):  # type: ignore[union-attr]
        scoped = "\n".join(
            t for _, t in prod_no_imports if (RUNTIME_SCOPE_RE.search(t) if owner == "Mc1Runtime" else re.search(rf"\b{re.escape(owner)}\b", t))
        )
        for snake, camel in methods:
            key = f"{owner}.{snake}"
            all_methods.append(key)
            if re.search(rf"(?:\.|::){re.escape(camel)}\s*\(|::{re.escape(camel)}\b", scoped):
                wired_methods.add(key)

    for trait, methods in sorted(surf["callbacks"].items()):  # type: ignore[union-attr]
        impl_texts = [body for _, _, body in ffi_files if re.search(rf":\s*{re.escape(trait)}\b", body)]
        for snake, camel in methods:
            key = f"{trait}.{snake}"
            all_methods.append(key)
            if any(re.search(rf"\boverride\s+(?:suspend\s+)?fun\s+{re.escape(camel)}\s*\(", body) for body in impl_texts):
                wired_methods.add(key)

    for camel, snake in surf["top_funcs"]:  # type: ignore[union-attr]
        key = f"top_level.{snake}"
        all_methods.append(key)
        imp_re = re.compile(rf"import\s+uniffi\.mc1_ffi\.(?:{re.escape(camel)}\b|\*)")
        qual_re = re.compile(rf"\buniffi\.mc1_ffi\.{re.escape(camel)}\s*\(")
        call_re = re.compile(rf"\b{re.escape(camel)}\s*\(|::{re.escape(camel)}\b")
        if any((imp_re.search(raw) and call_re.search(body)) or qual_re.search(body) for _, raw, body in ffi_files):
            wired_methods.add(key)

    allow_file = repo_root / ALLOWLIST_PATH
    allow = json.loads(allow_file.read_text(encoding="utf-8")) if allow_file.is_file() else {}
    errors = (
        check_category("command", surf["commands"], wired_commands, allow.get("unwired_commands", {}))  # type: ignore[arg-type]
        + check_category("event", surf["event_leaves"], wired_events, allow.get("unwired_events", {}))  # type: ignore[arg-type]
        + check_category("mutation", surf["mutations"], wired_mutations, allow.get("unwired_mutations", {}))  # type: ignore[arg-type]
        + check_category("method", all_methods, wired_methods, allow.get("unwired_methods", {}))
    )
    unwired = {
        "unwired_commands": [c for c in surf["commands"] if c not in wired_commands],  # type: ignore[union-attr]
        "unwired_events": [e for e in surf["event_leaves"] if e not in wired_events],  # type: ignore[union-attr]
        "unwired_mutations": [m for m in surf["mutations"] if m not in wired_mutations],  # type: ignore[union-attr]
        "unwired_methods": [m for m in all_methods if m not in wired_methods],
    }
    return unwired, errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO_ROOT, help="Repository root directory.")
    parser.add_argument("--bindings", type=Path, default=None, help="Pre-generated mc1_ffi.kt path.")
    parser.add_argument("--dump-unwired", action="store_true", help="Print unwired FFI symbols as JSON.")
    args = parser.parse_args(argv)
    unwired, errors = inspect_wiring(args.root.resolve(), args.bindings)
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
