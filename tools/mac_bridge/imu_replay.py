"""Offline replay of Goose NOOPIMU2 bundles. Signal time is strap UTC, independent of arrival time."""

import csv
import hashlib
import io
import itertools
import json
import math
import struct
import tempfile
import zipfile
import zlib
from datetime import datetime, timezone
from pathlib import Path
from statistics import median

AXES = ("ax", "ay", "az", "gx", "gy", "gz")
MAX_FRAMES = 24 * 3600
HEADER = struct.Struct(">8sqii")
BLOCK = struct.Struct(">iii")
RECORD = struct.Struct(">qqi")
COLUMNS = struct.Struct("<600h")


def require(ok):
    if not ok:
        raise ValueError("Invalid IMU session")


def decode(data):
    reader = io.BytesIO(data)
    def exact(n):
        raw = reader.read(n)
        require(len(raw) == n)
        return raw
    magic, _, rate, axes = HEADER.unpack(exact(HEADER.size))
    require((magic,rate,axes) == (b"NOOPIMU2",100,6))
    seconds = {}
    while reader.tell() < len(data):
        count, size, length = BLOCK.unpack(exact(BLOCK.size))
        require(1 <= count <= 30 and size == count*1220 and 0 < length <= size+128)
        inflater = zlib.decompressobj()
        try:
            raw = inflater.decompress(exact(length),size+1)
        except zlib.error as exc:
            raise ValueError("Invalid compressed block") from exc
        require(len(raw) == size and inflater.eof and not inflater.unused_data and not inflater.unconsumed_tail)
        for off in range(0,size,1220):
            second, _, n = RECORD.unpack_from(raw,off)
            require(0 <= second <= 0xffffffff and n == 1200 and second not in seconds and len(seconds)<MAX_FRAMES)
            seconds[second] = raw[off+20:off+1220]
    return dict(sorted(seconds.items()))


def _manifest(data):
    def unique(pairs):
        result = dict(pairs)
        require(len(result) == len(pairs))
        return result
    m = json.loads(data, object_pairs_hook=unique)
    require(isinstance(m,dict) and m.keys() == {"schema","format","sampleRateHz","axes","frames","partial","dropped","markers","sha256"})
    for k in ("schema","sampleRateHz","axes","frames","dropped"):
        require(type(m[k]) is int and m[k] >= 0)
    require((m["schema"],m["format"],m["sampleRateHz"],m["axes"]) == (1,"NOOPIMU2",100,6))
    require(type(m["partial"]) is bool and isinstance(m["markers"],list))
    for marker in m["markers"]:
        require(isinstance(marker,dict) and marker.keys() == {"kind","elapsedMs"} and
                marker["kind"] in ("TACK","GYBE","MARK","HEEL","NOTE") and type(marker["elapsedMs"]) is int and marker["elapsedMs"]>=0)
    return m


def _container_ends_at_eof(path):
    """The end-of-central-directory record and its declared comment must be the file's last bytes."""
    with open(path, "rb") as source:
        size = source.seek(0, 2)
        source.seek(max(0, size-22-0xffff))
        tail = source.read()
    at = tail.rfind(b"PK\x05\x06")
    return at >= 0 and len(tail)-at >= 22 and at+22+struct.unpack_from("<H",tail,at+20)[0] == len(tail)


def verify(path):
    require(_container_ends_at_eof(path))
    with zipfile.ZipFile(path) as bundle:
        require(sorted(bundle.namelist()) == ["manifest.json","session.imus"])
        require(bundle.getinfo("manifest.json").file_size <= 4*1024*1024)
        require(bundle.getinfo("session.imus").file_size <= MAX_FRAMES*1400)
        m = _manifest(bundle.read("manifest.json"))
        payload = bundle.read("session.imus")
    require(hashlib.sha256(payload).hexdigest() == m["sha256"])
    frames = decode(payload)
    require(len(frames) == m["frames"])
    return m, frames


def mean_accel(raw):
    cols = COLUMNS.unpack(raw)
    return tuple(sum(cols[a*100:(a+1)*100])/(4096*100) for a in range(3))


def compare_gravity(frames, reference):
    """Exact strap-second join, 100-sample boxcar; center axes separately to remove DC orientation."""
    pairs = [(mean_accel(frames[s]),reference[s]) for s in sorted(frames.keys() & reference.keys())]
    terms = []
    for a in range(3):
        x = [p[0][a] for p in pairs]
        y = [p[1][a] for p in pairs]
        if not x:
            terms.append((0,0,0))
            continue
        # A rounded mean can differ from identical samples, so a constant series is centred to exact zeros.
        def centred(v):
            if min(v) == max(v):
                return [0.0]*len(v)
            mean = math.fsum(v)/len(v)
            return [i-mean for i in v]
        dx, dy = centred(x), centred(y)
        terms.append((math.fsum(i*j for i,j in zip(dx,dy)),
                      math.fsum(i*i for i in dx),math.fsum(j*j for j in dy)))
    def coefficient(c, xx, yy):
        return max(-1.,min(1.,c/math.sqrt(xx*yy))) if xx and yy else None
    return dict(matched_seconds=len(pairs),r=coefficient(*map(math.fsum,zip(*terms))),
                axis_r=[coefficient(*v) for v in terms])


