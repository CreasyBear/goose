package com.noop.core

import com.noop.analytics.SleepEditBase
import com.noop.data.SleepSession
import org.json.JSONObject

/** The core's copy of a night before its first hand edit (`sleep.editBase`), one entry per sleep row. */
internal object CoreSleepEditBase {
    private fun args(row: SleepSession) = JSONObject().put("deviceId", row.deviceId).put("startTs", row.startTs)

    /**
     * The night as it was before its first edit. A row never edited is its own original, whatever was kept before
     * (the nightly scan may have rewritten it since). Reads only; [keep] writes, once an edit is going through.
     */
    fun baseOf(row: SleepSession): SleepEditBase {
        if (!row.userEdited || !CoreRuntime.available) return SleepEditBase.of(row)
        val value = CoreRuntime.call("sleep.editBase", args(row).toString())
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.let { if (it.isNull("value")) null else it.optString("value") }
        return SleepEditBase.parse(value) ?: SleepEditBase.of(row)
    }

    /** Keep [base] for [row] just before an edit is written: replaced for a never-edited row, otherwise kept once. */
    fun keep(row: SleepSession, base: SleepEditBase) {
        if (!CoreRuntime.available) return
        CoreRuntime.call("sleep.editBase",
            args(row).put("value", base.toJson()).put("overwrite", !row.userEdited).toString())
    }

    /** Forget the kept original of a night that has been deleted. */
    fun clear(row: SleepSession) {
        if (CoreRuntime.available) CoreRuntime.call("sleep.editBase", args(row).put("clear", true).toString())
    }
}
