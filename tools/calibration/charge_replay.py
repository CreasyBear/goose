#!/usr/bin/env python3
"""Owner-run leakage-free Charge replay, comparison & evaluation CLI (W5.4, #68).

Pure Python 3 standard library only:
- Zero network imports or calls.
- Zero file writes.
- Read-only SQLite URI against a closed, checkpointed snapshot.
- Symlink-resolving `assert_outside_repo`.
- Strict privacy invariant: NEVER prints literal yyyy-mm-dd dates, file paths,
  device IDs, raw rows, exception text, or tracebacks to stdout or stderr.
- Refusals emit empty stdout and exact `REFUSED: <CODE>\n` to stderr (exit 2,
  or exit 3 for `LEAKAGE_AUDIT_FAILED`).
"""

from __future__ import annotations

import csv
import hashlib
import json
import math
import random
import sqlite3
import sys
from datetime import date
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

if __package__:
    from ._common import (
        REPO_ROOT,
        PrivateArgumentParser,
        RefusalError,
        assert_outside_repo,
        average_ranks,
        extract_day_key,
        open_readonly_sqlite,
        spearman_rho,
    )
else:
    from _common import (
        REPO_ROOT,
        PrivateArgumentParser,
        RefusalError,
        assert_outside_repo,
        average_ranks,
        extract_day_key,
        open_readonly_sqlite,
        spearman_rho,
    )

# Shared key contract matching `ChargeProvenanceKeys.all` (Swift & Kotlin).
TERM_IDS = ("hrv", "rhr", "rest", "resp", "skin")
BASELINE_TERM_IDS = ("hrv", "rhr", "resp", "skin")
PROVENANCE_KEYS = (
    "charge_model",
    "charge_reason",
    "charge_reason_have",
    "charge_reason_need",
    "charge_conf",
    "charge_low_causes",
    "charge_flags",
    "charge_score_raw",
    "charge_pre_cap_raw",
    "charge_composite_z",
    "charge_anchor_day_num",
    "charge_hrv_epoch_day",
    "charge_rec_epoch_day",
    "charge_ev_hrv_windows",
    "charge_ev_staging_cov",
    "charge_ev_corr_frac",
    *(f"charge_{t}_{s}" for t in TERM_IDS for s in ("x", "q", "z", "w")),
    *(f"charge_{t}_{s}" for t in BASELINE_TERM_IDS for s in ("mu", "sd", "n", "st", "age", "dom")),
    "challenger_lnrmssd_7v60_z",
    "challenger_lnrmssd_7v60_band",
    "challenger_lnrmssd_7v60_n7",
    "challenger_lnrmssd_7v60_n60",
    "challenger_lnrmssd_7v60_m7",
    "challenger_lnrmssd_7v60_m60",
    "challenger_lnrmssd_7v60_sd60",
    "challenger_mad_dz_z",
    "challenger_mad_dz_score",
    "challenger_mad_dz_n_hrv",
    "challenger_mad_dz_n_rhr",
    "challenger_mad_dz_n_resp",
)

V1_CONSTANTS: Dict[str, Any] = {
    "versionId": "recovery-v1",
    "ordinal": 1,
    "wHrv": 0.50,
    "wRhr": 0.20,
    "wRest": 0.20,
    "wResp": 0.05,
    "wSkin": 0.05,
    "logisticK": 1.60,
    "logisticZ0": -0.20,
    "tanhCap": 2.5,
    "discordanceRhrZ": -2.0,
    "discordanceHrvZ": 0.0,
    "discordanceCap": 66.0,
    "redUpper": 34.0,
    "greenLower": 67.0,
    "restCenter": 0.85,
    "restScale": 0.12,
    "skinScaleC": 1.0,
    "spreadToSigma": 1.253,
    "minNightsSeed": 4,
    "minNightsTrust": 14,
    "windowDays": 90,
    "hrvMinMs": 8.0,
    "hrvMaxMs": 250.0,
    "rhrMinBpm": 30.0,
    "rhrMaxBpm": 120.0,
    "respMinBpm": 8.0,
    "respMaxBpm": 25.0,
    "restMin": 0.0,
    "restMax": 1.0,
    "skinDevMinC": -5.0,
    "skinDevMaxC": 5.0,
    "minHrvWindows": 5,
    "minStagingCoverage": 0.80,
    "maxCorrectedBeatFrac": 0.15,
}


def compute_v1_fingerprint() -> str:
    lines: List[str] = []
    for k in sorted(V1_CONSTANTS.keys()):
        v = V1_CONSTANTS[k]
        if isinstance(v, int):
            lines.append(f"{k}={v}")
        elif isinstance(v, float):
            lines.append(f"{k}={v:.6f}")
        else:
            lines.append(f"{k}={v}")
    return hashlib.sha256(("\n".join(lines) + "\n").encode("utf-8")).hexdigest()


V1_FINGERPRINT = compute_v1_fingerprint()


def iso_epoch_day(iso: str) -> Optional[int]:
    try:
        d = date.fromisoformat(iso.strip()[:10])
    except ValueError:
        return None
    return (d - date(1970, 1, 1)).days


# --- Independent Python recovery-v1 scorer (pinned to ChargeModel.recoveryV1.json) ---


def saturate_z(z: float, cap: float = 2.5) -> float:
    return cap * math.tanh(z / cap) if cap > 0.0 else z


def logistic_score(z: float, k: float = 1.60, z0: float = -0.20) -> float:
    raw = 100.0 / (1.0 + math.exp(-k * (z - z0)))
    return max(0.0, min(100.0, raw))


def round_half_away(x: float) -> int:
    a = abs(x)
    fl = math.floor(a)
    r = int(fl + 1) if (a - fl >= 0.5) else int(fl)
    return -r if x < 0.0 else r


