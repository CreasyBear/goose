#!/usr/bin/env python3
"""Offline Sleep Staging Benchmark, Band Concordance, Bland-Altman & Skin-Temp Screening CLI (W5.3, #67).

Pure Python 3 stdlib only. Zero network imports, zero subprocesses, zero file writes.
Privacy & refusal contract:
  - External/owner paths must resolve strictly outside the repository (symlink-resolved).
  - SQLite snapshots are opened strictly read-only/immutable and active WAL/journal sidecars are refused.
  - On refusal or unexpected error: empty stdout, stderr is EXACTLY `REFUSED: <CODE>\n`, exit 2.
  - Never prints file paths, device IDs, literal dates, raw rows, or exception tracebacks.

Clean-room implementations from published papers:
  - Cohen (1960) nominal agreement kappa
  - Bland & Altman (1986) limits of agreement
  - Phipson & Smyth (2010) permutation p-values
"""

import argparse
import csv
import hashlib
import itertools
import json
import math
import os
import pathlib
import random
import sys

if __package__:
    from ._common import (
        CALIBRATION_DIR,
        REPO_ROOT,
        SCRATCH_BENCH_DIR,
        PrivateArgumentParser,
        RefusalError,
        assert_outside_repo,
        bland_altman,
        cohens_kappa,
        cohens_kappa_components,
        open_readonly_sqlite,
        pearson_r as _pearson_r,
    )
else:
    from _common import (
        CALIBRATION_DIR,
        REPO_ROOT,
        SCRATCH_BENCH_DIR,
        PrivateArgumentParser,
        RefusalError,
        assert_outside_repo,
        bland_altman,
        cohens_kappa,
        cohens_kappa_components,
        open_readonly_sqlite,
        pearson_r as _pearson_r,
    )

STAGE_NAMES = ("wake", "light", "deep", "rem")
METHODS = frozenset(("v1", "v2", "v3", "adaptive-zangle-v1"))
EPS = 1e-12

Refusal = RefusalError


def refuse(code: str) -> None:
    raise RefusalError(code)


def _quantile_nearest_rank(sorted_vals: list[float], q: float) -> float:
    m = len(sorted_vals)
    idx = max(0, min(m - 1, math.ceil(q * m) - 1))
    return sorted_vals[idx]


# ---------------------------------------------------------------------------
# 1. Four-Class & Binary Sleep Agreement Reducer (S13)
# ---------------------------------------------------------------------------


