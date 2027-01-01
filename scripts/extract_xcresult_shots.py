#!/usr/bin/env python3
"""Pull PNG attachments out of an `.xcresult` bundle and check that screenshots keep the dark void (R6-04c).

  --extract-xcresult B --out-dir D   `xcrun xcresulttool export attachments`, then copy every PNG into D under its
                                     attachment name (`01-today-L.png`), without the exporter's `_<n>_<UUID>` tail.
                                     Fails when there is none (the walkthrough must have screenshots), unless
  --allow-empty                      is given: a unit run keeps whatever its tests attach and requires none.
  --verify-dark-void D               Every `*.png` under D, except Metal renders (`metal-*`) and the Pocket Pond
                                     (`02-pocket-pond*`, stars in its sky), must show the Optical
                                     Obsidian ground #030406 within 1 per channel (so 0..4, 0..5, 0..7: Pure OLED
                                     #000000 passes too) at pixel (2, 2) and at (4, min(h // 8, h - 1)), below the
                                     status bar. A washed-out ground (#20242C) or a light one fails.

Standard library only: the PNG decoder reads 8-bit RGB and RGBA, non-interlaced, with filter types 0-4.
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib
from pathlib import Path
from typing import Iterable, List, Sequence, Tuple

PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
VOID = (0x03, 0x04, 0x06)
TOLERANCE = 1
EXPORT_TAIL_RE = re.compile(r"_\d+_[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$")


class PngError(ValueError):
    pass


def _paeth(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    return b if pb <= pc else c


def read_png(path: Path, rows: int = -1) -> Tuple[int, int, int, List[bytearray]]:
    """(width, height, channels, rows): the first `rows` unfiltered scanlines (all when negative)."""
    data = path.read_bytes()
    if not data.startswith(PNG_SIGNATURE):
        raise PngError(f"{path}: not a PNG")
    pos, idat, header = len(PNG_SIGNATURE), [], None
    while pos + 8 <= len(data):
        length, kind = struct.unpack(">I4s", data[pos:pos + 8])
        body = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if kind == b"IHDR":
            header = struct.unpack(">IIBBBBB", body)
        elif kind == b"IDAT":
            idat.append(body)
        elif kind == b"IEND":
            break
    if header is None:
        raise PngError(f"{path}: no IHDR")
    width, height, depth, color, _, _, interlace = header
    channels = {2: 3, 6: 4}.get(color)
    if depth != 8 or channels is None or interlace != 0:
        raise PngError(f"{path}: unsupported PNG (bit depth {depth}, colour type {color}, interlace {interlace}); "
                       "only 8-bit RGB/RGBA, non-interlaced")
    raw = zlib.decompress(b"".join(idat))
    stride = width * channels
    count = height if rows < 0 else min(rows, height)
    if len(raw) < count * (stride + 1):
        raise PngError(f"{path}: truncated image data")
    out: List[bytearray] = []
    prev = bytearray(stride)
    for y in range(count):
        start = y * (stride + 1)
        kind, line = raw[start], bytearray(raw[start + 1:start + 1 + stride])
        if kind == 1:
            for i in range(channels, stride):
                line[i] = (line[i] + line[i - channels]) & 0xFF
        elif kind == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif kind == 3:
            for i in range(stride):
                left = line[i - channels] if i >= channels else 0
                line[i] = (line[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif kind == 4:
            for i in range(stride):
                left = line[i - channels] if i >= channels else 0
                up_left = prev[i - channels] if i >= channels else 0
                line[i] = (line[i] + _paeth(left, prev[i], up_left)) & 0xFF
        elif kind != 0:
            raise PngError(f"{path}: bad filter type {kind} on row {y}")
        out.append(line)
        prev = line
    return width, height, channels, out


def sample_points(width: int, height: int) -> List[Tuple[int, int]]:
    return [(min(2, width - 1), min(2, height - 1)), (min(4, width - 1), min(height // 8, height - 1))]


def dark_void_problems(path: Path) -> List[str]:
    try:
        head = path.read_bytes()[:33]
        if not head.startswith(PNG_SIGNATURE) or head[12:16] != b"IHDR":
            raise PngError(f"{path}: not a PNG")
        width, height = struct.unpack(">II", head[16:24])
        points = sample_points(width, height)
        _, _, channels, rows = read_png(path, rows=max(y for _, y in points) + 1)
    except PngError as exc:
        return [str(exc)]
    except (zlib.error, struct.error, ValueError, IndexError) as exc:
        return [f"{path}: unreadable PNG ({type(exc).__name__}: {exc})"]
    problems = []
    for x, y in points:
        rgb = tuple(rows[y][x * channels:x * channels + 3])
        if any(v > ref + TOLERANCE for v, ref in zip(rgb, VOID)):
            problems.append(f"{path}: pixel ({x}, {y}) is #{bytes(rgb).hex().upper()}, not the #030406 void (±{TOLERANCE})")
    return problems


# Not UI screens over the void: the Metal field render (`metal-*`), and the Pocket Pond, whose sky bakes stars and the
# sun into the rows above the horizon (`02-pocket-pond*`). Every other shot keeps the strict check.
NOT_VOID_PREFIXES = ("metal-", "02-pocket-pond")


def screenshots(root: Path) -> List[Path]:
    return sorted(p for p in root.rglob("*") if p.is_file() and p.suffix.lower() == ".png"
                  and not p.name.lower().startswith(NOT_VOID_PREFIXES))


def verify_dark_void(root: Path) -> int:
    shots = screenshots(root)
    if not shots:
        print(f"extract_xcresult_shots: FAIL no screenshots under {root}", file=sys.stderr)
        return 1
    problems = [problem for shot in shots for problem in dark_void_problems(shot)]
    for problem in problems:
        print(f"  FAIL {problem}", file=sys.stderr)
    print(f"extract_xcresult_shots: dark void {'FAIL' if problems else 'PASS'} ({len(shots)} screenshot(s))")
    return 1 if problems else 0


def attachment_name(entry: dict) -> str:
    name = entry.get("suggestedHumanReadableName") or entry.get("exportedFileName") or "attachment"
    stem = EXPORT_TAIL_RE.sub("", Path(name).stem)
    stem = re.sub(r"[^A-Za-z0-9._-]+", "-", stem).strip("-.") or "attachment"
    return f"{stem}.png"


def _manifest_attachments(manifest: object) -> Iterable[dict]:
    for test in manifest if isinstance(manifest, list) else []:
        for entry in test.get("attachments", []) if isinstance(test, dict) else []:
            if isinstance(entry, dict) and entry.get("exportedFileName"):
                yield entry


def extract(bundle: Path, out_dir: Path, allow_empty: bool = False) -> int:
    if not bundle.is_dir():
        print(f"extract_xcresult_shots: FAIL no result bundle {bundle}", file=sys.stderr)
        return 1
    out_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="goose-xcresult-") as tmp:
        export = Path(tmp)
        subprocess.run(["xcrun", "xcresulttool", "export", "attachments", "--path", str(bundle),
                        "--output-path", str(export)], check=True)
        manifest_path = export / "manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8")) if manifest_path.is_file() else []
        entries = list(_manifest_attachments(manifest))
        if not entries:  # no manifest: keep the exported names
            entries = [{"exportedFileName": p.name} for p in sorted(export.iterdir()) if p.name != "manifest.json"]
        copied = 0
        for entry in entries:
            source = export / entry["exportedFileName"]
            if not source.is_file() or not source.read_bytes()[:8] == PNG_SIGNATURE:
                continue
            target = out_dir / attachment_name(entry)
            n = 2
            while target.exists():
                target = out_dir / f"{attachment_name(entry)[:-4]}-{n}.png"
                n += 1
            shutil.copyfile(source, target)
            copied += 1
    print(f"extract_xcresult_shots: {copied} PNG attachment(s) from {bundle.name} -> {out_dir}")
    return 0 if copied or allow_empty else 1


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--extract-xcresult", type=Path, metavar="BUNDLE", help="an .xcresult bundle to export")
    parser.add_argument("--out-dir", type=Path, help="where extracted PNGs go")
    parser.add_argument("--verify-dark-void", type=Path, metavar="DIR", help="check every screenshot PNG under DIR")
    parser.add_argument("--allow-empty", action="store_true",
                        help="with --extract-xcresult: a bundle with no PNG attachment passes (a unit-test run)")
    args = parser.parse_args(argv)
    if not args.extract_xcresult and not args.verify_dark_void:
        parser.error("give --extract-xcresult and/or --verify-dark-void")
    if args.extract_xcresult:
        if not args.out_dir:
            parser.error("--extract-xcresult needs --out-dir")
        rc = extract(args.extract_xcresult, args.out_dir, allow_empty=args.allow_empty)
        if rc:
            return rc
    return verify_dark_void(args.verify_dark_void) if args.verify_dark_void else 0


if __name__ == "__main__":
    raise SystemExit(main())