def score_band(raw_score: float) -> str:
    if raw_score < 34.0:
        return "red"
    if raw_score < 67.0:
        return "yellow"
    return "green"


def score_v1(
    hrv_ms: Optional[float],
    rhr_bpm: Optional[float],
    hrv_base: Optional[Mapping[str, Any]],
    rhr_base: Optional[Mapping[str, Any]] = None,
    resp_bpm: Optional[float] = None,
    resp_base: Optional[Mapping[str, Any]] = None,
    rest_quality: Optional[float] = None,
    skin_dev_c: Optional[float] = None,
    resp_rr_coverage_failed: bool = False,
    k: float = 1.60,
    z0: float = -0.20,
) -> Dict[str, Any]:
    if hrv_ms is not None and (not math.isfinite(hrv_ms) or hrv_ms < 8.0 or hrv_ms > 250.0):
        return {"status": "invalid_input", "scoreRaw": None}
    if rhr_bpm is not None and (not math.isfinite(rhr_bpm) or rhr_bpm < 30.0 or rhr_bpm > 120.0):
        return {"status": "invalid_input", "scoreRaw": None}
    if hrv_base is not None:
        mu, sd = hrv_base.get("mean"), hrv_base.get("spread")
        if (mu is None or sd is None or not math.isfinite(mu) or not math.isfinite(sd)
                or sd <= 0.0 or hrv_base.get("domain") not in ("ln", "linear")):
            return {"status": "invalid_input", "scoreRaw": None}
    if hrv_ms is None:
        return {"status": "hrv_missing", "scoreRaw": None}
    if rhr_bpm is None:
        return {"status": "rhr_missing", "scoreRaw": None}
    if hrv_base is None or hrv_base.get("status") not in ("provisional", "trusted"):
        return {"status": "hrv_baseline_unusable", "scoreRaw": None}

    h_obs = math.log(hrv_ms) if hrv_base["domain"] == "ln" else hrv_ms
    raw_hrv_z = (h_obs - float(hrv_base["mean"])) / max(1.253 * float(hrv_base["spread"]), 1e-9)
    if not math.isfinite(raw_hrv_z):
        return {"status": "invalid_input", "scoreRaw": None}
    wsum = saturate_z(raw_hrv_z) * 0.50
    wtot = 0.50

    raw_rhr_z: Optional[float] = None
    if rhr_base is not None and rhr_base.get("status") in ("provisional", "trusted") and rhr_base.get("domain") == "linear":
        rmu, rsd = float(rhr_base["mean"]), float(rhr_base["spread"])
        if math.isfinite(rmu) and math.isfinite(rsd) and rsd > 0.0:
            z = (rmu - rhr_bpm) / max(1.253 * rsd, 1e-9)
            if math.isfinite(z):
                raw_rhr_z = z
                wsum += saturate_z(z) * 0.20
                wtot += 0.20

    if (
        resp_bpm is not None
        and math.isfinite(resp_bpm)
        and 8.0 <= resp_bpm <= 25.0
        and not resp_rr_coverage_failed
        and resp_base is not None
        and resp_base.get("status") in ("provisional", "trusted")
        and resp_base.get("domain") == "linear"
    ):
        rpmu, rpsd = float(resp_base["mean"]), float(resp_base["spread"])
        if math.isfinite(rpmu) and math.isfinite(rpsd) and rpsd > 0.0:
            rz = (rpmu - resp_bpm) / max(1.253 * rpsd, 1e-9)
            if math.isfinite(rz):
                wsum += saturate_z(rz) * 0.05
                wtot += 0.05

    if rest_quality is not None and math.isfinite(rest_quality) and 0.0 <= rest_quality <= 1.0:
        wsum += saturate_z((rest_quality - 0.85) / 0.12) * 0.20
        wtot += 0.20

    if skin_dev_c is not None and math.isfinite(skin_dev_c) and -5.0 <= skin_dev_c <= 5.0:
        wsum += saturate_z(-abs(skin_dev_c) / 1.0) * 0.05
        wtot += 0.05

    cz = wsum / wtot
    pre_cap = logistic_score(cz, k=k, z0=z0)
    d_pred = raw_rhr_z is not None and raw_rhr_z <= -2.0 and raw_hrv_z > 0.0
    raw = min(pre_cap, 66.0) if d_pred else pre_cap
    return {
        "status": "scored",
        "scoreRaw": raw,
        "preCapRaw": pre_cap,
        "displayInt": round_half_away(raw),
        "band": score_band(raw),
        "compositeZ": cz,
        "totalWeight": wtot,
        "rawHrvZ": raw_hrv_z,
        "discordancePredicate": d_pred,
        "discordanceCapApplied": d_pred and pre_cap > 66.0,
    }


def ewma_floor_score(raw_hrv_z: float) -> float:
    """Frozen simple EWMA floor: L_1(T(z_hrv)) with identical causal HRV baseline and no other terms."""
    return logistic_score(saturate_z(raw_hrv_z, 2.5), k=1.60, z0=-0.20)


# --- Statistical primitives (C16 exact midrank Spearman via _common, 3x4 confusion, block bootstrap) ---


def _band_idx(score: float) -> int:
    if score < 34.0:
        return 0
    if score < 67.0:
        return 1
    return 2


