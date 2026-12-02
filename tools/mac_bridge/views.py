"""Decomposed SQLite TEMP view definitions by domain (core, biohack, acquisition) & open.sql emitter.

Pure Python 3 standard library only (zero network, zero subprocess).
"""

from __future__ import annotations

from pathlib import Path
from typing import Callable, List, Sequence, Set, Tuple

if __package__:
    from .guard import VIEW_SCHEMA_VERSION
else:
    from guard import VIEW_SCHEMA_VERSION

CORE_STATE_ALLOWLIST = (
    "charge.model.active",
    "charge.provenance.schema",
    "sleep.provenance.schema",
    "sleep.engine.active",
    "sleep.method.active",
)

CHARGE_METRIC_KEYS: Tuple[str, ...] = (
    "charge_model",
    "charge_reason",
    "charge_conf",
    "charge_score_raw",
    "charge_pre_cap_raw",
    "charge_composite_z",
    "charge_hrv_x",
    "charge_hrv_q",
    "charge_hrv_z",
    "charge_hrv_w",
    "charge_rhr_x",
    "charge_rhr_q",
    "charge_rhr_z",
    "charge_rhr_w",
    "charge_rest_x",
    "charge_rest_q",
    "charge_rest_z",
    "charge_rest_w",
    "charge_resp_x",
    "charge_resp_q",
    "charge_resp_z",
    "charge_resp_w",
    "charge_skin_x",
    "charge_skin_q",
    "charge_skin_z",
    "charge_skin_w",
    "challenger_lnrmssd_7v60_z",
    "challenger_lnrmssd_7v60_band",
    "challenger_mad_dz_z",
    "challenger_mad_dz_score",
)

SLEEP_METRIC_KEYS: Tuple[str, ...] = (
    "slp_engine",
    "slp_method",
    "slp_state",
    "slp_ep_scored",
    "slp_ep_unscored",
    "slp_ep_unsure",
    "slp_excl_offwrist",
    "slp_excl_hrflag",
    "slp_excl_rrover",
    "slp_excl_onwrist",
    "slp_excl_rrcount",
    "slp_excl_union",
    "slp_sri_q",
    "slp_sri_days",
    "slp_sri_pairs",
)

WORKOUT_SPORT_MAP: Tuple[Tuple[str, str], ...] = (
    ("running", "running"),
    ("cycling", "cycling"),
    ("swimming", "swimming"),
    ("sailing", "sailing"),
    ("strength", "strength"),
    ("weightlifting", "strength"),
    ("walking", "walking"),
    ("hiking", "hiking"),
    ("rowing", "rowing"),
    ("yoga", "yoga"),
    ("hiit", "hiit"),
    ("functional", "functional"),
    ("elliptical", "elliptical"),
    ("basketball", "basketball"),
    ("tennis", "tennis"),
    ("soccer", "soccer"),
    ("golf", "golf"),
    ("skiing", "skiing"),
    ("climbing", "climbing"),
    ("boxing", "boxing"),
    ("martial arts", "martial_arts"),
    ("meditation", "meditation"),
    ("stretching", "stretching"),
    ("recovery", "recovery"),
    ("cardio", "cardio"),
)


def _pivot_max_sql(keys: Sequence[str], *, indent: str = "                        ") -> str:
    return ",\n".join(f"{indent}MAX(CASE WHEN key = '{k}' THEN value END) AS {k}" for k in keys)


def _sleep_stage_col_sql(array_pred: str, obj_key: str, alias: str) -> str:
    return f"""
                    CASE
                        WHEN s.stagesJSON IS NOT NULL AND json_valid(s.stagesJSON) AND json_type(s.stagesJSON) = 'array' THEN
                            (SELECT SUM(CASE WHEN lower(json_extract(je.value, '$.stage')) {array_pred}
                                THEN (CAST(json_extract(je.value, '$.end') AS REAL) - CAST(json_extract(je.value, '$.start') AS REAL)) / 60.0 ELSE 0.0 END)
                             FROM json_each(s.stagesJSON) je)
                        WHEN s.stagesJSON IS NOT NULL AND json_valid(s.stagesJSON) AND json_type(s.stagesJSON) = 'object' THEN
                            CAST(json_extract(s.stagesJSON, '$.{obj_key}') AS REAL)
                        ELSE NULL
                    END AS {alias}"""