def read_gravity(path):
    reference = {}
    with path.open(newline="") as source:
        for row in csv.DictReader(source):
            second = int(row["unix"])
            value = tuple(float(row["gravity_"+axis]) for axis in "xyz")
            require(second not in reference and all(map(math.isfinite,value)))
            reference[second] = value
    return reference


def samples(raw):
    cols = COLUMNS.unpack(raw)
    return zip(*(cols[i:i+100] for i in range(0,600,100)))


def write_signals(folder, frames):
    with (folder/"imu.csv").open("w",newline="") as out:
        csv_rows = csv.writer(out)
        csv_rows.writerow(["unix_s"]+[a+"_lsb" for a in AXES])
        # A separate WFDB record per contiguous span keeps missing strap seconds visible.
        for segment, (_,group) in enumerate(itertools.groupby(enumerate(frames),lambda p:p[1]-p[0]),1):
            seconds = [s for _,s in group]
            base = "imu" if segment==1 else f"imu_{segment}"
            checksums = [0]*6
            initial = None
            # WFDB reserves the minimum code for missing samples; widen only where int16 would collide.
            wide = any(-32768 in COLUMNS.unpack(frames[s]) for s in seconds)
            fmt = 32 if wide else 16
            pack = struct.Struct("<6i" if wide else "<6h")
            with (folder/(base+".dat")).open("wb") as signals:
                for s in seconds:
                    for i, row in enumerate(samples(frames[s])):
                        initial = initial or row
                        signals.write(pack.pack(*row))
                        csv_rows.writerow((f"{s}.{i*10:03d}",*row))
                        for a,v in enumerate(row): checksums[a] += v
            date = datetime.fromtimestamp(seconds[0],timezone.utc).strftime("%H:%M:%S %d/%m/%Y")
            with (folder/(base+".hea")).open("w") as header:
                header.write(f"{base} 6 100 {100*len(seconds)} {date}\n")
                for a in range(6):
                    scale = "4096(0)/g" if a<3 else "16.384(0)/deg/s"
                    checksum = (checksums[a]+32768)%65536-32768
                    header.write(f"{base}.dat {fmt} {scale} 16 0 {initial[a]} {checksum} 0 {AXES[a]}\n")


def parquet(folder):
    """Parquet is optional. A backend that fails leaves no partial file and never costs the CSV or WFDB."""
    try:
        return _write_parquet(folder)
    except Exception as exc:
        (folder/"imu.parquet").unlink(missing_ok=True)
        return f"failed ({type(exc).__name__}); CSV and WFDB kept"


def _write_parquet(folder):
    try:
        import pyarrow.csv as pc
        import pyarrow.parquet as pq
    except ImportError:
        try:
            import duckdb
        except ImportError:
            return "unavailable (install local pyarrow or duckdb)"
        with duckdb.connect(config={"autoinstall_known_extensions":"false"}) as db:
            db.read_csv(str(folder/"imu.csv")).write_parquet(str(folder/"imu.parquet"))
    else:
        with pc.open_csv(folder/"imu.csv") as reader, pq.ParquetWriter(folder/"imu.parquet",reader.schema) as writer:
            for batch in reader: writer.write_batch(batch)
    return "written"


def run(path, out=None, gravity=None, write_parquet=False):
    m, frames = verify(path)
    span = max(frames)-min(frames)+1 if frames else 0
    # T-MG-04 specifies an initial five minutes at rest. Report a measurement, not a rest classifier.
    first = next(iter(frames), 0)
    norms = [math.sqrt(sum(v*v for v in row[:3])) for s in frames if s-first<300
             for row in samples(frames[s])]
    rest = median(norms) if norms else None
    report = dict(samples=100*len(frames),covered_seconds=len(frames),span_seconds=span,
                  effective_hz=100*len(frames)/span if span else None,dropped_frames=m["dropped"],
                  initial_5min_median_accel_norm_lsb=rest,initial_norm_within_5pct_of_4096=None if rest is None else abs(rest/4096-1)<=0.05,
                  partial=m["partial"],sha256=m["sha256"],markers=m["markers"])
    if gravity is not None:
        report["gravity"] = compare_gravity(frames,read_gravity(gravity))
    if out is not None:
        require(not out.exists())
        out.parent.mkdir(parents=True,exist_ok=True)
        with tempfile.TemporaryDirectory(dir=out.parent) as temp:
            staging = Path(temp)/"imu"
            staging.mkdir(mode=0o700)
            write_signals(staging,frames)
            if write_parquet: report["parquet"] = parquet(staging)
            (staging/"manifest.json").write_text(json.dumps(m,sort_keys=True)+"\n")
            staging.rename(out)
    return report
