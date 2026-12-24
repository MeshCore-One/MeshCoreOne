#!/usr/bin/env python3
"""Compile Material Symbols SVG XML into Android XML vector drawables in :core:resources.

App chrome uses Material Symbols (FILL 0 outlined / FILL 1 filled) exported as standard
Android vector drawables (`ic_sym_<group>_<snake_name>.xml`) referenced by AppIcons.

Usage (from multiplatform/):
    python3 multiplatform-scripts/generate-material-symbols.py
    python3 multiplatform-scripts/generate-material-symbols.py --check-unused
"""

from __future__ import annotations

import argparse
import re
import ssl
import sys
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DRAWABLE_DIR = ROOT / "core/resources/src/main/res/drawable"
BASE = "https://fonts.gstatic.com/s/i/short-term/release/materialsymbolsoutlined"
USER_AGENT = "MeshCoreOne-material-symbols-generator/2.0"

# (Kotlin property, Google symbol name, force auto-mirror)
FILLED: list[tuple[str, str, bool]] = [
    ("AccessTime", "access_time", False),
    ("AccountCircle", "account_circle", False),
    ("Add", "add", False),
    ("AddCircle", "add_circle", False),
    ("AlternateEmail", "alternate_email", False),
    ("Archive", "archive", False),
    ("BatteryFull", "battery_full", False),
    ("Block", "block", False),
    ("Bluetooth", "bluetooth", False),
    ("Bolt", "bolt", False),
    ("Bookmark", "bookmark", False),
    ("BrokenImage", "broken_image", False),
    ("Brush", "brush", False),
    ("BugReport", "bug_report", False),
    ("Build", "build", False),
    ("Business", "business", False),
    ("CalendarMonth", "calendar_month", False),
    ("CellTower", "cell_tower", False),
    ("Check", "check", False),
    ("CheckCircle", "check_circle", False),
    ("Circle", "circle", False),
    ("Clear", "clear", False),
    ("Close", "close", False),
    ("CloudDownload", "cloud_download", False),
    ("Code", "code", False),
    ("ContentCopy", "content_copy", False),
    ("ContentPaste", "content_paste", False),
    ("Delete", "delete", False),
    ("DoNotTouch", "do_not_touch", False),
    ("Edit", "edit", False),
    ("Error", "error", False),
    ("ExpandMore", "expand_more", False),
    ("Favorite", "favorite", False),
    ("Feedback", "feedback", False),
    ("FilterList", "filter_list", False),
    ("Forum", "forum", False),
    ("FormatColorFill", "format_color_fill", False),
    ("FormatQuote", "format_quote", False),
    ("FrontHand", "front_hand", False),
    ("GraphicEq", "graphic_eq", False),
    ("GridOff", "grid_off", False),
    ("GridOn", "grid_on", False),
    ("Group", "group", False),
    ("GroupOff", "group_off", False),
    ("Groups", "groups", False),
    ("Hearing", "hearing", False),
    ("HighlightOff", "highlight_off", False),
    ("History", "history", False),
    ("ImageNotSupported", "image_not_supported", False),
    ("Info", "info", False),
    ("InkEraser", "ink_eraser", False),
    ("Key", "key", False),
    ("KeyboardArrowDown", "keyboard_arrow_down", False),
    ("KeyboardArrowUp", "keyboard_arrow_up", False),
    ("KeyboardHide", "keyboard_hide", False),
    ("Layers", "layers", False),
    ("Link", "link", False),
    ("LinkOff", "link_off", False),
    ("LocationOn", "location_on", False),
    ("Lock", "lock", False),
    ("LockOpen", "lock_open_right", False),
    ("LooksOne", "looks_one", False),
    ("Map", "map", False),
    ("MeetingRoom", "meeting_room", False),
    ("Memory", "memory", False),
    ("MoreVert", "more_vert", False),
    ("MyLocation", "my_location", False),
    ("NoAccounts", "no_accounts", False),
    ("Notifications", "notifications", False),
    ("NotificationsOff", "notifications_off", False),
    ("Palette", "palette", False),
    ("Pause", "pause", False),
    ("Person", "person", False),
    ("PersonAdd", "person_add", False),
    ("PersonOff", "person_off", False),
    ("Place", "place", False),
    ("PlayArrow", "play_arrow", False),
    ("Public", "public", False),
    ("PushPin", "keep", False),
    ("QrCodeScanner", "qr_code_scanner", False),
    ("RecordVoiceOver", "record_voice_over", False),
    ("Refresh", "refresh", False),
    ("Remove", "remove", False),
    ("Repeat", "repeat", False),
    ("Route", "route", False),
    ("Search", "search", False),
    ("Sensors", "sensors", False),
    ("SensorsOff", "sensors_off", False),
    ("SentimentSatisfied", "sentiment_satisfied", False),
    ("Settings", "settings", False),
    ("Share", "share", False),
    ("Shield", "shield", False),
    ("Smartphone", "smartphone", False),
    ("Star", "star", False),
    ("StarSlash", "star", False),
    ("StopCircle", "stop_circle", False),
    ("Storage", "storage", False),
    ("Straighten", "straighten", False),
    ("Sync", "sync", False),
    ("Tag", "tag", False),
    ("Terminal", "terminal", False),
    ("Timeline", "timeline", False),
    ("Translate", "translate", False),
    ("Visibility", "visibility", False),
    ("VisibilityOff", "visibility_off", False),
    ("Warning", "warning", False),
    ("Wifi", "wifi", False),
    ("WifiTethering", "wifi_tethering", False),
]