# ---------------------------------------------------------------------------
# Domain 1: Core DB views (daily, provenance, charge, sleep, workout, journal, state)
# ---------------------------------------------------------------------------


def _view_device_map(core_tables: Set[str], hr_has_ts_source: bool) -> str:
    union_parts = [
        f"SELECT DISTINCT deviceId FROM core.{tbl}"
        for tbl in ("dailyMetric", "metricSeries", "sleepSession", "workout", "journal", "hrSample")
        if tbl in core_tables
    ]
    raw_ids_sql = " UNION ".join(union_parts) if union_parts else "SELECT NULL AS deviceId WHERE 0"
    if "hrSample" in core_tables and hr_has_ts_source:
        non_import_sql = (
            "SELECT DISTINCT deviceId FROM core.hrSample "
            "WHERE ts_source IS NOT NULL AND ts_source <> 'imported'"
        )
    else:
        non_import_sql = "SELECT NULL AS deviceId WHERE 0"

    return f"""
            CREATE TEMP VIEW _bridge_device_map AS
            WITH raw_ids AS (
                {raw_ids_sql}
            ),
            non_import_hr AS (
                {non_import_sql}
            ),
            ordered AS (
                SELECT deviceId, ROW_NUMBER() OVER (ORDER BY deviceId ASC) AS rn
                FROM raw_ids
                WHERE deviceId IS NOT NULL
            )
            SELECT
                o.deviceId,
                'device-' || o.rn AS device_alias,
                CASE
                    WHEN o.deviceId = 'noop-journal' THEN 'goose_native_journal'
                    WHEN o.deviceId = 'apple-health' THEN 'apple_health'
                    WHEN o.deviceId LIKE '%-noop' THEN 'goose_computed'
                    WHEN o.deviceId NOT IN (SELECT deviceId FROM non_import_hr) THEN 'whoop_import'
                    ELSE 'strap_raw'
                END AS source_tier
            FROM ordered o
            """


def _views_daily() -> List[str]:
    v_day_source = """
                CREATE TEMP VIEW v_day_source AS
                SELECT
                    d.day,
                    m.device_alias,
                    m.source_tier,
                    d.totalSleepMin,
                    d.efficiency,
                    d.deepMin,
                    d.remMin,
                    d.lightMin,
                    d.disturbances,
                    d.restingHr,
                    d.avgHrv,
                    d.recovery,
                    d.strain,
                    d.exerciseCount,
                    d.spo2Pct,
                    d.skinTempDevC,
                    d.respRateBpm,
                    d.steps,
                    d.activeKcalEst
                FROM core.dailyMetric d
                JOIN temp._bridge_device_map m ON m.deviceId = d.deviceId
                """
    # v_day: exactly one row per day, side-by-side imported/computed + daily_source + n_sources
    v_day = """
                CREATE TEMP VIEW v_day AS
                WITH all_days AS (
                    SELECT day, COUNT(*) AS n_sources
                    FROM v_day_source
                    GROUP BY day
                ),
                imp AS (
                    SELECT *, ROW_NUMBER() OVER (PARTITION BY day ORDER BY device_alias ASC) AS rn
                    FROM v_day_source
                    WHERE source_tier = 'whoop_import'
                ),
                comp AS (
                    SELECT *, ROW_NUMBER() OVER (PARTITION BY day ORDER BY device_alias ASC) AS rn
                    FROM v_day_source
                    WHERE source_tier = 'goose_computed'
                )
                SELECT
                    ad.day,
                    CASE
                        WHEN i.day IS NOT NULL THEN 'whoop_import'
                        WHEN c.day IS NOT NULL THEN 'goose_computed'
                        ELSE 'other'
                    END AS daily_source,
                    ad.n_sources,
                    CASE WHEN i.day IS NOT NULL THEN i.recovery ELSE c.recovery END AS recovery_preferred,
                    i.recovery AS recovery_imported,
                    c.recovery AS recovery_computed,
                    CASE WHEN i.day IS NOT NULL THEN i.strain ELSE c.strain END AS strain_preferred,
                    i.strain AS strain_imported,
                    c.strain AS strain_computed,
                    CASE WHEN i.day IS NOT NULL THEN i.avgHrv ELSE c.avgHrv END AS avg_hrv_preferred,
                    i.avgHrv AS avg_hrv_imported,
                    c.avgHrv AS avg_hrv_computed,
                    CASE WHEN i.day IS NOT NULL THEN i.restingHr ELSE c.restingHr END AS resting_hr_preferred,
                    i.restingHr AS resting_hr_imported,
                    c.restingHr AS resting_hr_computed,
                    CASE WHEN i.day IS NOT NULL THEN i.totalSleepMin ELSE c.totalSleepMin END AS total_sleep_min_preferred,
                    i.totalSleepMin AS total_sleep_min_imported,
                    c.totalSleepMin AS total_sleep_min_computed
                FROM all_days ad
                LEFT JOIN imp i ON i.day = ad.day AND i.rn = 1
                LEFT JOIN comp c ON c.day = ad.day AND c.rn = 1
                """
    return [v_day_source, v_day]


