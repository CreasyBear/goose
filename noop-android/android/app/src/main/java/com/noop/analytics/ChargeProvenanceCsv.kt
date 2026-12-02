package com.noop.analytics

import java.util.Locale

/**
 * Deterministic local CSV formatter for per-night Charge provenance (W5.4, #68).
 * UTF-8 without BOM, `\n` line endings, `Locale.US` numeric formatting, empty cell for nil.
 * Schema pinned by `android/app/src/test/resources/charge_provenance/schema.json`.
 */
object ChargeProvenanceCsv {
    val TERM_IDS = listOf("hrv", "rhr", "rest", "resp", "skin")

    val HEADER_COLUMNS: List<String> = buildList {
        addAll(
            listOf(
                "day",
                "state",
                "model",
                "fingerprint",
                "score_raw",
                "pre_cap_raw",
                "display_int",
                "band",
                "reason",
                "reason_have",
                "reason_need",
                "confidence",
                "low_causes",
                "flags",
                "composite_z",
                "anchor_day",
                "hrv_epoch_day",
                "rec_epoch_day",
                "ev_hrv_windows",
                "ev_staging_cov",
                "ev_corr_frac",
            ),
        )
        for (t in TERM_IDS) {
            add("${t}_x")
            add("${t}_quality")
            add("${t}_mu")
            add("${t}_sd")
            add("${t}_n")
            add("${t}_status")
            add("${t}_z")
            add("${t}_w")
            add("${t}_sens_plus")
            add("${t}_sens_minus")
        }
        addAll(
            listOf(
                "challenger_lnrmssd_7v60_z",
                "challenger_lnrmssd_7v60_band",
                "challenger_lnrmssd_7v60_n7",
                "challenger_lnrmssd_7v60_n60",
                "challenger_mad_dz_z",
                "challenger_mad_dz_score",
                "challenger_mad_dz_n_hrv",
            ),
        )
    }

    fun format(rows: List<ChargeProvenance>): String {
        val sb = StringBuilder()
        sb.append(HEADER_COLUMNS.joinToString(",")).append('\n')
        for (p in rows.sortedBy { it.day }) {
            val termById = p.terms.associateBy { it.id }
            val cells = buildList {
                add(cell(p.day))
                add(cell(p.state))
                add(cell(p.modelVersion))
                add(cell(p.constantsFingerprint))
                add(num(p.scoreRaw))
                add(num(p.preCapRaw))
                add(intCell(p.displayInt))
                add(cell(p.band))
                add(cell(p.reason))
                add(intCell(p.reasonDetail?.have))
                add(intCell(p.reasonDetail?.need))
                add(cell(p.confidence))
                add(cell(p.lowCauses.joinToString(";").takeIf { it.isNotEmpty() }))
                add(cell(p.flags.joinToString(";").takeIf { it.isNotEmpty() }))
                add(num(p.compositeZ))
                add(cell(p.anchorDay))
                add(cell(p.hrvEpochDay))
                add(cell(p.recoveryEpochDay))
                add(intCell(p.evidence.hrvWindowsValid))
                add(num(p.evidence.stagingCoverage))
                add(num(p.evidence.correctedBeatFrac))

                for (id in TERM_IDS) {
                    val t = termById[id]
                    add(num(t?.value))
                    add(cell(t?.quality))
                    add(num(t?.baseline?.meanFold))
                    add(num(t?.baseline?.spread))
                    add(intCell(t?.baseline?.nightsUsed))
                    add(cell(t?.baseline?.status))
                    add(num(t?.rawZ))
                    add(num(t?.effectiveWeight))
                    add(num(t?.sensitivity?.plus1Sigma))
                    add(num(t?.sensitivity?.minus1Sigma))
                }

                val a = p.challengers?.lnRmssd7v60
                val b = p.challengers?.madDeadzone
                add(num(a?.z))
                add(cell(a?.band))
                add(intCell(a?.n7))
                add(intCell(a?.n60))
                add(num(b?.z))
                add(num(b?.shadowScore))
                add(intCell(b?.nHrv))
            }
            sb.append(cells.joinToString(",")).append('\n')
        }
        return sb.toString()
    }

    private fun num(v: Double?): String {
        if (v == null || !v.isFinite()) return ""
        val cleaned = if (v == 0.0) 0.0 else v
        return String.format(Locale.US, "%.6f", cleaned)
    }

    private fun intCell(v: Int?): String = v?.toString() ?: ""

    private fun cell(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return if (raw.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + raw.replace("\"", "\"\"") + "\""
        } else raw
    }
}