def score_epoch_nights(nights: list[dict]) -> dict:
    """Compute pooled 4-class kappa, per-stage recall, signed bias (pp), 2-class metrics,
    constant-asleep baseline, and onset/final-wake timing errors over fixed 30-s reference nights."""
    cm = [[0] * 4 for _ in range(4)]
    ref_counts = [0] * 4
    pred_counts = [0] * 4
    matched_by_ref = [0] * 4

    bin_cm = [[0, 0], [0, 0]]  # [ref_asleep(0/1)][pred_asleep(0/1)]
    bin_ref_asleep = 0
    bin_ref_total = 0

    total_epochs = 0
    unsure_count = 0
    unscored_count = 0

    onset_errs: list[float] = []
    final_wake_errs: list[float] = []
    missing_onset = 0
    missing_final_wake = 0

    for night in nights:
        truth = night.get("truth")
        pred = night.get("pred")
        kind = night.get("kind")
        epoch_s = night.get("epochS", 30)
        if not isinstance(truth, list) or not isinstance(pred, list) or len(truth) != len(pred):
            refuse("MALFORMED_INPUT")
        if any(v is not None and (type(v) is not int or v not in range(5)) for v in truth):
            refuse("MALFORMED_INPUT")
        if any(v is not None and (type(v) is not int or v not in range(6)) for v in pred):
            refuse("MALFORMED_INPUT")
        if kind is not None and (
            not isinstance(kind, list) or len(kind) != len(truth)
            or any(type(v) is not int or v not in (0, 1, 5, 6, 7, 8, 9) for v in kind)
        ):
            refuse("MALFORMED_INPUT")
        if type(epoch_s) is not int or epoch_s != 30:
            refuse("MALFORMED_INPUT")

        n = len(truth)
        total_epochs += n

        ref_first_asleep = None
        ref_last_asleep = None
        pred_first_asleep = None
        pred_last_asleep = None
        pred_unknown_before_onset = False
        pred_unknown_after_last = False

        # First pass to collect confusion matrices & reference boundaries.
        for i in range(n):
            t_val = truth[i]
            p_val = pred[i]
            k_val = kind[i] if kind is not None else 0
            if k_val == 1:
                unsure_count += 1
            elif k_val == 9 or (isinstance(k_val, int) and 5 <= k_val <= 8):
                unscored_count += 1

            if t_val not in (0, 1, 2, 3):
                continue

            ref_counts[t_val] += 1
            bin_ref_total += 1
            t_asleep = 1 if t_val in (1, 2, 3) else 0
            if t_asleep:
                bin_ref_asleep += 1
                if ref_first_asleep is None:
                    ref_first_asleep = i
                ref_last_asleep = i

            is_valid_pred = (p_val in (0, 1, 2, 3)) and (k_val in (0, 1))
            if is_valid_pred:
                cm[t_val][p_val] += 1
                pred_counts[p_val] += 1
                matched_by_ref[t_val] += 1
                p_asleep = 1 if p_val in (1, 2, 3) else 0
                bin_cm[t_asleep][p_asleep] += 1
                if p_asleep:
                    if pred_first_asleep is None:
                        pred_first_asleep = i
                    pred_last_asleep = i
            elif p_val == 5 and k_val in (0, 1):
                # Binary-only asleep prediction
                bin_cm[t_asleep][1] += 1
                if pred_first_asleep is None:
                    pred_first_asleep = i
                pred_last_asleep = i

        # Check whether unknowns conceal onset or final wake.
        if ref_first_asleep is not None and pred_first_asleep is not None:
            for i in range(pred_first_asleep):
                k_val = kind[i] if kind is not None else 0
                if truth[i] in (0, 1, 2, 3) and (pred[i] not in (0, 1, 2, 3, 5) or k_val not in (0, 1)):
                    pred_unknown_before_onset = True
                    break
            if not pred_unknown_before_onset:
                onset_errs.append(((pred_first_asleep - ref_first_asleep) * epoch_s) / 60.0)
            else:
                missing_onset += 1
        else:
            missing_onset += 1

        if ref_last_asleep is not None and pred_last_asleep is not None:
            for i in range(pred_last_asleep + 1, n):
                k_val = kind[i] if kind is not None else 0
                if truth[i] in (0, 1, 2, 3) and (pred[i] not in (0, 1, 2, 3, 5) or k_val not in (0, 1)):
                    pred_unknown_after_last = True
                    break
            if not pred_unknown_after_last:
                final_wake_errs.append((((pred_last_asleep + 1) - (ref_last_asleep + 1)) * epoch_s) / 60.0)
            else:
                missing_final_wake += 1
        else:
            missing_final_wake += 1

    n_ref = sum(ref_counts)
    n_paired = sum(sum(row) for row in cm)
    trace = sum(cm[k][k] for k in range(4))

    raw_agreement = (trace / n_ref) if n_ref > 0 else None
    kappa4, p_o, p_e = cohens_kappa_components(cm)

    recall = {}
    bias_pp = {}
    class_coverage = {}
    for idx, name in enumerate(STAGE_NAMES):
        rc = ref_counts[idx]
        recall[name] = (cm[idx][idx] / rc) if rc > 0 else None
        bias_pp[name] = (100.0 * (pred_counts[idx] - rc) / n_ref) if n_ref > 0 else None
        class_coverage[name] = (matched_by_ref[idx] / rc) if rc > 0 else None

    bin_paired = bin_cm[0][0] + bin_cm[0][1] + bin_cm[1][0] + bin_cm[1][1]
    bin_trace = bin_cm[0][0] + bin_cm[1][1]
    bin_raw = (bin_trace / bin_ref_total) if bin_ref_total > 0 else None
    const_asleep = (bin_ref_asleep / bin_ref_total) if bin_ref_total > 0 else None
    kappa2 = cohens_kappa(bin_cm)

    def timing_stats(errs: list[float]) -> dict:
        if not errs:
            return {"n": 0, "mean_min": None, "mae_min": None, "p50_min": None, "p90_abs_min": None}
        s = sorted(errs)
        abs_s = sorted(abs(x) for x in errs)
        return {
            "n": len(errs),
            "mean_min": sum(errs) / len(errs),
            "mae_min": sum(abs_s) / len(abs_s),
            "p50_min": _quantile_nearest_rank(s, 0.50),
            "p90_abs_min": _quantile_nearest_rank(abs_s, 0.90),
        }

    return {
        "nights": len(nights),
        "n_ref": n_ref,
        "n_paired": n_paired,
        "decision_coverage": (n_paired / n_ref) if n_ref > 0 else None,
        "class_coverage": class_coverage,
        "confusion": cm,
        "p_o": p_o,
        "p_e": p_e,
        "raw_agreement": raw_agreement,
        "kappa4": kappa4,
        "recall": recall,
        "bias_pp": bias_pp,
        "binary": {
            "n_paired": bin_paired,
            "raw_agreement": bin_raw,
            "const_asleep_agreement": const_asleep,
            "kappa2": kappa2,
            "confusion": bin_cm,
        },
        "onset_err": timing_stats(onset_errs),
        "final_wake_err": timing_stats(final_wake_errs),
        "missing_onset": missing_onset,
        "missing_final_wake": missing_final_wake,
        "unsure_fraction": (unsure_count / total_epochs) if total_epochs > 0 else None,
        "unscored_fraction": (unscored_count / total_epochs) if total_epochs > 0 else None,
    }