FILLED_AUTO: list[tuple[str, str, bool]] = [
    ("ArrowBack", "arrow_back", True),
    ("Chat", "chat", True),
    ("ChevronRight", "chevron_right", True),
    ("KeyboardArrowLeft", "keyboard_arrow_left", True),
    ("KeyboardArrowRight", "keyboard_arrow_right", True),
    ("KeyboardTab", "keyboard_tab", True),
    ("ListAlt", "list_alt", True),
    ("Redo", "redo", True),
    ("Reply", "reply", True),
    ("Send", "send", True),
    ("ShowChart", "show_chart", True),
    ("Sort", "sort", True),
    ("Undo", "undo", True),
]

OUTLINED: list[tuple[str, str, bool]] = [
    ("AddCircle", "add_circle", False),
    ("Build", "build", False),
    ("CellTower", "cell_tower", False),
    ("Favorite", "favorite", False),
    ("Map", "map", False),
    ("Settings", "settings", False),
    ("Star", "star", False),
]

OUTLINED_AUTO: list[tuple[str, str, bool]] = [
    ("Chat", "chat", True),
]

BUILTIN_FALLBACKS: dict[str, "SymbolXml"] = {
    "Filled.PushPin": None,  # populated below
    "Filled.StarSlash": None,
}


@dataclass(frozen=True)
class SymbolXml:
    path_data: str
    viewport: float
    auto_mirror: bool
    even_odd: bool = False


BUILTIN_FALLBACKS["Filled.PushPin"] = SymbolXml(
    path_data=(
        "M640,360L640,160L680,160L680,80L280,80L280,160L320,160L320,360"
        "C320,426.4 266.4,480 200,480L200,560L440,560L440,840L520,840L520,560"
        "L760,560L760,480C693.6,480 640,426.4 640,360Z"
    ),
    viewport=960.0,
    auto_mirror=False,
    even_odd=False,
)

BUILTIN_FALLBACKS["Filled.StarSlash"] = SymbolXml(
    path_data=(
        "M480,690.8L727.2,840L661.6,558.8L880,369.6L592.4,345.2L480,80"
        "L367.6,345.2L80,369.6L298.4,558.8L232.8,840Z"
        "M191.2,831.2L831.2,191.2L768.8,128.8L128.8,768.8Z"
    ),
    viewport=960.0,
    auto_mirror=False,
    even_odd=True,
)

PATH_ATTR = re.compile(r'android:pathData="([^"]+)"')
VIEWPORT_ATTR = re.compile(r'android:viewportWidth="([^"]+)"')
AUTO_MIRROR_ATTR = re.compile(r'android:autoMirrored="true"')