def _views_provenance_and_charge(core_tables: Set[str]) -> List[str]:
    v_metric_long = """
                CREATE TEMP VIEW v_metric_long AS
                SELECT
                    ms.day,
                    m.device_alias,
                    m.source_tier,
                    ms.key,
                    ms.value,
                    CASE
                        WHEN ms.key LIKE 'hrv\\_%' ESCAPE '\\' OR ms.key LIKE 'rhr\\_%' ESCAPE '\\' THEN 'w5_2'
                        WHEN ms.key LIKE 'slp\\_%' ESCAPE '\\' THEN 'w5_3'
                        WHEN ms.key LIKE 'charge\\_%' ESCAPE '\\' OR ms.key LIKE 'challenger\\_%' ESCAPE '\\' THEN 'w5_4'
                        ELSE 'other'
                    END AS family
                FROM core.metricSeries ms
                JOIN temp._bridge_device_map m ON m.deviceId = ms.deviceId
                """
    has_daily = "dailyMetric" in core_tables
    w55_source = (
        "SELECT DISTINCT day FROM v_day_source WHERE source_tier = 'goose_computed' "
        "UNION SELECT DISTINCT day FROM v_metric_long WHERE source_tier = 'goose_computed'"
        if has_daily
        else "SELECT DISTINCT day FROM v_metric_long WHERE source_tier = 'goose_computed'"
    )
    v_provenance_day = f"""
                CREATE TEMP VIEW v_provenance_day AS
                SELECT
                    day,
                    family,
                    COUNT(*) AS key_count,
                    'stored' AS status
                FROM v_metric_long
                WHERE source_tier = 'goose_computed'
                GROUP BY day, family
                UNION ALL
                SELECT
                    day,
                    'w5_5' AS family,
                    0 AS key_count,
                    'derived_on_read_not_stored' AS status
                FROM ({w55_source})
                """
    charge_days_sql = (
        "SELECT day FROM v_day WHERE recovery_computed IS NOT NULL "
        "UNION SELECT DISTINCT day FROM v_metric_long WHERE source_tier = 'goose_computed' AND family = 'w5_4'"
        if has_daily
        else "SELECT DISTINCT day FROM v_metric_long WHERE source_tier = 'goose_computed' AND family = 'w5_4'"
    )
    rec_join = "LEFT JOIN v_day vd ON vd.day = cd.day" if has_daily else ""
    rec_col = "vd.recovery_computed" if has_daily else "NULL"
    piv_cols = _pivot_max_sql(CHARGE_METRIC_KEYS)
    sel_cols = ", ".join(f"p.{k}" for k in CHARGE_METRIC_KEYS)
    v_charge_day = f"""
                CREATE TEMP VIEW v_charge_day AS
                WITH charge_days AS (
                    {charge_days_sql}
                ),
                piv AS (
                    SELECT
                        day,
{piv_cols}
                    FROM v_metric_long
                    WHERE source_tier = 'goose_computed' AND family = 'w5_4'
                    GROUP BY day
                )
                SELECT
                    cd.day,
                    {rec_col} AS recovery_computed,
                    {sel_cols}
                FROM charge_days cd
                {rec_join}
                LEFT JOIN piv p ON p.day = cd.day
                """
    return [v_metric_long, v_provenance_day, v_charge_day]