def check_regression_guard(metrics: dict, baseline: dict) -> tuple[bool, list[str]]:
    """Return (passed, failure_reasons). Strict below margin fails; equality passes (tol 1e-12)."""
    reasons: list[str] = []
    synth_base = baseline.get("synthetic")
    margins = baseline.get("margins", {})
    if not isinstance(synth_base, dict):
        refuse("BASELINE_MALFORMED")

    recall = synth_base.get("recall")
    base_cov = synth_base.get("class_coverage")
    if not isinstance(recall, dict) or not isinstance(base_cov, dict) or margins != {"kappa4": 0.02, "deep_recall": 0.05}:
        refuse("BASELINE_MALFORMED")

    def in_range(value: object, low: float) -> bool:
        return type(value) in (int, float) and low <= value <= 1.0

    k_base = synth_base.get("kappa4")
    d_base = recall.get("deep")
    if not in_range(k_base, -1.0) or not in_range(d_base, 0.0) or any(
        not in_range(base_cov.get(stage), 0.0) for stage in STAGE_NAMES
    ):
        refuse("BASELINE_MALFORMED")

    k_cur = metrics.get("kappa4")
    d_cur = metrics.get("recall", {}).get("deep")

    if k_cur is None or not math.isfinite(k_cur):
        reasons.append("kappa4_nonfinite")
    elif k_cur < k_base - 0.02 - EPS:
        reasons.append("kappa4_regression")

    if d_cur is None or not math.isfinite(d_cur):
        reasons.append("deep_recall_nonfinite")
    elif d_cur < d_base - 0.05 - EPS:
        reasons.append("deep_recall_regression")

    cur_cov = metrics.get("class_coverage", {})
    for stage_name in STAGE_NAMES:
        cc = cur_cov.get(stage_name)
        if cc is None or cc < base_cov[stage_name] - EPS:
            reasons.append(f"coverage_regression_{stage_name}")

    return (len(reasons) == 0, reasons)


# ---------------------------------------------------------------------------
# 2. Band sleep_state Concordance (S14)
# ---------------------------------------------------------------------------


def score_band_domain(night_pairs: list[list[tuple[int, int | None]]]) -> dict:
    """Each item is one reference night; missing predictions stay in the reference denominator."""
    n_nights = sum(any(b in (0, 1) and p in (0, 1) for b, p in pairs) for pairs in night_pairs)
    if n_nights < 5:
        return {"status": "cannot be measured", "nights": n_nights, "label": "band concordance; not PSG"}

    cm = [[0, 0], [0, 0]]
    ref = [0, 0]
    for pairs in night_pairs:
        for b, p in pairs:
            if b in (0, 1):
                ref[b] += 1
                if p in (0, 1):
                    cm[b][p] += 1
    n_ref = sum(ref)
    n_paired = sum(map(sum, cm))
    trace = cm[0][0] + cm[1][1]
    kappa2 = cohens_kappa(cm)
    return {
        "status": "measured",
        "label": "band concordance; not PSG",
        "nights": n_nights,
        "n_paired": n_paired,
        "n_ref": n_ref,
        "paired_agreement": trace / n_paired,
        "raw_agreement": trace / n_ref,
        "decision_coverage": n_paired / n_ref,
        "const_asleep_agreement": ref[1] / n_ref,
        "kappa2": kappa2,
        "confusion": cm,
    }


def map_band_code(code: int) -> int | None:
    if code in (0, 3):
        return 0
    if code == 2:
        return 1
    return None  # code == 1 ("still") or unknown excluded


# ---------------------------------------------------------------------------
# 3. Bland-Altman Agreement (S15)
# ---------------------------------------------------------------------------


def derive_timeline_metrics(
    segments: list[tuple[int, int, str]], tib_start: int | None = None, tib_end: int | None = None
) -> dict:
    """Derive metrics only for a complete, non-overlapping binary timeline."""
    ordered = sorted(segments)
    missing = {"tst_min": None, "sol_min": None, "waso_min": None}
    if not ordered:
        return missing
    origin = ordered[0][0] if tib_start is None else tib_start
    cursor = origin
    asleep_s = 0
    first_asleep = None
    last_asleep_end = None
    for s, e, st in ordered:
        low = st.strip().lower()
        if s != cursor or e <= s or low not in ("wake", "awake", "asleep", "light", "deep", "rem"):
            return missing
        cursor = e
        if low not in ("wake", "awake"):
            asleep_s += e - s
            if first_asleep is None:
                first_asleep = s
            last_asleep_end = e
    if tib_end is not None and cursor != tib_end:
        return missing
    if first_asleep is None or last_asleep_end is None:
        return {"tst_min": None, "sol_min": None, "waso_min": None}
    waso_s = 0
    for s, e, st in ordered:
        if e <= s:
            continue
        if st.strip().lower() in ("wake", "awake"):
            ov_s = max(s, first_asleep)
            ov_e = min(e, last_asleep_end)
            if ov_e > ov_s:
                waso_s += ov_e - ov_s
    return {
        "tst_min": asleep_s / 60.0,
        "sol_min": (first_asleep - origin) / 60.0,
        "waso_min": waso_s / 60.0,
    }


def bland_altman_summary(mg_vals: list[float], ref_vals: list[float]) -> dict:
    """Bland & Altman (1986) bias, sample SD (n-1), and 95% LoA = bias +/- 1.96 * sd. `n < 2 -> not measured`."""
    res = bland_altman(mg_vals, ref_vals)
    return {
        "status": "measured" if res["bias"] is not None else "not measured",
        "n": res["n"],
        "bias_min": res["bias"],
        "sd_min": res["sd"],
        "loa_low_min": res["loa_low"],
        "loa_high_min": res["loa_high"],
    }


