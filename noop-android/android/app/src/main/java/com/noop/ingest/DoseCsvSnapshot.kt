package com.noop.ingest

import android.content.Context
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.SqliteBiohackStore
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.data.StorageLifecycleConstants.sha256HexUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class DoseCsvSnapshot private constructor(
    private val csv: String,
    private val count: Int,
    private val firstDay: LocalDate?,
    private val lastDay: LocalDate?,
) {
    val digest = sha256HexUtf8(csv)
    val hasEntries: Boolean get() = count > 0

    fun confirmedCsv(expectedDigest: String): String {
        check(digest == expectedDigest) { "Doses changed. Review the dates and export again." }
        return csv
    }

    fun summary(locale: Locale): String {
        if (count == 0) return "0 entries"
        val date = DateTimeFormatter.ofPattern("d MMM yyyy", locale)
        val dates = if (firstDay == lastDay) date.format(firstDay)
            else "${date.format(firstDay)} – ${date.format(lastDay)}"
        return "${if (count == 1) "1 entry" else "$count entries"} · $dates"
    }

    companion object {
        suspend fun hasDoses(context: Context): Boolean = withContext(Dispatchers.IO) {
            context.getDatabasePath(SqliteBiohackStore.DEFAULT_DB_NAME).isFile &&
                BiohackStoreProvider.get(context).recentDoses(1).isNotEmpty()
        }

        suspend fun read(context: Context): DoseCsvSnapshot = withContext(Dispatchers.IO) {
            from(BiohackStoreProvider.get(context).doseExportPayloads(), ZoneId.systemDefault())
        }

        fun from(payloads: List<String>, zone: ZoneId): DoseCsvSnapshot {
            val csv = StringBuilder("local_datetime,name,amount,unit,route,source,row_id,group_id\r\n")
            var first: LocalDate? = null
            var last: LocalDate? = null
            for (payload in payloads) {
                val row = JSONObject(payload)
                fun value(key: String): String? = if (row.isNull(key)) null else row.getString(key)
                val offset = if (row.isNull("utcOffsetSeconds")) null else ZoneOffset.ofTotalSeconds(row.getInt("utcOffsetSeconds"))
                val local = Instant.ofEpochSecond(row.getLong("takenAtEpochSec")).atZone(offset ?: zone)
                val day = local.toLocalDate()
                if (first == null || day < first) first = day
                if (last == null || day > last) last = day

                val knownAmount = !row.optBoolean("doseUnknown")
                val journalQuantity = row.optJSONObject("journalQuantity")
                val legacyMg = !row.has("doseAmount") && !row.has("doseUnit") && !row.isNull("doseMg")
                val rawAmount = row.opt(if (legacyMg) "doseMg" else "doseAmount")
                val amount = when {
                    journalQuantity != null -> journalQuantity.getString("amount")
                    !knownAmount || rawAmount == null || rawAmount == JSONObject.NULL -> ""
                    rawAmount is Number -> WhoopCsvExporter.num(rawAmount.toDouble())
                    else -> rawAmount.toString()
                }
                val unit = value("doseUnit")
                val route = if (journalQuantity == null) value("route") else null
                val source = value("sourceKind")
                val fields = listOf(
                    DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(local), value("compoundName"), amount,
                    when {
                        journalQuantity != null -> journalQuantity.getString("unit")
                        !knownAmount -> ""
                        legacyMg -> "mg"
                        else -> DoseUnit.entries.find { it.name == unit }?.symbol ?: unit
                    },
                    Route.entries.find { it.name == route }?.label ?: route,
                    DoseSourceKind.entries.find { it.name == source }?.label ?: source,
                    row.getString("id"), row.optJSONObject("doseStack")?.getJSONArray("members")?.getString(0) ?: value("groupId"),
                )
                csv.append(fields.joinToString(",") { WhoopCsvExporter.csvField(it) }).append("\r\n")
            }
            return DoseCsvSnapshot(csv.toString(), payloads.size, first, last)
        }
    }
}
