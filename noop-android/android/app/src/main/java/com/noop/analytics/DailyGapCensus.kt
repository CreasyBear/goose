package com.noop.analytics

import com.noop.ble.ledger.LinkIdentity
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.data.EventRow
import com.noop.data.TsStorageSource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections
import java.util.TreeMap

/**
 * Cause assigned to a live-HR silence segment in [DailyGapCensus] (`#102`).
 *
 * Precedence when multiple evidence intervals overlap the same slice:
 * [OffWrist] > [AppKilled] > [PhoneAsleep] > [LinkDown] > [Unknown].
 */
sealed class GapCause(val wireTag: String) {
    data object OffWrist : GapCause("off-wrist")
    data class LinkDown(val reason: String) : GapCause("link-down")
    data object PhoneAsleep : GapCause("phone-asleep")
    data object AppKilled : GapCause("app-killed")
    data object Unknown : GapCause("unknown")

    /** Canonical label: `off-wrist`, `link-down(status=8)`, `phone-asleep`, `app-killed`, `unknown`. */
    val summary: String get() = if (this is LinkDown) "$wireTag($reason)" else wireTag
}

/** Half-open UTC epoch-ms span `[startMs, endMs)`. */
data class CensusSpan(val startMs: Long, val endMs: Long) {
    val isNonEmpty: Boolean get() = endMs > startMs
    /** Zero for empty or inverted spans; throws if a nonempty span cannot fit in a Long. */
    val durationMs: Long get() = if (isNonEmpty) Math.subtractExact(endMs, startMs) else 0L
}

/** One link session reduced to the pure fields needed by the census. */
data class CensusLink(
    val linkId: String,
    val startedAtMs: Long,
    val endedAtMs: Long?,
    val endReason: String?,
)

/** Pure inputs for [DailyGapCensus.compute]. All instants are UTC epoch milliseconds. */
data class GapCensusInput(
    /** Target local day `[startMs, endMs)` in UTC epoch-ms. The analysed duration must fit in a Long. */
    val day: CensusSpan,
    /** Live phone-receipt HR instants (UTC epoch-ms). Any order; duplicates allowed; may include pre/post-day context. */
    val liveHrAtMs: List<Long>,
    /** Paired off-wrist intervals `[startMs, endMs)`. */
    val offWrist: List<CensusSpan> = emptyList(),
    /** Paired host OS-idle / phone-asleep intervals `[startMs, endMs)`. Empty on main until a runtime recorder exists. */
    val phoneAsleep: List<CensusSpan> = emptyList(),
    /** Single-strap link sessions. Any order; may include pre/post-day context. */
    val links: List<CensusLink> = emptyList(),
    /** Analysis horizon (UTC epoch-ms). Future observations are ignored and evidence is clipped. */
    val asOfMs: Long? = null,
    /** Minimum silence duration strictly exceeded (`b - a > gapThresholdMs`) to qualify as a gap. Must be > 0. */
    val gapThresholdMs: Long = DailyGapCensus.DEFAULT_GAP_THRESHOLD_MS,
)

/** One contiguous attributed sub-interval `[startMs, endMs)` within an [HrGap]. */
data class GapSegment(val startMs: Long, val endMs: Long, val cause: GapCause) {
    val durationMs: Long get() = endMs - startMs
}

/** One clipped live-HR gap within a local day's analysed window. */
data class HrGap(
    val startMs: Long,
    val endMs: Long,
    /** Dominant cause by total segment duration within this clipped gap; ties break by precedence rank. */
    val cause: GapCause,
    /** Ordered, contiguous, non-overlapping partition covering `[startMs, endMs)` exactly. */
    val segments: List<GapSegment>,
    /** True if the gap starts at its original bounding live-HR sample. */
    val startObserved: Boolean,
    /** True if the gap ends at its original bounding live-HR sample. */
    val endObserved: Boolean,
) {
    val durationMs: Long get() = endMs - startMs
}