def _views_sleep(core_tables: Set[str], use_json1: bool) -> List[str]:
    if use_json1:
        stage_cols = ",".join((
            _sleep_stage_col_sql("IN ('wake','awake')", "awake", "wake_min"),
            _sleep_stage_col_sql("= 'light'", "light", "light_min"),
            _sleep_stage_col_sql("IN ('deep','sws')", "deep", "deep_min"),
            _sleep_stage_col_sql("= 'rem'", "rem", "rem_min"),
        ))
    else:
        stage_cols = "NULL AS wake_min, NULL AS light_min, NULL AS deep_min, NULL AS rem_min"

    v_sleep_session = f"""
                CREATE TEMP VIEW v_sleep_session AS
                WITH imported_end_days AS (
                    SELECT DISTINCT date(s2.endTs, 'unixepoch') AS end_utc_day
                    FROM core.sleepSession s2
                    JOIN temp._bridge_device_map m2 ON m2.deviceId = s2.deviceId
                    WHERE m2.source_tier = 'whoop_import'
                )
                SELECT
                    m.device_alias,
                    m.source_tier,
                    s.startTs,
                    s.endTs,
                    date(s.endTs, 'unixepoch') AS end_utc_day,
                    CAST(s.endTs - s.startTs AS REAL) / 60.0 AS duration_min,
                    s.efficiency,
                    s.restingHr,
                    s.avgHrv,
                    s.userEdited,
                    s.stagingSparse,
                    {stage_cols},
                    CASE
                        WHEN m.source_tier = 'whoop_import' THEN 1
                        WHEN m.source_tier = 'goose_computed'
                             AND date(s.endTs, 'unixepoch') NOT IN (SELECT end_utc_day FROM imported_end_days)
                            THEN 1
                        ELSE 0
                    END AS is_preferred
                FROM core.sleepSession s
                JOIN temp._bridge_device_map m ON m.deviceId = s.deviceId
                """

    if "metricSeries" in core_tables:
        slp_piv_cols = _pivot_max_sql(SLEEP_METRIC_KEYS)
        slp_cte = f"""
                slp_piv AS (
                    SELECT
                        day,
{slp_piv_cols}
                    FROM v_metric_long
                    WHERE source_tier = 'goose_computed' AND family = 'w5_3'
                    GROUP BY day
                )
                """
        slp_join = "LEFT JOIN slp_piv p ON p.day = pref.end_utc_day AND pref.source_tier = 'goose_computed'"
        slp_cols = ", ".join(f"p.{k}" for k in SLEEP_METRIC_KEYS)
    else:
        slp_cte = "slp_piv AS (SELECT NULL AS day WHERE 0)"
        slp_join = ""
        slp_cols = ", ".join(f"NULL AS {k}" for k in SLEEP_METRIC_KEYS)

    v_sleep_night = f"""
                CREATE TEMP VIEW v_sleep_night AS
                WITH ranked AS (
                    SELECT *,
                           ROW_NUMBER() OVER (PARTITION BY end_utc_day ORDER BY duration_min DESC, startTs ASC) AS rn
                    FROM v_sleep_session
                    WHERE is_preferred = 1
                ),
                pref AS (
                    SELECT * FROM ranked WHERE rn = 1
                ),
                {slp_cte}
                SELECT
                    pref.end_utc_day AS day,
                    pref.device_alias,
                    pref.source_tier,
                    pref.startTs,
                    pref.endTs,
                    pref.duration_min,
                    pref.efficiency,
                    pref.restingHr,
                    pref.avgHrv,
                    pref.wake_min,
                    pref.light_min,
                    pref.deep_min,
                    pref.rem_min,
                    {slp_cols}
                FROM pref
                {slp_join}
                """
    return [v_sleep_session, v_sleep_night]


def _view_workout() -> str:
    when_lines = "\n".join(
        f"                        WHEN '{raw}' THEN '{code}'" for raw, code in WORKOUT_SPORT_MAP
    )
    return f"""
                CREATE TEMP VIEW v_workout AS
                SELECT
                    m.device_alias,
                    m.source_tier,
                    w.startTs,
                    w.endTs,
                    date(w.startTs, 'unixepoch') AS utc_day,
                    CASE lower(w.sport)
{when_lines}
                        ELSE 'other'
                    END AS sport_code,
                    w.source,
                    w.durationS,
                    w.energyKcal,
                    w.avgHr,
                    w.maxHr,
                    w.strain,
                    w.distanceM,
                    w.steps
                FROM core.workout w
                JOIN temp._bridge_device_map m ON m.deviceId = w.deviceId
                """