def fetch(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    context = ssl.create_default_context()
    with urllib.request.urlopen(request, context=context, timeout=30) as response:
        return response.read().decode("utf-8")


def download(
    symbol: str,
    filled: bool,
    cache_name: str,
    svg_cache_dir: Path | None = None,
) -> SymbolXml:
    if cache_name == "Filled.StarSlash":
        return BUILTIN_FALLBACKS["Filled.StarSlash"]
    variant = "fill1" if filled else "default"
    url = f"{BASE}/{symbol}/{variant}/24px.xml"
    cache_file = svg_cache_dir / f"{cache_name}.xml" if svg_cache_dir else None
    if cache_file is not None and cache_file.is_file():
        xml = cache_file.read_text(encoding="utf-8")
    else:
        try:
            xml = fetch(url)
        except urllib.error.HTTPError as error:
            if cache_name in BUILTIN_FALLBACKS:
                return BUILTIN_FALLBACKS[cache_name]
            raise SystemExit(f"failed to download {url}: HTTP {error.code}") from error
        if cache_file is not None:
            cache_file.parent.mkdir(parents=True, exist_ok=True)
            cache_file.write_text(xml, encoding="utf-8")
    paths = PATH_ATTR.findall(xml)
    if not paths:
        raise SystemExit(f"no pathData in {url}")
    viewport_match = VIEWPORT_ATTR.search(xml)
    viewport = float(viewport_match.group(1)) if viewport_match else 960.0
    return SymbolXml(
        path_data="".join(paths),
        viewport=viewport,
        auto_mirror=bool(AUTO_MIRROR_ATTR.search(xml)),
    )


def camel_to_snake(name: str) -> str:
    return re.sub(r"(?<!^)(?=[A-Z])", "_", name).lower()


def drawable_resource_name(group_prefix: str, kotlin_name: str) -> str:
    return f"ic_sym_{group_prefix}_{camel_to_snake(kotlin_name)}"


def emit_drawable_xml(xml: SymbolXml, force_auto: bool) -> str:
    viewport = int(xml.viewport) if float(xml.viewport).is_integer() else xml.viewport
    auto_attr = '\n    android:autoMirrored="true"' if (xml.auto_mirror or force_auto) else ""
    fill_attr = '\n        android:fillType="evenOdd"' if xml.even_odd else ""
    return (
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    android:width="24dp"\n'
        '    android:height="24dp"\n'
        f'    android:viewportWidth="{viewport}"\n'
        f'    android:viewportHeight="{viewport}"{auto_attr}>\n'
        '    <path\n'
        '        android:fillColor="@android:color/white"'
        f'{fill_attr}\n'
        f'        android:pathData="{xml.path_data}" />\n'
        '</vector>\n'
    )


def write_group(
    group_prefix: str,
    title: str,
    entries: list[tuple[str, str, bool]],
    filled: bool,
    cache_prefix: str,
    svg_cache_dir: Path | None = None,
    only_symbols: set[str] | None = None,
) -> int:
    prefix = f"{cache_prefix}{title}"
    written = 0
    for kotlin_name, symbol, force_auto in entries:
        res_name = drawable_resource_name(group_prefix, kotlin_name)
        if only_symbols is not None and not (
            kotlin_name in only_symbols or symbol in only_symbols or res_name in only_symbols
        ):
            continue
        cache_name = f"{prefix}.{kotlin_name}"
        xml = download(symbol, filled=filled, cache_name=cache_name, svg_cache_dir=svg_cache_dir)
        print(f"  {res_name}.xml <- {symbol} ({'fill1' if filled else 'outlined'})", flush=True)
        (DRAWABLE_DIR / f"{res_name}.xml").write_text(
            emit_drawable_xml(xml, force_auto),
            encoding="utf-8",
        )
        written += 1
    return written


def check_unused_symbols(root: Path = ROOT) -> list[str]:
    expected_drawables: set[str] = set()
    duplicates: list[str] = []
    groups = (
        ("filled", FILLED),
        ("outlined", OUTLINED),
        ("filled_auto", FILLED_AUTO),
        ("outlined_auto", OUTLINED_AUTO),
    )
    for prefix, entries in groups:
        for kotlin_name, _, _ in entries:
            res_name = drawable_resource_name(prefix, kotlin_name)
            if res_name in expected_drawables:
                duplicates.append(res_name)
            expected_drawables.add(res_name)

    drawable_dir = root / "core/resources/src/main/res/drawable"
    on_disk = {p.stem for p in drawable_dir.glob("ic_sym_*.xml")} if drawable_dir.is_dir() else set()

    app_icons_path = (root / "core/ui/src/main/kotlin/one/meshcore/ui/icons/AppIcons.kt").resolve()
    app_icon_props: dict[str, str] = {}
    app_icons_fn_body = ""
    if app_icons_path.is_file():
        app_icons_text = app_icons_path.read_text(encoding="utf-8")
        for prop_name, res_name in re.findall(
            r"val\s+(\w+)(?:\s*:\s*Int)?\s*(?:get\(\))?\s*=\s*R\.drawable\.(ic_sym_[a-z0-9_]+)",
            app_icons_text,
        ):
            app_icon_props[prop_name] = res_name
        fn_idx = app_icons_text.find("fun ")
        if fn_idx >= 0:
            app_icons_fn_body = app_icons_text[fn_idx:]

    used: set[str] = set()
    used_app_icon_props: set[str] = set()
    kt_ref_re = re.compile(r"\bR\.drawable\.(ic_sym_[a-z0-9_]+)\b")
    app_icon_ref_re = re.compile(r"\bAppIcons\.(\w+)\b")
    xml_ref_re = re.compile(r"@drawable/(ic_sym_[a-z0-9_]+)\b")
    for folder in ("core", "feature", "app-shell", "androidApp"):
        base = root / folder
        if not base.is_dir():
            continue
        for kt in base.rglob("*.kt"):
            if "/build/" in kt.as_posix():
                continue
            if kt.resolve() == app_icons_path:
                continue
            text = kt.read_text(encoding="utf-8")
            used.update(kt_ref_re.findall(text))
            used_app_icon_props.update(app_icon_ref_re.findall(text))
        res_dir = base / "src/main/res"
        if res_dir.is_dir():
            for xml_path in res_dir.rglob("*.xml"):
                if "/build/" in xml_path.as_posix():
                    continue
                used.update(xml_ref_re.findall(xml_path.read_text(encoding="utf-8")))

    # Count AppIcons properties referenced via AppIcons helper functions (e.g., forTab) or direct callers.
    unused_app_icon_props: list[str] = []
    for prop_name, res_name in sorted(app_icon_props.items()):
        referenced_internally = bool(app_icons_fn_body and re.search(rf"\b{re.escape(prop_name)}\b", app_icons_fn_body))
        if prop_name in used_app_icon_props or referenced_internally:
            used.add(res_name)
        else:
            unused_app_icon_props.append(prop_name)

    errors: list[str] = []
    for dup in sorted(duplicates):
        errors.append(f"Duplicate drawable symbol entry: {dup}")
    for missing_file in sorted(expected_drawables - on_disk):
        errors.append(f"Missing drawable file for generator entry: {missing_file}.xml")
    for extra_file in sorted(on_disk - expected_drawables):
        errors.append(f"Orphan drawable file not in generator: {extra_file}.xml")
    for unused_prop in unused_app_icon_props:
        errors.append(f"Unused AppIcons property: AppIcons.{unused_prop}")
    for unused in sorted(expected_drawables - used):
        errors.append(f"Unused drawable symbol: {unused}")
    for missing in sorted(used - expected_drawables):
        errors.append(f"Referenced drawable symbol missing from generator: {missing}")
    return errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--check-unused",
        action="store_true",
        help="Verify offline that every Material Symbols drawable matches generator and is referenced.",
    )
    parser.add_argument(
        "--svg-cache-dir",
        type=Path,
        default=None,
        help="Optional directory for caching downloaded Material Symbols 24px XML files.",
    )
    parser.add_argument(
        "--symbol",
        action="append",
        default=None,
        help="Regenerate only the named symbol(s) (Kotlin name, Google symbol name, or ic_sym_* stem).",
    )
    args = parser.parse_args(argv)

    if args.check_unused:
        errors = check_unused_symbols()
        if errors:
            for err in errors:
                print(err, file=sys.stderr)
            return 1
        print("MaterialSymbols check OK: all drawables present, referenced, and unique.")
        return 0

    only_symbols = set(args.symbol) if args.symbol else None
    print("Generating Android XML vector drawables from Material Symbols…", flush=True)
    DRAWABLE_DIR.mkdir(parents=True, exist_ok=True)
    total = 0
    total += write_group(
        "filled", "Filled", FILLED, filled=True, cache_prefix="", svg_cache_dir=args.svg_cache_dir, only_symbols=only_symbols
    )
    total += write_group(
        "outlined", "Outlined", OUTLINED, filled=False, cache_prefix="", svg_cache_dir=args.svg_cache_dir, only_symbols=only_symbols
    )
    total += write_group(
        "filled_auto",
        "Filled",
        FILLED_AUTO,
        filled=True,
        cache_prefix="AutoMirrored.",
        svg_cache_dir=args.svg_cache_dir,
        only_symbols=only_symbols,
    )
    total += write_group(
        "outlined_auto",
        "Outlined",
        OUTLINED_AUTO,
        filled=False,
        cache_prefix="AutoMirrored.",
        svg_cache_dir=args.svg_cache_dir,
        only_symbols=only_symbols,
    )
    if only_symbols is not None and total == 0:
        raise SystemExit(f"no Material Symbols entries matched --symbol {sorted(only_symbols)}")
    print(f"Wrote {total} vector drawables to {DRAWABLE_DIR.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
