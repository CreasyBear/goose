#!/usr/bin/env python3
"""Validate or extend `altstore-source.json`, the AltStore / SideStore source for the sideloaded Goose iOS build.

The schema follows the upstream source at ryanbr/noop@2a1de7609843b095505274ad6fc811757210be80 (`altstore-source.json`,
read for its key names only), plus a `sha256` on each version (R6 arch §5.2).

  --check        Validate the source, and cross-check it against the app it describes: `bundleIdentifier` is the
                 lowercase id `GooseiOS.yml` + `Config/Goose.xcconfig` build, `appPermissions.entitlements` is exactly
                 the key set of `GooseiOS.entitlements`, and `appPermissions.privacy` is exactly the usage strings of
                 `GooseiOS/Resources/Info.plist`, verbatim. Any drift fails.
  --add-version  Put one release first in `apps[0].versions` (replacing an entry with the same version), mirror it in
                 the app-level fields older AltStore builds read, and validate the result before writing it.

Standard library only; it reads no network and writes nothing but the source file it is given.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import json
import plistlib
import re
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional
from urllib.parse import urlparse

REPO_ROOT = Path(__file__).resolve().parents[1]
SOURCE_REL = "altstore-source.json"
ENTITLEMENTS_REL = "ios/GooseiOS/Resources/GooseiOS.entitlements"
WIDGET_ENTITLEMENTS_REL = "ios/GooseiOSWidgets/GooseiOSWidgets.entitlements"
INFO_PLIST_REL = "ios/GooseiOS/Resources/Info.plist"
WIDGET_INFO_PLIST_REL = "ios/GooseiOSWidgets/Info.plist"
XCCONFIG_REL = "ios/Config/Goose.xcconfig"
SPEC_REL = "ios/GooseiOS.yml"
TOKENS_REL = "spec/design-tokens.json"

ID_KEYS = ("PRODUCT_BUNDLE_IDENTIFIER", "AppGroupIdentifier", "ALTAppGroups", "application-groups", "bundleIdentifier",
           "bundleIdPrefix", "BUNDLE_ID_PREFIX", "APP_GROUP_ID")
MACRO_RE = re.compile(r"\$\([^)]*\)|\$\{[^}]*\}")
YML_KEY_RE = re.compile(r"^\s*-?\s*[\"']?(?P<key>[\w.\-]+)[\"']?\s*:\s*(?P<value>.*)$")
YML_ITEM_RE = re.compile(r"^\s*-\s*(?P<value>.+)$")
YML_TARGET_RE = re.compile(r"^(?P<indent>\s+)(?P<name>[\w.\-]+)\s*:\s*$")
PLIST_ENTRY_RE = re.compile(r"<key>\s*([^<]*?)\s*</key>\s*(<array>.*?</array>|<string>.*?</string>)", re.S)
PLIST_STRING_RE = re.compile(r"<string>(.*?)</string>", re.S)

MIN_OS = (17, 0)
SEMVER_RE = re.compile(r"^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-[0-9A-Za-z.-]+)?$")
BUILD_RE = re.compile(r"^[1-9]\d*$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
OS_RE = re.compile(r"^(\d+)\.(\d+)(?:\.(\d+))?$")
TINT_RE = re.compile(r"^[0-9A-Fa-f]{6}$")
ID_RE = re.compile(r"^[a-z0-9]+(?:[.-][a-z0-9]+)+$")
SOURCE_KEYS = ("name", "identifier", "sourceURL", "subtitle", "description", "iconURL", "website", "tintColor", "apps")
APP_KEYS = ("name", "bundleIdentifier", "developerName", "subtitle", "localizedDescription", "iconURL", "tintColor",
            "category", "versions", "appPermissions")
VERSION_KEYS = ("version", "buildVersion", "date", "localizedDescription", "downloadURL", "size", "minOSVersion", "sha256")
# App-level copies of versions[0] that pre-2.0 AltStore reads (upstream carries them the same way).
LEGACY_MIRROR = {"version": "version", "buildVersion": "buildVersion", "versionDate": "date",
                 "versionDescription": "localizedDescription", "downloadURL": "downloadURL", "size": "size",
                 "minOSVersion": "minOSVersion"}


def _https(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    parsed = urlparse(value)
    return parsed.scheme == "https" and bool(parsed.netloc) and " " not in value


def _date_ok(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    try:
        if len(value) == 10:
            _dt.date.fromisoformat(value)
        else:
            _dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return False
    return True


def _min_os_ok(value: Any) -> bool:
    m = OS_RE.match(value) if isinstance(value, str) else None
    return bool(m) and (int(m.group(1)), int(m.group(2))) >= MIN_OS


def validate_version(entry: Any, where: str) -> List[str]:
    if not isinstance(entry, dict):
        return [f"{where}: not an object"]
    errors = [f"{where}: missing `{k}`" for k in VERSION_KEYS if k not in entry]
    if "version" in entry and not (isinstance(entry["version"], str) and SEMVER_RE.match(entry["version"])):
        errors.append(f"{where}: version `{entry['version']}` is not semver (MAJOR.MINOR.PATCH)")
    if "buildVersion" in entry and not (isinstance(entry["buildVersion"], str) and BUILD_RE.match(entry["buildVersion"])):
        errors.append(f"{where}: buildVersion `{entry['buildVersion']}` is not a positive integer string")
    if "date" in entry and not _date_ok(entry["date"]):
        errors.append(f"{where}: date `{entry['date']}` is not ISO 8601")
    if "downloadURL" in entry and not _https(entry["downloadURL"]):
        errors.append(f"{where}: downloadURL `{entry['downloadURL']}` is not an https:// URL")
    if "downloadURL" in entry and isinstance(entry["downloadURL"], str) and not entry["downloadURL"].endswith(".ipa"):
        errors.append(f"{where}: downloadURL does not name an .ipa")
    if "size" in entry and not (type(entry["size"]) is int and entry["size"] > 0):
        errors.append(f"{where}: size `{entry['size']}` is not a positive integer byte count")
    if "minOSVersion" in entry and not _min_os_ok(entry["minOSVersion"]):
        errors.append(f"{where}: minOSVersion `{entry['minOSVersion']}` is below 17.0 or malformed")
    if "sha256" in entry and not (isinstance(entry["sha256"], str) and SHA256_RE.match(entry["sha256"])):
        errors.append(f"{where}: sha256 is not 64 lowercase hex characters")
    if "localizedDescription" in entry and not isinstance(entry["localizedDescription"], str):
        errors.append(f"{where}: localizedDescription is not a string")
    return errors


def _xcconfig_value(text: str, key: str) -> Optional[str]:
    m = re.search(rf"^\s*{key}\s*=\s*(\S+)\s*$", text, re.M)
    return m.group(1) if m else None


def expected_bundle_id(root: Path) -> Optional[str]:
    """`PRODUCT_BUNDLE_IDENTIFIER` of the `GooseiOS` target in `GooseiOS.yml`, with `BUNDLE_ID_PREFIX` filled in."""
    spec, xcconfig = root / SPEC_REL, root / XCCONFIG_REL
    if not (spec.is_file() and xcconfig.is_file()):
        return None
    prefix = _xcconfig_value(xcconfig.read_text(encoding="utf-8"), "BUNDLE_ID_PREFIX")
    in_target = False
    for line in spec.read_text(encoding="utf-8").split("\n"):
        if re.match(r"^  \S", line):
            in_target = line.strip() == "GooseiOS:"
        elif in_target:
            m = re.match(r"^\s+PRODUCT_BUNDLE_IDENTIFIER:\s*(\S+)\s*$", line)
            if m and prefix:
                return m.group(1).replace("$(BUNDLE_ID_PREFIX)", prefix)
    return None


def design_tints(root: Path) -> Optional[set]:
    tokens = root / TOKENS_REL
    if not tokens.is_file():
        return None
    found: set = set()

    def walk(node: Any) -> None:
        if isinstance(node, dict):
            for v in node.values():
                walk(v)
        elif isinstance(node, list):
            for v in node:
                walk(v)
        elif isinstance(node, str) and re.fullmatch(r"#[0-9A-Fa-f]{6}", node):
            found.add(node[1:].upper())

    walk(json.loads(tokens.read_text(encoding="utf-8")).get("color", {}))
    return found


def _id_key(key: str) -> bool:
    return any(k.lower() in key.lower() for k in ID_KEYS)


def _check_lowercase_literal(value: str, rel: str, key: str) -> Optional[str]:
    literal = MACRO_RE.sub("", value.strip().strip("\"'"))
    if re.search(r"[A-Z]", literal):
        return f"{rel}: {key} `{value.strip()}` must be lowercase ASCII (SideStore code 35)"
    return None


def check_lowercase_ids(root: Path, data: Any = None) -> List[str]:
    """IOS3: bundle IDs, BUNDLE_ID_PREFIX/bundleIdPrefix, and App Group IDs stay lowercase ASCII across all iOS files."""
    errors: List[str] = []

    spec_path = root / SPEC_REL
    if spec_path.is_file():
        text = spec_path.read_text(encoding="utf-8")
        list_key: Optional[str] = None
        lines = [re.sub(r"\s#.*$", "", line) for line in text.split("\n")]
        for line in lines:
            item = YML_ITEM_RE.match(line)
            if list_key and item and ":" not in item.group("value"):
                err = _check_lowercase_literal(item.group("value"), SPEC_REL, list_key)
                if err:
                    errors.append(err)
                continue
            list_key = None
            m = YML_KEY_RE.match(line)
            if m and _id_key(m.group("key")):
                if m.group("value").strip():
                    for part in m.group("value").strip().strip("[]").split(","):
                        err = _check_lowercase_literal(part, SPEC_REL, m.group("key"))
                        if err:
                            errors.append(err)
                else:
                    list_key = m.group("key")
        if any(re.match(r"^\s*bundleIdPrefix\s*:", line) for line in lines):
            in_targets, child, target, has_id = False, None, None, False

            def close_target() -> None:
                if target and not has_id:
                    errors.append(
                        f"{SPEC_REL}: target `{target}` has no PRODUCT_BUNDLE_IDENTIFIER: with bundleIdPrefix set, "
                        "XcodeGen derives `<prefix>.<TargetName>`, which keeps uppercase letters"
                    )

            for line in lines:
                if not line.strip():
                    continue
                if not line[0].isspace():
                    close_target()
                    target = None
                    in_targets = re.match(r"^targets\s*:\s*$", line) is not None
                    continue
                if not in_targets:
                    continue
                indent = len(line) - len(line.lstrip())
                child = indent if child is None else child
                m = YML_TARGET_RE.match(line)
                if indent == child and m:
                    close_target()
                    target, has_id = m.group("name"), False
                elif "PRODUCT_BUNDLE_IDENTIFIER" in line:
                    has_id = True
            close_target()

    xcconfig_path = root / XCCONFIG_REL
    if xcconfig_path.is_file():
        for line in xcconfig_path.read_text(encoding="utf-8").split("\n"):
            m = re.match(r"^\s*(?P<key>[A-Za-z_]\w*)(?:\[[^]]*\])?\s*=\s*(?P<value>.*?)\s*(?://.*)?$", line)
            if m and _id_key(m.group("key")):
                err = _check_lowercase_literal(m.group("value"), XCCONFIG_REL, m.group("key"))
                if err:
                    errors.append(err)

    for rel in (INFO_PLIST_REL, WIDGET_INFO_PLIST_REL, ENTITLEMENTS_REL, WIDGET_ENTITLEMENTS_REL):
        path = root / rel
        if not path.is_file():
            continue
        text = path.read_text(encoding="utf-8")
        for m in PLIST_ENTRY_RE.finditer(text):
            if not _id_key(m.group(1)):
                continue
            for s in PLIST_STRING_RE.finditer(m.group(2)):
                err = _check_lowercase_literal(s.group(1), rel, m.group(1))
                if err:
                    errors.append(err)

    if data is not None:
        def walk_json(node: Any, key: str) -> None:
            if isinstance(node, dict):
                for k, v in node.items():
                    walk_json(v, str(k))
            elif isinstance(node, list):
                for item in node:
                    walk_json(item, key)
            elif isinstance(node, str) and (_id_key(key) or node.lower().startswith("group.")):
                err = _check_lowercase_literal(node, SOURCE_REL, key or "group")
                if err:
                    errors.append(err)
        walk_json(data, "")

    return errors


def cross_check(app: Dict[str, Any], root: Path, source_tint: Any = None, data: Any = None) -> List[str]:
    errors: List[str] = []
    perms = app.get("appPermissions") if isinstance(app.get("appPermissions"), dict) else {}
    ent_path, info_path = root / ENTITLEMENTS_REL, root / INFO_PLIST_REL
    if not ent_path.is_file() or not info_path.is_file():
        return [f"cannot cross-check: {ENTITLEMENTS_REL} or {INFO_PLIST_REL} is missing"]
    entitlements = sorted(plistlib.loads(ent_path.read_bytes()).keys())
    listed = perms.get("entitlements")
    if not isinstance(listed, list) or sorted(listed) != entitlements or len(set(listed)) != len(listed):
        errors.append(f"appPermissions.entitlements {listed} is not exactly {entitlements} ({ENTITLEMENTS_REL})")
    info = plistlib.loads(info_path.read_bytes())
    usage = {k: v for k, v in info.items() if re.fullmatch(r"NS\w+UsageDescription", k)}
    privacy = perms.get("privacy")
    if not isinstance(privacy, dict):
        errors.append("appPermissions.privacy is not an object")
    else:
        for k in sorted(set(usage) - set(privacy)):
            errors.append(f"appPermissions.privacy lacks `{k}`, which {INFO_PLIST_REL} declares")
        for k in sorted(set(privacy) - set(usage)):
            errors.append(f"appPermissions.privacy has `{k}`, which {INFO_PLIST_REL} does not declare")
        for k in sorted(set(privacy) & set(usage)):
            if privacy[k] != usage[k]:
                errors.append(f"appPermissions.privacy `{k}` is not the {INFO_PLIST_REL} string verbatim")
    want = expected_bundle_id(root)
    if want is None:
        errors.append(f"cannot derive the app's bundle id from {SPEC_REL} + {XCCONFIG_REL}")
    elif app.get("bundleIdentifier") != want:
        errors.append(f"bundleIdentifier `{app.get('bundleIdentifier')}` is not the built id `{want}`")
    tints = design_tints(root)
    for where, tint in (("source", source_tint), ("apps[0]", app.get("tintColor"))):
        if tints is not None and isinstance(tint, str) and tint.upper() not in tints:
            errors.append(f"{where}.tintColor `{tint}` is not a colour in {TOKENS_REL}")
    errors.extend(check_lowercase_ids(root, data))
    return errors


def validate(data: Any, root: Path = REPO_ROOT) -> List[str]:
    if not isinstance(data, dict):
        return ["source is not a JSON object"]
    errors = [f"source: missing `{k}`" for k in SOURCE_KEYS if k not in data]
    for k in ("sourceURL", "website", "iconURL"):
        if k in data and not _https(data[k]):
            errors.append(f"source: {k} `{data[k]}` is not an https:// URL")
    if "identifier" in data and not (isinstance(data["identifier"], str) and ID_RE.match(data["identifier"])):
        errors.append(f"source: identifier `{data['identifier']}` is not a lowercase reverse-DNS id")
    if "tintColor" in data and not (isinstance(data["tintColor"], str) and TINT_RE.match(data["tintColor"])):
        errors.append("source: tintColor is not six hex digits")
    apps = data.get("apps")
    if not isinstance(apps, list) or len(apps) != 1 or not isinstance(apps[0], dict):
        return errors + ["source: apps must hold exactly one app object"]
    app = apps[0]
    errors += [f"apps[0]: missing `{k}`" for k in APP_KEYS if k not in app]
    bid = app.get("bundleIdentifier")
    if not (isinstance(bid, str) and ID_RE.match(bid)):
        errors.append(f"apps[0]: bundleIdentifier `{bid}` must be lowercase ASCII (SideStore code 35)")
    if "iconURL" in app and not _https(app["iconURL"]):
        errors.append("apps[0]: iconURL is not an https:// URL")
    if "tintColor" in app and not (isinstance(app["tintColor"], str) and TINT_RE.match(app["tintColor"])):
        errors.append("apps[0]: tintColor is not six hex digits")
    perms = app.get("appPermissions")
    if isinstance(perms, dict):
        for group in perms.get("entitlements") or []:
            if isinstance(group, str) and re.search(r"[A-Z]", group):
                errors.append(f"apps[0]: entitlement `{group}` has uppercase letters")
    versions = app.get("versions")
    if not isinstance(versions, list):
        errors.append("apps[0]: versions is not a list")
        versions = []
    seen: set = set()
    for i, entry in enumerate(versions):
        errors += validate_version(entry, f"apps[0].versions[{i}]")
        v = entry.get("version") if isinstance(entry, dict) else None
        if v in seen:
            errors.append(f"apps[0].versions: version `{v}` appears twice")
        seen.add(v)
    if versions and isinstance(versions[0], dict):
        for legacy, key in LEGACY_MIRROR.items():
            if app.get(legacy) != versions[0].get(key):
                errors.append(f"apps[0].{legacy} does not mirror versions[0].{key}")
    elif not versions:
        stale = [k for k in LEGACY_MIRROR if k in app]
        if stale:
            errors.append(f"apps[0] has release fields {stale} but no versions")
    keyed = [(version_key(e.get("version")), e.get("buildVersion"), i) for i, e in enumerate(versions)
             if isinstance(e, dict) and version_key(e.get("version")) and isinstance(e.get("buildVersion"), str)
             and BUILD_RE.match(e["buildVersion"])]
    for (newer, newer_build, i), (older, older_build, _) in zip(keyed, keyed[1:]):
        if not (newer > older and int(newer_build) > int(older_build)):
            errors.append(f"apps[0].versions[{i}] is not strictly newer (version and build) than the entry after it")
    return errors + cross_check(app, root, data.get("tintColor"), data)


def load(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def dump(data: Any) -> str:
    return json.dumps(data, indent=2, ensure_ascii=False) + "\n"


def version_key(version: Any) -> Optional[tuple]:
    """SemVer §11 precedence: MAJOR.MINOR.PATCH, then a pre-release below its release. Pre-release identifiers compare
    left to right: all-digit ones as numbers (`beta.2` < `beta.10`), below any alphanumeric one, and a shorter list
    that matches the start of a longer one sorts first (R6-05c-check-R2 n-R2-2)."""
    m = SEMVER_RE.match(version) if isinstance(version, str) else None
    if not m:
        return None
    pre = version.partition("-")[2]
    ids = tuple((0, int(i), "") if i.isdigit() else (1, 0, i) for i in pre.split(".")) if pre else ()
    return int(m.group(1)), int(m.group(2)), int(m.group(3)), 0 if pre else 1, ids


def add_version(data: Dict[str, Any], entry: Dict[str, Any]) -> Dict[str, Any]:
    """Replace the entry of the same version in place, else put a strictly newer release first (R6-05c-check n-4)."""
    app = data["apps"][0]
    versions = list(app.get("versions", []))
    same = [i for i, v in enumerate(versions) if isinstance(v, dict) and v.get("version") == entry["version"]]
    if same:
        versions[same[0]] = entry
    else:
        newest = versions[0] if versions and isinstance(versions[0], dict) else None
        if newest and not (version_key(entry["version"]) > (version_key(newest.get("version")) or ())
                           and int(entry["buildVersion"]) > int(newest.get("buildVersion", "0") or 0)):
            raise ValueError(f"{entry['version']} ({entry['buildVersion']}) is not newer than the latest "
                             f"{newest.get('version')} ({newest.get('buildVersion')}): versions and builds only go up")
        versions.insert(0, entry)
    app["versions"] = versions
    for legacy, key in LEGACY_MIRROR.items():
        app[legacy] = versions[0][key]
    return data


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true", help="validate and cross-check the source")
    mode.add_argument("--add-version", action="store_true", help="prepend (or replace) one release")
    parser.add_argument("--source-file", type=Path, default=None, help=f"source JSON (default: <repo>/{SOURCE_REL})")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT, help="tree holding the app files to cross-check")
    parser.add_argument("--version")
    parser.add_argument("--build")
    parser.add_argument("--date", help="YYYY-MM-DD")
    parser.add_argument("--download-url")
    parser.add_argument("--sha256")
    parser.add_argument("--size", type=int)
    parser.add_argument("--min-os", default="17.0")
    parser.add_argument("--notes", default=None, help="localizedDescription (default: a one-line release note)")
    args = parser.parse_args(argv)
    root = args.repo_root.resolve()
    path = args.source_file or root / SOURCE_REL
    try:
        data = load(path)
    except (OSError, ValueError) as e:
        print(f"altstore-source: FAIL cannot read {path}: {e}", file=sys.stderr)
        return 1

    if args.add_version:
        missing = [f"--{n.replace('_', '-')}" for n in ("version", "build", "date", "download_url", "sha256", "size")
                   if getattr(args, n) is None]
        if missing:
            parser.error("--add-version needs " + ", ".join(missing))
        entry = {"version": args.version, "buildVersion": str(args.build), "date": args.date,
                 "localizedDescription": args.notes or f"Goose {args.version}. See the release notes for what changed.",
                 "downloadURL": args.download_url, "size": args.size, "minOSVersion": args.min_os,
                 "sha256": args.sha256.lower() if SHA256_RE.match(args.sha256.lower()) else args.sha256}
        entry_errors = validate_version(entry, "new version")
        if entry_errors or not validate_shape_ok(data):
            for e in entry_errors or ["source is malformed: run --check"]:
                print(f"  FAIL {e}", file=sys.stderr)
            return 1
        try:
            data = add_version(data, entry)
        except ValueError as e:
            print(f"  FAIL {e}", file=sys.stderr)
            return 1

    errors = validate(data, root)
    try:
        label = path.resolve().relative_to(root).as_posix()
    except ValueError:
        label = path.name
    if errors:
        print(f"altstore-source: FAIL {label} ({len(errors)} problem(s))", file=sys.stderr)
        for e in errors:
            print(f"  FAIL {e}", file=sys.stderr)
        return 1
    if args.add_version:
        path.write_text(dump(data), encoding="utf-8")
    versions = data["apps"][0]["versions"]
    print(f"altstore-source: PASS {label} (bundle {data['apps'][0]['bundleIdentifier']}, {len(versions)} version(s))")
    return 0


def validate_shape_ok(data: Any) -> bool:
    return isinstance(data, dict) and isinstance(data.get("apps"), list) and len(data["apps"]) == 1 \
        and isinstance(data["apps"][0], dict)


if __name__ == "__main__":
    raise SystemExit(main())
