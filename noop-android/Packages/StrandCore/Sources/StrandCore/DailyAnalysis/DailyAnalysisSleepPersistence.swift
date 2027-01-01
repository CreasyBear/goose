import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    func persistAndHealSleep(store: WhoopStore, settings: AnalysisSettings, computedId: String, now: Int,
                             maxDays: Int, windowStart: Int, sleepInputs: SleepAnalysisInputs,
                             scoredNights: [ScoredNight], regDevices: [PairedDevice],
                             resolvedTzByDay: [String: Int], scanned: [DayScan], scannedDays: Set<String>,
                             cachedSleep: [CachedSleepSession], sleepSidecarsByStart: [Int: String],
                             editedRows: [CachedSleepSession], markPostLoopPhase: (String) -> Void) async -> Bool? {
        let cachedSleepKept: [CachedSleepSession]
        do {
            cachedSleepKept = try await store.withSleepUndoRead { ctx in
                try Self.sleepsToStore(cachedSleep, setByWearer: editedRows, owner: computedId, ctx: ctx)
            }
            if cachedSleepKept.count < cachedSleep.count {
                host.diagnostic("Sleep: \(cachedSleep.count - cachedSleepKept.count) found again where the wearer "
                    + "corrected the night; the corrected one stands", domain: nil)
            }
            if !cachedSleepKept.isEmpty {
                _ = try await store.upsertSleepSessions(cachedSleepKept, deviceId: computedId)
            }
            var wakeDays: [String: Range<Int>] = [:]
            for scan in scanned where scan.vitalsShadow != nil {
                let day = scan.result.daily.day
                if let bounds = Self.civilDayBounds(forDayKey: day, offsetSec: resolvedTzByDay[day]) {
                    wakeDays[day] = bounds
                }
            }
            try await store.reconcileDetectedSleepWithContext(
                deviceId: computedId,
                wakeDays: wakeDays,
                keeping: scanned.reduce(into: Set(cachedSleepKept.map(\.startTs))) {
                    $0.formUnion($1.lostSleeps)
                },
                dismissed: sleepInputs.dismissals,
                takenBack: { try sleepInputs.takenBack($0) }
            )
        } catch {
            host.diagnostic("score persistence failed", domain: nil)
            host.diagnostic("re-score: sleep persistence failed; history repair remains pending", domain: nil)
            unfinishedPasses += 1
            return nil
        }
        // ── Persist per-epoch motion (H8) beside each kept session's stagesJSON ──────────────────────────
        // The sleepSession rows exist now (just upserted), so the targeted motion UPDATE lands. Persist ONLY
        // for the sessions actually kept (not edited/dismissed), keyed by the detected start `analyzeDay`
        // returned. A session whose gravity wouldn't grid was omitted from the map and is left as NULL , an
        // absent motion series stays absent, never a fabricated zero array.
        let keptStarts = Set(cachedSleepKept.map { $0.startTs })
        var motionByStart: [Int: [Double]] = [:]
        for night in scoredNights {
            for (start, motion) in night.sessionMotion where keptStarts.contains(start) {
                motionByStart[start] = motion
            }
        }
        for (start, motion) in motionByStart {
            _ = try? await store.persistSessionMotion(deviceId: computedId, sessionStart: start, motionEpochs: motion)
        }
        // Always-on, rare-event evidence: a kept session that staged but got NO per-epoch motion shows
        // "No movement detail" on the Sleep tab, and nothing in a report said why. States only what this
        // pass observed (the engine's motion grid came back empty for that window) plus the two settings a
        // reporter might suspect, and attributes no cause. Silent when every kept session has motion, and once
        // per session per launch, so a re-score every few minutes does not repeat it.
        let motionAwareWakeOn = settings.motionAwareWake
        for session in cachedSleepKept where motionByStart[session.startTs] == nil
            && loggedMissingMotionStarts.insert(session.startTs).inserted {
            let sparse = session.stagingSparse.map { $0 ? "yes" : "no" } ?? "unknown"
            host.diagnostic("sleep motion: none persisted for session start=\(session.startTs) "
                + "dur=\((session.endTs - session.startTs) / 60)m (motion grid empty for its window) "
                + "sparse=\(sparse) motionAwareWake=\(motionAwareWakeOn ? "on" : "off")", domain: nil)
        }
        // ── Persist per-epoch BAND sleep_state (#175) beside each kept session's stagesJSON ──────────────
        // This is the source `sessionSleepStateJSON` lacked (v7.7.0 finding: the write path had no producer
        // because the raw stream was dropped at extraction). Now analyzeDay grids the RAW `sleepStateSample`
        // stream per session; persist it here so the NEXT pass's `bandSleepStateSamples` read (the H7 confirm)
        // and the display can see the strap's OWN scored band. ONLY for kept (not edited/dismissed) sessions;
        // a session with no band samples was omitted (no key) and stays NULL — an absent signal stays absent.
        var sleepStateByStart: [Int: [Int]] = [:]
        for night in scoredNights {
            for (start, states) in night.sessionSleepState where keptStarts.contains(start) {
                sleepStateByStart[start] = states
            }
        }
        for (start, states) in sleepStateByStart {
            _ = try? await store.persistSessionSleepState(deviceId: computedId, sessionStart: start, states: states)
        }
        // W5.3 (#67): Persist Lane B capped 120-night RLE epoch sidecars + Lane C global metadata in coreHostState.
        if !sleepSidecarsByStart.isEmpty {
            let updates = sleepSidecarsByStart.filter { keptStarts.contains($0.key) }
            do {
                try await store.persistSleepEpochSidecarsTransaction(
                    computedId: computedId,
                    updates: updates,
                    maxCount: SleepProvenanceConstants.sidecarMaxCount
                )
            } catch {
                host.diagnostic("score persistence failed", domain: nil)
                unfinishedPasses += 1
                return nil
            }
        }
        if store.coreHostStateString(forKey: "sleep.provenance.schema") != "\(SleepProvenanceConstants.schemaVersion)" {
            store.setCoreHostState("\(SleepProvenanceConstants.schemaVersion)", forKey: "sleep.provenance.schema")
        }
        if store.coreHostStateString(forKey: "sleep.engine.active") != "\(SleepProvenanceConstants.activeEngine)" {
            store.setCoreHostState("\(SleepProvenanceConstants.activeEngine)", forKey: "sleep.engine.active")
        }
        if store.coreHostStateString(forKey: "sleep.method.active") != settings.sleepStagerMethod.rawValue {
            store.setCoreHostState(settings.sleepStagerMethod.rawValue, forKey: "sleep.method.active")
        }
        markPostLoopPhase("sleepWrite")
        // ── Overlap-aware banked-sleep heal (#899) ────────────────────────────────────────────────────
        // An unstable strap clock re-banks the SAME night under a shifted timebase, so successive passes
        // detect it at shifted bounds and the upsert above lands a SECOND row beside the stale one (the
        // (deviceId, startTs) key differs, and sleep has no delete-reinsert reconcile like dailyMetric /
        // workout). Collapse the window's stored sessions with the overlap rule, treating the rows THIS
        // pass just banked as the bank-recency witness (the strap's current timebase), and delete the
        // stale copies. Scoped to sessions whose wake day lies inside the [oldestDay, newestDay] daily
        // reconcile window: exactly the days this pass re-scored/evicted, so a session row is never
        // deleted out from under a daily row the pass did not refresh. Edited rows are never dropped.
        // #1248: heal EVERY device that banks sleep in this window, not just `computedId`. A live source
        // (an Oura ring) banks its OWN hypnogram under its device id; a night re-banked there accumulates
        // overlapping copies the computedId-only heal never saw — and, worse, those un-healed ring rows are
        // re-read as `providedSleep` and re-detected every pass, so one night ballooned to 14 rows / 9
        // "naps". Dedup each device's rows AMONG THEMSELVES and delete stale copies under that SAME id
        // (never across ids, so a survivor is never orphaned under an id the day-owner read skips).
        // `freshStarts` (this pass's computed bank witness) is handed ONLY to the computedId sweep; every
        // other id falls back to longest-wins, the read-side dedup's own default. It used to be passed to
        // every id on the claim that it "only matches the computedId rows" — false on an Oura day, where the
        // pass's sessions ARE the ring's `providedSleep` rows with `startTs` copied verbatim. The ring row
        // the pass had READ was then ranked "fresh" in the ring's own sweep and outranked every fuller
        // re-serve the ring banked while the pass was in flight (hours, when iOS suspends the app between
        // the read and this heal): on 09-19/20 the heal deleted the 598-min full night one second after it
        // landed and kept the 337-min row read at 04:14, so the day ended at 04:48 instead of 08:21.
        // `SleepSessionDedup.healWitness` is the one shared rule (twin of Kotlin's). Sorted for a
        // deterministic order.
        let healDeviceIds = Self.healDeviceIds(computedId: computedId, registeredIds: regDevices.map { $0.id })
        // Compact shape of a row for the #1284 heal log — the two measures that adjudicate WHICH copy is
        // fuller (stage-segment count + decoded JSON length), in the SAME format as the dup-gen diagnostic
        // (`dupGenShape`) so the two lines parse identically. Window + shape counts only, never stage content
        // or vitals; the strap log stays local and is shared only when the user exports it (as dup-gen does).
        func sleepShape(_ s: CachedSleepSession) -> String {
            let json = s.stagesJSON ?? ""
            let segs = json.components(separatedBy: "\"stage\"").count - 1
            return "[\(s.startTs) -> \(s.endTs)] min=\((s.endTs - s.effectiveStartTs) / 60) segs=\(segs) json=\(json.utf8.count)"
        }
        var healDropped: [CachedSleepSession] = []
        for healId in healDeviceIds {
            let witness = SleepSessionDedup.healWitness(for: healId, computedId: computedId, keptStarts: keptStarts)
            let sweep: (kept: [CachedSleepSession], dropped: [CachedSleepSession])
            do {
                sweep = try await store.healSleepOverlaps(deviceId: healId, from: windowStart, to: now,
                    scannedDays: scannedDays, wakeDay: { StoreReader.sleepEndDayKey($0) }, freshStarts: witness)
            } catch {
                host.diagnostic("score persistence failed", domain: nil)
                host.diagnostic("re-score: sleep overlap repair remains pending", domain: nil)
                unfinishedPasses += 1
                return nil
            }
            for stale in sweep.dropped {
                // #1284: log which copy was dropped and which survived, so the corpus can confirm the heal
                // keeps the fuller / end-correct row (the survivor the collapse resolved this stale into).
                if let survivor = sweep.kept.first(where: { SleepSessionDedup.isDuplicate($0, stale) }) {
                    host.diagnostic("Dedup(#1284): dropped \(sleepShape(stale)) kept \(sleepShape(survivor)) - heal", domain: nil)
                }
            }
            healDropped.append(contentsOf: sweep.dropped)
        }
        // #1284: log the sweep ALWAYS, even at zero removals — a heal that collapsed rows was previously
        // silent (the line below only fired on a non-empty drop), so from the strap log alone it was
        // indistinguishable from never having run. Counts only, no PII.
        host.diagnostic("Dedup(#899): swept \(healDeviceIds.count) device id(s), removed "
            + "\(healDropped.count) overlapping duplicate session(s).", domain: nil)
        if !healDropped.isEmpty {
            host.diagnostic("Dedup(#899): removed \(healDropped.count) overlapping duplicate sleep "
                + "session(s) re-banked under a shifted strap timebase; re-scoring the affected days.", domain: nil)
            // Re-score against the cleaned store via the existing #899-A re-arm: the days scored THIS
            // pass consumed the read-side deduped view, but that view had no bank-recency witness (the
            // fresh detections weren't banked yet), so its survivor can differ from the heal's. One
            // forced re-pass reconciles them. HARD-BOUNDED: if the re-pass's own heal drops rows
            // again (detection oscillating under its own feedback), it does NOT re-arm a second time,
            // matching the Android one-re-pass bound; the budget restores once a pass heals nothing.
            if !healRearmedThisCycle {
                healRearmedThisCycle = true
                enqueueFollowup(maxDays: maxDays, reason: .semanticChange)
            }
        } else {
            healRearmedThisCycle = false
        }
        return !healDropped.isEmpty
    }

    /// The found sleeps that are stored. One that is a night the wearer corrected, found again, is not: its onset drifts
    /// as more data arrives, so it would stand beside the corrected night as a second one (#318). What the night was
    /// before the correction is kept (`SleepEditBase`), and undoing the edit brings it back. Beside a sleep the wearer
    /// added, every found sleep is stored.
    nonisolated static func sleepsToStore(_ found: [CachedSleepSession], setByWearer: [CachedSleepSession], owner: String,
                                          ctx: WhoopStore.SleepUndoReadContext) throws -> [CachedSleepSession] {
        let corrected = try setByWearer.filter { !$0.isAddedByHand }.flatMap { row -> [CachedSleepSession] in
            let before: SleepEditBase?
            do { before = try SleepEditBase.kept(ctx, row: row, owner: row.deviceId ?? owner) }
            catch SleepWriteRefusal.originalUnreadable { before = nil }
            guard let before else { return [row] }
            // Hours the wearer took off the night are still that night when the strap finds it again.
            return [row, CachedSleepSession(startTs: before.start, endTs: before.end, efficiency: row.efficiency,
                                            restingHr: row.restingHr, avgHrv: row.avgHrv,
                                            stagesJSON: before.stages ?? row.stagesJSON, userEdited: true)]
        }
        // The key of a row is its start, and an added sleep keeps its own.
        let taken = Set(setByWearer.filter { $0.isAddedByHand && ($0.deviceId ?? owner) == owner }.map(\.startTs))
        return found.filter { sleep in
            !corrected.contains { $0.startTs == sleep.startTs || SleepSessionDedup.isDuplicate($0, sleep) }
        }.map { sleep in
            var start = sleep.startTs
            while taken.contains(start) { start += 1 }
            guard start != sleep.startTs else { return sleep }
            return CachedSleepSession(startTs: start, endTs: sleep.endTs, efficiency: sleep.efficiency,
                                      restingHr: sleep.restingHr, avgHrv: sleep.avgHrv, stagesJSON: sleep.stagesJSON,
                                      userEdited: sleep.userEdited, startTsAdjusted: sleep.startTsAdjusted,
                                      stagingSparse: sleep.stagingSparse, deviceId: sleep.deviceId)
        }
    }

    /// #1248: the device ids the banked-sleep heal (#899) must sweep — the computed-scores id AND every
    /// registered device id. A live source (an Oura ring) banks its OWN hypnogram under its OWN device id,
    /// so a computedId-only heal never sees (or collapses) those rows, and they are re-read as
    /// `providedSleep` and re-detected every pass — one night ballooned to 14 stored rows / 9 phantom
    /// "naps". The de-duplicated union, sorted for a deterministic sweep order. Pure so it's unit-tested
    /// directly; byte-identical to the Android `healDeviceIds`.
    package nonisolated static func healDeviceIds(computedId: String, registeredIds: [String]) -> [String] {
        Set([computedId] + registeredIds).sorted()
    }
}