# ---------------------------------------------------------------------------
# 4. Skin-Temperature Circular-Shift Permutation Screen (S16)
# ---------------------------------------------------------------------------


def _longest_complete_run(bins: list[dict]) -> list[tuple[float, float]]:
    best: list[tuple[float, float]] = []
    cur: list[tuple[float, float]] = []
    for b in bins:
        temp = b.get("temp")
        resid = b.get("resid")
        valid_sec = b.get("valid_temp_sec", 300)
        complete = (
            temp is not None
            and resid is not None
            and math.isfinite(temp)
            and math.isfinite(resid)
            and valid_sec >= 150
        )
        if complete:
            cur.append((float(temp), float(resid)))
            if len(cur) > len(best):
                best = list(cur)
        else:
            cur = []
    return best


def screen_skin_temp_nights(
    nights: list[dict],
    *,
    exact_cap: int = 10_000,
    mc_draws: int = 9999,
    seed: int = 67,
) -> dict:
    """Offline circular-shift permutation screen of residual N3 vs skin temperature (S16).
    Each night dict: `{"participant": str, "bins": [{"temp": float, "resid": float, "valid_temp_sec": int}]}`."""
    eligible: list[tuple[list[float], list[float]]] = []
    participants: set[str] = set()

    for night in nights:
        run = _longest_complete_run(night.get("bins", []))
        if len(run) < 6:
            continue
        xs = [p[0] for p in run]
        ys = [p[1] for p in run]
        if _pearson_r(xs, ys) is None:
            continue
        eligible.append((xs, ys))
        participants.add(str(night.get("participant", "")))

    n_elig = len(eligible)
    if n_elig < 5 or len(participants) < 2:
        return {"status": "not measured", "eligible_nights": n_elig, "participants": len(participants)}

    # Precompute r(night, shift) for every circular shift 0..m_n-1.
    r_table: list[list[float]] = []
    for xs, ys in eligible:
        m = len(xs)
        shifts = []
        for s in range(m):
            rot = xs[s:] + xs[:s]
            r_val = _pearson_r(rot, ys)
            shifts.append(0.0 if r_val is None else r_val)
        r_table.append(shifts)

    t_obs = abs(sum(row[0] for row in r_table) / n_elig)
    lengths = [len(row) for row in r_table]
    total_combos = 1
    for m in lengths:
        total_combos *= m

    null_vals: list[float] = []
    if total_combos <= exact_cap:
        mode = "exact"
        for offsets in itertools.product(*(range(m) for m in lengths)):
            val = abs(sum(r_table[i][offsets[i]] for i in range(n_elig)) / n_elig)
            null_vals.append(val)
        ge = sum(1 for v in null_vals if v >= t_obs - EPS)
        p_val = ge / float(total_combos)
    else:
        mode = "monte_carlo"
        rng = random.Random(seed)
        for _ in range(mc_draws):
            offsets = [rng.randrange(m) for m in lengths]
            val = abs(sum(r_table[i][offsets[i]] for i in range(n_elig)) / n_elig)
            null_vals.append(val)
        ge = sum(1 for v in null_vals if v >= t_obs - EPS)
        p_val = (1 + ge) / float(mc_draws + 1)

    null_sorted = sorted(null_vals)
    q025 = _quantile_nearest_rank(null_sorted, 0.025)
    q50 = _quantile_nearest_rank(null_sorted, 0.50)
    q95 = _quantile_nearest_rank(null_sorted, 0.95)
    q975 = _quantile_nearest_rank(null_sorted, 0.975)
    exceeds = (p_val <= 0.05 + EPS) and (t_obs > q95 + EPS)

    return {
        "status": "measured",
        "mode": mode,
        "eligible_nights": n_elig,
        "participants": len(participants),
        "T_obs": t_obs,
        "p_value": p_val,
        "q025": q025,
        "q50": q50,
        "q95": q95,
        "q975": q975,
        "verdict": "SCREEN: exceeds null (offline validation only; not staging use)" if exceeds else "SCREEN: not distinguishable from null",
    }


# ---------------------------------------------------------------------------
# CLI Commands & Self-Test (S13, S14, S15, S16)
# ---------------------------------------------------------------------------


def _load_jsonl_epochs(path: pathlib.Path) -> list[dict]:
    if not path.is_file():
        refuse("INPUT_UNREADABLE")
    rows: list[dict] = []
    try:
        with path.open("r", encoding="utf-8") as fh:
            for line in fh:
                s = line.strip()
                if not s:
                    continue
                obj = json.loads(s)
                if not isinstance(obj, dict):
                    refuse("MALFORMED_INPUT")
                rows.append(obj)
    except Refusal:
        raise
    except Exception:
        refuse("MALFORMED_INPUT")
    if not rows:
        refuse("MALFORMED_INPUT")
    return rows


