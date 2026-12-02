"""Check linked shortcut intents. Usage: python3 check_shortcut_packages.py AAPT2 ARCHIVE [ARCHIVE ...]"""

import re
import subprocess
import sys


def check_package(aapt2, archive):
    def dump(kind, *options):
        return subprocess.check_output([aapt2, "dump", kind, archive, *options], text=True)

    package = dump("packagename").strip()
    resource = re.search(
        r'resource (0x[0-9a-f]+) string/shortcut_target_package\s+\(\) "([^"]+)"',
        dump("resources"),
    )
    if not resource or resource[2] != package:
        raise ValueError(f"{archive}: shortcut_target_package must match {package}")

    xml = dump("xmltree", "--file", "res/xml/shortcuts.xml")
    targets = re.findall(r":targetPackage\([^)]*\)=(\S+)", xml)
    if targets != ["@" + resource[1]] * 4:
        raise ValueError(f"{archive}: unexpected shortcut targets {targets}")
    print(f"{archive}: all four shortcuts target {package}")


if __name__ == "__main__":
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    for archive_path in sys.argv[2:]:
        check_package(sys.argv[1], archive_path)
