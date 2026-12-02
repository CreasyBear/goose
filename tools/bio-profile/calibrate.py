#!/usr/bin/env python3
"""Weaponized-Curiosity (E-ID / H-ID / T-ID) temporal-holdout calibration engine (Phase 5A).

Zero external dependencies (Python 3 standard library only).
Zero network access.

Implements leakage-free evaluation over a local bio-profile SQLite warehouse:
  - Strict chronological Train/Validation holdout split (zero random shuffling across time)
  - T-REC-01: Recovery / Charge Backtest (causal trailing 7d vs 60d ln-RMSSD + median/MAD z-score
    + RHR + sleep performance -> RMSE, MAE, Spearman rho, Bland-Altman bias/LoA, R/Y/G agreement)
  - T-STR-01: Strain / Effort Calibration (workout duration, HR-zone load, average HR -> Day Strain
    0-21 RMSE, Spearman rho, Bland-Altman LoA, calibration curve parameters)
  - T-DRIFT-01: Longitudinal Drift Decomposition (yearly/quarterly HRV/RHR trends alongside strain,
    sleep, alcohol frequency, and sailing/strength volume -> E-ID evidence + ranked H-ID hypotheses
    without causal overclaims)
  - T-NOF1-01: Detrended N-of-1 Journal Leaderboard (strictly causal prior-30-day rolling-median
    detrending excluding fever nights + 3-day moving-block bootstrap 95% CIs ->
    CONFIRMED+, NEGATIVE-, NEUTRAL, LOW_N)
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import math
import random
import sqlite3
import statistics
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from warehouse import connect_warehouse, load_merged_cycles  # noqa: E402

MAD_TO_SIGMA = 1.4826

SAILING_KEYWORDS = (
    "sail",
    "yacht",
    "regatta",
    "dinghy",
    "windsurf",
    "kitesurf",
    "catamaran",
    "keelboat",
)
STRENGTH_KEYWORDS = (
    "strength",
    "weight",
    "lift",
    "functional fitness",
    "gym",
    "hypertrophy",
    "crossfit",
    "resistance",
    "powerlifting",
    "kettlebell",
)
ALCOHOL_KEYWORDS = ("alcohol", "drink", "wine", "beer", "cocktail", "liquor", "spirits")
ILLNESS_KEYWORDS = ("fever", "sick", "illness", "flu", "covid", "infection", "unwell")


# ---------------------------------------------------------------------------
# Pure-stdlib numerical and statistical primitives
# ---------------------------------------------------------------------------


def median(values: Sequence[float]) -> float:
    if not values:
        raise ValueError("median requires non-empty input")
    return float(statistics.median(values))


def mad_sigma(values: Sequence[float], floor: float = 0.0) -> float:
    if not values:
        return floor
    med = median(values)
    abs_devs = [abs(v - med) for v in values]
    sigma = MAD_TO_SIGMA * median(abs_devs)
    return max(sigma, floor)


def _average_ranks(values: Sequence[float]) -> List[float]:
    indexed = sorted(enumerate(values), key=lambda kv: kv[1])
    ranks = [0.0] * len(values)
    i = 0
    n = len(indexed)
    while i < n:
        j = i
        while j + 1 < n and indexed[j + 1][1] == indexed[i][1]:
            j += 1
        avg_rank = (i + j) / 2.0 + 1.0
        for k in range(i, j + 1):
            ranks[indexed[k][0]] = avg_rank
        i = j + 1
    return ranks


def pearson_r(xs: Sequence[float], ys: Sequence[float]) -> Optional[float]:
    n = len(xs)
    if n < 2 or n != len(ys):
        return None
    mx = sum(xs) / n
    my = sum(ys) / n
    num = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    dx = math.sqrt(sum((x - mx) ** 2 for x in xs))
    dy = math.sqrt(sum((y - my) ** 2 for y in ys))
    if dx == 0.0 or dy == 0.0:
        return None
    return num / (dx * dy)


def spearman_rho(xs: Sequence[float], ys: Sequence[float]) -> Optional[float]:
    if len(xs) < 2 or len(xs) != len(ys):
        return None
    return pearson_r(_average_ranks(xs), _average_ranks(ys))


def rmse(y_true: Sequence[float], y_pred: Sequence[float]) -> float:
    if not y_true:
        return 0.0
    return math.sqrt(sum((t - p) ** 2 for t, p in zip(y_true, y_pred)) / len(y_true))


def mae(y_true: Sequence[float], y_pred: Sequence[float]) -> float:
    if not y_true:
        return 0.0
    return sum(abs(t - p) for t, p in zip(y_true, y_pred)) / len(y_true)


def bland_altman(y_true: Sequence[float], y_pred: Sequence[float]) -> Dict[str, Optional[float]]:
    if not y_true:
        return {"bias": None, "sd_diff": None, "loa_lower": None, "loa_upper": None}
    diffs = [p - t for t, p in zip(y_true, y_pred)]
    bias = sum(diffs) / len(diffs)
    if len(diffs) < 2:
        return {"bias": round(bias, 4), "sd_diff": 0.0, "loa_lower": round(bias, 4), "loa_upper": round(bias, 4)}
    sd = statistics.stdev(diffs)
    return {
        "bias": round(bias, 4),
        "sd_diff": round(sd, 4),
        "loa_lower": round(bias - 1.96 * sd, 4),
        "loa_upper": round(bias + 1.96 * sd, 4),
    }


def _solve_linear_system(a: List[List[float]], b: List[float]) -> List[float]:
    """Gauss-Jordan elimination with partial pivoting for small positive-definite systems."""
    n = len(b)
    mat = [row[:] + [b[i]] for i, row in enumerate(a)]
    for col in range(n):
        pivot = max(range(col, n), key=lambda r: abs(mat[r][col]))
        mat[col], mat[pivot] = mat[pivot], mat[col]
        diag = mat[col][col]
        if abs(diag) < 1e-12:
            mat[col][col] = 1e-12
            diag = 1e-12
        for j in range(col, n + 1):
            mat[col][j] /= diag
        for r in range(n):
            if r == col:
                continue
            factor = mat[r][col]
            if factor != 0.0:
                for j in range(col, n + 1):
                    mat[r][j] -= factor * mat[col][j]
    return [mat[i][n] for i in range(n)]


def fit_ridge_ols(
    x_rows: Sequence[Sequence[float]],
    y: Sequence[float],
    ridge_lambda: float = 1e-3,
) -> List[float]:
    """Fit intercept + feature weights via ridge-stabilized OLS strictly on training rows."""
    n = len(x_rows)
    if n == 0:
        return []
    k = len(x_rows[0])
    # Design matrix has leading 1.0 for intercept (not penalized).
    p = k + 1
    xtx = [[0.0] * p for _ in range(p)]
    xty = [0.0] * p
    for row, yi in zip(x_rows, y):
        aug = [1.0] + list(row)
        for i in range(p):
            xty[i] += aug[i] * yi
            ai = aug[i]
            for j in range(p):
                xtx[i][j] += ai * aug[j]
    for i in range(1, p):
        xtx[i][i] += ridge_lambda
    return _solve_linear_system(xtx, xty)


def predict_linear(coeffs: Sequence[float], x_row: Sequence[float]) -> float:
    return coeffs[0] + sum(c * v for c, v in zip(coeffs[1:], x_row))


def temporal_holdout_split(
    records: Sequence[Dict[str, Any]],
    train_fraction: float = 0.70,
    day_key: str = "day",
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]:
    """Strictly chronological train/validation holdout split (zero random shuffling)."""
    if not (0.2 <= train_fraction <= 0.9):
        raise ValueError(f"train_fraction must be in [0.2, 0.9], got {train_fraction}")
    ordered = sorted(records, key=lambda r: str(r[day_key]))
    if len(ordered) < 2:
        return list(ordered), []
    split_idx = int(math.floor(len(ordered) * train_fraction))
    split_idx = max(1, min(len(ordered) - 1, split_idx))
    train = ordered[:split_idx]
    val = ordered[split_idx:]
    # Guarantee no day boundary straddling if duplicate day strings exist
    if train and val and train[-1][day_key] == val[0][day_key]:
        boundary_day = train[-1][day_key]
        while val and val[0][day_key] == boundary_day:
            train.append(val.pop(0))
    return train, val


def _dead_zone_and_saturate(z: float, dead_zone: float = 0.25, cap: float = 2.0) -> float:
    if abs(z) <= dead_zone:
        return 0.0
    shifted = math.copysign(abs(z) - dead_zone, z)
    return cap * math.tanh(shifted / cap)


def _recovery_band(score: float) -> str:
    if score >= 67.0:
        return "green"
    if score >= 34.0:
        return "yellow"
    return "red"


def _cohens_kappa(y_true_bands: Sequence[str], y_pred_bands: Sequence[str]) -> Optional[float]:
    n = len(y_true_bands)
    if n == 0:
        return None
    labels = ("red", "yellow", "green")
    po = sum(1 for a, b in zip(y_true_bands, y_pred_bands) if a == b) / n
    pe = 0.0
    for lbl in labels:
        pt = sum(1 for a in y_true_bands if a == lbl) / n
        pp = sum(1 for b in y_pred_bands if b == lbl) / n
        pe += pt * pp
    if abs(1.0 - pe) < 1e-12:
        return 1.0 if abs(po - 1.0) < 1e-12 else 0.0
    return (po - pe) / (1.0 - pe)


def _percentile_sorted(sorted_vals: Sequence[float], p: float) -> float:
    clamped = max(0.0, min(1.0, p))
    idx = clamped * (len(sorted_vals) - 1)
    lo = int(math.floor(idx))
    hi = int(math.ceil(idx))
    if lo == hi:
        return float(sorted_vals[lo])
    frac = idx - lo
    return float(sorted_vals[lo] + frac * (sorted_vals[hi] - sorted_vals[lo]))


def _sample_moving_block_mean(values: Sequence[float], block_len: int, rng: random.Random) -> float:
    n = len(values)
    eff = min(block_len, n)
    max_start = n - eff
    total = 0.0
    count = 0
    while count < n:
        start = 0 if max_start == 0 else rng.randint(0, max_start)
        take = min(eff, n - count)
        for k in range(take):
            total += values[start + k]
        count += take
    return total / n


def _theil_sen_slope_per_year(points: Sequence[Tuple[float, float]]) -> Optional[float]:
    """Robust Theil-Sen median pairwise slope (units per year) over (year_frac, value) pairs."""
    n = len(points)
    if n < 2:
        return None
    # Subsample deterministically if huge to stay fast while exact on <= 400 points
    pts = list(points)
    if n > 300:
        step = n / 300.0
        pts = [points[int(i * step)] for i in range(300)]
    slopes: List[float] = []
    m = len(pts)
    for i in range(m):
        xi, yi = pts[i]
        for j in range(i + 1, m):
            xj, yj = pts[j]
            dx = xj - xi
            if abs(dx) >= 1e-4:
                slopes.append((yj - yi) / dx)
    if not slopes:
        return None
    return median(slopes)


def _day_to_ordinal(day: str) -> int:
    return dt.date.fromisoformat(day).toordinal()


def _day_to_quarter(day: str) -> str:
    year = day[:4]
    month = int(day[5:7])
    q = (month - 1) // 3 + 1
    return f"{year}-Q{q}"


def _matches_any(text: Optional[str], keywords: Sequence[str]) -> bool:
    if not text:
        return False
    low = text.lower()
    return any(k in low for k in keywords)


# ---------------------------------------------------------------------------
# Causal Feature Builder (shared by T-REC-01 & leakage-isolation tests)
# ---------------------------------------------------------------------------


def build_causal_recovery_features(
    cycles: Sequence[Dict[str, Any]],
    long_window: int = 60,
    short_window: int = 7,
    min_prior_nights: int = 7,
) -> List[Dict[str, Any]]:
    """Compute strictly causal trailing features for each chronological day.

    Day i uses ONLY observations with index j < i (strictly earlier calendar days).
    Future observations never enter day i's baseline or features.
    """
    ordered = sorted(cycles, key=lambda r: str(r["day"]))
    prior_ln_rmssd: List[float] = []
    prior_rhr: List[float] = []
    prior_sleep_min: List[float] = []
    prior_resp: List[float] = []

    features: List[Dict[str, Any]] = []
    for row in ordered:
        day = str(row["day"])
        hrv = row.get("hrv_rmssd_ms")
        ln_rmssd = math.log(hrv) if (hrv is not None and hrv > 0.0) else None
        rhr = row.get("resting_hr_bpm")
        sleep_perf = row.get("sleep_performance_pct")
        asleep_min = row.get("asleep_duration_min")
        resp = row.get("respiratory_rate_rpm")
        rec = row.get("recovery_score_pct")

        feat: Dict[str, Any] = {
            "day": day,
            "recovery_score_pct": rec,
            "hrv_rmssd_ms": hrv,
            "ln_rmssd": ln_rmssd,
            "resting_hr_bpm": rhr,
            "sleep_performance_pct": sleep_perf,
            "prior_hrv_count": len(prior_ln_rmssd[-long_window:]),
            "ready": False,
        }

        win60_ln = prior_ln_rmssd[-long_window:]
        win7_ln = prior_ln_rmssd[-short_window:]
        win60_rhr = prior_rhr[-long_window:]
        win60_sleep = prior_sleep_min[-long_window:]
        win60_resp = prior_resp[-long_window:]

        if ln_rmssd is not None and len(win60_ln) >= min_prior_nights:
            med60_ln = median(win60_ln)
            sig60_ln = mad_sigma(win60_ln, floor=0.12)
            raw_ln_z = (ln_rmssd - med60_ln) / sig60_ln
            ln_z = _dead_zone_and_saturate(raw_ln_z)

            if len(win7_ln) >= 3:
                mean7_ln = sum(win7_ln) / len(win7_ln)
                swc = 0.50 * sig60_ln
                if mean7_ln > med60_ln + swc:
                    band_pos = "ABOVE"
                elif mean7_ln < med60_ln - swc:
                    band_pos = "BELOW"
                else:
                    band_pos = "WITHIN"
                trend7_z = _dead_zone_and_saturate((mean7_ln - med60_ln) / sig60_ln)
            else:
                mean7_ln = None
                band_pos = "INSUFFICIENT"
                trend7_z = 0.0

            if rhr is not None and len(win60_rhr) >= min_prior_nights:
                med60_rhr = median(win60_rhr)
                sig60_rhr = mad_sigma(win60_rhr, floor=2.0)
                rhr_z = _dead_zone_and_saturate(-(rhr - med60_rhr) / sig60_rhr)
            else:
                med60_rhr = None
                sig60_rhr = None
                rhr_z = 0.0

            if sleep_perf is not None:
                sleep_z = _dead_zone_and_saturate((sleep_perf - 85.0) / 12.0)
            elif asleep_min is not None and len(win60_sleep) >= min_prior_nights:
                med60_slp = median(win60_sleep)
                sig60_slp = mad_sigma(win60_sleep, floor=30.0)
                sleep_z = _dead_zone_and_saturate((asleep_min - med60_slp) / sig60_slp)
            else:
                sleep_z = 0.0

            if resp is not None and len(win60_resp) >= min_prior_nights:
                med60_resp = median(win60_resp)
                sig60_resp = mad_sigma(win60_resp, floor=0.6)
                resp_z = _dead_zone_and_saturate(-(resp - med60_resp) / sig60_resp)
            else:
                resp_z = 0.0

            # Uncalibrated Goose Charge v1 prior score (0-100 logistic)
            composite_z = 0.48 * ln_z + 0.27 * rhr_z + 0.15 * sleep_z + 0.05 * trend7_z + 0.05 * resp_z
            prior_charge_v1 = 100.0 / (1.0 + math.exp(-1.45 * (composite_z - (-0.20))))

            feat.update(
                {
                    "ready": True,
                    "ln_rmssd_60d_median": round(med60_ln, 6),
                    "ln_rmssd_60d_mad_sigma": round(sig60_ln, 6),
                    "ln_rmssd_7d_mean": round(mean7_ln, 6) if mean7_ln is not None else None,
                    "ln_rmssd_band_pos": band_pos,
                    "ln_rmssd_raw_z": round(raw_ln_z, 6),
                    "ln_rmssd_z": round(ln_z, 6),
                    "ln_rmssd_7d_trend_z": round(trend7_z, 6),
                    "rhr_60d_median": round(med60_rhr, 4) if med60_rhr is not None else None,
                    "rhr_z": round(rhr_z, 6),
                    "sleep_z": round(sleep_z, 6),
                    "resp_z": round(resp_z, 6),
                    "prior_charge_v1": round(prior_charge_v1, 4),
                }
            )
        features.append(feat)

        # Append day i's observations strictly AFTER computing day i's features
        if ln_rmssd is not None:
            prior_ln_rmssd.append(ln_rmssd)
        if rhr is not None:
            prior_rhr.append(float(rhr))
        if asleep_min is not None:
            prior_sleep_min.append(float(asleep_min))
        if resp is not None:
            prior_resp.append(float(resp))

    return features


# ---------------------------------------------------------------------------
# T-REC-01: Recovery / Charge Chronological Holdout Backtest
# ---------------------------------------------------------------------------


def evaluate_recovery_backtest(
    cycles: Sequence[Dict[str, Any]],
    train_fraction: float = 0.70,
) -> Dict[str, Any]:
    feats = build_causal_recovery_features(cycles)
    eligible = [
        f for f in feats if f["ready"] and f.get("recovery_score_pct") is not None
    ]
    if len(eligible) < 10:
        return {
            "test_id": "T-REC-01",
            "status": "INSUFFICIENT_DATA",
            "n_eligible": len(eligible),
            "message": "Need at least 10 causally warmed-up days with recorded WHOOP Recovery score %.",
        }

    train, val = temporal_holdout_split(eligible, train_fraction=train_fraction)
    feature_names = ("ln_rmssd_z", "ln_rmssd_7d_trend_z", "rhr_z", "sleep_z", "resp_z")

    x_train = [[float(r[k]) for k in feature_names] for r in train]
    y_train = [float(r["recovery_score_pct"]) for r in train]
    coeffs = fit_ridge_ols(x_train, y_train, ridge_lambda=0.5)

    y_val_true = [float(r["recovery_score_pct"]) for r in val]
    y_val_pred = [
        max(1.0, min(99.0, predict_linear(coeffs, [float(r[k]) for k in feature_names])))
        for r in val
    ]
    y_val_prior = [float(r["prior_charge_v1"]) for r in val]

    true_bands = [_recovery_band(v) for v in y_val_true]
    pred_bands = [_recovery_band(v) for v in y_val_pred]
    band_order = {"red": 0, "yellow": 1, "green": 2}
    exact_agree = sum(1 for a, b in zip(true_bands, pred_bands) if a == b)
    adj_agree = sum(
        1 for a, b in zip(true_bands, pred_bands) if abs(band_order[a] - band_order[b]) <= 1
    )

    confusion: Dict[str, Dict[str, int]] = {
        t: {p: 0 for p in ("red", "yellow", "green")} for t in ("red", "yellow", "green")
    }
    for tb, pb in zip(true_bands, pred_bands):
        confusion[tb][pb] += 1

    band_breakdown: Dict[str, Dict[str, Any]] = {}
    for pos in ("ABOVE", "WITHIN", "BELOW"):
        vals = [float(r["recovery_score_pct"]) for r in val if r.get("ln_rmssd_band_pos") == pos]
        band_breakdown[pos] = {
            "count": len(vals),
            "mean_recovery_pct": round(sum(vals) / len(vals), 2) if vals else None,
        }

    holdout_rmse = round(rmse(y_val_true, y_val_pred), 4)
    holdout_mae = round(mae(y_val_true, y_val_pred), 4)
    holdout_rho = spearman_rho(y_val_true, y_val_pred)
    holdout_r = pearson_r(y_val_true, y_val_pred)
    ba = bland_altman(y_val_true, y_val_pred)
    kappa = _cohens_kappa(true_bands, pred_bands)
    exact_pct = round(100.0 * exact_agree / len(val), 2)

    prior_rmse = round(rmse(y_val_true, y_val_prior), 4)
    prior_rho = spearman_rho(y_val_true, y_val_prior)

    verdict = "PASS" if (holdout_rho is not None and holdout_rho >= 0.60 and holdout_rmse <= 16.0) else "WARN"
    evidence = [
        {
            "id": "E-REC-01",
            "claim": (
                f"On {len(val)} strictly chronological holdout days ({val[0]['day']} to {val[-1]['day']}), "
                f"causal ln-RMSSD + RHR + sleep model achieved RMSE={holdout_rmse:.2f} pts, "
                f"MAE={holdout_mae:.2f} pts, Spearman rho={holdout_rho:.3f}" if holdout_rho is not None
                else f"Evaluated on {len(val)} holdout days with RMSE={holdout_rmse:.2f} pts."
            ),
            "holdout_n": len(val),
            "leakage_free": True,
        },
        {
            "id": "E-REC-02",
            "claim": (
                f"Red/Yellow/Green band exact agreement={exact_pct:.1f}% "
                f"(Cohen's kappa={round(kappa, 3) if kappa is not None else None}); "
                f"Bland-Altman bias={ba['bias']} pts (95% LoA [{ba['loa_lower']}, {ba['loa_upper']}])."
            ),
        },
    ]

    return {
        "test_id": "T-REC-01",
        "status": verdict,
        "split": {
            "method": "chronological_holdout",
            "train_fraction": train_fraction,
            "n_train": len(train),
            "n_holdout": len(val),
            "train_range": [train[0]["day"], train[-1]["day"]],
            "holdout_range": [val[0]["day"], val[-1]["day"]],
            "strict_temporal_separation": train[-1]["day"] < val[0]["day"],
        },
        "holdout_metrics": {
            "rmse": holdout_rmse,
            "mae": holdout_mae,
            "spearman_rho": round(holdout_rho, 4) if holdout_rho is not None else None,
            "pearson_r": round(holdout_r, 4) if holdout_r is not None else None,
            "bland_altman": ba,
            "band_agreement": {
                "exact_agreement_pct": exact_pct,
                "adjacent_or_exact_pct": round(100.0 * adj_agree / len(val), 2),
                "cohens_kappa": round(kappa, 4) if kappa is not None else None,
                "confusion_matrix": confusion,
            },
        },
        "uncalibrated_prior_v1_holdout": {
            "rmse": prior_rmse,
            "spearman_rho": round(prior_rho, 4) if prior_rho is not None else None,
        },
        "ln_rmssd_7d_vs_60d_band_breakdown": band_breakdown,
        "fitted_parameters": {
            "intercept": round(coeffs[0], 4),
            "weights": {name: round(w, 4) for name, w in zip(feature_names, coeffs[1:])},
        },
        "evidence": evidence,
    }


# ---------------------------------------------------------------------------
# T-STR-01: Strain / Effort Chronological Holdout Calibration
# ---------------------------------------------------------------------------


def evaluate_strain_calibration(
    cycles: Sequence[Dict[str, Any]],
    workouts: Sequence[Dict[str, Any]],
    train_fraction: float = 0.70,
) -> Dict[str, Any]:
    workouts_by_day: Dict[str, List[Dict[str, Any]]] = {}
    for w in workouts:
        workouts_by_day.setdefault(str(w["day"]), []).append(w)

    records: List[Dict[str, Any]] = []
    for c in sorted(cycles, key=lambda r: str(r["day"])):
        day_strain = c.get("day_strain")
        if day_strain is None:
            continue
        day = str(c["day"])
        day_ws = workouts_by_day.get(day, [])
        total_dur_min = 0.0
        weighted_zone_load = 0.0
        hr_dur_sum = 0.0
        hr_weight_sum = 0.0
        peak_hr = 0.0

        for w in day_ws:
            dur = float(w.get("duration_min") or 0.0)
            total_dur_min += dur
            z1 = float(w.get("hr_zone_1_pct") or 0.0) / 100.0
            z2 = float(w.get("hr_zone_2_pct") or 0.0) / 100.0
            z3 = float(w.get("hr_zone_3_pct") or 0.0) / 100.0
            z4 = float(w.get("hr_zone_4_pct") or 0.0) / 100.0
            z5 = float(w.get("hr_zone_5_pct") or 0.0) / 100.0
            z_sum = z1 + z2 + z3 + z4 + z5
            if dur > 0.0:
                if z_sum > 0.0:
                    weighted_zone_load += dur * (
                        1.0 * z1 + 2.0 * z2 + 3.5 * z3 + 5.5 * z4 + 8.0 * z5
                    )
                else:
                    # Fallback when zone breakdown missing: scale by avg HR intensity
                    w_hr = float(w.get("avg_hr_bpm") or c.get("avg_hr_bpm") or 120.0)
                    weighted_zone_load += dur * max(0.5, (w_hr - 80.0) / 25.0)
            if w.get("avg_hr_bpm") is not None:
                wt = max(dur, 1.0)
                hr_dur_sum += float(w["avg_hr_bpm"]) * wt
                hr_weight_sum += wt
            if w.get("max_hr_bpm") is not None:
                peak_hr = max(peak_hr, float(w["max_hr_bpm"]))

        avg_hr = (
            hr_dur_sum / hr_weight_sum
            if hr_weight_sum > 0.0
            else float(c.get("avg_hr_bpm") or c.get("resting_hr_bpm") or 65.0)
        )
        rhr = float(c.get("resting_hr_bpm") or 55.0)
        hr_reserve_elevation = max(0.0, avg_hr - rhr)
        if peak_hr == 0.0 and c.get("max_hr_bpm") is not None:
            peak_hr = float(c["max_hr_bpm"])

        records.append(
            {
                "day": day,
                "day_strain": float(day_strain),
                "log_zone_load": math.log1p(max(0.0, weighted_zone_load)),
                "sqrt_duration_min": math.sqrt(max(0.0, total_dur_min)),
                "hr_elevation_bpm": hr_reserve_elevation,
                "workout_count": len(day_ws),
                "total_duration_min": total_dur_min,
            }
        )

    if len(records) < 10:
        return {
            "test_id": "T-STR-01",
            "status": "INSUFFICIENT_DATA",
            "n_eligible": len(records),
            "message": "Need at least 10 days with recorded WHOOP Day Strain (0-21).",
        }

    train, val = temporal_holdout_split(records, train_fraction=train_fraction)
    feat_names = ("log_zone_load", "sqrt_duration_min", "hr_elevation_bpm")
    x_train = [[float(r[k]) for k in feat_names] for r in train]
    y_train = [float(r["day_strain"]) for r in train]
    coeffs = fit_ridge_ols(x_train, y_train, ridge_lambda=0.5)

    y_val_true = [float(r["day_strain"]) for r in val]
    y_val_pred = [
        max(0.0, min(21.0, predict_linear(coeffs, [float(r[k]) for k in feat_names])))
        for r in val
    ]

    holdout_rmse = round(rmse(y_val_true, y_val_pred), 4)
    holdout_mae = round(mae(y_val_true, y_val_pred), 4)
    holdout_rho = spearman_rho(y_val_true, y_val_pred)
    holdout_r = pearson_r(y_val_true, y_val_pred)
    ba = bland_altman(y_val_true, y_val_pred)

    verdict = "PASS" if (holdout_rho is not None and holdout_rho >= 0.65 and holdout_rmse <= 3.0) else "WARN"
    return {
        "test_id": "T-STR-01",
        "status": verdict,
        "split": {
            "method": "chronological_holdout",
            "train_fraction": train_fraction,
            "n_train": len(train),
            "n_holdout": len(val),
            "train_range": [train[0]["day"], train[-1]["day"]],
            "holdout_range": [val[0]["day"], val[-1]["day"]],
            "strict_temporal_separation": train[-1]["day"] < val[0]["day"],
        },
        "holdout_metrics": {
            "rmse": holdout_rmse,
            "mae": holdout_mae,
            "spearman_rho": round(holdout_rho, 4) if holdout_rho is not None else None,
            "pearson_r": round(holdout_r, 4) if holdout_r is not None else None,
            "bland_altman": ba,
        },
        "calibration_curve": {
            "formula": "clip(intercept + b1*ln(1 + weighted_zone_load) + b2*sqrt(duration_min) + b3*hr_elevation_bpm, 0, 21)",
            "zone_weights": {"z1": 1.0, "z2": 2.0, "z3": 3.5, "z4": 5.5, "z5": 8.0},
            "intercept": round(coeffs[0], 4),
            "coefficients": {name: round(w, 4) for name, w in zip(feat_names, coeffs[1:])},
        },
        "evidence": [
            {
                "id": "E-STR-01",
                "claim": (
                    f"On {len(val)} chronological holdout days ({val[0]['day']} to {val[-1]['day']}), "
                    f"nonlinear HR-zone/duration Strain curve achieved RMSE={holdout_rmse:.2f} (0-21 scale), "
                    f"Spearman rho={holdout_rho:.3f}." if holdout_rho is not None
                    else f"Evaluated on {len(val)} holdout days with RMSE={holdout_rmse:.2f}."
                ),
                "holdout_n": len(val),
                "leakage_free": True,
            }
        ],
    }


# ---------------------------------------------------------------------------
# T-DRIFT-01: Longitudinal Multi-Year Drift Decomposition (E-ID / H-ID)
# ---------------------------------------------------------------------------


def _aggregate_period_bucket(
    cycles_bucket: Sequence[Dict[str, Any]],
    workouts_bucket: Sequence[Dict[str, Any]],
    alcohol_by_day: Dict[str, int],
) -> Dict[str, Any]:
    hrvs = [float(c["hrv_rmssd_ms"]) for c in cycles_bucket if c.get("hrv_rmssd_ms") is not None and c["hrv_rmssd_ms"] > 0]
    rhrs = [float(c["resting_hr_bpm"]) for c in cycles_bucket if c.get("resting_hr_bpm") is not None]
    recs = [float(c["recovery_score_pct"]) for c in cycles_bucket if c.get("recovery_score_pct") is not None]
    strains = [float(c["day_strain"]) for c in cycles_bucket if c.get("day_strain") is not None]
    sleeps = [float(c["asleep_duration_min"]) for c in cycles_bucket if c.get("asleep_duration_min") is not None]
    effs = [float(c["sleep_efficiency_pct"]) for c in cycles_bucket if c.get("sleep_efficiency_pct") is not None]

    days_in_bucket = {str(c["day"]) for c in cycles_bucket}
    alc_logged = [alcohol_by_day[d] for d in days_in_bucket if d in alcohol_by_day]
    alc_freq_pct = round(100.0 * sum(alc_logged) / len(alc_logged), 2) if alc_logged else None

    sailing_ws = [w for w in workouts_bucket if _matches_any(w.get("activity_name"), SAILING_KEYWORDS)]
    strength_ws = [w for w in workouts_bucket if _matches_any(w.get("activity_name"), STRENGTH_KEYWORDS)]

    return {
        "n_days": len(cycles_bucket),
        "hrv_median_ms": round(median(hrvs), 2) if hrvs else None,
        "hrv_mean_ms": round(sum(hrvs) / len(hrvs), 2) if hrvs else None,
        "ln_rmssd_mean": round(sum(math.log(h) for h in hrvs) / len(hrvs), 4) if hrvs else None,
        "rhr_median_bpm": round(median(rhrs), 2) if rhrs else None,
        "rhr_mean_bpm": round(sum(rhrs) / len(rhrs), 2) if rhrs else None,
        "recovery_mean_pct": round(sum(recs) / len(recs), 2) if recs else None,
        "day_strain_mean": round(sum(strains) / len(strains), 2) if strains else None,
        "sleep_duration_mean_min": round(sum(sleeps) / len(sleeps), 1) if sleeps else None,
        "sleep_efficiency_mean_pct": round(sum(effs) / len(effs), 2) if effs else None,
        "alcohol_logged_days": len(alc_logged),
        "alcohol_freq_pct": alc_freq_pct,
        "sailing_sessions": len(sailing_ws),
        "sailing_hours": round(sum(float(w.get("duration_min") or 0.0) for w in sailing_ws) / 60.0, 2),
        "strength_sessions": len(strength_ws),
        "strength_hours": round(sum(float(w.get("duration_min") or 0.0) for w in strength_ws) / 60.0, 2),
    }


def evaluate_drift_decomposition(
    cycles: Sequence[Dict[str, Any]],
    workouts: Sequence[Dict[str, Any]],
    journal_entries: Sequence[Dict[str, Any]],
) -> Dict[str, Any]:
    ordered = sorted(cycles, key=lambda r: str(r["day"]))
    if not ordered:
        return {
            "test_id": "T-DRIFT-01",
            "status": "INSUFFICIENT_DATA",
            "yearly": {},
            "quarterly": {},
            "evidence": [],
            "hypotheses": [],
        }

    # Build day -> alcohol flag (1 if any alcohol journal question answered yes, 0 if logged no)
    alcohol_by_day: Dict[str, int] = {}
    for j in journal_entries:
        if _matches_any(j.get("question_text"), ALCOHOL_KEYWORDS) and j.get("answered_yes") is not None:
            day = str(j["day"])
            val = int(j["answered_yes"])
            alcohol_by_day[day] = max(alcohol_by_day.get(day, 0), val)

    by_year_c: Dict[str, List[Dict[str, Any]]] = {}
    by_qtr_c: Dict[str, List[Dict[str, Any]]] = {}
    for c in ordered:
        d = str(c["day"])
        by_year_c.setdefault(d[:4], []).append(c)
        by_qtr_c.setdefault(_day_to_quarter(d), []).append(c)

    by_year_w: Dict[str, List[Dict[str, Any]]] = {}
    by_qtr_w: Dict[str, List[Dict[str, Any]]] = {}
    for w in workouts:
        d = str(w["day"])
        by_year_w.setdefault(d[:4], []).append(w)
        by_qtr_w.setdefault(_day_to_quarter(d), []).append(w)

    yearly = {
        yr: _aggregate_period_bucket(by_year_c[yr], by_year_w.get(yr, []), alcohol_by_day)
        for yr in sorted(by_year_c.keys())
    }
    quarterly = {
        q: _aggregate_period_bucket(by_qtr_c[q], by_qtr_w.get(q, []), alcohol_by_day)
        for q in sorted(by_qtr_c.keys())
    }

    # Overall multi-year slopes (per year) using day ordinals
    t0 = _day_to_ordinal(str(ordered[0]["day"]))
    hrv_pts = [
        ((_day_to_ordinal(str(c["day"])) - t0) / 365.25, float(c["hrv_rmssd_ms"]))
        for c in ordered
        if c.get("hrv_rmssd_ms") is not None and c["hrv_rmssd_ms"] > 0
    ]
    ln_pts = [(t, math.log(v)) for t, v in hrv_pts]
    rhr_pts = [
        ((_day_to_ordinal(str(c["day"])) - t0) / 365.25, float(c["resting_hr_bpm"]))
        for c in ordered
        if c.get("resting_hr_bpm") is not None
    ]

    hrv_slope_yr = _theil_sen_slope_per_year(hrv_pts)
    ln_slope_yr = _theil_sen_slope_per_year(ln_pts)
    rhr_slope_yr = _theil_sen_slope_per_year(rhr_pts)
    span_years = round((_day_to_ordinal(str(ordered[-1]["day"])) - t0) / 365.25, 2)

    years_sorted = sorted(yearly.keys())
    first_yr, last_yr = years_sorted[0], years_sorted[-1]
    hrv_first_last_delta = None
    if yearly[first_yr]["hrv_median_ms"] is not None and yearly[last_yr]["hrv_median_ms"] is not None:
        hrv_first_last_delta = round(
            yearly[last_yr]["hrv_median_ms"] - yearly[first_yr]["hrv_median_ms"], 2
        )
    rhr_first_last_delta = None
    if yearly[first_yr]["rhr_median_bpm"] is not None and yearly[last_yr]["rhr_median_bpm"] is not None:
        rhr_first_last_delta = round(
            yearly[last_yr]["rhr_median_bpm"] - yearly[first_yr]["rhr_median_bpm"], 2
        )

    # Quarterly covariate correlations with quarterly median HRV
    q_keys = sorted(quarterly.keys())

    def _qtr_corr(metric_key: str) -> Tuple[Optional[float], Optional[float]]:
        pairs = [
            (quarterly[q]["hrv_median_ms"], quarterly[q][metric_key])
            for q in q_keys
            if quarterly[q]["hrv_median_ms"] is not None and quarterly[q][metric_key] is not None
        ]
        if len(pairs) < 3:
            return None, None
        xs = [p[1] for p in pairs]
        ys = [p[0] for p in pairs]
        rho = spearman_rho(xs, ys)
        delta = round(pairs[-1][1] - pairs[0][1], 2)
        return (round(rho, 4) if rho is not None else None), delta

    strain_rho, strain_delta = _qtr_corr("day_strain_mean")
    sleep_rho, sleep_delta = _qtr_corr("sleep_duration_mean_min")
    eff_rho, eff_delta = _qtr_corr("sleep_efficiency_mean_pct")
    alc_rho, alc_delta = _qtr_corr("alcohol_freq_pct")
    sail_rho, sail_delta = _qtr_corr("sailing_hours")
    str_rho, str_delta = _qtr_corr("strength_hours")

    evidence: List[Dict[str, Any]] = [
        {
            "id": "E-DRIFT-01",
            "claim": (
                f"Over {span_years:.2f} years ({ordered[0]['day']} to {ordered[-1]['day']}, n={len(ordered)} days), "
                f"robust Theil-Sen HRV slope is {round(hrv_slope_yr, 2) if hrv_slope_yr is not None else None} ms/yr "
                f"and RHR slope is {round(rhr_slope_yr, 2) if rhr_slope_yr is not None else None} bpm/yr "
                f"({first_yr}->{last_yr} median HRV delta={hrv_first_last_delta} ms, RHR delta={rhr_first_last_delta} bpm)."
            ),
            "hrv_slope_ms_per_year": round(hrv_slope_yr, 3) if hrv_slope_yr is not None else None,
            "rhr_slope_bpm_per_year": round(rhr_slope_yr, 3) if rhr_slope_yr is not None else None,
        },
        {
            "id": "E-DRIFT-02",
            "claim": (
                f"Quarterly alcohol frequency co-movement with HRV: Spearman rho={alc_rho}, "
                f"first-to-last quarter shift={alc_delta} percentage points."
            ),
            "spearman_rho": alc_rho,
            "quarter_shift": alc_delta,
        },
        {
            "id": "E-DRIFT-03",
            "claim": (
                f"Quarterly sleep co-movement with HRV: duration rho={sleep_rho} (shift={sleep_delta} min), "
                f"efficiency rho={eff_rho} (shift={eff_delta} pct pts)."
            ),
            "duration_rho": sleep_rho,
            "duration_shift_min": sleep_delta,
            "efficiency_rho": eff_rho,
            "efficiency_shift_pct": eff_delta,
        },
        {
            "id": "E-DRIFT-04",
            "claim": (
                f"Quarterly training load & modality shifts: Day Strain rho={strain_rho} (shift={strain_delta}), "
                f"sailing hours rho={sail_rho} (shift={sail_delta} h), "
                f"strength hours rho={str_rho} (shift={str_delta} h)."
            ),
            "strain_rho": strain_rho,
            "sailing_rho": sail_rho,
            "strength_rho": str_rho,
        },
    ]

    # Rank competing hypotheses without making causal claims
    def _score_hyp(rho: Optional[float], expected_sign: int, shift: Optional[float]) -> float:
        if rho is None:
            return 0.0
        # Alignment bonus when correlation direction matches physiological expectation
        aligned = rho * expected_sign
        base = max(0.0, aligned)
        if shift is not None and abs(shift) > 0:
            base += 0.15 * min(1.0, abs(rho))
        return round(min(1.0, base), 4)

    def _conf_tier(score: float) -> str:
        if score >= 0.55:
            return "PLAUSIBLE_COVARIATE"
        if score >= 0.25:
            return "WEAK_COVARIATE"
        return "UNSUPPORTED"

    hypotheses = [
        {
            "id": "H-DRIFT-01",
            "title": "Alcohol exposure shift co-varying with autonomic trend",
            "observational_only": True,
            "alignment_score": _score_hyp(alc_rho, -1, alc_delta),
            "supporting_evidence": ["E-DRIFT-01", "E-DRIFT-02"],
            "caveat": "Observational co-variation only; requires within-period N-of-1 washout (T-NOF1-01) to separate acute vs chronic effects.",
            "falsification_test": "T-NOF1-01 (30d-detrended alcohol effect) + 30-day alcohol-free washout block.",
        },
        {
            "id": "H-DRIFT-02",
            "title": "Sleep duration / efficiency drift co-varying with autonomic trend",
            "observational_only": True,
            "alignment_score": max(
                _score_hyp(sleep_rho, 1, sleep_delta),
                _score_hyp(eff_rho, 1, eff_delta),
            ),
            "supporting_evidence": ["E-DRIFT-01", "E-DRIFT-03"],
            "caveat": "Bidirectional confounding possible (poor recovery can fragment sleep and vice versa); not proof of unidirectional causality.",
            "falsification_test": "Controlled sleep-extension block (>=45 min/night for 21d) evaluated via T-NOF1-01.",
        },
        {
            "id": "H-DRIFT-03",
            "title": "Training strain and sailing vs strength modality mix shift",
            "observational_only": True,
            "alignment_score": round(
                max(
                    abs(strain_rho or 0.0) * 0.8,
                    abs(sail_rho or 0.0) * 0.7,
                    abs(str_rho or 0.0) * 0.7,
                ),
                4,
            ),
            "supporting_evidence": ["E-DRIFT-01", "E-DRIFT-04"],
            "caveat": "Overreaching depresses HRV while aerobic base expands it; modality mix alone cannot establish causation without load-controlled blocks.",
            "falsification_test": "Compare 14d deload HRV rebound against regatta/high-strain weeks.",
        },
        {
            "id": "H-DRIFT-04",
            "title": "Unmeasured secular, seasonal, firmware/sensor, or age-related baseline shift",
            "observational_only": True,
            "alignment_score": 0.35,
            "supporting_evidence": ["E-DRIFT-01"],
            "caveat": "Null/residual hypothesis always retained when lifestyle covariates do not fully explain multi-year drift or when strap hardware/firmware changed.",
            "falsification_test": "Cross-check against raw R-R intervals from Goose RawBundleExport and external chest-strap/ECG calibration.",
        },
    ]
    for h in hypotheses:
        h["confidence_tier"] = _conf_tier(float(h["alignment_score"]))
    hypotheses.sort(key=lambda h: float(h["alignment_score"]), reverse=True)

    return {
        "test_id": "T-DRIFT-01",
        "status": "COMPLETE",
        "date_range": [str(ordered[0]["day"]), str(ordered[-1]["day"])],
        "span_years": span_years,
        "overall_trend": {
            "hrv_slope_ms_per_year": round(hrv_slope_yr, 3) if hrv_slope_yr is not None else None,
            "ln_rmssd_slope_per_year": round(ln_slope_yr, 4) if ln_slope_yr is not None else None,
            "rhr_slope_bpm_per_year": round(rhr_slope_yr, 3) if rhr_slope_yr is not None else None,
            "first_to_last_year_hrv_delta_ms": hrv_first_last_delta,
            "first_to_last_year_rhr_delta_bpm": rhr_first_last_delta,
        },
        "yearly": yearly,
        "quarterly": quarterly,
        "evidence": evidence,
        "hypotheses": hypotheses,
    }


# ---------------------------------------------------------------------------
# T-NOF1-01: Strictly Causal 30d-Detrended Block-Bootstrap Journal Leaderboard
# ---------------------------------------------------------------------------


def detect_fever_days(
    cycles: Sequence[Dict[str, Any]],
    journal_entries: Sequence[Dict[str, Any]],
) -> Dict[str, str]:
    """Identify fever/illness-confounded nights strictly causally."""
    ordered = sorted(cycles, key=lambda r: str(r["day"]))
    illness_journal_days = {
        str(j["day"])
        for j in journal_entries
        if j.get("answered_yes") == 1 and _matches_any(j.get("question_text"), ILLNESS_KEYWORDS)
    }

    fever_reasons: Dict[str, str] = {}
    prior_temps: List[float] = []
    prior_rhrs: List[float] = []
    prior_resps: List[float] = []

    for c in ordered:
        day = str(c["day"])
        temp_dev = c.get("skin_temp_dev_c")
        temp_c = c.get("skin_temp_c")
        rhr = c.get("resting_hr_bpm")
        resp = c.get("respiratory_rate_rpm")

        reason: Optional[str] = None
        if day in illness_journal_days:
            reason = "journal_illness_flag"
        elif temp_dev is not None and float(temp_dev) >= 0.8:
            reason = f"skin_temp_dev_c={float(temp_dev):.2f}"
        elif temp_c is not None and len(prior_temps) >= 7:
            base_t = median(prior_temps[-30:])
            if float(temp_c) - base_t >= 0.8:
                reason = f"causal_skin_temp_spike=+{float(temp_c) - base_t:.2f}C"
        elif (
            rhr is not None
            and resp is not None
            and len(prior_rhrs) >= 7
            and len(prior_resps) >= 7
        ):
            if float(rhr) >= median(prior_rhrs[-30:]) + 6.0 and float(resp) >= median(prior_resps[-30:]) + 2.0:
                reason = "rhr_and_resp_illness_spike"

        if reason is not None:
            fever_reasons[day] = reason
        else:
            if temp_c is not None:
                prior_temps.append(float(temp_c))
            if rhr is not None:
                prior_rhrs.append(float(rhr))
            if resp is not None:
                prior_resps.append(float(resp))

    return fever_reasons


def evaluate_nof1_leaderboard(
    cycles: Sequence[Dict[str, Any]],
    journal_entries: Sequence[Dict[str, Any]],
    metric: str = "hrv_rmssd_ms",
    window_days: int = 30,
    block_length_days: int = 3,
    iterations: int = 2000,
    min_n: int = 10,
    practical_threshold: Optional[float] = None,
    seed: int = 42,
) -> Dict[str, Any]:
    """Compute strictly causal prior-30d rolling-median detrended N-of-1 leaderboard."""
    metric_defaults = {
        "hrv_rmssd_ms": (3.0, True, "ms"),
        "resting_hr_bpm": (1.5, False, "bpm"),
        "recovery_score_pct": (5.0, True, "%"),
        "deep_sleep_min": (10.0, True, "min"),
    }
    if metric not in metric_defaults:
        raise ValueError(f"Unsupported metric '{metric}'; expected one of {tuple(metric_defaults.keys())}")
    default_thresh, higher_is_better, unit = metric_defaults[metric]
    threshold = default_thresh if practical_threshold is None else float(practical_threshold)

    ordered = sorted(cycles, key=lambda r: str(r["day"]))
    fever_days = detect_fever_days(ordered, journal_entries)

    # Strictly causal prior-30-day rolling median detrending (excluding fever nights)
    prior_valid: List[float] = []
    detrended_by_day: Dict[str, Tuple[float, float, float]] = {}  # day -> (raw, baseline, residual)
    for c in ordered:
        day = str(c["day"])
        val = c.get(metric)
        if val is None or day in fever_days:
            continue
        fval = float(val)
        if len(prior_valid) >= 7:
            baseline = median(prior_valid[-window_days:])
            detrended_by_day[day] = (fval, baseline, fval - baseline)
        prior_valid.append(fval)

    # Group journal responses by question_text
    by_question: Dict[str, Dict[str, int]] = {}
    for j in journal_entries:
        q = str(j.get("question_text") or "").strip()
        ans = j.get("answered_yes")
        day = str(j["day"])
        if not q or ans is None or day not in detrended_by_day:
            continue
        by_question.setdefault(q, {})[day] = int(ans)

    items: List[Dict[str, Any]] = []
    rng = random.Random(seed)
    all_detrended_days = sorted(detrended_by_day.keys())

    for q in sorted(by_question.keys()):
        day_map = by_question[q]
        yes_days = sorted(d for d, v in day_map.items() if v == 1)
        no_days = sorted(d for d, v in day_map.items() if v == 0)
        # Fallback if user only logged YES events without explicit NO rows:
        # compare against other non-fever days within the question's active span.
        if not no_days and yes_days:
            span_start, span_end = yes_days[0], yes_days[-1]
            yes_set = set(yes_days)
            no_days = [
                d for d in all_detrended_days if span_start <= d <= span_end and d not in yes_set
            ]

        n_yes = len(yes_days)
        n_no = len(no_days)
        raw_yes = [detrended_by_day[d][0] for d in yes_days]
        raw_no = [detrended_by_day[d][0] for d in no_days]
        res_yes = [detrended_by_day[d][2] for d in yes_days]
        res_no = [detrended_by_day[d][2] for d in no_days]

        raw_naive_delta = (
            round((sum(raw_yes) / n_yes) - (sum(raw_no) / n_no), 3)
            if (n_yes > 0 and n_no > 0)
            else None
        )

        if n_yes < min_n or n_no < min_n:
            point_est = (
                round((sum(res_yes) / n_yes) - (sum(res_no) / n_no), 3)
                if (n_yes > 0 and n_no > 0)
                else None
            )
            items.append(
                {
                    "question": q,
                    "status": "LOW_N",
                    "n_yes": n_yes,
                    "n_no": n_no,
                    "point_estimate": point_est,
                    "ci_lower_95": None,
                    "ci_upper_95": None,
                    "raw_naive_delta": raw_naive_delta,
                    "unit": unit,
                }
            )
            continue

        point_est = (sum(res_yes) / n_yes) - (sum(res_no) / n_no)
        deltas = [
            _sample_moving_block_mean(res_yes, block_length_days, rng)
            - _sample_moving_block_mean(res_no, block_length_days, rng)
            for _ in range(iterations)
        ]
        deltas.sort()
        ci_lo = _percentile_sorted(deltas, 0.025)
        ci_hi = _percentile_sorted(deltas, 0.975)

        if higher_is_better:
            if ci_lo > 0.0 and point_est >= threshold:
                status = "CONFIRMED+"
            elif ci_hi < 0.0 and point_est <= -threshold:
                status = "NEGATIVE-"
            else:
                status = "NEUTRAL"
        else:
            # Lower is better (e.g. RHR)
            if ci_hi < 0.0 and point_est <= -threshold:
                status = "CONFIRMED+"
            elif ci_lo > 0.0 and point_est >= threshold:
                status = "NEGATIVE-"
            else:
                status = "NEUTRAL"

        items.append(
            {
                "question": q,
                "status": status,
                "n_yes": n_yes,
                "n_no": n_no,
                "point_estimate": round(point_est, 3),
                "ci_lower_95": round(ci_lo, 3),
                "ci_upper_95": round(ci_hi, 3),
                "raw_naive_delta": raw_naive_delta,
                "unit": unit,
            }
        )

    status_rank = {"CONFIRMED+": 0, "NEGATIVE-": 1, "NEUTRAL": 2, "LOW_N": 3}
    items.sort(
        key=lambda it: (
            status_rank.get(it["status"], 9),
            -abs(it["point_estimate"] if it["point_estimate"] is not None else 0.0),
            it["question"],
        )
    )

    confirmed = [i["question"] for i in items if i["status"] == "CONFIRMED+"]
    negative = [i["question"] for i in items if i["status"] == "NEGATIVE-"]

    return {
        "test_id": "T-NOF1-01",
        "status": "COMPLETE",
        "metric": metric,
        "unit": unit,
        "window_days": window_days,
        "block_length_days": block_length_days,
        "bootstrap_iterations": iterations,
        "min_n": min_n,
        "practical_threshold": threshold,
        "fever_nights_excluded": len(fever_days),
        "detrended_nights_evaluated": len(detrended_by_day),
        "summary": {
            "confirmed_positive": confirmed,
            "negative": negative,
            "neutral_count": sum(1 for i in items if i["status"] == "NEUTRAL"),
            "low_n_count": sum(1 for i in items if i["status"] == "LOW_N"),
        },
        "leaderboard": items,
        "evidence": [
            {
                "id": "E-NOF1-01",
                "claim": (
                    f"Evaluated {len(items)} journal factors across {len(detrended_by_day)} non-fever nights "
                    f"({len(fever_days)} fever/illness nights excluded) using strictly causal prior-{window_days}d "
                    f"rolling-median detrending and {block_length_days}d moving-block bootstrap: "
                    f"{len(confirmed)} CONFIRMED+, {len(negative)} NEGATIVE-."
                ),
            }
        ],
    }


# ---------------------------------------------------------------------------
# Full Calibration Suite + Markdown / JSON Formatter
# ---------------------------------------------------------------------------


def run_full_calibration(
    conn: sqlite3.Connection,
    train_fraction: float = 0.70,
    min_n: int = 10,
    seed: int = 42,
    source_tier: Optional[str] = None,
) -> Dict[str, Any]:
    cycles = load_merged_cycles(conn, source_tier=source_tier)
    if source_tier is not None:
        workouts = [
            dict(r)
            for r in conn.execute(
                "SELECT * FROM workouts WHERE source_tier = ? ORDER BY workout_start_ts ASC",
                (source_tier,),
            )
        ]
        journal = [
            dict(r)
            for r in conn.execute(
                "SELECT * FROM journal_entries WHERE source_tier = ? ORDER BY day ASC",
                (source_tier,),
            )
        ]
    else:
        workouts = [
            dict(r) for r in conn.execute("SELECT * FROM workouts ORDER BY workout_start_ts ASC")
        ]
        journal = [
            dict(r) for r in conn.execute("SELECT * FROM journal_entries ORDER BY day ASC")
        ]

    return {
        "framework": "weaponized-curiosity-v1",
        "leakage_policy": "strict_chronological_holdout_and_causal_trailing_windows",
        "data_coverage": {
            "cycles": len(cycles),
            "workouts": len(workouts),
            "journal_entries": len(journal),
            "date_range": [cycles[0]["day"], cycles[-1]["day"]] if cycles else None,
        },
        "T-REC-01": evaluate_recovery_backtest(cycles, train_fraction=train_fraction),
        "T-STR-01": evaluate_strain_calibration(cycles, workouts, train_fraction=train_fraction),
        "T-DRIFT-01": evaluate_drift_decomposition(cycles, workouts, journal),
        "T-NOF1-01": evaluate_nof1_leaderboard(cycles, journal, min_n=min_n, seed=seed),
    }


def render_markdown_report(report: Dict[str, Any]) -> str:
    lines: List[str] = []
    cov = report.get("data_coverage", {})
    lines.append("# Goose Bio-Profile Calibration Report (Weaponized-Curiosity Suite)")
    lines.append("")
    lines.append(
        f"- **Coverage:** {cov.get('cycles', 0)} cycles, {cov.get('workouts', 0)} workouts, "
        f"{cov.get('journal_entries', 0)} journal entries (`{cov.get('date_range')}`)"
    )
    lines.append(f"- **Leakage Policy:** `{report.get('leakage_policy')}`")
    lines.append("")

    # T-REC-01
    rec = report["T-REC-01"]
    lines.append(f"## T-REC-01 — Recovery / Charge Chronological Holdout ({rec['status']})")
    if rec["status"] != "INSUFFICIENT_DATA":
        sp = rec["split"]
        hm = rec["holdout_metrics"]
        ba = hm["bland_altman"]
        ag = hm["band_agreement"]
        lines.append(
            f"- **Split:** train `{sp['train_range'][0]}..{sp['train_range'][1]}` (n={sp['n_train']}) "
            f"-> holdout `{sp['holdout_range'][0]}..{sp['holdout_range'][1]}` (n={sp['n_holdout']})"
        )
        lines.append(
            f"- **Accuracy:** RMSE={hm['rmse']} pts | MAE={hm['mae']} pts | "
            f"Spearman rho={hm['spearman_rho']} | Pearson r={hm['pearson_r']}"
        )
        lines.append(
            f"- **Bland-Altman:** bias={ba['bias']} pts | 95% LoA=[{ba['loa_lower']}, {ba['loa_upper']}]"
        )
        lines.append(
            f"- **R/Y/G Agreement:** exact={ag['exact_agreement_pct']}% | "
            f"adjacent/exact={ag['adjacent_or_exact_pct']}% | kappa={ag['cohens_kappa']}"
        )
    else:
        lines.append(f"- {rec.get('message')}")
    lines.append("")

    # T-STR-01
    st = report["T-STR-01"]
    lines.append(f"## T-STR-01 — Strain / Effort Chronological Holdout ({st['status']})")
    if st["status"] != "INSUFFICIENT_DATA":
        sp = st["split"]
        hm = st["holdout_metrics"]
        ba = hm["bland_altman"]
        lines.append(
            f"- **Split:** train `{sp['train_range'][0]}..{sp['train_range'][1]}` (n={sp['n_train']}) "
            f"-> holdout `{sp['holdout_range'][0]}..{sp['holdout_range'][1]}` (n={sp['n_holdout']})"
        )
        lines.append(
            f"- **Accuracy:** RMSE={hm['rmse']} | MAE={hm['mae']} | Spearman rho={hm['spearman_rho']}"
        )
        lines.append(
            f"- **Bland-Altman:** bias={ba['bias']} | 95% LoA=[{ba['loa_lower']}, {ba['loa_upper']}]"
        )
        lines.append(f"- **Calibration Curve:** `{st['calibration_curve']['formula']}`")
    else:
        lines.append(f"- {st.get('message')}")
    lines.append("")

    # T-DRIFT-01
    dr = report["T-DRIFT-01"]
    lines.append(f"## T-DRIFT-01 — Longitudinal Drift Decomposition ({dr['status']})")
    if dr.get("overall_trend"):
        ot = dr["overall_trend"]
        lines.append(
            f"- **Multi-Year Slopes:** HRV={ot['hrv_slope_ms_per_year']} ms/yr | "
            f"ln-RMSSD={ot['ln_rmssd_slope_per_year']}/yr | RHR={ot['rhr_slope_bpm_per_year']} bpm/yr"
        )
        lines.append("")
        lines.append("| Year | Days | HRV Med (ms) | RHR Med (bpm) | Strain | Sleep (min) | Alc % | Sail (h) | Strength (h) |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|")
        for yr, info in dr["yearly"].items():
            lines.append(
                f"| {yr} | {info['n_days']} | {info['hrv_median_ms']} | {info['rhr_median_bpm']} | "
                f"{info['day_strain_mean']} | {info['sleep_duration_mean_min']} | "
                f"{info['alcohol_freq_pct']} | {info['sailing_hours']} | {info['strength_hours']} |"
            )
        lines.append("")
        lines.append("### Competing Hypotheses (Observational Only — No Causal Overclaims)")
        for h in dr["hypotheses"]:
            lines.append(
                f"- **{h['id']}** ({h['confidence_tier']}, score={h['alignment_score']}): "
                f"{h['title']} — *Evidence:* {', '.join(h['supporting_evidence'])}. *Caveat:* {h['caveat']}"
            )
    lines.append("")

    # T-NOF1-01
    nf = report["T-NOF1-01"]
    lines.append(f"## T-NOF1-01 — Detrended N-of-1 Journal Leaderboard ({nf['metric']})")
    lines.append(
        f"- **Evaluated:** {nf['detrended_nights_evaluated']} non-fever nights "
        f"({nf['fever_nights_excluded']} fever nights excluded), prior-{nf['window_days']}d rolling median, "
        f"{nf['block_length_days']}d moving-block bootstrap."
    )
    lines.append("")
    lines.append("| Question | Status | n(Y/N) | Detrended Effect | 95% CI | Raw Naive Delta |")
    lines.append("|---|---|---:|---:|---|---:|")
    for item in nf["leaderboard"]:
        ci = (
            f"[{item['ci_lower_95']}, {item['ci_upper_95']}]"
            if item["ci_lower_95"] is not None
            else "n/a"
        )
        lines.append(
            f"| {item['question']} | {item['status']} | {item['n_yes']}/{item['n_no']} | "
            f"{item['point_estimate']} {item['unit']} | {ci} | {item['raw_naive_delta']} |"
        )
    lines.append("")
    return "\n".join(lines)


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Goose Phase 5A Weaponized-Curiosity temporal-holdout calibration engine."
    )
    parser.add_argument("--db", required=True, type=Path, help="Path to SQLite warehouse.")
    parser.add_argument(
        "--format",
        choices=("json", "md"),
        default="md",
        help="Output format: json or md (default: md).",
    )
    parser.add_argument(
        "--train-fraction",
        type=float,
        default=0.70,
        help="Chronological train split fraction in [0.2, 0.9] (default: 0.70).",
    )
    parser.add_argument(
        "--min-n",
        type=int,
        default=10,
        help="Minimum YES and NO observations per journal factor (default: 10).",
    )
    parser.add_argument("--seed", type=int, default=42, help="Deterministic bootstrap seed.")
    parser.add_argument("--tier", default=None, help="Optional source_tier filter.")
    args = parser.parse_args(argv)

    conn = connect_warehouse(args.db, readonly=True)
    try:
        report = run_full_calibration(
            conn,
            train_fraction=args.train_fraction,
            min_n=args.min_n,
            seed=args.seed,
            source_tier=args.tier,
        )
    finally:
        conn.close()

    if args.format == "json":
        print(json.dumps(report, indent=2, sort_keys=True))
    else:
        print(render_markdown_report(report))
    return 0


if __name__ == "__main__":
    sys.exit(main())
