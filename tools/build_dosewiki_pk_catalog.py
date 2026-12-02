#!/usr/bin/env python3
"""Build the bundled Public Domain (CC0 1.0) dose.wiki offline substance phase-envelope catalog.

Fetches ONLY from the official public unauthenticated dose.wiki v1 API
(`https://dose.wiki/api/v1`, inspected via `https://dose.wiki/api/v1/openapi.json`)
and extracts STRICTLY CC0 1.0 structured numeric & identifier fields:
  - slug, name, clean aliases, psychoactive/chemical class
  - primary route, standard dose unit (mg, µg, g, mL, IU), typical (light/common) dose
  - per-route subjective duration phase bounds (onset, comeup, peak, offset, total, after-effects) in minutes

STRICTLY EXCLUDED (never read or emitted):
  - TripSit `interactions` data or combination guidance (non-CC0)
  - Any CC BY-SA PsychonautWiki prose or article descriptions (`summary`, `subjective_effects`,
    `pharmacology`, `tolerance`, `harm_potential`, `history_culture`, `legality`, `notes`, etc.)
  - ProtestKit `reagent_testing` data (third-party terms)
  - Replication media/images/audio, molecule SVGs, legacy trip reports, or medical advice
  - Plasma elimination half-life (`half_life` / `half_life_notes`) — never fabricated or imported;
    compounds render strictly as `KineticModel.PhaseEnvelope` (`halfLifeHours = null`).

Tier 1 Clinical Priority:
  Any record colliding with Goose's 20 curated FDA DailyMed / clinical profiles in
  `PkCompoundCatalog.ALL` (by slug, name, or alias) is skipped so Tier 1 always remains canonical.

Licence: Public Domain (CC0 1.0 Universal) — dose.wiki structured dataset & normalization work
         (https://dose.wiki/docs/license), excluding third-party `interactions` and media.
Stdlib only; zero third-party Python dependencies.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import hashlib
import io
import json
import math
import re
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

TABLE_FORMAT = 1
API_BASE = "https://dose.wiki/api/v1"
LICENSE_URL = "https://dose.wiki/docs/license"

TSV_COLUMNS = [
    "slug",
    "name",
    "aliases",
    "psychoactive_class",
    "route",
    "dose_unit",
    "typical_dose",
    "onset_min_min",
    "onset_max_min",
    "comeup_min_min",
    "comeup_max_min",
    "peak_min_min",
    "peak_max_min",
    "offset_min_min",
    "offset_max_min",
    "total_min_min",
    "total_max_min",
    "after_min_min",
    "after_max_min",
]

# All 20 Tier 1 curated clinical compound IDs, names, and aliases in `PkCompoundCatalog.ALL`.
TIER1_RESERVED_RAW = {
    "caffeine",
    "ethanol",
    "alcohol",
    "electrolytes_sodium",
    "electrolytes",
    "sodium",
    "semaglutide_sc",
    "semaglutide_oral",
    "semaglutide",
    "ozempic",
    "wegovy",
    "rybelsus",
    "tirzepatide_sc",
    "tirzepatide",
    "mounjaro",
    "zepbound",
    "liraglutide_sc",
    "liraglutide",
    "victoza",
    "saxenda",
    "l_theanine",
    "l-theanine",
    "theanine",
    "magnesium_glycinate",
    "magnesium_bisglycinate",
    "magnesium_l_threonate",
    "magnesium",
    "melatonin_ir",
    "melatonin_er",
    "melatonin",
    "creatine_monohydrate",
    "creatine",
    "alpha_gpc",
    "alpha-gpc",
    "l_tyrosine",
    "l-tyrosine",
    "tyrosine",
    "rhodiola_rosea",
    "rhodiola",
    "ashwagandha",
    "nicotine_buccal",
    "nicotine",
    "nicotine_pouch",
    "vitamin_d3",
    "vitamin_d",
    "cholecalciferol",
    "omega_3",
    "fish_oil",
    "epa_dha",
}

DURATION_UNIT_TO_MINUTES: Dict[str, float] = {
    "second": 1.0 / 60.0,
    "seconds": 1.0 / 60.0,
    "sec": 1.0 / 60.0,
    "s": 1.0 / 60.0,
    "minute": 1.0,
    "minutes": 1.0,
    "min": 1.0,
    "mins": 1.0,
    "hour": 60.0,
    "hours": 60.0,
    "houres": 60.0,
    "hours hours": 60.0,
    "hr": 60.0,
    "hrs": 60.0,
    "h": 60.0,
    "day": 1440.0,
    "days": 1440.0,
}

ROUTE_NORMALIZATION: Dict[str, str] = {
    "oral": "ORAL",
    "sublingual": "SUBLINGUAL",
    "buccal": "BUCCAL",
    "subcutaneous": "SUBCUTANEOUS",
    "sc": "SUBCUTANEOUS",
    "transdermal": "TRANSDERMAL",
    "inhaled": "INHALED",
    "inhalation": "INHALED",
    "smoked": "INHALED",
    "vaporized": "INHALED",
    "vapourized": "INHALED",
    "insufflated": "INSUFFLATED",
    "intramuscular": "INTRAMUSCULAR",
    "i.m.": "INTRAMUSCULAR",
    "im": "INTRAMUSCULAR",
    "rectal": "RECTAL",
    "intravenous": "IV_BOLUS",
    "iv": "IV_BOLUS",
}

ROUTE_PREFERENCE_ORDER = [
    "ORAL",
    "SUBLINGUAL",
    "BUCCAL",
    "SUBCUTANEOUS",
    "TRANSDERMAL",
    "INHALED",
    "INSUFFLATED",
    "INTRAMUSCULAR",
    "RECTAL",
    "IV_BOLUS",
]

DOSE_UNIT_NORMALIZATION: Dict[str, str] = {
    "mg": "mg",
    "µg": "µg",
    "μg": "µg",
    "ug": "µg",
    "mcg": "µg",
    "g": "g",
    "gm": "g",
    "ml": "mL",
    "iu": "IU",
}

SLUG_RE = re.compile(r"^[a-z0-9]+(?:-[a-z0-9]+)*$")
BANNED_TEXT_RE = re.compile(
    r"(tripsit|psychonautwiki|cc\s*by-sa|http://|https://|\[cite:|medical advice|protestkit)",
    re.IGNORECASE,
)


def norm_key(raw: str) -> str:
    return re.sub(r"[^a-z0-9]+", "_", raw.strip().lower()).strip("_")


TIER1_RESERVED_KEYS: Set[str] = {norm_key(k) for k in TIER1_RESERVED_RAW}


def sanitize_token(raw: str, max_len: int = 48) -> str:
    s = raw.replace("\t", " ").replace("\r", " ").replace("\n", " ").replace("|", "/")
    s = re.sub(r"\s+", " ", s).strip(" ,;.")
    if len(s) > max_len:
        return ""
    if not s or BANNED_TEXT_RE.search(s):
        return ""
    # Restrict to clean printable ASCII + micro/degree/dash symbols so the TSV stays lean & portable.
    if any(ord(ch) < 32 or (ord(ch) > 126 and ch not in "µμ–—αβγ") for ch in s):
        return ""
    return s


def fmt_num(val: float) -> str:
    if not math.isfinite(val) or abs(val) < 1e-9:
        return "0"
    if abs(val) >= 100:
        s = f"{val:.1f}"
    elif abs(val) >= 10:
        s = f"{val:.2f}"
    else:
        s = f"{val:.3f}"
    if "." in s:
        s = s.rstrip("0").rstrip(".")
    return "0" if s in ("", "-0") else s


def fetch_json(url: str) -> Dict[str, Any]:
    last_err: Optional[Exception] = None
    for attempt in range(5):
        req = urllib.request.Request(
            url,
            headers={
                "User-Agent": "goose-dosewiki-cc0-catalog-builder/1.0",
                "Accept": "application/json",
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=25) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as err:
            last_err = err
            if err.code in (429, 502, 503, 504):
                time.sleep(1.0 * (2**attempt))
                continue
            raise
        except Exception as err:  # noqa: BLE001
            last_err = err
            time.sleep(0.5 * (2**attempt))
    raise RuntimeError(f"Failed fetching {url}: {last_err}")


def fetch_or_load_all(cache_dir: Path, allow_download: bool, workers: int) -> List[Dict[str, Any]]:
    cache_dir.mkdir(parents=True, exist_ok=True)
    index_path = cache_dir / "_index.json"

    if index_path.is_file():
        slugs: List[str] = json.loads(index_path.read_text(encoding="utf-8"))
    else:
        if not allow_download:
            raise FileNotFoundError(
                f"Missing cached substance index at {index_path} (run without --offline to fetch)"
            )
        slugs = []
        cursor: Optional[str] = None
        while True:
            url = f"{API_BASE}/substances?limit=100" + (f"&cursor={cursor}" if cursor else "")
            page = fetch_json(url)
            slugs.extend(item["slug"] for item in page.get("data", []) if item.get("slug"))
            pag = page.get("pagination") or {}
            if not pag.get("has_more") or not pag.get("next_cursor"):
                break
            cursor = pag["next_cursor"]
        slugs = sorted(set(slugs))
        index_path.write_text(json.dumps(slugs, indent=2) + "\n", encoding="utf-8")

    missing = [s for s in slugs if not (cache_dir / f"{s}.json").is_file()]
    if missing:
        if not allow_download:
            raise FileNotFoundError(
                f"Missing {len(missing)} cached substance JSON files in {cache_dir} (first: {missing[0]})"
            )
        print(f"Fetching {len(missing)} substance records from {API_BASE} ...", file=sys.stderr)

        def _fetch_one(slug: str) -> None:
            doc = fetch_json(f"{API_BASE}/substances/{slug}")
            (cache_dir / f"{slug}.json").write_text(
                json.dumps(doc, ensure_ascii=False),
                encoding="utf-8",
            )

        with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
            futs = {pool.submit(_fetch_one, s): s for s in missing}
            for fut in concurrent.futures.as_completed(futs):
                fut.result()

    docs: List[Dict[str, Any]] = []
    for slug in sorted(slugs):
        raw = json.loads((cache_dir / f"{slug}.json").read_text(encoding="utf-8"))
        if isinstance(raw, dict) and isinstance(raw.get("data"), dict):
            docs.append(raw["data"])
    return docs


def parse_stage_minutes(stages: Dict[str, Any], key: str) -> Optional[Tuple[float, float]]:
    obj = stages.get(key)
    if not isinstance(obj, dict):
        return None
    lo_raw = obj.get("min")
    hi_raw = obj.get("max")
    if lo_raw is None and hi_raw is None:
        return None
    unit_raw = str(obj.get("unit") or "").strip().lower()
    mul = DURATION_UNIT_TO_MINUTES.get(unit_raw)
    if mul is None:
        return None
    try:
        lo = float(lo_raw if lo_raw is not None else hi_raw) * mul
        hi = float(hi_raw if hi_raw is not None else lo_raw) * mul
    except (TypeError, ValueError):
        return None
    if not (math.isfinite(lo) and math.isfinite(hi)):
        return None
    if lo > hi:
        lo, hi = hi, lo
    if lo < 0.0 or hi <= 0.0:
        return None
    return (lo, hi)


def normalize_route(raw_route: Any) -> Optional[str]:
    if not isinstance(raw_route, str):
        return None
    key = raw_route.strip().lower()
    if key in ROUTE_NORMALIZATION:
        return ROUTE_NORMALIZATION[key]
    if "(oral)" in key:
        return "ORAL"
    return None


def extract_typical_dose(dosage_obj: Any, preferred_route: str) -> Optional[Tuple[str, float]]:
    if not isinstance(dosage_obj, dict):
        return None
    routes = dosage_obj.get("routes")
    if not isinstance(routes, list):
        return None

    def _from_route(entry: Dict[str, Any]) -> Optional[Tuple[str, float]]:
        ranges = entry.get("dose_ranges")
        if not isinstance(ranges, dict):
            return None
        # Prefer conservative light-to-common range midpoint, falling back to moderate/threshold.
        for tier in ("light", "moderate", "common", "threshold"):
            spec = ranges.get(tier)
            if not isinstance(spec, dict):
                continue
            unit_norm = DOSE_UNIT_NORMALIZATION.get(str(spec.get("unit") or "").strip().lower())
            if not unit_norm:
                continue
            lo_raw = spec.get("min")
            hi_raw = spec.get("max")
            if lo_raw is None and hi_raw is None:
                continue
            try:
                lo = float(lo_raw) if lo_raw is not None else None
                hi = float(hi_raw) if hi_raw is not None else None
            except (TypeError, ValueError):
                continue
            if lo is not None and hi is not None and math.isfinite(lo) and math.isfinite(hi) and lo > 0 and hi > 0:
                val = 0.5 * (lo + hi)
            elif lo is not None and math.isfinite(lo) and lo > 0:
                val = lo
            elif hi is not None and math.isfinite(hi) and hi > 0:
                val = hi
            else:
                continue
            return (unit_norm, val)
        return None

    # 1. Exact matching route first
    for r in routes:
        if isinstance(r, dict) and normalize_route(r.get("route")) == preferred_route:
            res = _from_route(r)
            if res is not None:
                return res
    # 2. Fallback to any valid standard-unit route on the same substance
    for r in routes:
        if isinstance(r, dict):
            res = _from_route(r)
            if res is not None:
                return res
    return None


@dataclass(frozen=True)
class DoseWikiRow:
    slug: str
    name: str
    aliases: Tuple[str, ...]
    classes: Tuple[str, ...]
    route: str
    dose_unit: str
    typical_dose: float
    onset_min: float
    onset_max: float
    comeup_min: float
    comeup_max: float
    peak_min: float
    peak_max: float
    offset_min: float
    offset_max: float
    total_min: float
    total_max: float
    after_min: float
    after_max: float


def is_explicitly_non_cc0(data: Dict[str, Any]) -> bool:
    for key in ("license", "licence", "license_id", "rights"):
        val = data.get(key)
        if isinstance(val, str) and val.strip():
            low = val.lower()
            if "cc0" not in low and "public domain" not in low:
                return True
    return False


def extract_row(data: Dict[str, Any]) -> Tuple[Optional[DoseWikiRow], str]:
    """Strictly extracts CC0 structured fields from one SubstanceDetail object.

    Returns `(row, status)` where status is `"ok"`, `"tier1_collision"`, `"non_cc0"`, or `"incomplete"`.
    """
    if is_explicitly_non_cc0(data):
        return None, "non_cc0"

    slug = str(data.get("slug") or "").strip().lower()
    if not slug or not SLUG_RE.match(slug):
        return None, "incomplete"

    ident = data.get("identification") if isinstance(data.get("identification"), dict) else {}
    raw_name = str(data.get("title") or ident.get("common_name") or "").strip()
    name = sanitize_token(raw_name, max_len=64)
    if len(name) < 2:
        return None, "incomplete"

    # Check Tier 1 clinical priority collision against slug, canonical name, and alternative names.
    raw_alts = ident.get("alternative_names") if isinstance(ident.get("alternative_names"), list) else []
    candidate_keys = [norm_key(slug), norm_key(name)] + [
        norm_key(str(a)) for a in raw_alts if isinstance(a, str)
    ]
    if any(k in TIER1_RESERVED_KEYS for k in candidate_keys):
        return None, "tier1_collision"

    # Pick the single best route with valid total_duration + (onset or peak).
    dur_obj = data.get("duration") if isinstance(data.get("duration"), dict) else {}
    dur_routes = dur_obj.get("routes") if isinstance(dur_obj.get("routes"), list) else []
    route_candidates: List[Tuple[int, int, int, str, Tuple[Optional[Tuple[float, float]], ...]]] = []
    for r in dur_routes:
        if not isinstance(r, dict):
            continue
        r_norm = normalize_route(r.get("route"))
        if r_norm is None:
            continue
        stages = r.get("stages")
        if not isinstance(stages, dict):
            continue
        on = parse_stage_minutes(stages, "onset")
        cu = parse_stage_minutes(stages, "come_up")
        pk = parse_stage_minutes(stages, "peak")
        of = parse_stage_minutes(stages, "offset")
        tot = parse_stage_minutes(stages, "total_duration")
        aft = parse_stage_minutes(stages, "after_effects")
        if tot is None or (on is None and pk is None):
            continue
        # Reject clearly malformed rows where onset exceeds total max.
        if on is not None and on[0] >= tot[1]:
            continue
        completeness = sum(x is not None for x in (on, cu, pk, of, tot))
        pref_idx = ROUTE_PREFERENCE_ORDER.index(r_norm)
        is_oral = 0 if r_norm == "ORAL" else 1
        route_candidates.append((is_oral, -completeness, pref_idx, r_norm, (on, cu, pk, of, tot, aft)))

    if not route_candidates:
        return None, "incomplete"

    route_candidates.sort(key=lambda item: (item[0], item[1], item[2]))
    _, _, _, chosen_route, (on, cu, pk, of, tot, aft) = route_candidates[0]
    assert tot is not None

    dose_info = extract_typical_dose(data.get("dosage"), chosen_route)
    if dose_info is None:
        return None, "incomplete"
    dose_unit, typical_dose = dose_info

    # Normalize duration phases monotonically in minutes while never inventing missing stages.
    onset_min, onset_max = on if on is not None else (0.0, 0.0)
    comeup_min, comeup_max = cu if cu is not None else (0.0, 0.0)
    peak_min, peak_max = pk if pk is not None else (0.0, 0.0)
    offset_min, offset_max = of if of is not None else (0.0, 0.0)
    total_min, total_max = tot
    after_min, after_max = aft if aft is not None else (0.0, 0.0)

    # Guarantee total_min >= onset_min and total_max >= onset_max cleanly.
    if total_min < onset_min:
        total_min = onset_min
    if total_max < max(total_min, onset_max):
        total_max = max(total_min, onset_max)
    if total_min <= 0.0:
        return None, "incomplete"

    # Clean aliases (deduplicated case-insensitively, excluding canonical name & Tier 1 keys).
    clean_aliases: List[str] = []
    seen_alias_norm: Set[str] = {norm_key(slug), norm_key(name)}
    for raw_a in raw_alts:
        if not isinstance(raw_a, str):
            continue
        tok = sanitize_token(raw_a, max_len=40)
        if len(tok) < 2:
            continue
        nk = norm_key(tok)
        if not nk or nk in seen_alias_norm or nk in TIER1_RESERVED_KEYS:
            continue
        seen_alias_norm.add(nk)
        clean_aliases.append(tok)
        if len(clean_aliases) >= 8:
            break

    # Clean psychoactive / chemical class labels (structured tags only, no prose).
    cls_obj = data.get("classification") if isinstance(data.get("classification"), dict) else {}
    raw_classes = cls_obj.get("psychoactive_class") if isinstance(cls_obj.get("psychoactive_class"), list) else []
    if not raw_classes and isinstance(cls_obj.get("chemical_class"), list):
        raw_classes = cls_obj["chemical_class"][:2]
    clean_classes: List[str] = []
    seen_cls: Set[str] = set()
    for raw_c in raw_classes:
        if not isinstance(raw_c, str):
            continue
        tok = sanitize_token(raw_c, max_len=36)
        if len(tok) < 2:
            continue
        low = tok.lower()
        if low in seen_cls:
            continue
        seen_cls.add(low)
        clean_classes.append(tok)
        if len(clean_classes) >= 4:
            break
    if not clean_classes:
        clean_classes = ["Other"]

    return (
        DoseWikiRow(
            slug=slug,
            name=name,
            aliases=tuple(clean_aliases),
            classes=tuple(clean_classes),
            route=chosen_route,
            dose_unit=dose_unit,
            typical_dose=typical_dose,
            onset_min=onset_min,
            onset_max=onset_max,
            comeup_min=comeup_min,
            comeup_max=comeup_max,
            peak_min=peak_min,
            peak_max=peak_max,
            offset_min=offset_min,
            offset_max=offset_max,
            total_min=total_min,
            total_max=total_max,
            after_min=after_min,
            after_max=after_max,
        ),
        "ok",
    )


def write_catalog(
    rows: List[DoseWikiRow],
    skipped_tier1: List[str],
    skipped_incomplete: int,
    skipped_non_cc0: int,
    out_tsv: Path,
    out_json: Path,
    build_date: str,
) -> None:
    out_tsv.parent.mkdir(parents=True, exist_ok=True)
    ordered = sorted(rows, key=lambda r: r.slug)

    buf = io.StringIO()
    buf.write("\t".join(TSV_COLUMNS) + "\n")
    for r in ordered:
        fields = [
            r.slug,
            r.name,
            "|".join(r.aliases),
            "|".join(r.classes),
            r.route,
            r.dose_unit,
            fmt_num(r.typical_dose),
            fmt_num(r.onset_min),
            fmt_num(r.onset_max),
            fmt_num(r.comeup_min),
            fmt_num(r.comeup_max),
            fmt_num(r.peak_min),
            fmt_num(r.peak_max),
            fmt_num(r.offset_min),
            fmt_num(r.offset_max),
            fmt_num(r.total_min),
            fmt_num(r.total_max),
            fmt_num(r.after_min),
            fmt_num(r.after_max),
        ]
        buf.write("\t".join(fields) + "\n")

    tsv_bytes = buf.getvalue().encode("utf-8")
    out_tsv.write_bytes(tsv_bytes)
    table_sha = hashlib.sha256(tsv_bytes).hexdigest()

    meta = {
        "tableFormat": TABLE_FORMAT,
        "source": "dose.wiki",
        "sourceUrl": API_BASE,
        "openApiUrl": f"{API_BASE}/openapi.json",
        "licenseUrl": LICENSE_URL,
        "licence": "CC0 1.0",
        "licenceNotice": (
            "Public Domain (CC0 1.0 Universal) — structured numeric duration phases, route, "
            "dose unit, and identifier fields extracted from dose.wiki public API v1. "
            "Strictly excludes TripSit interactions, PsychonautWiki CC BY-SA prose, "
            "ProtestKit reagent data, replication media, trip reports, and plasma half-lives."
        ),
        "epistemicNotice": "Duration phase window (dose.wiki CC0) — not blood concentration",
        "rows": len(ordered),
        "skippedTier1Collisions": sorted(set(skipped_tier1)),
        "skippedIncomplete": skipped_incomplete,
        "skippedNonCc0": skipped_non_cc0,
        "buildDate": build_date,
        "tableSha256": table_sha,
    }
    out_json.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Build bundled CC0 1.0 dose.wiki offline phase-envelope catalog TSV + JSON."
    )
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=Path("/tmp/dosewiki-api-cache"),
        help="Directory to cache downloaded dose.wiki API v1 JSON responses.",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=Path("noop-android/android/app/src/main/assets"),
        help="Output directory for pk-dosewiki-cc0.tsv and pk-dosewiki-cc0.json.",
    )
    parser.add_argument(
        "--offline",
        action="store_true",
        help="Fail instead of fetching from network if cache files are missing.",
    )
    parser.add_argument(
        "--workers",
        type=int,
        default=8,
        help="Concurrent fetch workers when populating --cache-dir.",
    )
    parser.add_argument(
        "--build-date",
        type=str,
        default=datetime.date.today().isoformat(),
        help="ISO build date written into pk-dosewiki-cc0.json.",
    )
    args = parser.parse_args(argv)

    docs = fetch_or_load_all(args.cache_dir, allow_download=not args.offline, workers=args.workers)

    rows: List[DoseWikiRow] = []
    skipped_tier1: List[str] = []
    skipped_incomplete = 0
    skipped_non_cc0 = 0

    for doc in docs:
        row, status = extract_row(doc)
        if status == "ok" and row is not None:
            rows.append(row)
        elif status == "tier1_collision":
            skipped_tier1.append(str(doc.get("slug") or ""))
        elif status == "non_cc0":
            skipped_non_cc0 += 1
        else:
            skipped_incomplete += 1

    out_tsv = args.out_dir / "pk-dosewiki-cc0.tsv"
    out_json = args.out_dir / "pk-dosewiki-cc0.json"
    write_catalog(
        rows=rows,
        skipped_tier1=skipped_tier1,
        skipped_incomplete=skipped_incomplete,
        skipped_non_cc0=skipped_non_cc0,
        out_tsv=out_tsv,
        out_json=out_json,
        build_date=args.build_date,
    )

    tsv_size = out_tsv.stat().st_size
    print(
        f"Built {out_tsv} ({len(rows)} CC0 rows; skipped_tier1={len(skipped_tier1)}, "
        f"skipped_incomplete={skipped_incomplete}, skipped_non_cc0={skipped_non_cc0}; "
        f"size={tsv_size / 1024.0:.1f} KiB)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
