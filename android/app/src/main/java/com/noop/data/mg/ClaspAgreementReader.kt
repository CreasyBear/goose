package com.noop.data.mg

import com.noop.core.ClaspAnchorRequest
import com.noop.core.ClaspBeatsRequest
import com.noop.core.DeviceId
import com.noop.core.EcgReadingId
import com.noop.core.EpochSeconds
import com.noop.core.Result
import com.noop.core.StorePort
import com.noop.core.CoreHydratedStore
import com.noop.data.TsStorageSource
import com.noop.mgcore.*

/** [reading] is null for a strip without optical beats beside it; [pool] is the strap's other strips all the same. */
internal data class ComparedStrip(val reading: AgreementReading?, val pool: PooledAgreement)

internal suspend fun compareClaspReading(id: String, signal: EcgAnalysis, seconds: Double,
                                         index: MgWaveIndexStore): ComparedStrip? = try {
    compareOnStrapClock(id,signal,seconds,index)
} catch (e: kotlinx.coroutines.CancellationException) { throw e }
catch (e: java.io.IOException) { null }
catch (e: android.database.SQLException) { null }

internal suspend fun loadClaspBeats(device: String, start: Long, end: Long): List<CoreHydratedStore.ClaspRrRow> {
    // Older strips may still be in cold storage. The hydrated read spans both tiers.
    CoreHydratedStore.claspRr(device, start, end)?.let { return it }
    val request = ClaspBeatsRequest(DeviceId(device), EpochSeconds(start), EpochSeconds(end))
    return when (val result = StorePort.claspBeats(request)) {
        is Result.Ok -> result.value.value.map { CoreHydratedStore.ClaspRrRow(it.ts, it.rrMs, it.srcChannel, it.tsSource) }
        is Result.Err -> throw java.io.IOException("Clasp beats unavailable: " + result.error)
    }
}

private suspend fun compareOnStrapClock(id: String, signal: EcgAnalysis, seconds: Double,
                                        index: MgWaveIndexStore): ComparedStrip? {
    val row = when (val result = StorePort.claspAnchor(ClaspAnchorRequest(EcgReadingId(id)))) {
        is Result.Err -> return null
        is Result.Ok -> result.value.value
    }
    if (row == null) { index.forgetAgreement(id); return null }
    val start = row.strapSeconds
    val sub = row.strapSubseconds
    val device = row.deviceId.value
    val offset = sub * 1000.0/32768
    val beats = loadClaspBeats(device, start, start + kotlin.math.ceil(seconds + 1).toLong())
    val optical = beats.mapNotNull {
        rawStrapInterval(it.srcChannel, it.tsSource, it.ts, start, offset, it.rrMs.toDouble())
    }.filter { it.endMs + 500 >= 0 && it.endMs - 500 < seconds*1000 }
    val matched = EcgAgreement.compare(id,signal.intervals,optical,500.0,wholeSecondBins=true)
    val pool = index.pool(device,matched)
    return ComparedStrip(matched.takeIf { optical.isNotEmpty() },pool)
}

/** R17 packet ticks and uncorrected historical channel 5 share the device RTC. */
internal fun rawStrapInterval(channel: Int, source: String, ts: Long, start: Long, offset: Double, ms: Double): BeatInterval? {
    if (channel != 5 || source != TsStorageSource.STRAP_CLOCK_RAW.wireTag) return null
    return BeatInterval((ts-start)*1000.0 + 500-offset, ms)
}