def _view_journal(hash_expr_fn: Callable[[str], str]) -> str:
    q_hash = hash_expr_fn("j.question")
    return f"""
                CREATE TEMP VIEW v_journal_day AS
                WITH native_keys AS (
                    SELECT DISTINCT day, question
                    FROM core.journal
                    WHERE deviceId = 'noop-journal'
                )
                SELECT
                    j.day,
                    {q_hash} AS question_hash,
                    m.device_alias,
                    m.source_tier,
                    j.answeredYes,
                    j.numericValue,
                    CASE
                        WHEN j.deviceId = 'noop-journal' THEN 1
                        WHEN EXISTS (
                            SELECT 1 FROM native_keys nk
                            WHERE nk.day = j.day AND nk.question = j.question
                        ) THEN 0
                        ELSE 1
                    END AS is_preferred
                FROM core.journal j
                JOIN temp._bridge_device_map m ON m.deviceId = j.deviceId
                """


def _view_core_state(core_tables: Set[str]) -> str:
    if "coreHostState" in core_tables:
        allow_sql = ", ".join(f"'{k}'" for k in CORE_STATE_ALLOWLIST)
        return f"""
                CREATE TEMP VIEW v_core_state AS
                SELECT key, value
                FROM core.coreHostState
                WHERE key IN ({allow_sql})
                """
    return """
                CREATE TEMP VIEW v_core_state AS
                SELECT CAST(NULL AS TEXT) AS key, CAST(NULL AS TEXT) AS value WHERE 0
                """


def build_core_views(
    *,
    core_tables: Set[str],
    hr_has_ts_source: bool,
    use_json1: bool,
    hash_expr_fn: Callable[[str], str],
) -> List[str]:
    """Build TEMP views for the attached `core` SQLite database."""
    stmts: List[str] = [_view_device_map(core_tables, hr_has_ts_source)]
    if "dailyMetric" in core_tables:
        stmts.extend(_views_daily())
    if "metricSeries" in core_tables:
        stmts.extend(_views_provenance_and_charge(core_tables))
    if "sleepSession" in core_tables:
        stmts.extend(_views_sleep(core_tables, use_json1))
    if "workout" in core_tables:
        stmts.append(_view_workout())
    if "journal" in core_tables:
        stmts.append(_view_journal(hash_expr_fn))
    stmts.append(_view_core_state(core_tables))
    return stmts


# ---------------------------------------------------------------------------
# Domain 2: Biohack DB views (JSON1 direct or Python-materialized fallback)
# ---------------------------------------------------------------------------


def _trial_obs_phase_sql(t_hash: str, phase: str, json_path: str) -> str:
    return f"""
                SELECT
                    {t_hash} AS trial_id_hash,
                    'biohack' AS source_tier,
                    '{phase}' AS phase,
                    json_extract(je.value, '$.date') AS day,
                    CAST(json_extract(je.value, '$.metricValue') AS REAL) AS metric_value,
                    CASE
                        WHEN json_extract(je.value, '$.doseTaken') IS NULL THEN NULL
                        WHEN json_extract(je.value, '$.doseTaken') THEN 1
                        ELSE 0
                    END AS dose_taken,
                    COALESCE(json_array_length(je.value, '$.confounders'), 0) AS confounder_count
                FROM bio.trials t, json_each(t.payload, '{json_path}') je"""