/** Daily live-HR gap census output for one local day. */
data class DayGapCensus(
    val day: CensusSpan,
    /** Day intersected with the analysis horizon, or an empty span at `day.startMs` for invalid bounds. */
    val analysed: CensusSpan,
    val gapThresholdMs: Long,
    /** Gaps in strictly ascending `startMs` order. */
    val gaps: List<HrGap>,
) {
    val totalGapMs: Long get() = gaps.sumOf { it.durationMs }

    /** Sum of segment durations keyed by `GapCause.summary`, deterministic first-seen order. */
    val msByCause: Map<String, Long> = buildMsByCause(gaps)

    private companion object {
        fun buildMsByCause(gaps: List<HrGap>): Map<String, Long> {
            val totals = LinkedHashMap<String, Long>()
            for (gap in gaps) {
                for (segment in gap.segments) {
                    val key = segment.cause.summary
                    totals[key] = (totals[key] ?: 0L) + segment.durationMs
                }
            }
            return Collections.unmodifiableMap(totals)
        }
    }
}

/**
 * Derived, unstored daily live-HR gap census with cause attribution (`#102`, `wo-gap-census`).
 *
 * Pure headless Kotlin analytics engine (zero Android framework dependencies, zero BLE writes,
 * zero database migrations, zero network calls).
 *
 * Epistemic boundaries:
 * 1. **Live HR basis (`phone-receipt` only):** Live HR observations are strictly rows with
 *    `ts_source == TsStorageSource.PHONE_RECEIPT` and `recv_ms > 0` (from both `hrSample` and
 *    `hrSampleAlt` when queried by a SQL caller). Strap-clock rows include framed `REALTIME_DATA`
 *    as well as historical offload; neither raw nor corrected strap timestamps establish receipt.
 *    Imported, unknown-legacy and `ppgHrSample` rows also never enter this census.
 * 2. **`phone-asleep` has no runtime producer yet:** No Android `BroadcastReceiver` records
 *    Doze/device-idle transitions today. This engine supports explicit typed [GapCensusInput.phoneAsleep]
 *    spans and reserved `EventRow` kinds ([KIND_PHONE_IDLE_ENTER] / [KIND_PHONE_IDLE_EXIT]), and
 *    never infers `phone-asleep` from human sleep, screen state, battery saver, Doze exemption,
 *    or clock hours. Without host-idle evidence, a gap can only use the other evidence or stay unknown.
 * 3. **`app-killed` is inferred from repaired orphan ledger rows:** The sole persisted evidence is
 *    a [LinkLedgerRecord] finalized by `LinkLedgerStore.closeOrphans()` with
 *    `disconnectReason == LinkIdentity.DISCONNECT_PROCESS_DEATH` (`"process-death"`) and
 *    `endedAtMs > startedAtMs` (proving durable receipt advancement past link start, not a
 *    start-time fallback on empty inventory). A next link bounds the inference at its start.
 *    Without a successor in the supplied rows, the inference stops at the analysed end.
 *    Neither bound certifies an exact OS kill mechanism or timestamp.
 */
object DailyGapCensus {
    const val DEFAULT_GAP_THRESHOLD_MS = 60_000L
    const val KIND_WRIST_OFF = "WRIST_OFF"
    const val KIND_WRIST_ON = "WRIST_ON"

    /** Reserved host-idle event kinds (`deviceId = "noop-app"`). No runtime writer exists yet. */
    const val KIND_PHONE_IDLE_ENTER = "PHONE_IDLE_ENTER"
    const val KIND_PHONE_IDLE_EXIT = "PHONE_IDLE_EXIT"
    const val APP_EVENT_DEVICE_ID = "noop-app"
    const val REASON_UNSPECIFIED = "unspecified"
    const val REASON_SUPERSEDED = "superseded"

    private const val MAX_EPOCH_SEC = Long.MAX_VALUE / 1_000L
    private const val FLAG_ENTER = 1
    private const val FLAG_EXIT = 2
    private val ALLOWLISTED_STATUS_REASON = Regex("^status=-?[0-9]{1,9}$")

    /** DST-safe local day via [LocalDayWindows]. Null if skipped or outside the calendar's range. */
    fun dayWindow(date: LocalDate, zone: ZoneId): CensusSpan? {
        val calendarDate = LocalCalendarDate(date.year, date.monthValue, date.dayOfMonth)
        if (calendarDate.daysSinceEpoch.toLong() != date.toEpochDay()) return null
        val window = LocalDayWindows(zone, referenceInstant = Instant.EPOCH).window(calendarDate) ?: return null
        val startMs = Math.multiplyExact(window.start.epochSecond, 1_000L)
        val endMs = Math.multiplyExact(window.nextStart.epochSecond, 1_000L)
        return if (endMs > startMs) CensusSpan(startMs, endMs) else null
    }

