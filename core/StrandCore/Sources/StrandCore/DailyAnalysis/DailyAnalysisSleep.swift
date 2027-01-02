import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// #299: the edited / hand-logged sleep rows that belong to `day` — the ones whose edits may be folded
    /// into THAT day's sleep total. An edit belongs to the day its night ENDS on (`dayString(endTs)`),
    /// matching AnalyticsEngine's end-day session bucket; `endTs` is stable under a bedtime edit (only the
    /// onset moves). Scoping this per day is the fix: the edit set was built window-wide and
    /// `sleepEditedDaily` folds any row that isn't a twin of a day's detected sessions in as a "manual"
    /// block, so one edit / nap leaked its total onto EVERY night. Byte-identical twin of Android
    /// `DailyAnalysis.editedRowsForDay`.
    package static func editedRowsForDay(_ editedRows: [CachedSleepSession], day: String,
                                 tzOffsetSeconds: Int) -> [CachedSleepSession] {
        editedRows.filter { AnalyticsEngine.dayString($0.endTs, offsetSec: tzOffsetSeconds) == day }
    }
    /// Override a day's detected sleep aggregates with the user's hand-corrected window when one of the
    /// night's blocks was edited. Substitutes each edited block (matched by its stable startTs) for its
    /// detected twin and recomputes totalSleep / efficiency / stage minutes from the reshaped stages, so
    /// the Rest composite and recovery score the corrected sleep , not the auto-detected window. No edit
    /// touching the night → the detected daily is returned unchanged. (#318)
    func sleepEditedDaily(_ daily: DailyMetric, detected: [CachedSleepSession],
                                 editsByStart: [Int: CachedSleepSession],
                                 habitualMidsleepSec: Int?, unread: [Range<Int>] = []) -> DailyMetric {
        guard !editsByStart.isEmpty else { return daily }
        let detectedTuples = detected.map { (startTs: $0.startTs, stagesJSON: $0.stagesJSON) }
        let editedStages = editsByStart.mapValues { $0.stagesJSON }
        // A hand-logged nap is a userEdited row with NO detected twin , it would never be
        // visited by the substitution pass, so its minutes were dropped from the day's Rest
        // total. Pass those twinless rows through the union channel so they fold in. (#518/#508)
        let detectedStarts = Set(detected.map { $0.startTs })
        let manualTuples = editsByStart
            .filter { !detectedStarts.contains($0.key) }
            .map { (startTs: $0.key, stagesJSON: $0.value.stagesJSON) }
        // #525/#547: supply each block's EFFECTIVE onset (audit finding C / #8) keyed by its stable
        // detected startTs, plus the device tz offset + learned habitual midsleep, so the edited recompute
        // picks the SAME MAIN NIGHT the Sleep tab shows. The onset must be the user-CORRECTED bedtime
        // (`startTsAdjusted ?? startTs`) when a block was edited, NOT the immutable detected start , a
        // bedtime edit crossing the overnight boundary would otherwise let the seam and the Sleep tab pick
        // different blocks. For a detected block the effective onset is its edited twin's effectiveStartTs
        // (an edit moves the onset) when edited, else the detected block's own effectiveStartTs; for a
        // twinless manual block it's that row's effectiveStartTs. Without these the seam falls back to the
        // legacy SUM and an overnight+nap day would re-include the nap in the headline total.
        var onsetByStart: [Int: Int] = [:]
        for d in detected {
            onsetByStart[d.startTs] = editsByStart[d.startTs]?.effectiveStartTs ?? d.effectiveStartTs
        }
        for (start, edit) in editsByStart where !detectedStarts.contains(start) {
            onsetByStart[start] = edit.effectiveStartTs
        }
        var endByStart = Dictionary(detected.map { ($0.startTs, $0.endTs) }, uniquingKeysWith: { first, _ in first })
        for (start, edit) in editsByStart { endByStart[start] = edit.endTs }
        guard let r = SleepStageTotals.dailyAggregateHonoringEdits(detected: detectedTuples,
                                                                   edited: editedStages,
                                                                   manual: manualTuples,
                                                                   onsetByStart: onsetByStart,
                                                                   offsetSec: Self.utcOffset(forDayKey: daily.day),
                                                                   habitualMidsleepSec: habitualMidsleepSec,
                                                                   endByStart: endByStart, unread: unread),
              r.editApplied else { return daily }
        let agg = r.sleep
        return daily.with(totalSleepMin: agg.totalSleepMin, efficiency: agg.efficiency,
                          deepMin: agg.deepMin, remMin: agg.remMin, lightMin: agg.lightMin)
    }
    /// The user's habitual midsleep (local time-of-day seconds), or nil under `habitualMinDays` of
    /// history (cold-start). Reads the stored sleep sessions (imported + computed) over the window, makes
    /// one `HistoryBlock` per session , start/end are the EFFECTIVE (edited) bounds so a corrected bedtime
    /// is learned, dayKey is the LOCAL calendar day of the midpoint , and defers to
    /// `SleepStageTotals.habitualMidsleepSec`, which keeps the longest block per day (naps drop out). The
    /// imported + computed sets can overlap; both are unioned and the learner de-dupes per day by length.
    /// (#547) Mirrors the Android `computeHabitualSleep`.
    /// CONSUME (#531 / H8): the prior pass's persisted v18 BAND sleep_state for sessions overlapping
    /// `[from, to]`, expanded to timestamped `(ts, state)` samples on the 30 s epoch grid, for the H7
    /// morning-stillness guard's re-onset confirmation. Reads the computed sessions in the window, then each
    /// one's persisted per-epoch sleep_state (NULL when never banded , first pass / imported night), and maps
    /// epoch `i` to `startTs + i*30`. Empty when nothing is banded yet, so the guard simply falls back to the
    /// HR bar. Honest: only real banded states are surfaced, never a fabricated reading. The grid here mirrors
    /// `SleepStager`'s 30 s epoch grid, so an epoch's timestamp lands inside the candidate run it scores.
    /// `nonisolated static` (FIX 1): touches only the `store` actor + value params, so the off-main scan
    /// loop calls it without hopping back to the main actor each iteration. Logic identical.
    package nonisolated static func bandSleepStateSamples(computedId: String, from: Int, to: Int,
                                                  store: WhoopStore) async throws -> [(ts: Int, state: Int)] {
        let epochS = 30
        // #899: collapse overlapping timebase-shifted duplicates BEFORE consuming band state. A stale
        // re-banked copy of the night would otherwise feed "asleep" epochs at the OLD times into the H7
        // re-onset guard, letting the stale block keep confirming itself. Read-side only (no bank-recency
        // witness here); the store itself is healed post-upsert in analyzeRecent.
        let sessions = SleepSessionDedup.dedupe(
            try await store.sleepSessions(deviceId: computedId, from: from, to: to, limit: 4000)).kept
        // One range read of the window's banked band state, keyed by startTs, instead of a single-row SELECT
        // per kept session. We still expand ONLY the kept (deduped) sessions, in order, so the output is
        // identical to the old per-session loop — just without the N round-trips.
        let stateByStart = try await store.sessionSleepStates(deviceId: computedId, from: from, to: to)
        var samples: [(ts: Int, state: Int)] = []
        for s in sessions {
            guard let states = stateByStart[s.startTs], !states.isEmpty else { continue }
            for (i, st) in states.enumerated() {
                samples.append((ts: s.startTs + i * epochS, state: st))
            }
        }
        return samples
    }

    /// Habitual midsleep (local seconds) AND the hours asleep of each night before (chronological) from the stored
    /// sessions. One read serves both the main-night midsleep learner (#547), which takes the longest block of each
    /// LOCAL day, and the personal sleep need and regularity of `analyzeDay` (Wave 0 · SL1/T1). For those a night is
    /// all its parts, on the day it ended, with the sleep that was staged in it. A night of which nobody knows how
    /// much was slept is not among them. Throws when a source could not be read: a person without nights has the
    /// population's need, and a failed read must not look like one.
    ///
    /// Only sessions that ended before `finishedBefore` (the pass's local midnight) are learned from. Tonight's
    /// session is re-banked by every sync while it is still growing, and each time it moved the learned
    /// consistency and midsleep, so every pass through a morning found the day-cache signature changed and
    /// re-scored all 21 nights from scratch. On a backgrounded phone that turned a seconds-long pass into
    /// hours (a field log: 8 813 s and 2 345 s, back to back). A night still being slept is not a habit yet;
    /// it joins the history the day after, once, when the window rolls anyway.
    ///
    /// Internal rather than private only so a test can drive the `finishedBefore` cutoff directly.
    ///
    /// AI-34: the nights reach back `nightsLookbackDays` before `windowStart` (the per-night need reads the
    /// `Rest.needWindowDays` before each night), while the midsleep learner keeps reading only
    /// `[windowStart, windowEnd]`, so the learned bedtime and the main-night pick are unchanged.
    package static func computeHabitualSleep(
        store: WhoopStore, deviceIds: [String],
        windowStart: Int, windowEnd: Int, finishedBefore: Int, offsetSec: Int,
        nightsLookbackDays: Int = 0, dismissedSleep: [Range<Int>] = []
    ) async throws -> (midsleepSec: Int?, nights: [AnalyticsEngine.Rest.Night]) {
        let readStart = windowStart - max(0, nightsLookbackDays) * 86_400
        var stored: [CachedSleepSession] = []
        for id in deviceIds {
            stored += try await store.sleepSessions(deviceId: id, from: readStart, to: windowEnd, limit: 4000)
        }
        // #899: collapse overlapping timebase-shifted duplicates BEFORE the learner sees the history.
        // A stale re-banked copy of a night lands on a DIFFERENT day key, so the per-day longest-block
        // de-dup below never caught it and the learned midsleep drifted toward the stale timing, which
        // then steered the main-night pick (day assignment) to the stale block. The same collapse also
        // covers an imported night and its computed twin (the longest capture wins, exactly what the
        // per-day length rule chose anyway).
        let eligible = stored.filter { row in
            row.endTs < finishedBefore && !dismissedSleep.contains {
                row.effectiveStartTs < $0.upperBound && $0.lowerBound < row.endTs
            }
        }
        let merged = SleepSessionDedup.dedupe(eligible).kept
        let blocks = merged.compactMap { s -> SleepStageTotals.HistoryBlock? in
            let start = s.effectiveStartTs, end = s.endTs
            // The learner reads its own window only; the earlier sessions serve the nights alone.
            guard end > start, s.startTs >= windowStart else { return nil }   // the store's own `from` predicate
            return SleepStageTotals.HistoryBlock(start: start, end: end,
                                                 dayKey: AnalyticsEngine.dayString(start + (end - start) / 2, offsetSec: offsetSec))
        }
        let midsleep = SleepStageTotals.habitualMidsleepSec(blocks, offsetSec: offsetSec)

        // The longest night of each day, its parts together. When nobody knows how much was slept in it, the day has none: a
        // shorter sleep of that day does not stand in.
        let parts = merged.filter { $0.endTs > $0.effectiveStartTs && !SleepNight.isBinaryNap($0) }
        var longestByDay: [String: (span: Int, hours: Double?)] = [:]
        for night in SleepStageTotals.bridgedNightGroups(
            parts.map { SleepStageTotals.NightBlock(start: $0.effectiveStartTs, end: $0.endTs) }, offsetSec: offsetSec) {
            let group = night.indices.map { parts[$0] }, hours = group.compactMap(Self.hoursAsleep)
            guard let start = group.map(\.effectiveStartTs).min(), let end = group.map(\.endTs).max() else { continue }
            let day = AnalyticsEngine.dayString(end, offsetSec: offsetSec)
            guard end - start > (longestByDay[day]?.span ?? 0) else { continue }
            longestByDay[day] = (end - start, hours.count == group.count ? hours.reduce(0, +) : nil)
        }
        // Chronological (day-key string sort == date order) so a recent-window suffix is well-defined.
        let nights = longestByDay.keys.sorted().compactMap { day in
            (longestByDay[day]?.hours).map { AnalyticsEngine.Rest.Night(day: day, tstHours: $0) }
        }
        return (midsleep, nights)
    }

    /// The hours asleep in one block: those of its stages. An import without stages gives them by its efficiency. Nil when neither
    /// is there, or when the strap read nothing.
    nonisolated static func hoursAsleep(_ s: CachedSleepSession) -> Double? {
        if let staged = SleepStageTotals.minutes(
            fromStagesJSON: SleepStageTotals.clampStagesToOnset(s.stagesJSON, onsetSec: s.effectiveStartTs)) {
            return staged.asleep > 0 ? staged.asleep / 60 : nil
        }
        return s.efficiency.flatMap { 0 < $0 && $0 <= 1 ? Double(s.endTs - s.effectiveStartTs) / 3600 * $0 : nil }
    }
    nonisolated static func ownedSessions(_ rows: [CachedSleepSession], defaultOwner: String) -> [CachedSleepSession] {
        rows.map { row in
            guard row.deviceId == nil else { return row }
            return CachedSleepSession(startTs: row.startTs, endTs: row.endTs, efficiency: row.efficiency,
                                      restingHr: row.restingHr, avgHrv: row.avgHrv, stagesJSON: row.stagesJSON,
                                      userEdited: row.userEdited, startTsAdjusted: row.startTsAdjusted,
                                      stagingSparse: row.stagingSparse, deviceId: defaultOwner)
        }
    }
}