def build_biohack_views(
    *,
    use_json1: bool,
    hash_expr_fn: Callable[[str], str],
) -> List[str]:
    """Build TEMP views for biohack trials, evidence, doses, and metabolic logs."""
    if not use_json1:
        return [
            "CREATE TEMP VIEW v_trial AS SELECT * FROM main.bio_trial_mat",
            "CREATE TEMP VIEW v_trial_observation AS SELECT * FROM main.bio_trial_observation_mat",
            "CREATE TEMP VIEW v_evidence AS SELECT * FROM main.bio_evidence_mat",
            "CREATE TEMP VIEW v_dose_day AS SELECT * FROM main.bio_dose_day_mat",
            "CREATE TEMP VIEW v_metabolic_day AS SELECT * FROM main.bio_metabolic_day_mat",
        ]

    t_hash = hash_expr_fn("t.id")
    e_hash = hash_expr_fn("e.id")
    e_thash = hash_expr_fn("json_extract(e.payload, '$.trialId')")
    c_hash = hash_expr_fn("json_extract(d.payload, '$.compoundId')")

    v_trial = f"""
                CREATE TEMP VIEW v_trial AS
                SELECT
                    {t_hash} AS trial_id_hash,
                    'biohack' AS source_tier,
                    json_extract(t.payload, '$.state') AS state,
                    json_extract(t.payload, '$.protocol.primaryMetric') AS primary_metric,
                    json_extract(t.payload, '$.protocol.expectedDirection') AS expected_direction,
                    CAST(json_extract(t.payload, '$.protocol.baselineDaysRequired') AS INTEGER) AS baseline_days_required,
                    CAST(json_extract(t.payload, '$.protocol.activeDaysRequired') AS INTEGER) AS active_days_required,
                    CAST(json_extract(t.payload, '$.protocol.washoutDays') AS INTEGER) AS washout_days,
                    CAST(json_extract(t.payload, '$.protocol.frozenAtEpochSec') AS INTEGER) AS frozen_at_epoch_sec,
                    COALESCE(json_array_length(t.payload, '$.baselineObservations'), 0) AS baseline_obs_count,
                    COALESCE(json_array_length(t.payload, '$.activeObservations'), 0) AS active_obs_count,
                    COALESCE(json_array_length(t.payload, '$.washoutObservations'), 0) AS washout_obs_count,
                    COALESCE(CAST(json_extract(t.payload, '$.washoutBreachCount') AS INTEGER), 0) AS washout_breach_count
                FROM bio.trials t
                """

    obs_unions = "\n                UNION ALL".join((
        _trial_obs_phase_sql(t_hash, "baseline", "$.baselineObservations"),
        _trial_obs_phase_sql(t_hash, "active", "$.activeObservations"),
        _trial_obs_phase_sql(t_hash, "washout", "$.washoutObservations"),
    ))
    v_trial_observation = f"""
                CREATE TEMP VIEW v_trial_observation AS{obs_unions}
                """

    v_evidence = f"""
                CREATE TEMP VIEW v_evidence AS
                SELECT
                    {e_hash} AS evidence_id_hash,
                    {e_thash} AS trial_id_hash,
                    'biohack' AS source_tier,
                    json_extract(e.payload, '$.verdict') AS verdict,
                    json_extract(e.payload, '$.primaryMetric') AS primary_metric,
                    json_extract(e.payload, '$.expectedDirection') AS expected_direction,
                    CAST(json_extract(e.payload, '$.effect.pointEstimate') AS REAL) AS point_estimate,
                    CAST(json_extract(e.payload, '$.effect.ciLower95') AS REAL) AS ci_lower_95,
                    CAST(json_extract(e.payload, '$.effect.ciUpper95') AS REAL) AS ci_upper_95,
                    CAST(json_extract(e.payload, '$.adherencePct') AS REAL) AS adherence_pct,
                    CAST(json_extract(e.payload, '$.confounderOverlapPct') AS REAL) AS confounder_overlap_pct,
                    CAST(json_extract(e.payload, '$.washoutCleanDays') AS INTEGER) AS washout_clean_days,
                    CASE WHEN json_extract(e.payload, '$.singleBlockWarning') THEN 1 ELSE 0 END AS single_block_warning,
                    CASE WHEN json_extract(e.payload, '$.requiresCrossover') THEN 1 ELSE 0 END AS requires_crossover
                FROM bio.evidence_ledger e
                """

    v_dose_day = f"""
                CREATE TEMP VIEW v_dose_day AS
                SELECT
                    date(d.takenAt, 'unixepoch') AS utc_day,
                    {c_hash} AS compound_hash,
                    'biohack' AS source_tier,
                    COUNT(*) AS dose_count,
                    SUM(CAST(json_extract(d.payload, '$.doseMg') AS REAL)) AS total_mg
                FROM bio.dose_logs d
                GROUP BY date(d.takenAt, 'unixepoch'), {c_hash}
                """

    v_metabolic_day = """
                CREATE TEMP VIEW v_metabolic_day AS
                SELECT
                    json_extract(m.payload, '$.date') AS day,
                    'biohack' AS source_tier,
                    CAST(json_extract(m.payload, '$.alcoholUnits') AS REAL) AS alcohol_units,
                    CAST(json_extract(m.payload, '$.electrolytesMg') AS REAL) AS electrolytes_mg,
                    COALESCE(json_array_length(m.payload, '$.confounders'), 0) AS confounder_count,
                    CAST(json_extract(m.payload, '$.rhrNadirOffsetHours') AS REAL) AS rhr_nadir_offset_hours
                FROM bio.metabolic_logs m
                """
    return [v_trial, v_trial_observation, v_evidence, v_dose_day, v_metabolic_day]