    /** Exact live-HR predicate: returns `recvMs` iff `tsSource == PHONE_RECEIPT && recvMs > 0L` (and optional `tsSec` check). */
    fun liveReceiptMs(tsSource: TsStorageSource?, recvMs: Long?, tsSec: Long? = null): Long? {
        if (tsSource != TsStorageSource.PHONE_RECEIPT) return null
        if (recvMs == null || recvMs <= 0L) return null
        if (tsSec != null) {
            if (tsSec <= 0L) return null
            if (recvMs / 1_000L != tsSec) return null
        }
        return recvMs
    }

    /**
     * Pairs exact wear or phone-idle transitions within each device ID, returning spans ordered by start then end.
     * Unpaired tails and same-second enter/exit collisions within a device fail closed.
     */
    fun pairEvents(
        events: List<EventRow>,
        enterKind: String,
        exitKind: String,
        allowedDeviceIds: Set<String>? = null,
        asOfMs: Long? = null,
    ): List<CensusSpan> {
        if (events.isEmpty() || enterKind.isEmpty() || exitKind.isEmpty()) return emptyList()
        val byDevice = HashMap<String, TreeMap<Long, Int>>()
        for (row in events) {
            if (allowedDeviceIds != null && row.deviceId !in allowedDeviceIds) continue
            val ts = row.ts
            if (ts <= 0L || ts > MAX_EPOCH_SEC) continue
            val eventMs = ts * 1_000L
            if (asOfMs != null && eventMs > asOfMs) continue
            val isEnter = matchesEventKind(row.kind, enterKind)
            val isExit = matchesEventKind(row.kind, exitKind)
            if (!isEnter && !isExit) continue
            val byTime = byDevice.getOrPut(row.deviceId) { TreeMap() }
            var flags = byTime[eventMs] ?: 0
            if (isEnter) flags = flags or FLAG_ENTER
            if (isExit) flags = flags or FLAG_EXIT
            byTime[eventMs] = flags
        }
        if (byDevice.isEmpty()) return emptyList()

        val spans = ArrayList<CensusSpan>()
        for (byTime in byDevice.values) {
            var openStartMs: Long? = null
            for ((eventMs, flags) in byTime) {
                when (flags) {
                    FLAG_ENTER -> if (openStartMs == null) openStartMs = eventMs
                    FLAG_EXIT -> {
                        val start = openStartMs
                        if (start != null) spans.add(CensusSpan(start, eventMs))
                        openStartMs = null
                    }
                    // Contradictory transitions cannot confirm any part of an open span.
                    else -> openStartMs = null
                }
            }
        }
        if (byDevice.size > 1) {
            spans.sortWith(compareBy<CensusSpan> { it.startMs }.thenBy { it.endMs })
        }
        return spans
    }

    /** Maps single-strap [LinkLedgerRecord] rows to [CensusLink], optionally filtering by `deviceKey`. */
    fun linksFrom(records: List<LinkLedgerRecord>, deviceKey: String? = null): List<CensusLink> {
        if (records.isEmpty()) return emptyList()
        val out = ArrayList<CensusLink>(records.size)
        for (record in records) {
            if (deviceKey != null && record.deviceKey != deviceKey) continue
            out.add(
                CensusLink(
                    linkId = record.linkId,
                    startedAtMs = record.startedAtMs,
                    endedAtMs = record.endedAtMs,
                    endReason = record.disconnectReason,
                ),
            )
        }
        return out
    }

