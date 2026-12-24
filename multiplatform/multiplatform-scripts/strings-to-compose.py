#!/usr/bin/env python3
"""Convert iOS .strings and .stringsdict localization into Android string resources.

Source of truth is the iOS app's `.strings` / `.stringsdict` families under
`MC1/Resources/Localization/<locale>.lproj/`. This script parses them and emits
Android resources (`core/resources/src/main/res/values[-<qualifier>]/strings.xml`).
A `.stringsdict` key replaces the always-`other` `.strings` row with a `<plurals>` block.
Generated files are checked in, mirroring how SwiftGen output is committed on the iOS side;
CI runs `check-parity.py` to catch drift.

Output is deterministic: families are processed in a fixed order, and keys keep their
source-file order within each family, so running twice produces byte-identical files.

--------------------------------------------------------------------------------------------
KEY-DERIVATION RULE  (parity checks depend on this being stable)
--------------------------------------------------------------------------------------------
Android string resource names must be valid, unique, lowercase identifiers. Each iOS key is
transformed as follows:

  1. The iOS key body is normalized:
       - dots replaced by underscores            (welcome.title      -> welcome_title)
       - camelCase boundaries split by underscore (getStarted         -> get_started)
                                                  (nodeCLIHelp        -> node_cli_help)
       - everything lowercased
       - any remaining non [a-z0-9_] replaced by underscore
       - runs of underscores collapsed, leading/trailing underscores stripped
  2. The lowercased family name (chats, contacts, localizable, map, onboarding, remotenodes,
     settings, tools, whatsnew) is prepended as `"<family>_"` UNLESS the normalized body already
     begins with that token. Most iOS keys are already namespaced by feature (e.g. "chats.foo",
     "settings.bar"), so this avoids redundant `chats_chats_...` names while still forcing a
     family prefix onto un-namespaced keys (e.g. Localizable's "common.ok" -> localizable_common_ok).
     The prefix guarantees cross-family uniqueness and that a name never equals a Kotlin keyword.

  Examples:  Onboarding "welcome.getStarted"  ->  onboarding_welcome_get_started
             Chats      "chats.blockSender"    ->  chats_block_sender   (no doubled prefix)
             Localizable "common.ok"           ->  localizable_common_ok

If two distinct iOS keys in the same family derive to the same name, the script errors out
rather than silently dropping a translation.

--------------------------------------------------------------------------------------------
FORMAT-SPECIFIER REMAP  (iOS/printf -> Java/Android)
--------------------------------------------------------------------------------------------
Each `%[argnum$][flags][width][.precision][length]conversion` token is rewritten:

  iOS            -> Android      note
  %@             -> %s           object -> string
  %1$@ %2$@ ...  -> %1$s %2$s    positional object -> string (index preserved)
  %d %i          -> %d           int
  %u             -> %d           unsigned int -> int (Java has no %u)
  %lld %llu %ld  -> %d           C length modifiers (l/ll/h/hh/z/j/t/q/L) are dropped
  %2$lld         -> %2$d         positional long -> int
  %f %.1f %.2f   -> %f %.1f      float; precision/width preserved as-is
  %x %X %o %e %g %c %s -> unchanged (already Java-compatible)
  %%             -> %            one literal percent. Android getString() does not treat %% as an escape,
                                 and iOS String(format:) already shows one %
  %@ %d %u %lld  -> %1$s %2$d …  bare %s and %d are numbered left to right. An existing n$ stays.

Positional (`n$`), flags, width, and precision are always preserved; only the C length
modifier is dropped and the conversion letter is normalized. Bare `%s` and `%d` with no
flags, width, or precision receive indexes so Android formatters can fill them. Do not mix a bare
specifier with an explicit index in one string: the bare counter starts at 1 on its own.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

# Android/CLDR quantity order. iOS stringsdict uses the same names (zero/one/two/few/many/other).
ANDROID_QUANTITIES = ("zero", "one", "two", "few", "many", "other")
_PLURAL_VAR_RE = re.compile(r"%(\d+\$)?#@(\w+)@")

# Fixed processing order -> deterministic output.
FAMILIES = [
    "Chats",
    "Contacts",
    "Localizable",
    "Map",
    "Onboarding",
    "RemoteNodes",
    "Settings",
    "Tools",
    "WhatsNew",
]

# iOS lproj name -> Android values qualifier ("" means the default `values`) and optional BCP-47 tag.
_LOCALES_CONFIG_FILE = Path(__file__).resolve().parents[1] / "config" / "locales.json"


def _load_locale_config(path: Path) -> tuple[dict[str, str], dict[str, str]]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    qualifiers: dict[str, str] = {}
    bcp47: dict[str, str] = {}
    for locale, entry in raw.items():
        if isinstance(entry, dict):
            qualifiers[locale] = str(entry["qualifier"])
            if entry.get("bcp47"):
                bcp47[locale] = str(entry["bcp47"])
        else:
            qualifiers[locale] = str(entry)
    return qualifiers, bcp47


LOCALE_QUALIFIER, LOCALE_BCP47 = _load_locale_config(_LOCALES_CONFIG_FILE)

_STRINGS_ESCAPES = {
    "n": "\n",
    "t": "\t",
    "r": "\r",
    '"': '"',
    "\\": "\\",
    "0": "\0",
}


class StringsParseError(RuntimeError):
    pass


def _decode_quoted(text: str, i: int, path: Path) -> tuple[str, int]:
    """Read a double-quoted string starting at text[i] == '"'; return (value, index_after)."""
    assert text[i] == '"'
    i += 1
    out: list[str] = []
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == "\\":
            if i + 1 >= n:
                raise StringsParseError(f"{path}: dangling escape at end of file")
            nxt = text[i + 1]
            if nxt in ("U", "u"):
                hex_digits = text[i + 2 : i + 6]
                if len(hex_digits) < 4 or any(c not in "0123456789abcdefABCDEF" for c in hex_digits):
                    raise StringsParseError(f"{path}: malformed unicode escape near \\{nxt}{hex_digits}")
                out.append(chr(int(hex_digits, 16)))
                i += 6
            else:
                out.append(_STRINGS_ESCAPES.get(nxt, nxt))
                i += 2
        elif ch == '"':
            return "".join(out), i + 1
        else:
            out.append(ch)
            i += 1
    raise StringsParseError(f"{path}: unterminated string literal")


def parse_strings(path: Path) -> list[tuple[str, str]]:
    """Parse a .strings file into an ordered list of (key, value) with escapes decoded."""
    text = path.read_text(encoding="utf-8")
    entries: list[tuple[str, str]] = []
    i, n = 0, len(text)
    while i < n:
        ch = text[i]
        if ch.isspace() or ch == ";":
            i += 1
        elif text.startswith("//", i):
            nl = text.find("\n", i)
            i = n if nl == -1 else nl + 1
        elif text.startswith("/*", i):
            end = text.find("*/", i + 2)
            if end == -1:
                raise StringsParseError(f"{path}: unterminated block comment")
            i = end + 2
        elif ch == '"':
            key, i = _decode_quoted(text, i, path)
            while i < n and text[i].isspace():
                i += 1
            if i >= n or text[i] != "=":
                raise StringsParseError(f"{path}: expected '=' after key {key!r}")
            i += 1
            while i < n and text[i].isspace():
                i += 1
            if i >= n or text[i] != '"':
                raise StringsParseError(f"{path}: expected quoted value after key {key!r}")
            value, i = _decode_quoted(text, i, path)
            entries.append((key, value))
        else:
            raise StringsParseError(f"{path}: unexpected character {ch!r} at offset {i}")
    return entries


class StringsdictParseError(RuntimeError):
    pass


def _plist_value(elem: ET.Element):
    if elem.tag == "dict":
        return _plist_dict(elem)
    if elem.tag == "string":
        return elem.text or ""
    if elem.tag == "integer":
        return int(elem.text or "0")
    if elem.tag == "true":
        return True
    if elem.tag == "false":
        return False
    return None


def _plist_dict(elem: ET.Element) -> dict:
    children = list(elem)
    result: dict = {}
    index = 0
    while index < len(children):
        child = children[index]
        if child.tag != "key":
            index += 1
            continue
        if index + 1 >= len(children):
            break
        result[child.text or ""] = _plist_value(children[index + 1])
        index += 2
    return result


def _plural_variable(
    localized_format: str, nested: dict, path: Path, ios_key: str
) -> tuple[str, str | None, str | None]:
    matches = list(_PLURAL_VAR_RE.finditer(localized_format or ""))
    if len(matches) > 1:
        raise StringsdictParseError(
            f"{path}: {ios_key!r} defines multiple plural variables ({len(matches)})"
        )
    if len(matches) == 1:
        arg_prefix = matches[0].group(1)
        argnum = arg_prefix[:-1] if arg_prefix else None
        return matches[0].group(2), matches[0].group(0), argnum
    for key, value in nested.items():
        if isinstance(value, dict) and value.get("NSStringFormatSpecTypeKey") == "NSStringPluralRuleType":
            return key, None, None
    return "", None, None


_TOKEN_OR_SPEC_RE = re.compile(
    r"(?:%(\d+\$)?#@\w+@)"
    r"|%(?:(\d+)\$)?([-+0#]*)(\d+)?(?:\.(\d+))?(hh|h|ll|l|L|q|j|z|t)?([@diufFeEgGxXoscaA%])"
)


def _expand_stringsdict_template(
    localized_format: str,
    token: str,
    token_argnum: str | None,
    value: str,
) -> str:
    value_specs = [m for m in _SPEC_RE.finditer(value) if m.group(6) != "%"]
    has_explicit_value = any(m.group(1) for m in value_specs)
    has_bare_value = any(not m.group(1) for m in value_specs)

    effective_argnum = token_argnum
    if effective_argnum is None:
        outer_has_explicit = False
        bare_ordinal = 1
        token_start = localized_format.find(token)
        for m in _TOKEN_OR_SPEC_RE.finditer(localized_format):
            if m.start() == token_start:
                continue
            if m.group(7) == "%":
                continue
            if m.group(1) or m.group(2):
                outer_has_explicit = True
            else:
                if m.start() < token_start:
                    bare_ordinal += 1
        if outer_has_explicit and has_bare_value and not has_explicit_value:
            effective_argnum = str(bare_ordinal)
    else:
        # Outer format uses an explicit positional token; normalize any bare inner specifiers to its arg index.
        pass

    expanded_value = value
    if effective_argnum and has_bare_value and not has_explicit_value:
        def _inject_pos(match: re.Match[str]) -> str:
            argnum, flags, width, precision, length, conv = match.groups()
            if conv == "%" or argnum:
                return match.group(0)
            return f"%{effective_argnum}${flags or ''}{width or ''}{f'.{precision}' if precision is not None else ''}{length or ''}{conv}"

        expanded_value = _SPEC_RE.sub(_inject_pos, value)
    return localized_format.replace(token, expanded_value, 1)


def parse_stringsdict(path: Path) -> dict[str, dict[str, str]]:
    """Parse a .stringsdict into ios_key -> {quantity: template}.

    Each top-level key maps onto the nested NSStringPluralRuleType variable named by
    NSStringLocalizedFormatKey (`%#@count@` / `%2$#@totalNodes@`). Surrounding literal text
    in NSStringLocalizedFormatKey is preserved around the substituted quantity template.
    """
    text = path.read_text(encoding="utf-8")
    text = re.sub(r"<!DOCTYPE[^>]*>", "", text, count=1)
    root = ET.fromstring(text)
    plist_root = root.find("dict")
    if plist_root is None:
        raise StringsdictParseError(f"{path}: missing plist dict")
    top = _plist_dict(plist_root)
    out: dict[str, dict[str, str]] = {}
    for ios_key, entry in top.items():
        if not isinstance(entry, dict):
            continue
        localized_format = str(entry.get("NSStringLocalizedFormatKey") or "")
        variable, token, token_argnum = _plural_variable(localized_format, entry, path, ios_key)
        if not variable:
            raise StringsdictParseError(f"{path}: {ios_key!r} has no plural variable")
        nested = entry.get(variable)
        if not isinstance(nested, dict):
            raise StringsdictParseError(f"{path}: {ios_key!r} missing {variable!r} plural dict")
        raw_quantities = {
            name: value
            for name, value in nested.items()
            if name in ANDROID_QUANTITIES and isinstance(value, str)
        }
        if token is not None and localized_format != token:
            quantities = {
                name: _expand_stringsdict_template(localized_format, token, token_argnum, value)
                for name, value in raw_quantities.items()
            }
        else:
            quantities = raw_quantities
        if "other" not in quantities:
            raise StringsdictParseError(f"{path}: {ios_key!r} is missing the required 'other' quantity")
        out[ios_key] = quantities
    return out


def _plurals_xml(name: str, quantities: dict[str, str]) -> list[str]:
    remapped_items = [
        (quantity, remap_specifiers(quantities[quantity]))
        for quantity in ANDROID_QUANTITIES
        if quantity in quantities
    ]
    has_specifier = any(_JAVA_SPEC_RE.search(value) for _, value in remapped_items)
    lines = [f'    <plurals name="{name}">']
    for quantity, remapped in remapped_items:
        escaped = aapt_escape(remapped, force_java_percent=has_specifier)
        lines.append(f'        <item quantity="{quantity}">{escaped}</item>')
    lines.append("    </plurals>")
    return lines


_CAMEL_1 = re.compile(r"(?<=[a-z0-9])(?=[A-Z])")
_CAMEL_2 = re.compile(r"(?<=[A-Z])(?=[A-Z][a-z])")


def derive_key(family: str, ios_key: str) -> str:
    s = ios_key.replace(".", "_")
    s = _CAMEL_1.sub("_", s)
    s = _CAMEL_2.sub("_", s)
    s = s.lower()
    s = re.sub(r"[^a-z0-9_]", "_", s)
    s = re.sub(r"_+", "_", s).strip("_")
    prefix = family.lower()
    if s == prefix or s.startswith(f"{prefix}_"):
        return s
    return f"{prefix}_{s}"


_SPEC_RE = re.compile(
    r"%(?:(\d+)\$)?([-+0#]*)(\d+)?(?:\.(\d+))?(hh|h|ll|l|L|q|j|z|t)?([@diufFeEgGxXoscaA%])"
)
_CONV_MAP = {"@": "s", "i": "d", "u": "d"}


def remap_specifiers(value: str) -> str:
    next_bare = 1
    has_explicit = False
    has_bare = False

    def repl(match: re.Match[str]) -> str:
        nonlocal next_bare, has_explicit, has_bare
        argnum, flags, width, precision, _length, conv = match.groups()
        if conv == "%":
            return "%"
        new_conv = _CONV_MAP.get(conv, conv)
        if argnum:
            has_explicit = True
            index = argnum
        else:
            has_bare = True
            index = str(next_bare)
            next_bare += 1
        parts = ["%", f"{index}$", flags or ""]
        if width:
            parts.append(width)
        if precision is not None:
            parts.append(f".{precision}")
        parts.append(new_conv)
        return "".join(parts)

    remapped = _SPEC_RE.sub(repl, value)
    if has_explicit and has_bare:
        raise StringsParseError(f"mixed positional and bare format specifiers in {value!r}")
    return remapped


# A Java specifier as `remap_specifiers` emits it. The space flag is left out so "90% of" stays literal.
_JAVA_SPEC_RE = re.compile(r"%(?:\d+\$)?[-+0#]*\d*(?:\.\d+)?[sdfFeEgGxXocaA]")
_SPEC_OR_PERCENT_RE = re.compile(f"{_JAVA_SPEC_RE.pattern}|%")
_MULTI_SPACE_RE = re.compile(r" {2,}")


def java_format_escape(value: str, force: bool = False) -> str:
    """Double each literal `%` in a value that also has specifiers (or when `force` is true)."""
    if not force and not _JAVA_SPEC_RE.search(value):
        return value
    return _SPEC_OR_PERCENT_RE.sub(lambda m: m.group(0) if m.group(0) != "%" else "%%", value)


def _escape_aapt_whitespace(value: str) -> str:
    """Preserve leading, trailing, and consecutive spaces against AAPT XML whitespace collapsing."""
    out = _MULTI_SPACE_RE.sub(lambda m: " " + "\\u0020" * (len(m.group(0)) - 1), value)
    if out.startswith(" "):
        out = "\\u0020" + out[1:]
    if out.endswith(" "):
        out = out[:-1] + "\\u0020"
    return out


def aapt_escape(value: str, force_java_percent: bool = False) -> str:
    """Escape a string for AAPT `res/values/strings.xml`."""
    out = java_format_escape(value, force=force_java_percent).replace("\\", "\\\\")
    out = out.replace("\n", "\\n").replace("\t", "\\t").replace("\r", "\\r")
    out = out.replace("'", "\\'").replace('"', '\\"')
    out = out.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    out = _escape_aapt_whitespace(out)
    if out.startswith(("@", "?")):
        out = "\\" + out
    return out


def _string_xml(name: str, remapped: str) -> str:
    attrs = f'name="{name}"'
    if "%" in remapped and not _JAVA_SPEC_RE.search(remapped):
        attrs += ' formatted="false"'
    return f"    <string {attrs}>{aapt_escape(remapped)}</string>"


def locale_bcp47(locale: str) -> str:
    """iOS lproj / convertStrings locale name -> BCP-47 tag for `locales_config.xml`."""
    return LOCALE_BCP47.get(locale, locale)


def write_locales_config(android_app_res: Path, locales: list[str]) -> None:
    xml_dir = android_app_res / "xml"
    xml_dir.mkdir(parents=True, exist_ok=True)
    ordered = [loc for loc in locales if loc == "en"] + [loc for loc in locales if loc != "en"]
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        "<!-- Generated by multiplatform-scripts/strings-to-compose.py from the locale list. Do not edit by hand. -->",
        '<locale-config xmlns:android="http://schemas.android.com/apk/res/android">',
    ]
    lines.extend(f'    <locale android:name="{locale_bcp47(loc)}" />' for loc in ordered)
    lines.append("</locale-config>")
    (xml_dir / "locales_config.xml").write_text("\n".join(lines) + "\n", encoding="utf-8")


def discover_families(ios_root: Path) -> list[str]:
    en_lproj = ios_root / "en.lproj"
    if not en_lproj.is_dir():
        return list(FAMILIES)
    stems = {p.stem for p in en_lproj.glob("*.strings")} | {p.stem for p in en_lproj.glob("*.stringsdict")}
    return sorted(stems) if stems else list(FAMILIES)


def discover_string_families(ios_root: Path) -> list[str]:
    en_lproj = ios_root / "en.lproj"
    if not en_lproj.is_dir():
        return list(FAMILIES)
    stems = {p.stem for p in en_lproj.glob("*.strings")}
    return sorted(stems) if stems else list(FAMILIES)


def render_locale(
    ios_root: Path,
    locale: str,
    supplement_root: Path | None = None,
    families: list[str] | None = None,
) -> tuple[str, dict[str, int]]:
    if locale not in LOCALE_QUALIFIER:
        raise SystemExit(f"unknown locale {locale!r}; known: {', '.join(LOCALE_QUALIFIER)}")
    lproj = ios_root / f"{locale}.lproj"
    if not lproj.is_dir():
        raise SystemExit(f"missing localization directory: {lproj}")

    active_families = families if families is not None else discover_families(ios_root)
    resource_lines: list[str] = []
    seen: dict[str, str] = {}
    counts: dict[str, int] = {}
    for family in active_families:
        src = lproj / f"{family}.strings"
        dict_src = lproj / f"{family}.stringsdict"
        plurals = parse_stringsdict(dict_src) if dict_src.exists() else {}
        if not src.exists() and not plurals:
            counts[family] = 0
            continue
        family_count = 0
        consumed_plurals: set[str] = set()
        for ios_key, value in parse_strings(src) if src.exists() else []:
            name = derive_key(family, ios_key)
            if name in seen and seen[name] != ios_key:
                raise SystemExit(
                    f"key collision in {family}: {ios_key!r} and {seen[name]!r} both derive {name!r}"
                )
            seen[name] = ios_key
            if ios_key in plurals:
                quantities = plurals[ios_key]
                resource_lines.extend(_plurals_xml(name, quantities))
                consumed_plurals.add(ios_key)
            else:
                remapped = remap_specifiers(value)
                resource_lines.append(_string_xml(name, remapped))
            family_count += 1
        for ios_key, quantities in plurals.items():
            if ios_key in consumed_plurals:
                continue
            name = derive_key(family, ios_key)
            if name in seen and seen[name] != ios_key:
                raise SystemExit(
                    f"key collision in {family}: {ios_key!r} and {seen[name]!r} both derive {name!r}"
                )
            seen[name] = ios_key
            resource_lines.extend(_plurals_xml(name, quantities))
            family_count += 1
        counts[family] = family_count

    # Android-only supplement: strings the iOS app does not ship or host manifest/shortcut copy.
    # Keys are already final resource names, appended verbatim after the iOS families. A supplement
    # key that collides with a derived iOS name is an error so a resurrected key cannot shadow it.
    supplement_count = 0
    if supplement_root is not None:
        supp = supplement_root / f"{locale}.strings"
        supp_dict = supplement_root / f"{locale}.stringsdict"
        supp_plurals = parse_stringsdict(supp_dict) if supp_dict.exists() else {}
        supp_plural_consumed: set[str] = set()
        if supp.exists():
            for name, value in parse_strings(supp):
                if name in seen:
                    raise SystemExit(
                        f"supplement key {name!r} collides with iOS-derived key in locale {locale}"
                    )
                seen[name] = name
                if name in supp_plurals:
                    resource_lines.extend(_plurals_xml(name, supp_plurals[name]))
                    supp_plural_consumed.add(name)
                else:
                    remapped = remap_specifiers(value)
                    resource_lines.append(_string_xml(name, remapped))
                supplement_count += 1
        for name, quantities in supp_plurals.items():
            if name in supp_plural_consumed:
                continue
            if name in seen:
                raise SystemExit(
                    f"supplement key {name!r} collides with iOS-derived key in locale {locale}"
                )
            seen[name] = name
            resource_lines.extend(_plurals_xml(name, quantities))
            supplement_count += 1
    counts["Supplement"] = supplement_count

    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        "<!-- Generated by multiplatform-scripts/strings-to-compose.py from MC1/Resources/Localization. Do not edit by hand. -->",
        "<resources>",
        *resource_lines,
        "</resources>",
    ]
    return "\n".join(lines) + "\n", counts


def convert_locale(
    ios_root: Path,
    out_root: Path,
    locale: str,
    supplement_root: Path | None = None,
    families: list[str] | None = None,
) -> dict[str, int]:
    xml_text, counts = render_locale(
        ios_root=ios_root,
        locale=locale,
        supplement_root=supplement_root,
        families=families,
    )
    qualifier = LOCALE_QUALIFIER[locale]
    out_dir = out_root / (f"values-{qualifier}" if qualifier else "values")
    out_dir.mkdir(parents=True, exist_ok=True)
    out_file = out_dir / "strings.xml"
    out_file.write_text(xml_text, encoding="utf-8")
    return counts


def main() -> int:
    ap = argparse.ArgumentParser(description="Convert iOS .strings to Android string resources.")
    ap.add_argument("--ios-root", type=Path, default=None, help="Path to <locale>.lproj parent dir.")
    ap.add_argument("--out-root", type=Path, default=None, help="Android res output dir (core/resources/src/main/res).")
    ap.add_argument(
        "--locales",
        default=None,
        help="Comma-separated locale list (defaults to all locales in config/locales.json).",
    )
    ap.add_argument(
        "--supplement-root",
        type=Path,
        default=None,
        help="Optional dir of <locale>.strings supplements keyed by final Android resource name.",
    )
    ap.add_argument(
        "--android-app-res",
        type=Path,
        default=None,
        help="Optional androidApp src/main/res dir. Writes locales_config.xml.",
    )
    ap.add_argument(
        "--locales-config-only",
        action="store_true",
        help="Only write locales_config.xml under --android-app-res and exit.",
    )
    args = ap.parse_args()

    locales = (
        [loc.strip() for loc in args.locales.split(",") if loc.strip()]
        if args.locales
        else list(LOCALE_QUALIFIER.keys())
    )
    if args.locales_config_only:
        if args.android_app_res is None:
            ap.error("--locales-config-only requires --android-app-res")
        write_locales_config(args.android_app_res, locales)
        return 0
    if args.ios_root is None or args.out_root is None:
        ap.error("--ios-root and --out-root are required unless --locales-config-only is set")

    families = discover_families(args.ios_root)
    total = 0
    for locale in locales:
        counts = convert_locale(
            args.ios_root,
            args.out_root,
            locale,
            args.supplement_root,
            families=families,
        )
        per_family = ", ".join(f"{fam}={counts[fam]}" for fam in [*families, "Supplement"])
        n = sum(counts.values())
        total += n
        print(f"[{locale}] {n} keys  ({per_family})")
    if args.android_app_res is not None:
        write_locales_config(args.android_app_res, locales)
    print(f"done: {total} keys across {len(locales)} locale(s)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