# ---------------------------------------------------------------------------
# Domain 3: Acquisition export views
# ---------------------------------------------------------------------------


def build_acquisition_views(
    *,
    has_core: bool,
    core_tables: Set[str],
    tz_explicit: bool,
) -> List[str]:
    """Build TEMP views over bridge-owned `acq_*` tables and core reconciliation."""
    v_acq_sample = """
        CREATE TEMP VIEW v_acq_sample AS
        SELECT
            MIN(export_id) AS export_id,
            'acquisition_export' AS source_tier,
            stream,
            unix_s,
            ts_source,
            value,
            occ_idx,
            MIN(recv_ms) AS recv_ms
        FROM main.acq_sample
        GROUP BY stream, unix_s, ts_source, value, occ_idx
        """
    v_acq_conflict = """
        CREATE TEMP VIEW v_acq_conflict AS
        SELECT
            stream,
            unix_s,
            ts_source,
            COUNT(DISTINCT value) AS distinct_values,
            MIN(value) AS min_value,
            MAX(value) AS max_value,
            COUNT(DISTINCT export_id) AS export_count
        FROM main.acq_sample
        WHERE stream = 'hr'
        GROUP BY stream, unix_s, ts_source
        HAVING COUNT(DISTINCT value) > 1
        """

    local_day_sel = "                local_day,\n" if tz_explicit else ""
    local_day_grp = ", local_day" if tz_explicit else ""
    v_acq_hour = f"""
            CREATE TEMP VIEW v_acq_hour AS
            SELECT
                export_id,
                'acquisition_export' AS source_tier,
                date(unix_s, 'unixepoch') AS utc_day,
                strftime('%Y-%m-%dT%H:00:00Z', unix_s, 'unixepoch') AS utc_hour,
{local_day_sel}                ts_source,
                SUM(CASE WHEN stream = 'hr' THEN 1 ELSE 0 END) AS hr_seconds,
                SUM(CASE WHEN stream = 'hr_alt' THEN 1 ELSE 0 END) AS hr_alt_seconds,
                SUM(CASE WHEN stream = 'rr' THEN 1 ELSE 0 END) AS rr_count
            FROM main.acq_sample
            GROUP BY export_id, utc_day, utc_hour{local_day_grp}, ts_source
            """

    if has_core and "hrSample" in core_tables:
        hr_alt_sub = (
            "(SELECT COUNT(*) FROM core.hrSampleAlt a WHERE a.deviceId = wd.only_dev "
            "AND a.ts >= e.from_unix_s AND a.ts < e.to_unix_s)"
            if "hrSampleAlt" in core_tables
            else "0"
        )
        rr_sub = (
            "(SELECT COUNT(*) FROM core.rrInterval r WHERE r.deviceId = wd.only_dev "
            "AND r.ts >= e.from_unix_s AND r.ts < e.to_unix_s)"
            if "rrInterval" in core_tables
            else "0"
        )
        v_acq_reconcile = f"""
            CREATE TEMP VIEW v_acq_window_reconcile AS
            WITH win_dev AS (
                SELECT
                    e.export_id,
                    COUNT(DISTINCT h.deviceId) AS n_devices,
                    MIN(h.deviceId) AS only_dev
                FROM main.acq_export e
                LEFT JOIN core.hrSample h
                    ON h.ts >= e.from_unix_s AND h.ts < e.to_unix_s
                GROUP BY e.export_id
            )
            SELECT
                e.export_id,
                'acquisition_export' AS source_tier,
                e.from_unix_s,
                e.to_unix_s,
                CASE
                    WHEN wd.n_devices = 0 THEN 'no_core_rows'
                    WHEN wd.n_devices > 1 THEN 'ambiguous_device'
                    ELSE 'reconciled'
                END AS status,
                e.hr_count AS csv_hr_count,
                e.hr_alt_count AS csv_hr_alt_count,
                e.rr_count AS csv_rr_count,
                CASE
                    WHEN wd.n_devices = 1 THEN
                        (SELECT COUNT(*) FROM core.hrSample h
                         WHERE h.deviceId = wd.only_dev
                           AND h.ts >= e.from_unix_s AND h.ts < e.to_unix_s)
                    ELSE NULL
                END AS core_hr_count,
                CASE
                    WHEN wd.n_devices = 1 THEN {hr_alt_sub}
                    ELSE NULL
                END AS core_hr_alt_count,
                CASE
                    WHEN wd.n_devices = 1 THEN {rr_sub}
                    ELSE NULL
                END AS core_rr_count
            FROM main.acq_export e
            JOIN win_dev wd ON wd.export_id = e.export_id
            """
    else:
        v_acq_reconcile = """
            CREATE TEMP VIEW v_acq_window_reconcile AS
            SELECT
                e.export_id,
                'acquisition_export' AS source_tier,
                e.from_unix_s,
                e.to_unix_s,
                'no_core_db' AS status,
                e.hr_count AS csv_hr_count,
                e.hr_alt_count AS csv_hr_alt_count,
                e.rr_count AS csv_rr_count,
                CAST(NULL AS INTEGER) AS core_hr_count,
                CAST(NULL AS INTEGER) AS core_hr_alt_count,
                CAST(NULL AS INTEGER) AS core_rr_count
            FROM main.acq_export e
            """

    return [v_acq_sample, v_acq_conflict, v_acq_hour, v_acq_reconcile]


