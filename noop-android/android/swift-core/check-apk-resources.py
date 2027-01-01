#!/usr/bin/env python3
"""Verify that each Swift core package's production resources reached the actual APK unchanged."""
from pathlib import Path
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[2]
RESOURCE_ROOTS = (
    ROOT / "Packages/WhoopProtocol/Sources/WhoopProtocol/Resources",
    ROOT / "Packages/StrandCore/Sources/StrandCore/Resources",
)


def core_resources():
    resources = {}
    for directory in RESOURCE_ROOTS:
        if not directory.is_dir():
            raise SystemExit(f"missing core resource root: {directory}")
        for source in sorted(directory.rglob("*")):
            if source.is_file():
                asset = "assets/" + source.relative_to(directory).as_posix()
                if asset in resources:
                    raise ValueError(f"duplicate core asset: {asset}")
                resources[asset] = source
    return resources


def main():
    if len(sys.argv) < 2:
        raise SystemExit("usage: check-apk-resources.py <apk> [<apk> ...]")
    resources = core_resources()
    if not resources:
        raise SystemExit("no core resources discovered; check package resource roots")
    failed = False
    for name in sys.argv[1:]:
        with zipfile.ZipFile(name) as apk:
            for asset, source in sorted(resources.items()):
                if asset not in apk.namelist():
                    print(f"{Path(name).name}: missing {asset}", file=sys.stderr)
                    failed = True
                elif apk.read(asset) != source.read_bytes():
                    print(f"{Path(name).name}: stale {asset}", file=sys.stderr)
                    failed = True
        print(f"{Path(name).name}: checked {len(resources)} Swift core resources")
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