def _cmd_synthetic(args: argparse.Namespace) -> int:
    required = os.environ.get("SLEEP_BENCH_REQUIRED", "0") == "1"
    if not args.epochs:
        if required:
            refuse("INPUT_UNREADABLE")
        print("synthetic: not measured")
        return 0

    ep_path = assert_outside_repo(args.epochs, allow_scratch=True)
    if not ep_path.is_file():
        if required:
            refuse("INPUT_UNREADABLE")
        print("synthetic: not measured")
        return 0

    base_path = assert_outside_repo(args.baseline, allow_calibration=True)
    if not base_path.is_file():
        refuse("BASELINE_MISSING")
    try:
        baseline = json.loads(base_path.read_text(encoding="utf-8"))
    except Exception:
        refuse("BASELINE_MALFORMED")
    if not isinstance(baseline, dict) or baseline.get("schema") != 1 or baseline.get("engine") != 5300 or baseline.get("shipped_method") != "v3":
        refuse("BASELINE_MALFORMED")

    corpus_path = CALIBRATION_DIR / "sleep_corpus.json"
    if not corpus_path.is_file():
        refuse("BASELINE_MALFORMED")
    corpus_sha = hashlib.sha256(corpus_path.read_bytes()).hexdigest()
    if baseline.get("corpus_sha256") != corpus_sha:
        refuse("CORPUS_MISMATCH")

    rows = _load_jsonl_epochs(ep_path)
    by_method: dict[str, list[dict]] = {}
    corpus = json.loads(corpus_path.read_text(encoding="utf-8"))
    truth_by_night = {
        night["id"]: [seg["stage"] for seg in night["segments"] for _ in range(seg["epochs"])]
        for night in corpus["nights"]
    }
    seen: set[tuple[str, str]] = set()
    for r in rows:
        m, night = r.get("method"), r.get("night")
        if not isinstance(m, str) or m not in METHODS or not isinstance(night, str):
            refuse("MALFORMED_INPUT")
        if night not in truth_by_night or r.get("truth") != truth_by_night[night] or (m, night) in seen:
            refuse("CORPUS_MISMATCH")
        seen.add((m, night))
        by_method.setdefault(m, []).append(r)

    shipped = "v3"
    if {night for method, night in seen if method == shipped} != truth_by_night.keys():
        refuse("CORPUS_MISMATCH")

    summary = {"mode": "synthetic", "shipped_method": shipped, "methods": {}}
    for m, m_rows in sorted(by_method.items()):
        summary["methods"][m] = score_epoch_nights(m_rows)

    passed, reasons = check_regression_guard(summary["methods"][shipped], baseline)
    summary["guard_ok"] = passed
    summary["guard_failures"] = reasons
    print(json.dumps(summary, sort_keys=True))
    return 0 if passed else 1


def _cmd_psg(args: argparse.Namespace) -> int:
    if not args.epochs:
        print("psg: not measured")
        return 0
    ep_path = assert_outside_repo(args.epochs, allow_scratch=False)
    if not ep_path.exists():
        print("psg: not measured")
        return 0
    rows = _load_jsonl_epochs(ep_path)
    by_method: dict[str, list[dict]] = {}
    for r in rows:
        m = r.get("method", "v3")
        if not isinstance(m, str) or m not in METHODS:
            refuse("MALFORMED_INPUT")
        by_method.setdefault(m, []).append(r)
    out = {"mode": "psg", "methods": {m: score_epoch_nights(m_rows) for m, m_rows in sorted(by_method.items())}}
    print(json.dumps(out, sort_keys=True))
    return 0