def aggregate_predictions(
    references: Sequence[Optional[float]],
    predictions: Sequence[Optional[float]],
) -> Dict[str, Any]:
    """Compute C16 exact aggregates over aligned opportunities."""
    if len(references) != len(predictions):
        raise RefusalError("INVALID_INPUT")

    labelled = 0
    missing_target = 0
    covered = 0
    abstained = 0
    confusion = [[0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]
    cond_sums = [0.0, 0.0, 0.0]
    cond_counts = [0, 0, 0]
    paired_ref: List[float] = []
    paired_pred: List[float] = []

    for ref, pred in zip(references, predictions):
        if ref is None:
            missing_target += 1
            continue
        labelled += 1
        tb = _band_idx(ref)
        if pred is None:
            abstained += 1
            confusion[tb][3] += 1
            continue
        covered += 1
        pb = _band_idx(pred)
        confusion[tb][pb] += 1
        cond_sums[pb] += ref
        cond_counts[pb] += 1
        paired_ref.append(ref)
        paired_pred.append(pred)

    if covered > 0:
        diffs = [p - r for p, r in zip(paired_pred, paired_ref)]
        mae: Optional[float] = sum(abs(d) for d in diffs) / covered
        bias: Optional[float] = sum(diffs) / covered
        rmse: Optional[float] = math.sqrt(sum(d * d for d in diffs) / covered)
        exact_band = sum(confusion[k][k] for k in range(3)) / covered
    else:
        mae = None
        bias = None
        rmse = None
        exact_band = None

    rho = spearman_rho(paired_ref, paired_pred) if covered >= 2 else None
    abstention = (abstained / labelled) if labelled > 0 else None
    cond_means: List[Optional[float]] = [
        (cond_sums[k] / cond_counts[k]) if cond_counts[k] > 0 else None for k in range(3)
    ]

    return {
        "labelled": labelled,
        "covered": covered,
        "abstained": abstained,
        "missing_target": missing_target,
        "abstention_rate": abstention,
        "mae": mae,
        "bias": bias,
        "rmse": rmse,
        "spearman_rho": rho,
        "band_accuracy": exact_band,
        "confusion_3x4": confusion,
        "cond_ref_mean_by_pred_band": cond_means,
    }


def block_bootstrap_mae_ci(
    errors_by_day: Sequence[Tuple[int, float]],
    block_size: int = 7,
    replicates: int = 2000,
    seed: int = 68,
) -> Tuple[Optional[float], Optional[float]]:
    if len(errors_by_day) < 2:
        return None, None
    # Group by civil days, not by the index of the next available prediction.
    first_day = errors_by_day[0][0]
    blocks: Dict[int, List[float]] = {}
    for day, err in errors_by_day:
        blocks.setdefault((day - first_day) // block_size, []).append(err)
    if len(blocks) < 2:
        return None, None
    totals = [(sum(block), len(block)) for block in blocks.values()]
    rng = random.Random(seed)
    means: List[float] = []
    for _ in range(replicates):
        draws = [rng.choice(totals) for _ in totals]
        means.append(sum(s for s, _ in draws) / sum(n for _, n in draws))
    means.sort()
    lo_idx = int(0.05 * (replicates - 1))
    hi_idx = int(0.95 * (replicates - 1))
    return means[lo_idx], means[hi_idx]


# --- Read-only data loaders (SQLite mode=ro + WHOOP CSV) ---


def load_goose_store(
    db_path: Path,
    device_id: Optional[str] = None,
    repo_root: Path = REPO_ROOT,
) -> Dict[str, Any]:
    resolved = assert_outside_repo(db_path, repo_root=repo_root)
    conn = open_readonly_sqlite(resolved, busy_code="INPUT_UNREADABLE")

    try:
        cur = conn.cursor()
        cur.execute("BEGIN")
        devices = [
            row[0]
            for row in cur.execute(
                "SELECT DISTINCT deviceId FROM dailyMetric ORDER BY deviceId"
            ).fetchall()
        ]
        if not devices:
            raise RefusalError("NO_PROVENANCE")

        if device_id is None:
            computed_devs = [d for d in devices if isinstance(d, str) and d.endswith("-noop")]
            if len(computed_devs) == 1:
                selected = computed_devs[0]
            elif len(devices) == 1:
                selected = devices[0]
            else:
                raise RefusalError("AMBIGUOUS_DEVICE")
        else:
            if device_id not in devices:
                raise RefusalError("NO_PROVENANCE")
            selected = device_id

        daily_rows = cur.execute(
            "SELECT day, recovery FROM dailyMetric WHERE deviceId = ? ORDER BY day ASC",
            (selected,),
        ).fetchall()

        placeholders = ",".join("?" for _ in PROVENANCE_KEYS)
        series_rows = cur.execute(
            f"SELECT day, key, value FROM metricSeries WHERE deviceId = ? AND key IN ({placeholders}) ORDER BY day ASC",
            (selected, *PROVENANCE_KEYS),
        ).fetchall()
    except RefusalError:
        raise
    except sqlite3.Error as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc
    finally:
        conn.close()

    by_day: Dict[str, Dict[str, Any]] = {}
    for day, rec in daily_rows:
        if not isinstance(day, str) or extract_day_key(day) != day:
            raise RefusalError("INVALID_INPUT")
        if day in by_day:
            raise RefusalError("AMBIGUOUS_REVISION")
        rec_val: Optional[float] = None
        if rec is not None:
            try:
                f = float(rec)
            except (TypeError, ValueError) as exc:
                raise RefusalError("INVALID_INPUT") from exc
            if not math.isfinite(f) or not 0.0 <= f <= 100.0:
                raise RefusalError("INVALID_INPUT")
            rec_val = f
        by_day[day] = {"day": day, "stored_recovery": rec_val, "series": {}}

    for day, key, value in series_rows:
        if not isinstance(day, str) or extract_day_key(day) != day:
            raise RefusalError("INVALID_INPUT")
        try:
            f = float(value)
        except (TypeError, ValueError) as exc:
            raise RefusalError("INVALID_INPUT") from exc
        if not math.isfinite(f):
            raise RefusalError("INVALID_INPUT")
        entry = by_day.setdefault(day, {"day": day, "stored_recovery": None, "series": {}})
        if key in entry["series"]:
            raise RefusalError("AMBIGUOUS_REVISION")
        entry["series"][key] = f

    return {"is_computed_namespace": isinstance(selected, str) and selected.endswith("-noop"), "days": by_day}


def load_whoop_recovery_csv(whoop_dir: Path, repo_root: Path = REPO_ROOT) -> Dict[str, float]:
    resolved_dir = assert_outside_repo(whoop_dir, repo_root=repo_root)
    csv_path = assert_outside_repo(resolved_dir / "physiological_cycles.csv", repo_root=repo_root)
    if not csv_path.is_file():
        raise RefusalError("INPUT_UNREADABLE")

    by_day: Dict[str, float] = {}
    try:
        with csv_path.open("r", encoding="utf-8-sig", newline="") as handle:
            reader = csv.DictReader(handle, strict=True)
            if not reader.fieldnames:
                raise RefusalError("INVALID_INPUT")
            headers = {h.strip().lower(): h for h in reader.fieldnames if h is not None}
            if len(headers) != len(reader.fieldnames):
                raise RefusalError("INVALID_INPUT")
            wake_col = headers.get("wake onset") or headers.get("wake_onset")
            rec_col = (
                headers.get("recovery score %")
                or headers.get("recovery_score_%")
                or headers.get("recovery score")
                or headers.get("recovery_score")
            )
            if not wake_col or not rec_col:
                raise RefusalError("INVALID_INPUT")
            for row in reader:
                raw_val = (row.get(rec_col) or "").strip()
                if not raw_val:
                    continue
                wake = (row.get(wake_col) or "").strip()
                day = extract_day_key(wake)
                if day is None or not wake.startswith(day):
                    raise RefusalError("INVALID_INPUT")
                if day in by_day:
                    raise RefusalError("AMBIGUOUS_REVISION")
                try:
                    val = float(raw_val)
                except ValueError as exc:
                    raise RefusalError("INVALID_INPUT") from exc
                if not math.isfinite(val) or val < 0.0 or val > 100.0:
                    raise RefusalError("INVALID_INPUT")
                by_day[day] = val
    except RefusalError:
        raise
    except (OSError, csv.Error, UnicodeError) as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc
    return by_day


def _decode_baseline_from_series(series: Mapping[str, float], term: str) -> Optional[Dict[str, Any]]:
    mu = series.get(f"charge_{term}_mu")
    sd = series.get(f"charge_{term}_sd")
    if mu is None or sd is None or sd <= 0.0:
        return None
    st_code = series.get(f"charge_{term}_st")
    st_map = {0: "calibrating", 1: "provisional", 2: "trusted", 3: "stale"}
    dom_code = series.get(f"charge_{term}_dom")
    if st_code not in st_map or dom_code not in (0, 1) or (term != "hrv" and dom_code != 0):
        raise RefusalError("INVALID_INPUT")
    return {
        "mean": mu,
        "spread": sd,
        "status": st_map[st_code],
        "domain": "ln" if dom_code == 1 else "linear",
    }


def _reconstruct_day(day: str, entry: Mapping[str, Any]) -> Dict[str, Any]:
    s: Mapping[str, float] = entry["series"]
    day_num = iso_epoch_day(day)
    if day_num is None:
        raise RefusalError("INVALID_INPUT")

    if "charge_model" not in s and "charge_reason" not in s:
        return {"has_provenance": False, "legacy": entry["stored_recovery"] is not None}

    model_ord = s.get("charge_model")
    reason_code = s.get("charge_reason", 11.0)
    if reason_code not in range(12):
        reason_code = 11
    reason_code = int(reason_code)
    anchor_num = s.get("charge_anchor_day_num")

    leak_errors = 0
    if model_ord not in (1, 2):
        leak_errors += 1
    if anchor_num is None:
        leak_errors += int(reason_code == 0)
    elif not anchor_num.is_integer() or anchor_num >= day_num:
        leak_errors += 1
    for term in BASELINE_TERM_IDS:
        n = s.get(f"charge_{term}_n")
        if n is not None and (not n.is_integer() or not 0 <= n <= 90):
            leak_errors += 1
    if leak_errors:
        raise RefusalError("LEAKAGE_AUDIT_FAILED", exit_code=3)

    if reason_code != 0:
        return {
            "has_provenance": True,
            "scored": False,
            "model_ordinal": model_ord,
            "reason_code": reason_code,
            "stored_raw": None,
            "replayed_raw": None,
            "raw_hrv_z": None,
            "composite_z": None,
            "challenger_a_z": s.get("challenger_lnrmssd_7v60_z"),
            "challenger_b_z": s.get("challenger_mad_dz_z"),
            "challenger_b_score": s.get("challenger_mad_dz_score"),
        }

    hrv_b = _decode_baseline_from_series(s, "hrv")
    rhr_b = _decode_baseline_from_series(s, "rhr")
    resp_b = _decode_baseline_from_series(s, "resp")
    resp_q = s.get("charge_resp_q")
    replayed = score_v1(
        hrv_ms=s.get("charge_hrv_x"),
        rhr_bpm=s.get("charge_rhr_x"),
        hrv_base=hrv_b,
        rhr_base=rhr_b,
        resp_bpm=None if resp_q == 5 else s.get("charge_resp_x"),
        resp_base=resp_b,
        rest_quality=s.get("charge_rest_x"),
        skin_dev_c=s.get("charge_skin_x"),
        k=1.45 if model_ord == 2 else 1.60,
        z0=-0.60 if model_ord == 2 else -0.20,
    )
    stored_raw = s.get("charge_score_raw")
    daily_raw = entry["stored_recovery"]
    replayed_raw = replayed.get("scoreRaw")
    if (stored_raw is None or not 0.0 <= stored_raw <= 100.0 or replayed_raw is None
            or daily_raw is None or abs(stored_raw - daily_raw) > 1.0
            or abs(stored_raw - replayed_raw) > 1.0):
        raise RefusalError("REPLAY_MISMATCH")
    return {
        "has_provenance": True,
        "scored": replayed.get("status") == "scored",
        "reason_code": reason_code,
        "stored_raw": stored_raw,
        "replayed_raw": replayed_raw,
        "raw_hrv_z": replayed.get("rawHrvZ"),
        "discordance": replayed["discordancePredicate"],
        "model_ordinal": model_ord,
        "composite_z": replayed.get("compositeZ"),
        "challenger_a_z": s.get("challenger_lnrmssd_7v60_z"),
        "challenger_b_z": s.get("challenger_mad_dz_z"),
        "challenger_b_score": s.get("challenger_mad_dz_score"),
    }


# --- Revision resolution & temporal split helpers (C15) ---


def resolve_as_of_revisions(
    revisions: Sequence[Mapping[str, Any]],
    cutoff_ts: int,
) -> Mapping[str, Any]:
    """Select the single authoritative revision available <= cutoff_ts; refuse ambiguous ties."""
    eligible = [r for r in revisions if int(r["available_at"]) <= cutoff_ts]
    if not eligible:
        raise RefusalError("INSUFFICIENT_SUPPORT")
    eligible.sort(key=lambda r: (int(r.get("priority", 0)), int(r["available_at"])), reverse=True)
    top = eligible[0]
    top_key = (int(top.get("priority", 0)), int(top["available_at"]))
    for other in eligible[1:]:
        if (int(other.get("priority", 0)), int(other["available_at"])) != top_key:
            break
        if other.get("payload") != top.get("payload"):
            raise RefusalError("AMBIGUOUS_REVISION")
    return eligible[0]


def select_sleep_blocks_as_of(
    blocks: Sequence[Mapping[str, Any]],
    target_day: str,
    cutoff_ts: int,
) -> Tuple[List[str], List[str]]:
    """Return (prior_block_ids, current_block_ids) strictly respecting wake-day and cutoff_ts."""
    target_num = iso_epoch_day(target_day)
    if target_num is None:
        raise RefusalError("INVALID_INPUT")
    prior_ids: List[str] = []
    current_ids: List[str] = []
    for blk in blocks:
        if int(blk["end_ts"]) > cutoff_ts:
            continue
        w_num = iso_epoch_day(str(blk["wake_day"]))
        if w_num is None:
            continue
        if w_num < target_num:
            prior_ids.append(str(blk["id"]))
        elif w_num == target_num:
            current_ids.append(str(blk["id"]))
    return sorted(prior_ids), sorted(current_ids)


def split_temporal_days(
    days: Sequence[str],
    train_frac: float = 0.7,
    embargo: int = 14,
    train_to: Optional[str] = None,
    test_from: Optional[str] = None,
    min_train: int = 20,
    min_test: int = 10,
) -> Tuple[List[str], List[str]]:
    if not (0.1 <= train_frac <= 0.9) or embargo < 0:
        raise RefusalError("ARGS")
    ordered = sorted(days)
    if not ordered:
        raise RefusalError("INSUFFICIENT_SUPPORT")
    if len(set(ordered)) != len(ordered):
        raise RefusalError("AMBIGUOUS_REVISION")
    day_nums = {}
    for day in ordered:
        num = iso_epoch_day(day)
        if num is None or extract_day_key(day) != day:
            raise RefusalError("INVALID_INPUT")
        day_nums[day] = num

    if train_to is not None or test_from is not None:
        if train_to is None or test_from is None:
            raise RefusalError("ARGS")
        t_to = iso_epoch_day(train_to)
        t_from = iso_epoch_day(test_from)
        if t_to is None or t_from is None or extract_day_key(train_to) != train_to or extract_day_key(test_from) != test_from:
            raise RefusalError("INVALID_INPUT")
        if t_from <= t_to:
            raise RefusalError("SPLIT_OVERLAP")
        if t_from <= t_to + embargo:
            raise RefusalError("SPLIT_EMBARGO")
    else:
        first, last = day_nums[ordered[0]], day_nums[ordered[-1]]
        t_to = first + math.floor((last - first + 1) * train_frac) - 1
        t_from = t_to + embargo + 1
    train_days = [d for d in ordered if day_nums[d] <= t_to]
    test_days = [d for d in ordered if day_nums[d] >= t_from]

    if len(train_days) < min_train or len(test_days) < min_test:
        raise RefusalError("INSUFFICIENT_SUPPORT")
    if train_days[-1] >= test_days[0]:
        raise RefusalError("SPLIT_OVERLAP")
    return train_days, test_days


# --- Core subcommand implementations ---


def cmd_replay(db_path: Path, device_id: Optional[str] = None, repo_root: Path = REPO_ROOT) -> Dict[str, Any]:
    store = load_goose_store(db_path, device_id=device_id, repo_root=repo_root)
    days = store["days"]
    prov_nights = 0
    scored_nights = 0
    legacy_nights = 0
    max_abs_diff = 0.0
    if not store["is_computed_namespace"]:
        raise RefusalError("NO_PROVENANCE")
    refused_by_reason: Dict[str, int] = {}

    for day in sorted(days.keys()):
        rec = _reconstruct_day(day, days[day])
        if not rec["has_provenance"]:
            if rec.get("legacy"):
                legacy_nights += 1
            continue
        prov_nights += 1
        if not rec["scored"]:
            rc = str(rec["reason_code"])
            refused_by_reason[rc] = refused_by_reason.get(rc, 0) + 1
            continue
        scored_nights += 1
        max_abs_diff = max(max_abs_diff, abs(rec["stored_raw"] - rec["replayed_raw"]))

    if prov_nights == 0:
        raise RefusalError("NO_PROVENANCE")

    return {
        "v1_fingerprint": V1_FINGERPRINT,
        "nights": prov_nights,
        "scored_nights": scored_nights,
        "legacy_nights": legacy_nights,
        "max_abs_diff": max_abs_diff,
        "nights_over_1pt": 0,
        "refused_by_reason": refused_by_reason,
        "leakage_audit": "pass",
    }


def cmd_compare(
    db_path: Path,
    whoop_dir: Path,
    device_id: Optional[str] = None,
    min_nights: int = 30,
    repo_root: Path = REPO_ROOT,
) -> Dict[str, Any]:
    if min_nights < 30:
        raise RefusalError("ARGS")
    store = load_goose_store(db_path, device_id=device_id, repo_root=repo_root)
    if not store["is_computed_namespace"]:
        raise RefusalError("IMPORT_SELF_COMPARE")
    whoop = load_whoop_recovery_csv(whoop_dir, repo_root=repo_root)

    reconstructed: Dict[str, Dict[str, Any]] = {}
    for day, entry in store["days"].items():
        rec = _reconstruct_day(day, entry)
        if rec["has_provenance"]:
            reconstructed[day] = rec

    if not reconstructed:
        raise RefusalError("NO_PROVENANCE")

    first, last = min(reconstructed), max(reconstructed)
    all_days = sorted(set(reconstructed) | {d for d in whoop if first <= d <= last})
    paired_days = sorted(set(reconstructed.keys()) & set(whoop.keys()))
    if len(paired_days) < min_nights:
        raise RefusalError("INSUFFICIENT_SUPPORT")

    refs = [whoop.get(d) for d in all_days]
    preds = [reconstructed[d]["stored_raw"] if d in reconstructed and reconstructed[d]["scored"] else None for d in all_days]
    agg = aggregate_predictions(refs, preds)

    first_num = iso_epoch_day(paired_days[0]) or 0
    last_num = iso_epoch_day(paired_days[-1]) or 0
    span_days = (last_num - first_num) + 1

    # Shadow challenger rank correlations on paired nights
    ch_a_ref, ch_a_z = [], []
    ch_b_ref, ch_b_z = [], []
    for d in paired_days:
        r = reconstructed[d]
        if r.get("challenger_a_z") is not None:
            ch_a_ref.append(whoop[d])
            ch_a_z.append(float(r["challenger_a_z"]))
        if r.get("challenger_b_z") is not None:
            ch_b_ref.append(whoop[d])
            ch_b_z.append(float(r["challenger_b_z"]))

    return {
        "paired_nights": len(paired_days),
        "span_days": span_days,
        **agg,
        "challenger_lnrmssd_7v60_spearman": spearman_rho(ch_a_ref, ch_a_z),
        "challenger_mad_dz_spearman": spearman_rho(ch_b_ref, ch_b_z),
    }


def cmd_evaluate(
    db_path: Path,
    whoop_dir: Path,
    device_id: Optional[str] = None,
    min_nights: int = 30,
    train_frac: float = 0.7,
    embargo: int = 14,
    seed: int = 68,
    train_to: Optional[str] = None,
    test_from: Optional[str] = None,
    repo_root: Path = REPO_ROOT,
) -> Dict[str, Any]:
    if min_nights < 30:
        raise RefusalError("ARGS")
    store = load_goose_store(db_path, device_id=device_id, repo_root=repo_root)
    if not store["is_computed_namespace"]:
        raise RefusalError("IMPORT_SELF_COMPARE")
    whoop = load_whoop_recovery_csv(whoop_dir, repo_root=repo_root)

    reconstructed: Dict[str, Dict[str, Any]] = {}
    for day, entry in store["days"].items():
        rec = _reconstruct_day(day, entry)
        if rec["has_provenance"]:
            if rec["model_ordinal"] != 1:
                raise RefusalError("UNSUPPORTED_MODEL")
            reconstructed[day] = rec
    if not reconstructed:
        raise RefusalError("NO_PROVENANCE")

    paired_days = sorted(set(reconstructed.keys()) & set(whoop.keys()))
    if len(paired_days) < min_nights:
        raise RefusalError("INSUFFICIENT_SUPPORT")

    train_days, test_days = split_temporal_days(
        sorted(reconstructed),
        train_frac=train_frac,
        embargo=embargo,
        train_to=train_to,
        test_from=test_from,
        min_train=20,
        min_test=10,
    )
    train_days = [d for d in train_days if d in whoop]
    first_eval, last_eval = test_days[0], test_days[-1]
    test_days = sorted(set(test_days) | {d for d in whoop if first_eval <= d <= last_eval})
    if sum(d in whoop for d in test_days) < 10:
        raise RefusalError("INSUFFICIENT_SUPPORT")

    # Train-only grid refit of (k, z0) over compositeZ -> reference
    train_pairs = [
        (reconstructed[d], whoop[d])
        for d in train_days
        if reconstructed[d]["scored"] and reconstructed[d]["composite_z"] is not None
    ]
    if len(train_pairs) < 20:
        raise RefusalError("INSUFFICIENT_SUPPORT")

    best_k, best_z0 = 1.60, -0.20
    best_loss = float("inf")

    def refit_score(row: Mapping[str, Any], k: float, z0: float) -> float:
        raw = logistic_score(row["composite_z"], k=k, z0=z0)
        return min(raw, 66.0) if row["discordance"] else raw

    for k_step in range(8, 25):  # 0.80 .. 2.40
        k_cand = k_step * 0.10
        for z0_step in range(-10, 11):  # -1.00 .. +1.00
            z0_cand = z0_step * 0.10
            loss = sum(abs(refit_score(row, k_cand, z0_cand) - y) for row, y in train_pairs) / len(train_pairs)
            if loss < best_loss:
                best_loss = loss
                best_k, best_z0 = k_cand, z0_cand

    test_refs = [whoop.get(d) for d in test_days]
    test_rows = [reconstructed.get(d, {}) for d in test_days]
    v1_preds = [
        row["stored_raw"] if row.get("scored") else None
        for row in test_rows
    ]
    refit_preds = [
        refit_score(row, best_k, best_z0)
        if row.get("scored") and row.get("composite_z") is not None else None
        for row in test_rows
    ]
    ewma_preds = [
        ewma_floor_score(row["raw_hrv_z"])
        if row.get("scored") and row.get("raw_hrv_z") is not None else None
        for row in test_rows
    ]
    mad_preds = [
        row.get("challenger_b_score") for row in test_rows
    ]

    v1_agg = aggregate_predictions(test_refs, v1_preds)
    refit_agg = aggregate_predictions(test_refs, refit_preds)
    ewma_agg = aggregate_predictions(test_refs, ewma_preds)
    mad_agg = aggregate_predictions(test_refs, mad_preds)

    v1_errs = [
        (date.fromisoformat(d).toordinal(), abs(p - y))
        for d, p, y in zip(test_days, v1_preds, test_refs) if p is not None and y is not None
    ]
    ci_lo, ci_hi = block_bootstrap_mae_ci(v1_errs, block_size=7, replicates=2000, seed=seed)

    beats_floor = (
        v1_agg["mae"] is not None
        and ewma_agg["mae"] is not None
        and v1_agg["mae"] < ewma_agg["mae"]
    )

    return {
        "train_nights": len(train_days),
        "test_nights": sum(d in whoop for d in test_days),
        "embargo_days": embargo,
        "v1_heldout": v1_agg,
        "v1_mae_ci90": [ci_lo, ci_hi],
        "v1_refit_params": {"k": round(best_k, 4), "z0": round(best_z0, 4)},
        "v1_refit_heldout": refit_agg,
        "ewma_floor_heldout": ewma_agg,
        "mad_deadzone_heldout": mad_agg,
        "beats_ewma_floor": beats_floor,
    }


def run_selftest() -> Dict[str, Any]:
    """Check frozen synthetic model vectors and exact statistics without private data."""
    if not __debug__:
        raise RefusalError("SELFTEST_DISABLED")
    assert V1_FINGERPRINT == "4b093721ad662ce3400f56c770b53d891d1fd093dfeb791a176c5829c14423b3"
    baselines = [dict(zip(("mean", "spread", "status", "domain"), row)) for row in (
        (4, 0.1, "trusted", "ln"),
        (56, 3.1923383878691145, "trusted", "linear"),
        (15, 0.5, "trusted", "linear"),
        (60, 8, "trusted", "linear"),
    )]
    cases = (
        # ID; HRV, RHR, baseline indices (HRV/RHR/resp), resp, rest, skin, resp coverage failure; expected fields.
        ("C03_discordance_cap_64",
         (90.12521669634968, 64, 0, 1, None, None, 0.85, None, False),
         ("scored", 66, 85.54370476656202, 66, "yellow", 0.9111858976379607, 0.8999999999999999, True, True)),
        ("C03_discordance_off_63",
         (90.12521669634968, 63, 0, 1, None, None, 0.85, None, False),
         ("scored", 86.18732577416671, 86.18732577416671, 86, "green", 0.9443353382772304, 0.8999999999999999, False, False)),
        ("C03_discordance_zh0",
         (54.598150033144236, 64, 0, 1, None, None, 0.85, None, False),
         ("scored", 43.284451683163546, 43.284451683163546, 43, "yellow", -0.36890931681547173, 0.8999999999999999, False, False)),
        ("C03_discordance_zh_eighth",
         (55.460025501199816, 64, 0, 1, None, None, 0.85, None, False),
         ("scored", 46.02748305146463, 46.02748305146463, 46, "yellow", -0.2995226849295258, 0.8999999999999999, True, False)),
        ("C04_tanh_neg10",
         (15.595774310040003, 56, 0, None, None, None, None, None, False),
         ("scored", 2.4666890154575314, 2.4666890154575314, 2, "red", -2.4983232493476675, 0.5, False, False)),
        ("C04_tanh_neg2p5",
         (39.91491246259881, 56, 0, None, None, None, None, None, False),
         ("scored", 6.143475689943494, 6.143475689943494, 6, "red", -1.9039853898894123, 0.5, False, False)),
        ("C04_tanh_0",
         (54.598150033144236, 56, 0, None, None, None, None, None, False),
         ("scored", 57.932425214874954, 57.932425214874954, 58, "yellow", 0, 0.5, False, False)),
        ("C04_tanh_pos2p5",
         (74.68281409448046, 56, 0, None, None, None, None, None, False),
         ("scored", 96.66370350926422, 96.66370350926422, 97, "green", 1.9039853898894123, 0.5, False, False)),
        ("C04_tanh_pos10",
         (191.13882567040574, 56, 0, None, None, None, None, None, False),
         ("scored", 98.68398857929058, 98.68398857929058, 99, "green", 2.4983232493476675, 0.5, False, False)),
        ("C08_invalid_hrv_zero",
         (0, 56, 0, None, None, None, None, None, False),
         ("invalid_input", None)),
        ("C08_invalid_rhr_high",
         (54.598150033144236, 150, 0, None, None, None, None, None, False),
         ("invalid_input", None)),
        ("C08_optional_resp_oob_26",
         (61.88637237747285, 56, 0, 1, 2, 26, 0.85, None, False),
         ("scored", 76.21187941212477, 76.21187941212477, 76, "green", 0.5277068920211465, 0.8999999999999999, False, False)),
        ("C08_optional_resp_rr_fail",
         (61.88637237747285, 56, 0, 1, 2, 15, 0.85, None, True),
         ("scored", 76.21187941212477, 76.21187941212477, 76, "green", 0.5277068920211465, 0.8999999999999999, False, False)),
        ("C13_neutral_56_sensitivity",
         (90.12521669634968, 56, 0, 1, None, None, 0.85, None, False),
         ("scored", 91.43662986964897, 91.43662986964897, 91, "green", 1.2800952144534323, 0.8999999999999999, False, False)),
        ("C13_skin_temp_zero",
         (54.598150033144236, 56, 0, None, None, None, None, 0, False),
         ("scored", 57.932425214874954, 57.932425214874954, 58, "yellow", 0, 0.55, False, False)),
        ("C13_rest_094_outside_domain",
         (54.598150033144236, 56, 0, None, None, None, 0.94, None, False),
         ("scored", 65.7670134699999, 65.7670134699999, 66, "yellow", 0.20808043746542204, 0.7, False, False)),
        ("C14_linear_domain_explicit",
         (68, 56, 3, 1, None, None, 0.85, None, False),
         ("scored", 73.22862762844804, 73.22862762844804, 73, "green", 0.42890831927137923, 0.8999999999999999, False, False)),
    )
    fields = ("status", "scoreRaw", "preCapRaw", "displayInt", "band", "compositeZ", "totalWeight", "discordancePredicate", "discordanceCapApplied")
    for name, (hrv, rhr, hb, rb, pb, resp, rest, skin, resp_failed), expected in cases:
        got = score_v1(hrv, rhr, baselines[hb] if hb is not None else None,
                       rhr_base=baselines[rb] if rb is not None else None,
                       resp_bpm=resp, resp_base=baselines[pb] if pb is not None else None,
                       rest_quality=rest, skin_dev_c=skin, resp_rr_coverage_failed=resp_failed)
        for key, value in zip(fields, expected):
            if type(value) is float:
                assert math.isclose(got[key], value, abs_tol=1e-9, rel_tol=0), (name, key)
            else:
                assert got[key] == value, (name, key)
    assert math.isclose(ewma_floor_score(0.0), 57.932425214874954, abs_tol=1e-9)

    # C16 exact aggregate vector
    c16_ref: List[Optional[float]] = [20, 20, 50, 50, 50, 80, 80, 80, 80, 80, None]
    c16_pred: List[Optional[float]] = [20, 50, 20, 50, 80, 50, 80, 80, 80, None, 60]
    agg = aggregate_predictions(c16_ref, c16_pred)
    assert agg["covered"] == 9
    assert agg["labelled"] == 10
    assert agg["missing_target"] == 1
    assert abs(agg["mae"] - (40.0 / 3.0)) <= 1e-12
    assert abs(agg["bias"] - 0.0) <= 1e-12
    assert abs(agg["spearman_rho"] - (68.0 / 105.0)) <= 1e-12
    assert abs(agg["band_accuracy"] - (5.0 / 9.0)) <= 1e-12
    assert abs(agg["abstention_rate"] - 0.1) <= 1e-12
    assert agg["confusion_3x4"] == [[1, 1, 0, 0], [1, 1, 1, 0], [0, 1, 3, 1]]
    assert agg["cond_ref_mean_by_pred_band"] == [35.0, 50.0, 72.5]

    return {
        "selftest": "pass",
        "oracle_cases": len(cases),
        "v1_fingerprint": V1_FINGERPRINT,
        "c16_verified": True,
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = PrivateArgumentParser(prog="charge-replay", allow_abbrev=False)
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_rep = sub.add_parser("replay", allow_abbrev=False)
    p_rep.add_argument("--goose-db", required=True, type=Path)
    p_rep.add_argument("--device", default=None)

    p_cmp = sub.add_parser("compare", allow_abbrev=False)
    p_cmp.add_argument("--goose-db", required=True, type=Path)
    p_cmp.add_argument("--whoop-dir", required=True, type=Path)
    p_cmp.add_argument("--device", default=None)
    p_cmp.add_argument("--min-nights", type=int, default=30)

    p_eval = sub.add_parser("evaluate", allow_abbrev=False)
    p_eval.add_argument("--goose-db", required=True, type=Path)
    p_eval.add_argument("--whoop-dir", required=True, type=Path)
    p_eval.add_argument("--device", default=None)
    p_eval.add_argument("--min-nights", type=int, default=30)
    p_eval.add_argument("--train-frac", type=float, default=0.7)
    p_eval.add_argument("--embargo", type=int, default=14)
    p_eval.add_argument("--seed", type=int, default=68)
    p_eval.add_argument("--train-to", default=None)
    p_eval.add_argument("--test-from", default=None)

    sub.add_parser("selftest")

    try:
        args = parser.parse_args(argv)
        if args.cmd == "replay":
            result = cmd_replay(args.goose_db, device_id=args.device)
        elif args.cmd == "compare":
            result = cmd_compare(args.goose_db, args.whoop_dir, device_id=args.device, min_nights=args.min_nights)
        elif args.cmd == "evaluate":
            result = cmd_evaluate(
                args.goose_db,
                args.whoop_dir,
                device_id=args.device,
                min_nights=args.min_nights,
                train_frac=args.train_frac,
                embargo=args.embargo,
                seed=args.seed,
                train_to=args.train_to,
                test_from=args.test_from,
            )
        elif args.cmd == "selftest":
            result = run_selftest()
        else:
            raise RefusalError("ARGS")
        output = json.dumps(result, sort_keys=True, allow_nan=False) + "\n"
    except RefusalError as exc:
        sys.stderr.write(f"REFUSED: {exc.code}\n")
        return exc.exit_code
    except KeyboardInterrupt:
        sys.stderr.write("REFUSED: INTERRUPTED\n")
        return 2
    except Exception:
        sys.stderr.write("REFUSED: INTERNAL_ERROR\n")
        return 2

    sys.stdout.write(output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
