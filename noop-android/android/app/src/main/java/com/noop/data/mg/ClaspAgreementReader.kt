package com.noop.data.mg

import com.noop.core.CoreDb
import com.noop.core.CoreHydratedStore
import com.noop.data.TsStorageSource
import com.noop.mgcore.*

internal data class ComparedStrip(val reading: AgreementReading, val pool: PooledAgreement)

internal suspend fun compareClaspReading(id: String, signal: EcgAnalysis, seconds: Double,
                                         index: MgWaveIndexStore): ComparedStrip? = try {
    compareOnStrapClock(id,signal,seconds,index)
} catch (e: kotlinx.coroutines.CancellationException) { throw e }
catch (e: java.io.IOException) { null }
catch (e: android.database.SQLException) { null }
catch (e: CoreDb.SqlException) { null }

internal suspend fun loadClaspBeats(device: String, start: Long, end: Long): List<CoreHydratedStore.ClaspRrRow> =
    CoreHydratedStore.claspRr(device, start, end)
        ?: CoreDb.query(
            "SELECT ts,rrMs,srcChannel,ts_source FROM rrInterval WHERE deviceId=:id AND ts BETWEEN :a AND :b AND srcChannel IN (5,7) AND (tsSuspect IS NULL OR tsSuspect<>1) ORDER BY ts,ord",
            mapOf("id" to device, "a" to start, "b" to end),
        ).map {
            CoreHydratedStore.ClaspRrRow(
                ts = it.long("ts"),
                rrMs = it.int("rrMs"),
                srcChannel = it.int("srcChannel"),
                tsSource = it.string("ts_source"),
            )
        }

private suspend fun compareOnStrapClock(id: String, signal: EcgAnalysis, seconds: Double,
                                        index: MgWaveIndexStore): ComparedStrip? {
    val row = CoreDb.query("""
        SELECT r.deviceId,p.strapSeconds,p.strapSubseconds FROM ecgReading r
        JOIN ecgReadingPacket p ON p.readingId=r.id WHERE r.id=:id AND p.position=0
        AND p.isPlaceholder=0 AND p.strapSeconds IS NOT NULL AND p.strapSubseconds BETWEEN 0 AND 32767
    """.trimIndent(),mapOf("id" to id)).singleOrNull()
    if (row == null) { index.forgetAgreement(id); return null }
    val start = row.long("strapSeconds")
    val sub = row.long("strapSubseconds")
    val device = row.string("deviceId")
    val offset = sub * 1000.0/32768
    val beats = loadClaspBeats(device, start, start + kotlin.math.ceil(seconds + 1).toLong())
    val optical = beats.mapNotNull {
        rawStrapInterval(it.srcChannel, it.tsSource, it.ts, start, offset, it.rrMs.toDouble())
    }.filter { it.endMs + 500 >= 0 && it.endMs - 500 < seconds*1000 }
    val matched = EcgAgreement.compare(id,signal.intervals,optical,500.0,wholeSecondBins=true)
    val pool = index.pool(device,matched)
    return if (optical.isEmpty()) null else ComparedStrip(matched,pool)
}

/** R17 packet ticks and uncorrected historical channel 5 share the device RTC. */
internal fun rawStrapInterval(channel: Int, source: String, ts: Long, start: Long, offset: Double, ms: Double): BeatInterval? {
    if (channel != 5 || source != TsStorageSource.STRAP_CLOCK_RAW.wireTag) return null
    return BeatInterval((ts-start)*1000.0 + 500-offset, ms)
}