def _cmd_band_state(args: argparse.Namespace) -> int:
    db_path = assert_outside_repo(args.db)
    conn = open_readonly_sqlite(db_path)
    try:
        cur = conn.cursor()
        tables = {r[0] for r in cur.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
        if "sleepStateSample" not in tables:
            refuse("DB_SCHEMA")
        in_session_nights: dict[tuple[str, str], list[tuple[int, int | None]]] = {}
        whole_record_nights: dict[tuple[str, str], list[tuple[int, int | None]]] = {}
        columns = {row[1] for row in cur.execute("PRAGMA table_info(sleepStateSample)")}
        # The stored app hypnogram can consume this very reference. Only accept a separate, band-blind
        # Swift V3 projection with explicit worn acquisition cells and reference-night identity.
        if "sleepBenchV3Epoch" in tables and "rawByte" in columns:
            cells = cur.execute("""
                SELECT deviceId, nightId, epochStart, inSession, prediction FROM sleepBenchV3Epoch
                ORDER BY deviceId, epochStart
            """).fetchall()
            band = {}
            for dev, ep, state, raw in cur.execute("SELECT deviceId, ts, state, rawByte FROM sleepStateSample"):
                if raw is None or (raw & 3) != 1:
                    continue
                b = map_band_code(state)
                if b is not None:
                    counts = band.setdefault((dev, (ep // 30) * 30), [0, 0])
                    counts[b] += 1
            seen: set[tuple[str, int]] = set()
            for dev, night, ep, in_session, prediction in cells:
                if (not isinstance(dev, str) or not dev or not isinstance(night, str) or not night
                    or type(ep) is not int or ep % 30 or type(in_session) is not int or in_session not in (0, 1)
                    or (prediction is not None and (type(prediction) is not int or prediction not in (0, 1)))
                    or (dev, ep) in seen):
                    refuse("MALFORMED_INPUT")
                seen.add((dev, ep))
                counts = band.get((dev, ep))
                if counts is None or counts[0] == counts[1]:
                    continue
                reference = int(counts[1] > counts[0])
                pair = (reference, prediction if in_session else 0)
                whole_record_nights.setdefault((dev, night), []).append(pair)
                if in_session:
                    in_session_nights.setdefault((dev, night), []).append(pair)

        out = {
            "mode": "band-state",
            "in_session": score_band_domain(list(in_session_nights.values())),
            "whole_record": score_band_domain(list(whole_record_nights.values())),
        }
        print(json.dumps(out, sort_keys=True))
        return 0
    finally:
        conn.close()


def _cmd_bland_altman(args: argparse.Namespace) -> int:
    db_path = assert_outside_repo(args.db)
    csv_path = assert_outside_repo(args.reference_csv)
    if not csv_path.is_file():
        refuse("INPUT_UNREADABLE")

    ref_by_id: dict[str, dict[str, float]] = {}
    try:
        with csv_path.open("r", encoding="utf-8", newline="") as fh:
            reader = csv.DictReader(fh)
            if not reader.fieldnames or "pair_id" not in reader.fieldnames:
                refuse("MALFORMED_INPUT")
            for row in reader:
                pid = (row.get("pair_id") or "").strip()
                if not pid or pid in ref_by_id or None in row:
                    refuse("MALFORMED_INPUT")
                entry: dict[str, float] = {}
                lights_off = (row.get("lights_off_s") or "").strip()
                if lights_off:
                    entry["lights_off_s"] = int(lights_off)
                for col in ("tst_min", "sol_min", "waso_min"):
                    raw = (row.get(col) or "").strip()
                    if raw:
                        val = float(raw)
                        if not math.isfinite(val):
                            refuse("MALFORMED_INPUT")
                        entry[col] = val
                ref_by_id[pid] = entry
    except Refusal:
        raise
    except Exception:
        refuse("MALFORMED_INPUT")

    conn = open_readonly_sqlite(db_path)
    try:
        cur = conn.cursor()
        tables = {r[0] for r in cur.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
        if "sleepSession" not in tables:
            refuse("DB_SCHEMA")
        rows = cur.execute("""
            SELECT COALESCE(startTsAdjusted, startTs), endTs, stagesJSON FROM sleepSession
            WHERE deviceId GLOB '*-noop' AND stagesJSON IS NOT NULL
        """).fetchall()
        mg_by_id: dict[str, dict[str, float | None]] = {}
        for start_ts, end_ts, stages_json in rows:
            pid = f"{int(start_ts)}|{int(end_ts)}"
            ref = ref_by_id.get(pid)
            if ref is None:
                continue
            try:
                segs = json.loads(stages_json)
                if isinstance(segs, dict):
                    continue  # no timed trace
                tups = [(int(s["start"]), int(s["end"]), s["stage"]) for s in segs]
                if any(not isinstance(stage, str) for _, _, stage in tups):
                    refuse("MALFORMED_INPUT")
            except (KeyError, TypeError, ValueError):
                refuse("MALFORMED_INPUT")
            if any(stage.lower() == "asleep" for _, _, stage in tups):
                continue  # binary manual/accepted nap, not a main-night trace
            if pid in mg_by_id:
                refuse("MALFORMED_INPUT")
            metrics = derive_timeline_metrics(tups, start_ts, end_ts)
            if ref.get("lights_off_s") != start_ts:
                metrics["sol_min"] = None
            mg_by_id[pid] = metrics

        out = {"mode": "bland-altman", "label": "agreement; not PSG accuracy", "metrics": {}}
        for m in ("tst_min", "sol_min", "waso_min"):
            mg_v: list[float] = []
            ref_v: list[float] = []
            for pid, r_ent in ref_by_id.items():
                if pid in mg_by_id and m in r_ent and mg_by_id[pid].get(m) is not None:
                    mg_v.append(float(mg_by_id[pid][m]))
                    ref_v.append(float(r_ent[m]))
            out["metrics"][m] = bland_altman_summary(mg_v, ref_v)
        print(json.dumps(out, sort_keys=True))
        return 0
    finally:
        conn.close()


def _cmd_screen_temp(args: argparse.Namespace) -> int:
    db_path = assert_outside_repo(args.db)
    conn = open_readonly_sqlite(db_path)
    try:
        # Offline PSG-paired temperature screening requires external PSG bins table; absent -> not measured.
        cur = conn.cursor()
        tables = {r[0] for r in cur.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
        if "psgTempBins" not in tables:
            print(json.dumps({"mode": "screen-temp", "status": "not measured"}, sort_keys=True))
            return 0
        rows = cur.execute(
            "SELECT participant, nightId, binIdx, tempC, residN3, validTempSec FROM psgTempBins ORDER BY participant, nightId, binIdx"
        ).fetchall()
        by_night: dict[tuple[str, str], list[dict]] = {}
        last_idx: dict[tuple[str, str], int] = {}
        for part, nid, bidx, tc, res, vsec in rows:
            if not isinstance(part, str) or not part or not isinstance(nid, str) or not nid or type(bidx) is not int:
                refuse("MALFORMED_INPUT")
            key = (part, nid)
            bins = by_night.setdefault(key, [])
            prev = last_idx.get(key)
            if prev is not None:
                if bidx <= prev:
                    refuse("MALFORMED_INPUT")
                if bidx != prev + 1:
                    bins.append({"valid_temp_sec": 0})
            last_idx[key] = bidx
            if type(vsec) is not int or not 0 <= vsec <= 300 or (
                tc is not None and (type(tc) not in (int, float) or not 5 <= tc <= 45)
            ) or (res is not None and (type(res) not in (int, float) or not -1 <= res <= 1)):
                refuse("MALFORMED_INPUT")
            bins.append({"temp": tc, "resid": res, "valid_temp_sec": vsec})
        nights = [{"participant": k[0], "bins": v} for k, v in sorted(by_night.items())]
        res = screen_skin_temp_nights(nights)
        res["mode"] = "screen-temp"
        print(json.dumps(res, sort_keys=True))
        return 0
    finally:
        conn.close()


def run_selftest() -> int:
    # S13: exact 8-cell analytic check
    truth = [0, 1, 1, 2, 2, 3, 3, 0]
    pred = [0, 0, 1, 1, 2, 3, 0, 0]
    s13 = score_epoch_nights([{"night": "S13", "epochS": 30, "truth": truth, "pred": pred, "kind": [0] * 8}])
    assert s13["confusion"] == [[2, 0, 0, 0], [1, 1, 0, 0], [0, 1, 1, 0], [1, 0, 0, 1]]
    assert abs(s13["raw_agreement"] - 5 / 8) < 1e-12
    assert abs(s13["p_e"] - 0.25) < 1e-12
    assert abs(s13["kappa4"] - 0.5) < 1e-12
    assert abs(s13["recall"]["wake"] - 1.0) < 1e-12
    assert abs(s13["recall"]["light"] - 0.5) < 1e-12
    assert abs(s13["recall"]["deep"] - 0.5) < 1e-12
    assert abs(s13["recall"]["rem"] - 0.5) < 1e-12
    assert abs(s13["bias_pp"]["wake"] - 25.0) < 1e-12
    assert abs(s13["bias_pp"]["light"] - 0.0) < 1e-12
    assert abs(s13["bias_pp"]["deep"] - (-12.5)) < 1e-12
    assert abs(s13["bias_pp"]["rem"] - (-12.5)) < 1e-12
    assert abs(s13["binary"]["raw_agreement"] - 6 / 8) < 1e-12
    assert abs(s13["binary"]["const_asleep_agreement"] - 6 / 8) < 1e-12
    assert abs(s13["onset_err"]["mean_min"] - 0.5) < 1e-12
    assert abs(s13["final_wake_err"]["mean_min"] - (-0.5)) < 1e-12

    # Regression guard checks
    base = {
        "synthetic": {
            "kappa4": 0.5,
            "recall": {"deep": 0.5},
            "class_coverage": {"wake": 1.0, "light": 1.0, "deep": 1.0, "rem": 1.0},
        },
        "margins": {"kappa4": 0.02, "deep_recall": 0.05},
    }
    assert check_regression_guard(s13, base)[0] is True
    pred_k = list(pred)
    pred_k[0] = 1
    s13_k = score_epoch_nights([{"night": "S13k", "epochS": 30, "truth": truth, "pred": pred_k, "kind": [0] * 8}])
    assert abs(s13_k["kappa4"] - (1 / 3)) < 1e-12
    assert check_regression_guard(s13_k, base)[0] is False
    pred_d = list(pred)
    pred_d[4] = 1
    pred_d[1] = 1
    s13_d = score_epoch_nights([{"night": "S13d", "epochS": 30, "truth": truth, "pred": pred_d, "kind": [0] * 8}])
    assert abs(s13_d["kappa4"] - 0.5) < 1e-12
    assert abs(s13_d["recall"]["deep"] - 0.0) < 1e-12
    assert check_regression_guard(s13_d, base)[0] is False

    # S14: band sleep_state domain & 5-night floor
    band_codes = [2, 0, 2, 3, 1]
    preds = [0, 0, 1, 0, 0]
    in_sess_one = [(map_band_code(band_codes[i]), preds[i]) for i in (1, 2) if map_band_code(band_codes[i]) is not None]
    whole_one = [(map_band_code(band_codes[i]), preds[i]) for i in range(5) if map_band_code(band_codes[i]) is not None]
    assert score_band_domain([in_sess_one] * 4)["status"] == "cannot be measured"
    assert score_band_domain([whole_one] * 4)["status"] == "cannot be measured"
    in5 = score_band_domain([in_sess_one] * 5)
    wh5 = score_band_domain([whole_one] * 5)
    assert in5["n_paired"] == 10 and abs(in5["raw_agreement"] - 1.0) < 1e-12 and abs(in5["kappa2"] - 1.0) < 1e-12
    assert abs(in5["const_asleep_agreement"] - 0.5) < 1e-12
    assert wh5["n_paired"] == 20 and abs(wh5["raw_agreement"] - 0.75) < 1e-12 and abs(wh5["kappa2"] - 0.5) < 1e-12
    assert score_band_domain([in_sess_one] * 4 + [[]])["status"] == "cannot be measured"

    # S15: Bland-Altman exact math + timeline derivation
    ba_tst = bland_altman_summary([390, 400, 410], [400, 400, 400])
    ba_sol = bland_altman_summary([20, 25, 30], [20, 20, 20])
    ba_waso = bland_altman_summary([24, 26, 28], [30, 30, 30])
    assert abs(ba_tst["bias_min"] - 0.0) < 1e-12 and abs(ba_tst["loa_low_min"] - (-19.6)) < 1e-9 and abs(ba_tst["loa_high_min"] - 19.6) < 1e-9
    assert abs(ba_sol["bias_min"] - 5.0) < 1e-12 and abs(ba_sol["loa_low_min"] - (-4.8)) < 1e-9 and abs(ba_sol["loa_high_min"] - 14.8) < 1e-9
    assert abs(ba_waso["bias_min"] - (-4.0)) < 1e-12 and abs(ba_waso["loa_low_min"] - (-7.92)) < 1e-9 and abs(ba_waso["loa_high_min"] - (-0.08)) < 1e-9
    assert bland_altman_summary([400], [400])["status"] == "not measured"
    tl = derive_timeline_metrics([(0, 60, "wake"), (60, 360, "light"), (360, 420, "wake"), (420, 600, "deep"), (600, 660, "wake")])
    assert abs(tl["tst_min"] - 8.0) < 1e-12 and abs(tl["sol_min"] - 1.0) < 1e-12 and abs(tl["waso_min"] - 1.0) < 1e-12

    # S16: Skin-temp exact 7,776-rotation circular-shift permutation test
    def make_night(part: str, temps: list[float]) -> dict:
        resids = [0.75, -0.25, -0.25, -0.25, -0.25, -0.25]
        return {
            "participant": part,
            "bins": [{"temp": t, "resid": r, "valid_temp_sec": 300} for t, r in zip(temps, resids)],
        }

    aligned = [make_night("P1" if i < 3 else "P2", [34, 33, 33, 33, 33, 33]) for i in range(5)]
    res_pos = screen_skin_temp_nights(aligned)
    assert res_pos["mode"] == "exact"
    assert abs(res_pos["T_obs"] - 1.0) < 1e-12
    assert abs(res_pos["p_value"] - (1 / 7776)) < 1e-12
    assert abs(res_pos["q025"] - 0.04) < 1e-12
    assert abs(res_pos["q50"] - 0.20) < 1e-12
    assert abs(res_pos["q95"] - 0.28) < 1e-12
    assert abs(res_pos["q975"] - 0.52) < 1e-12

    shifted = [make_night("P1" if i < 3 else "P2", [33, 34, 33, 33, 33, 33]) for i in range(5)]
    res_shift = screen_skin_temp_nights(shifted)
    assert abs(res_shift["T_obs"] - 0.20) < 1e-12
    assert abs(res_shift["p_value"] - (4651 / 7776)) < 1e-12

    const_nights = [make_night("P1" if i < 3 else "P2", [33] * 6) for i in range(5)]
    assert screen_skin_temp_nights(const_nights)["status"] == "not measured"

    # Monte Carlo determinism check (seed 67)
    mc_a = screen_skin_temp_nights(aligned, exact_cap=100, mc_draws=9999, seed=67)
    mc_b = screen_skin_temp_nights(aligned, exact_cap=100, mc_draws=9999, seed=67)
    assert mc_a == mc_b and mc_a["mode"] == "monte_carlo"

    print("selftest: ok (4 analytic suites: S13, S14, S15, S16)")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = PrivateArgumentParser(prog="sleep_bench.py", add_help=True, allow_abbrev=False)
    sub = parser.add_subparsers(dest="cmd")

    p_syn = sub.add_parser("synthetic")
    p_syn.add_argument("--epochs", default="")
    p_syn.add_argument("--baseline", default=str(CALIBRATION_DIR / "sleep_baseline.json"))

    p_psg = sub.add_parser("psg")
    p_psg.add_argument("--epochs", default="")

    p_band = sub.add_parser("band-state")
    p_band.add_argument("--db", required=True)

    p_ba = sub.add_parser("bland-altman")
    p_ba.add_argument("--db", required=True)
    p_ba.add_argument("--reference-csv", required=True)

    p_st = sub.add_parser("screen-temp")
    p_st.add_argument("--db", required=True)

    sub.add_parser("selftest")
    return parser


def main(argv: list[str] | None = None) -> int:
    try:
        parser = build_parser()
        args = parser.parse_args(argv)
        if not args.cmd:
            refuse("ARGS")
        if args.cmd == "selftest":
            return run_selftest()
        if args.cmd == "synthetic":
            return _cmd_synthetic(args)
        if args.cmd == "psg":
            return _cmd_psg(args)
        if args.cmd == "band-state":
            return _cmd_band_state(args)
        if args.cmd == "bland-altman":
            return _cmd_bland_altman(args)
        if args.cmd == "screen-temp":
            return _cmd_screen_temp(args)
        refuse("ARGS")
    except RefusalError as r:
        sys.stderr.write(f"REFUSED: {r.code}\n")
        return r.exit_code
    except KeyboardInterrupt:
        sys.stderr.write("REFUSED: INTERRUPTED\n")
        return 2
    except SystemExit as se:
        return 0 if se.code == 0 else 2
    except Exception:
        sys.stderr.write("REFUSED: INTERNAL_ERROR\n")
        return 2
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