# ---------------------------------------------------------------------------
# Unified TEMP view composer & open.sql emitter
# ---------------------------------------------------------------------------


def _build_temp_view_sql(
    *,
    has_core: bool,
    core_tables: Set[str],
    hr_has_ts_source: bool,
    has_biohack: bool,
    use_json1: bool,
    tz_explicit: bool,
    hash_expr_fn: Callable[[str], str],
) -> List[str]:
    """Return ordered list of TEMP DDL statements for open_analytics() and open.sql."""
    stmts: List[str] = []
    if has_core:
        stmts.extend(
            build_core_views(
                core_tables=core_tables,
                hr_has_ts_source=hr_has_ts_source,
                use_json1=use_json1,
                hash_expr_fn=hash_expr_fn,
            )
        )
    if has_biohack:
        stmts.extend(
            build_biohack_views(
                use_json1=use_json1,
                hash_expr_fn=hash_expr_fn,
            )
        )
    stmts.extend(
        build_acquisition_views(
            has_core=has_core,
            core_tables=core_tables,
            tz_explicit=tz_explicit,
        )
    )
    return stmts


def _sqlite_ro_attach_uri(path: Path) -> str:
    uri = f"{path.resolve(strict=False).as_uri()}?mode=ro&immutable=1"
    return uri.replace("'", "''")


def _generate_open_sql(
    *,
    final_snapshot_dir: Path,
    has_core: bool,
    core_tables: Set[str],
    hr_has_ts_source: bool,
    has_biohack: bool,
    has_ledger: bool,
    use_json1: bool,
    tz_explicit: bool,
) -> str:
    """Emit open.sql for `sqlite3 -readonly -init open.sql analytics.sqlite` from any cwd."""
    lines = [
        "-- Goose Mac Bridge read-only analytics view initializer",
        f"-- view_schema: {VIEW_SCHEMA_VERSION}",
        "PRAGMA trusted_schema = OFF;",
        "PRAGMA cell_size_check = ON;",
    ]
    if has_core:
        core_uri = _sqlite_ro_attach_uri(final_snapshot_dir / "core" / "noop-core.sqlite")
        lines.append(f"ATTACH DATABASE '{core_uri}' AS core;")
    if has_biohack:
        bio_uri = _sqlite_ro_attach_uri(final_snapshot_dir / "biohack" / "goose_biohack.sqlite")
        lines.append(f"ATTACH DATABASE '{bio_uri}' AS bio;")
    if has_ledger:
        ledger_uri = _sqlite_ro_attach_uri(final_snapshot_dir / "ledger" / "noop_link_ledger.db")
        lines.append(f"ATTACH DATABASE '{ledger_uri}' AS ledger;")
    stmts = _build_temp_view_sql(
        has_core=has_core,
        core_tables=core_tables,
        hr_has_ts_source=hr_has_ts_source,
        has_biohack=has_biohack,
        use_json1=use_json1,
        tz_explicit=tz_explicit,
        hash_expr_fn=lambda col: f"substr(lower(hex(sha3({col}))), 1, 16)",
    )
    for s in stmts:
        lines.append(s.strip() + ";")
    lines.append("PRAGMA query_only = ON;")
    return "\n\n".join(lines) + "\n"