    /** Pure census computation. Deterministic and order-independent. */
    fun compute(input: GapCensusInput): DayGapCensus {
        require(input.gapThresholdMs > 0L) { "gapThresholdMs must be > 0, got ${input.gapThresholdMs}" }

        val day = input.day
        val asOfMs = input.asOfMs
        val analysedEnd = minOf(day.endMs, asOfMs ?: day.endMs)
        if (day.startMs >= analysedEnd || exceedsThreshold(day.startMs, analysedEnd, Long.MAX_VALUE)) {
            return DayGapCensus(
                day = day,
                analysed = CensusSpan(day.startMs, day.startMs),
                gapThresholdMs = input.gapThresholdMs,
                gaps = emptyList(),
            )
        }
        val analysed = CensusSpan(day.startMs, analysedEnd)

        val samples = extractValidSortedUniqueSamples(input.liveHrAtMs, asOfMs)
        val clippedGaps = detectAndClipGaps(samples, analysed, input.gapThresholdMs)
        if (clippedGaps.isEmpty()) {
            return DayGapCensus(
                day = day,
                analysed = analysed,
                gapThresholdMs = input.gapThresholdMs,
                gaps = emptyList(),
            )
        }

        val offWristSpans = normalizeAndClipSpans(input.offWrist, analysed)
        val phoneAsleepSpans = normalizeAndClipSpans(input.phoneAsleep, analysed)
        val linkEvidence = deriveLinkEvidence(input.links, analysed, asOfMs)

        val attributedGaps = ArrayList<HrGap>(clippedGaps.size)
        for (raw in clippedGaps) {
            attributedGaps.add(
                attributeGap(
                    gap = raw,
                    offWristSpans = offWristSpans,
                    appKilledSpans = linkEvidence.appKilledSpans,
                    phoneAsleepSpans = phoneAsleepSpans,
                    linkDownSpans = linkEvidence.linkDownSpans,
                ),
            )
        }

        return DayGapCensus(
            day = day,
            analysed = analysed,
            gapThresholdMs = input.gapThresholdMs,
            gaps = attributedGaps,
        )
    }

    /**
     * Census for one strap. Supply [deviceId] and [deviceKey] to filter mixed row inputs;
     * if either selector is omitted its rows must already be scoped. HR instants are always pre-scoped.
     */
    fun fromRows(
        day: CensusSpan,
        liveHrAtMs: List<Long>,
        events: List<EventRow>,
        ledger: List<LinkLedgerRecord>,
        deviceId: String? = null,
        deviceKey: String? = null,
        asOfMs: Long? = null,
        gapThresholdMs: Long = DEFAULT_GAP_THRESHOLD_MS,
    ): DayGapCensus {
        val wristDevices = deviceId?.let { setOf(it) }
        val idleDevices = deviceId?.let { setOf(APP_EVENT_DEVICE_ID, it) }
        val offWrist = pairEvents(
            events = events,
            enterKind = KIND_WRIST_OFF,
            exitKind = KIND_WRIST_ON,
            allowedDeviceIds = wristDevices,
            asOfMs = asOfMs,
        )
        val phoneAsleep = pairEvents(
            events = events,
            enterKind = KIND_PHONE_IDLE_ENTER,
            exitKind = KIND_PHONE_IDLE_EXIT,
            allowedDeviceIds = idleDevices,
            asOfMs = asOfMs,
        )
        val links = linksFrom(ledger, deviceKey = deviceKey)
        return compute(
            GapCensusInput(
                day = day,
                liveHrAtMs = liveHrAtMs,
                offWrist = offWrist,
                phoneAsleep = phoneAsleep,
                links = links,
                asOfMs = asOfMs,
                gapThresholdMs = gapThresholdMs,
            ),
        )
    }

    private data class RawGap(
        val startMs: Long,
        val endMs: Long,
        val startObserved: Boolean,
        val endObserved: Boolean,
    )

    private data class LinkDownSpan(
        val startMs: Long,
        val endMs: Long,
        val cause: GapCause.LinkDown,
    )

    private data class LinkEvidence(
        val appKilledSpans: List<CensusSpan>,
        val linkDownSpans: List<LinkDownSpan>,
    )

    private fun matchesEventKind(kind: String, target: String): Boolean {
        if (kind == target) return true
        if (kind.length <= target.length + 2) return false
        if (!kind.startsWith(target)) return false
        if (kind[target.length] != '(' || kind[kind.length - 1] != ')') return false
        for (i in (target.length + 1) until (kind.length - 1)) {
            if (kind[i] !in '0'..'9') return false
        }
        return true
    }

    private fun extractValidSortedUniqueSamples(raw: List<Long>, asOfMs: Long?): LongArray {
        if (raw.isEmpty()) return LongArray(0)
        val buf = LongArray(raw.size)
        var n = 0
        for (t in raw) {
            if (t > 0L && (asOfMs == null || t <= asOfMs)) {
                buf[n++] = t
            }
        }
        if (n == 0) return LongArray(0)
        buf.sort(0, n)
        var uniqueCount = 1
        for (i in 1 until n) {
            if (buf[i] != buf[uniqueCount - 1]) {
                buf[uniqueCount++] = buf[i]
            }
        }
        return if (uniqueCount == buf.size) buf else buf.copyOf(uniqueCount)
    }

