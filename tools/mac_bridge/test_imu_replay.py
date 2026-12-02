import base64
from contextlib import redirect_stdout
import io
import csv
import hashlib
import json
import struct
import tempfile
import unittest
from unittest.mock import patch
import zipfile
import zlib
from pathlib import Path

from tools.mac_bridge import goose_bridge as bridge
from tools.mac_bridge import imu_replay as imu


def fixture(seconds=(100, 101, 103)):
    # DataOutputStream BE file/block/record headers, StreamPersistence LE signed columns.
    raw = b""
    for ts in seconds:
        cols = [v for v in (ts, -ts, 4096, -32767, 4, 25) for _ in range(100)]
        raw += struct.pack(">qqi", ts, ts * 1000 + 18, 1200) + struct.pack("<600h", *cols)
    packed = zlib.compress(raw)
    return struct.pack(">8sqiiiii", b"NOOPIMU2", 0, 100, 6, len(seconds), len(raw), len(packed)) + packed


class ImuReplayTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def bundle(self, data, digest=None, frames=3):
        path = self.root / "capture.zip"
        with zipfile.ZipFile(path, "w") as out:
            out.writestr("session.imus", data)
            out.writestr("manifest.json", json.dumps(dict(schema=1, format="NOOPIMU2", sampleRateHz=100,
                axes=6, frames=frames, dropped=2, partial=False, sha256=digest or hashlib.sha256(data).hexdigest(),
                markers=[dict(elapsedMs=1500, kind="TACK")])))
        return path

    def test_android_layout_round_trip_csv_and_gap_honest_wfdb(self):
        path = self.bundle(fixture())
        folder = self.root / "replay"
        report = imu.run(path, folder)
        self.assertEqual((300, 3, 75.0, 2), tuple(report[k] for k in
                         ("samples", "covered_seconds", "effective_hz", "dropped_frames")))
        self.assertEqual("TACK", report["markers"][0]["kind"])
        with (folder / "imu.csv").open() as stream:
            rows = list(csv.DictReader(stream))
        self.assertEqual(("100.000", "100", "-32767"), tuple(rows[0][k] for k in ("unix_s", "ax_lsb", "gx_lsb")))
        self.assertEqual("103.990", rows[-1]["unix_s"])
        self.assertEqual((100, -100, 4096, -32767, 4, 25), struct.unpack("<6h",(folder/"imu.dat").read_bytes()[:12]))
        self.assertIn("6 100 200", (folder/"imu.hea").read_text())
        self.assertIn("4096(0)/g", (folder/"imu.hea").read_text())
        self.assertIn("16.384(0)/deg/s", (folder/"imu.hea").read_text())
        self.assertTrue((folder/"imu_2.hea").exists())
        result = io.StringIO()
        with redirect_stdout(result):
            self.assertEqual(0, bridge.main(["imu-verify", "--archive", str(path)]))
        self.assertEqual(report, json.loads(result.getvalue()))

    def test_current_jvm_writer_golden_preserves_all_six_signed_columns(self):
        payload = base64.b64decode((Path(__file__).parent/"fixtures"/"android_imu2.b64").read_bytes())
        self.assertEqual("ba9275e39553e48d4ad7370e7e8be0e869fc4abe44277881ac35f1696178b8a2",
                         hashlib.sha256(payload).hexdigest())
        [(second, raw)] = imu.decode(payload).items()
        self.assertEqual(1700000000, second)
        self.assertEqual(tuple(range(-280,320)), struct.unpack("<600h",raw))

    def test_sha_tamper_refuses_before_any_output(self):
        path = self.bundle(fixture(), "0"*64)
        folder = self.root/"out"
        with self.assertRaises(ValueError): imu.run(path, folder)
        self.assertFalse(folder.exists())

    def test_rehashed_truncation_and_compressed_trailing_bytes_refused(self):
        full = fixture()
        for data in (full[:-1], full+b"x", full[:24], full[:23]):
            with self.subTest(length=len(data)), self.assertRaises(ValueError):
                imu.run(self.bundle(data))
        length = struct.unpack_from(">i",full,32)[0]
        with self.assertRaises(ValueError):
            imu.run(self.bundle(full[:32]+struct.pack(">i",length+1)+full[36:]+b"x"))

    def test_optional_parquet_absence_keeps_verified_csv_and_wfdb(self):
        path = self.bundle(fixture())
        out = self.root/"offline"
        with patch.dict("sys.modules",{"pyarrow":None,"duckdb":None}):
            result = imu.run(path,out,write_parquet=True)
        self.assertIn("unavailable",result["parquet"])
        self.assertTrue((out/"imu.csv").is_file())
        self.assertTrue((out/"imu.hea").is_file())
        self.assertFalse((out/"imu.parquet").exists())

    def test_gravity_downsampling_pearson_and_flat_axis_abstention(self):
        rows = imu.decode(fixture())
        gravity = {s:(-s/4096, s/4096, 1) for s in rows}
        self.assertEqual(-1.0, imu.compare_gravity(rows,gravity)["r"])
        self.assertIsNone(imu.compare_gravity(rows,gravity)["axis_r"][2])
        self.assertIsNone(imu.compare_gravity(rows,{})["r"])

    def test_repeated_inexact_constant_abstains_instead_of_claiming_correlation(self):
        # Sixty 410s and forty 409s average 409.6 LSB, which is 0.1 g: summing three of those rounds the mean.
        raw = struct.pack("<600h", *([410]*60+[409]*40)*3, *[0]*300)
        rows = {s: raw for s in (100, 101, 102)}
        self.assertEqual((0.1, 0.1, 0.1), imu.mean_accel(raw))
        result = imu.compare_gravity(rows, {s: (0.1, 0.1, 0.1) for s in rows})
        self.assertEqual(3, result["matched_seconds"])
        self.assertIsNone(result["r"])
        self.assertEqual([None]*3, result["axis_r"])

    def test_bytes_after_the_zip_container_are_refused(self):
        path = self.bundle(fixture())
        clean = path.read_bytes()
        imu.run(path)
        # The last case repeats the end record, so only zipfile's own directory check can refuse it.
        for tail, refusal in ((b"x", ValueError), (b"\0"*22, ValueError), (clean[-22:], zipfile.BadZipFile)):
            with self.subTest(tail=len(tail)):
                path.write_bytes(clean+tail)
                with self.assertRaises(refusal): imu.run(path, self.root/"trailing")
                self.assertFalse((self.root/"trailing").exists())
        with zipfile.ZipFile(path, "w") as out:
            out.comment = b"declared"
            out.writestr("session.imus", fixture())
            out.writestr("manifest.json", zipfile.ZipFile(io.BytesIO(clean)).read("manifest.json"))
        self.assertEqual(3, imu.run(path)["covered_seconds"])

    def test_failing_parquet_backend_keeps_verified_csv_and_wfdb(self):
        def broken(folder):
            (folder/"imu.parquet").write_bytes(b"PAR1 partial")
            raise OSError("backend failed")
        header_only = struct.pack(">8sqii", b"NOOPIMU2", 0, 100, 6)
        for name, data, frames in (("full", fixture(), 3), ("empty", header_only, 0)):
            with self.subTest(name), patch.object(imu, "_write_parquet", broken):
                out = self.root/name
                result = imu.run(self.bundle(data, frames=frames), out, write_parquet=True)
                self.assertEqual("failed (OSError); CSV and WFDB kept", result["parquet"])
                self.assertEqual(100*frames, result["samples"])
                self.assertEqual(100*frames+1, len((out/"imu.csv").read_text().splitlines()))
                self.assertEqual(frames > 0, (out/"imu.hea").is_file())
                self.assertTrue((out/"manifest.json").is_file())
                self.assertFalse((out/"imu.parquet").exists())
