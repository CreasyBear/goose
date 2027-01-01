package com.noop.data

import java.text.SimpleDateFormat
import java.util.Locale

internal object LogExportFormats {
    fun yyMmDdHhMm(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyMMdd-HHmm", Locale.US).format(nowMs)

    fun yyyyMmDdHhMmSs(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(nowMs)
}