    private fun exceedsThreshold(startMs: Long, endMs: Long, thresholdMs: Long): Boolean {
        // thresholdMs is positive. If start + threshold is not representable, no end can exceed it.
        return startMs <= Long.MAX_VALUE - thresholdMs && endMs > startMs + thresholdMs
    }

    private fun detectAndClipGaps(
        samples: LongArray,
        analysed: CensusSpan,
        gapThresholdMs: Long,
    ): List<RawGap> {
        val rawGaps = ArrayList<RawGap>()
        if (samples.isEmpty()) {
            if (exceedsThreshold(analysed.startMs, analysed.endMs, gapThresholdMs)) {
                rawGaps.add(
                    RawGap(
                        startMs = analysed.startMs,
                        endMs = analysed.endMs,
                        startObserved = false,
                        endObserved = false,
                    ),
                )
            }
        } else {
            val first = samples[0]
            if (first > analysed.startMs && exceedsThreshold(analysed.startMs, first, gapThresholdMs)) {
                rawGaps.add(
                    RawGap(
                        startMs = analysed.startMs,
                        endMs = first,
                        startObserved = false,
                        endObserved = true,
                    ),
                )
            }
            for (i in 0 until samples.size - 1) {
                val a = samples[i]
                val b = samples[i + 1]
                if (exceedsThreshold(a, b, gapThresholdMs)) {
                    rawGaps.add(
                        RawGap(
                            startMs = a,
                            endMs = b,
                            startObserved = true,
                            endObserved = true,
                        ),
                    )
                }
            }
            val last = samples[samples.size - 1]
            if (last < analysed.endMs && exceedsThreshold(last, analysed.endMs, gapThresholdMs)) {
                rawGaps.add(
                    RawGap(
                        startMs = last,
                        endMs = analysed.endMs,
                        startObserved = true,
                        endObserved = false,
                    ),
                )
            }
        }

        if (rawGaps.isEmpty()) return emptyList()
        val clipped = ArrayList<RawGap>(rawGaps.size)
        for (raw in rawGaps) {
            val clippedStart = maxOf(raw.startMs, analysed.startMs)
            val clippedEnd = minOf(raw.endMs, analysed.endMs)
            if (clippedEnd <= clippedStart) continue
            clipped.add(
                RawGap(
                    startMs = clippedStart,
                    endMs = clippedEnd,
                    startObserved = raw.startObserved && raw.startMs >= analysed.startMs,
                    endObserved = raw.endObserved && raw.endMs <= analysed.endMs,
                ),
            )
        }
        return clipped
    }

    private fun normalizeSpans(spans: List<CensusSpan>): List<CensusSpan> {
        val valid = spans
            .asSequence()
            .filter { it.endMs > it.startMs }
            .sortedWith(compareBy<CensusSpan> { it.startMs }.thenBy { it.endMs })
            .toList()
        if (valid.isEmpty()) return emptyList()
        val merged = ArrayList<CensusSpan>(valid.size)
        var current = valid[0]
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.startMs <= current.endMs) {
                if (next.endMs > current.endMs) {
                    current = CensusSpan(current.startMs, next.endMs)
                }
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    private fun normalizeAndClipSpans(spans: List<CensusSpan>, window: CensusSpan): List<CensusSpan> {
        if (spans.isEmpty()) return emptyList()
        val clipped = ArrayList<CensusSpan>(spans.size)
        for (span in spans) {
            if (span.endMs <= span.startMs) continue
            val s = maxOf(span.startMs, window.startMs)
            val e = minOf(span.endMs, window.endMs)
            if (e > s) {
                clipped.add(CensusSpan(s, e))
            }
        }
        return normalizeSpans(clipped)
    }

    private fun isCoveredAt(normalizedSpans: List<CensusSpan>, instantMs: Long): Boolean {
        for (span in normalizedSpans) {
            if (instantMs < span.startMs) return false
            if (instantMs < span.endMs) return true
        }
        return false
    }

    private fun subtractSpans(target: CensusSpan, subtract: List<CensusSpan>): List<CensusSpan> {
        if (target.endMs <= target.startMs) return emptyList()
        if (subtract.isEmpty()) return listOf(target)
        val result = ArrayList<CensusSpan>()
        var cursor = target.startMs
        for (cut in subtract) {
            if (cut.endMs <= cursor) continue
            if (cut.startMs >= target.endMs) break
            if (cut.startMs > cursor) {
                result.add(CensusSpan(cursor, minOf(cut.startMs, target.endMs)))
            }
            if (cut.endMs > cursor) {
                cursor = cut.endMs
            }
            if (cursor >= target.endMs) break
        }
        if (cursor < target.endMs) {
            result.add(CensusSpan(cursor, target.endMs))
        }
        return result
    }

    private fun sanitizeDisconnectReason(trimmed: String?): String {
        if (trimmed.isNullOrEmpty()) return REASON_UNSPECIFIED
        return when {
            trimmed == "intentional" -> "intentional"
            trimmed == "bond-refused" -> "bond-refused"
            ALLOWLISTED_STATUS_REASON.matches(trimmed) -> trimmed // At most nine digits fit in an Int.
            else -> REASON_UNSPECIFIED
        }
    }

    private fun deriveLinkEvidence(
        rawLinks: List<CensusLink>,
        analysed: CensusSpan,
        asOfMs: Long?,
    ): LinkEvidence {
        if (rawLinks.isEmpty()) return LinkEvidence(emptyList(), emptyList())

        val validLinks = rawLinks
            .asSequence()
            .filter { link ->
                link.startedAtMs > 0L &&
                    (link.endedAtMs == null || link.endedAtMs >= link.startedAtMs) &&
                    (asOfMs == null || link.startedAtMs <= asOfMs)
            }
            .sortedWith(
                compareBy<CensusLink> { it.startedAtMs }.thenBy { it.linkId }
                    .thenBy { sanitizeDisconnectReason(it.endReason?.trim()) },
            )
            .toList()
        if (validLinks.isEmpty()) return LinkEvidence(emptyList(), emptyList())

        val horizonEnd = asOfMs ?: Long.MAX_VALUE
        val rawConnected = ArrayList<CensusSpan>(validLinks.size)
        for (link in validLinks) {
            val end = minOf(link.endedAtMs ?: Long.MAX_VALUE, horizonEnd)
            if (end > link.startedAtMs) {
                rawConnected.add(CensusSpan(link.startedAtMs, end))
            }
        }
        val connectedSpans = normalizeSpans(rawConnected)

        val rawAppKilled = ArrayList<CensusSpan>()
        val linkDownSpans = ArrayList<LinkDownSpan>()

        for (i in validLinks.indices) {
            val link = validLinks[i]
            val endedAt = link.endedAtMs ?: continue
            if (asOfMs != null && endedAt > asOfMs) continue
            // If another link is still actively connected at the instant this link closed,
            // this closure did not initiate a disconnected period.
            if (isCoveredAt(connectedSpans, endedAt)) continue

            // Find the earliest subsequent valid link starting at or after endedAt, strictly after
            // this link's own start so same-timestamp zero-width peers do not cancel each other
            // (a real active link starting at endedAt already skips this closure via isCoveredAt).
            var nextStart = Long.MAX_VALUE
            for (j in (i + 1) until validLinks.size) {
                val candidateStart = validLinks[j].startedAtMs
                if (candidateStart >= endedAt && candidateStart > link.startedAtMs) {
                    nextStart = candidateStart
                    break
                }
            }
            val candidateEnd = minOf(nextStart, horizonEnd)
            if (candidateEnd <= endedAt) continue

            val trimmedReason = link.endReason?.trim()
            if (trimmedReason == REASON_SUPERSEDED) continue

            val isAppKilled = trimmedReason == LinkIdentity.DISCONNECT_PROCESS_DEATH
            if (isAppKilled && endedAt <= link.startedAtMs) {
                // Reject start-only orphan fallback (no durable receipt advancement past link start).
                continue
            }

            val uncovered = subtractSpans(CensusSpan(endedAt, candidateEnd), connectedSpans)
            if (uncovered.isEmpty()) continue

            if (isAppKilled) {
                for (span in uncovered) {
                    val s = maxOf(span.startMs, analysed.startMs)
                    val e = minOf(span.endMs, analysed.endMs)
                    if (e > s) rawAppKilled.add(CensusSpan(s, e))
                }
            } else {
                val cause = GapCause.LinkDown(sanitizeDisconnectReason(trimmedReason))
                for (span in uncovered) {
                    val s = maxOf(span.startMs, analysed.startMs)
                    val e = minOf(span.endMs, analysed.endMs)
                    if (e > s) {
                        linkDownSpans.add(
                            LinkDownSpan(
                                startMs = s,
                                endMs = e,
                                cause = cause,
                            ),
                        )
                    }
                }
            }
        }

        // The source sort owns precedence. Sanitized reason breaks exact duplicate source keys.
        return LinkEvidence(
            appKilledSpans = normalizeSpans(rawAppKilled),
            linkDownSpans = linkDownSpans,
        )
    }

    private fun causeRank(cause: GapCause): Int = when (cause) {
        GapCause.OffWrist -> 1
        GapCause.AppKilled -> 2
        GapCause.PhoneAsleep -> 3
        is GapCause.LinkDown -> 4
        GapCause.Unknown -> 5
    }

    private fun coversSlice(normalizedSpans: List<CensusSpan>, sliceStart: Long, sliceEnd: Long): Boolean {
        for (span in normalizedSpans) {
            if (span.startMs > sliceStart) return false
            if (span.endMs >= sliceEnd) return true
        }
        return false
    }

    private fun firstCoveringLinkDown(
        linkDownSpans: List<LinkDownSpan>,
        sliceStart: Long,
        sliceEnd: Long,
    ): GapCause.LinkDown? {
        for (span in linkDownSpans) {
            if (span.startMs <= sliceStart && span.endMs >= sliceEnd) {
                return span.cause
            }
        }
        return null
    }

    private fun attributeGap(
        gap: RawGap,
        offWristSpans: List<CensusSpan>,
        appKilledSpans: List<CensusSpan>,
        phoneAsleepSpans: List<CensusSpan>,
        linkDownSpans: List<LinkDownSpan>,
    ): HrGap {
        val gStart = gap.startMs
        val gEnd = gap.endMs

        val cuts = ArrayList<Long>(16)
        cuts.add(gStart)
        cuts.add(gEnd)

        fun addSpanCuts(spanStart: Long, spanEnd: Long) {
            if (spanEnd <= gStart || spanStart >= gEnd) return
            if (spanStart > gStart && spanStart < gEnd) cuts.add(spanStart)
            if (spanEnd > gStart && spanEnd < gEnd) cuts.add(spanEnd)
        }

        for (s in offWristSpans) addSpanCuts(s.startMs, s.endMs)
        for (s in appKilledSpans) addSpanCuts(s.startMs, s.endMs)
        for (s in phoneAsleepSpans) addSpanCuts(s.startMs, s.endMs)
        for (s in linkDownSpans) addSpanCuts(s.startMs, s.endMs)

        cuts.sort()
        val uniqueCuts = ArrayList<Long>(cuts.size)
        for (c in cuts) {
            if (uniqueCuts.isEmpty() || uniqueCuts[uniqueCuts.size - 1] != c) {
                uniqueCuts.add(c)
            }
        }

        val segments = ArrayList<GapSegment>(uniqueCuts.size - 1)
        for (k in 0 until uniqueCuts.size - 1) {
            val s = uniqueCuts[k]
            val e = uniqueCuts[k + 1]
            if (e <= s) continue
            val cause: GapCause = when {
                coversSlice(offWristSpans, s, e) -> GapCause.OffWrist
                coversSlice(appKilledSpans, s, e) -> GapCause.AppKilled
                coversSlice(phoneAsleepSpans, s, e) -> GapCause.PhoneAsleep
                else -> firstCoveringLinkDown(linkDownSpans, s, e) ?: GapCause.Unknown
            }
            if (segments.isNotEmpty() && segments[segments.size - 1].cause == cause) {
                val prev = segments[segments.size - 1]
                segments[segments.size - 1] = GapSegment(prev.startMs, e, cause)
            } else {
                segments.add(GapSegment(s, e, cause))
            }
        }

        val durationByCause = LinkedHashMap<GapCause, Long>()
        for (seg in segments) {
            durationByCause[seg.cause] = (durationByCause[seg.cause] ?: 0L) + seg.durationMs
        }
        var bestCause: GapCause = segments[0].cause
        var bestDuration = -1L
        var bestRank = Int.MAX_VALUE
        for ((cause, duration) in durationByCause) {
            val rank = causeRank(cause)
            if (duration > bestDuration || (duration == bestDuration && rank < bestRank)) {
                bestCause = cause
                bestDuration = duration
                bestRank = rank
            }
        }

        return HrGap(
            startMs = gStart,
            endMs = gEnd,
            cause = bestCause,
            segments = segments,
            startObserved = gap.startObserved,
            endObserved = gap.endObserved,
        )
    }
}
