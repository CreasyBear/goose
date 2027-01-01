import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    // #1005 (upstream) landed an IN-MEMORY per-day reuse cache for `analyzeRecent`'s pass-1 loop. This
    // fork skips the same work through the PERSISTED `dayScanFingerprint` / `analysisInputRevision` rows
    // instead (v38-v40; see the skip block in `analyzeRecent`), which survives relaunch and is invalidated
    // by the write-side revision rather than by a session-local key — so the in-memory twin is not carried
    // here. `AnalyzeRecentDayCache` (StrandAnalytics) still ships with upstream's key derivation, unused.

    /// Which `semanticSignature` FIELDS differ between a stored fingerprint and the current pass, as
    /// "key: stored → current" strings. Empty when the two are equal or either side is unparseable.
    ///
    /// D1 named `semanticSignature` as the condition that invalidates all 21 days at once, which is one
    /// question deeper than "the cache missed" but still one short of actionable: the signature folds
    /// twelve values (profile fields, unit toggles, baseline epochs), and knowing WHICH of them moved
    /// between two passes 11 ms apart is the difference between a stale profile write and a genuine
    /// settings change. Pure so the parsing is unit-testable; the format is built right above.
    package nonisolated static func semanticSignatureDiff(stored: String, current: String) -> [String] {
        func fields(_ s: String) -> [String: String] {
            var out: [String: String] = [:]
            for part in s.split(separator: "|") {
                guard let eq = part.firstIndex(of: "=") else { continue }
                out[String(part[part.startIndex..<eq])] = String(part[part.index(after: eq)...])
            }
            return out
        }
        let a = fields(stored), b = fields(current)
        guard !a.isEmpty, !b.isEmpty else { return [] }
        return Set(a.keys).union(b.keys).sorted().compactMap { key in
            let old = a[key] ?? "<absent>", new = b[key] ?? "<absent>"
            return old == new ? nil : "\(key): \(old) → \(new)"
        }
    }

    /// The body mass to score each day with: the wearer's weight AS OF that day, resolved causally from
    /// the weigh-in history, falling back to the current profile value for days no observation reaches.
    ///
    /// Weight used to enter the pass as ONE number applied to the whole window, folded into the
    /// pass-global `semanticSignature`. Two consequences, and the second is why this exists:
    ///
    ///  • Historical calories were rewritten by a future weigh-in. `EnergySeries` had already rejected
    ///    that — "using today's profile weight for history leaks future information backwards and can
    ///    rewrite old calorie totals after a new weigh-in" — and resolves per day. The day scan was the
    ///    last place still doing it the old way.
    ///  • Because the number was pass-global, every Health weigh-in invalidated ALL 21 days at once.
    ///    Measured on a real device: `miss: semanticSignature=21`, with the field diff naming
    ///    `weight: 211.0 → 209.55` — one morning weigh-in, synced from Health, costing a full
    ///    re-derivation of three weeks of sleep staging that weight cannot influence at all. (It reaches
    ///    exactly two persisted values: the day's `activeKcalEst` and the kcal of already-detected
    ///    workouts. Not staging, HRV, Rest, Charge or Effort, and not WHICH workouts are found.)
    ///
    /// `CausalWeightResolver` only ever consults observations at or before the instant asked for, so a
    /// weigh-in today cannot move any earlier day's value — that property is what makes the per-day
    /// signature stable, and it is pinned by test.
    ///
    /// The resolution instant matches `EnergySeries` exactly (day noon + 12 h, i.e. the day's end). Not
    /// cosmetic: a different instant here would score a day against a different weight than the energy
    /// series shows for it, which is the drift this whole change is closing.
    package nonisolated static func weightByDay(days: [String], observations: [CausalWeightObservation],
                                        fallbackKg: Double,
                                        calendar: Calendar = HostTimeZone.calendar()) -> [String: Double] {
        var out: [String: Double] = [:]
        for day in days {
            let resolved = WeightSeries.date(forDay: day).flatMap {
                CausalWeightResolver.weight(at: Int($0.timeIntervalSince1970 + 43_200),
                                            observations: observations, calendar: calendar)
            }
            out[day] = resolved ?? fallbackKg
        }
        return out
    }

    /// The measured nights that a day without one of its own is scored with (`RestingHeartRate`).
    struct NightsAround: Sendable {
        /// The resting rate of every night of the wearer, whichever strap or import it came from.
        private(set) var byDay: [String: Double]
        /// The same without the rows this pass writes itself. A day is never scored with the rate its own row had
        /// before the pass: that night may just have been deleted.
        let elsewhere: [String: Double]

        func rate(for day: String) -> RestingHeartRate? {
            var nights = byDay
            nights[day] = elsewhere[day]
            return RestingHeartRate.forDay(day, nights: nights)
        }

        /// The nights as they stand after these days were scored: what the pass measured, in the place of what it replaces.
        func replacing(_ scored: [DailyMetric]) -> NightsAround {
            var next = self
            for row in scored { next.byDay[row.day] = row.restingHr.flatMap { $0 > 0 ? Double($0) : nil } ?? elsewhere[row.day] }
            return next
        }
    }

    /// What the signature of a day says about its resting rate: nothing when its own night has one (`night`), else the
    /// rate it was scored with. Written from the scored day and compared from the stored one, so both say the same.
    nonisolated static func restingMark(night: Int?, given: Double?) -> String {
        guard night == nil else { return "" }
        return "|restingAround=" + (given.map { "\($0)" } ?? "none")
    }

        typealias ScanBatch = ([DayScan], [String], [String], [(day: String, misses: [String])],
                               (day: String, stored: String, current: String)?, [StoredDays.Kept])

    func scanWindow(store: WhoopStore, host: AnalysisHost, abandon: RescorePassAbandon, maxDays: Int, now: Int,
                    registry: DeviceRegistryStore, regDevices: [PairedDevice], regActiveId: String,
                    ownerFallbackId: String, tzOffset: Int, nowLocalMidnight: Int, scoringVersion: Int,
                    persistedRowsByDay: [String: DailyMetric], storedDays: StoredDays,
                    storedFingerprints: [String: DayScanFingerprint],
                    resolvedTzByDay: [String: Int], affectedUTCInterval: Range<Int>?,
                    semanticSignature: @escaping @Sendable (String, Int, Int, Int) -> String,
                    traitSignature: @escaping @Sendable (String) -> DayScanFingerprint.TraitSignature,
                    reuseAllowed: Bool, publishScanStep: @escaping @Sendable (Int, Int) -> Void,
                    nightInputs: NightScoringInputs) async -> ScanBatch? {
        let computedId = nightInputs.computedId
        return await runUnescalated(priority: .background) {
            var out: [DayScan] = []
            // Days reused from their persisted row (fingerprint matched) — carried out so the main-actor
            // fold can rebuild their pass-2 state, and so the RECONCILIATION below can tell them apart from
            // days this pass actually produced. That distinction is load-bearing: the window-wide cleanups
            // (detected-workout delete, sleep dedup) assume every day in range was re-created by this pass,
            // and a reused day supplies nothing for them to re-insert.
            var reusedDays: [String] = []
            // Days that stay as they are stored, because the readings they were scored from are not here any more.
            var kept: [StoredDays.Kept] = []
            // Days skipped below (too few HR samples) never get a DayScan, so this diagnostic can't ride
            // along on one; carried out alongside `out` and replayed through `host.diagnostic` on the main
            // actor below, same as `rhrLine`/the trace arrays. Mirrors the Kotlin `diag` sink.
            var skippedDayLines: [String] = []
            // D1: per-day reuse-miss reasons, carried out and replayed on the main actor (the sink is
            // main-actor bound), same pattern as `skippedDayLines`. Empty when reuse was not attempted.
            var reuseMissesByDay: [(day: String, misses: [String])] = []
            // Report the exact signatures compared for the first mismatch, including its owner's calibration.
            var firstSemanticMismatch: (day: String, stored: String, current: String)? = nil
            // #938: the WHOOP 4.0 ADC offset is per-device, not per-night. Learn one anchor per owner
            // from the whole scan window and reuse it for every night so cross-night deviations survive.
            let skinAnchorScanFrom = nowLocalMidnight - (maxDays - 1) * 86_400 - StreamReadCap.lookbackSeconds
            let skinAnchorScanTo = nowLocalMidnight + 18 * 3_600
            var skinAnchorByOwner: [String: Double] = [:]
            var paceMark = DispatchTime.now().uptimeNanoseconds
            /// One day: reused when nothing it was scored from has moved, else scanned. `again` is for a day whose
            /// resting rate moved during this pass: it is scanned whatever was decided before. False when a read failed.
            func walk(_ offset: Int, inputs nightInputs: NightScoringInputs, again: Bool = false) async -> Bool {
                // Cooperative hand-off between days (#goal-journey-freeze). Each day below is 10-18 s of
                // uninterrupted array crunching on a library with a deep raw-HR history (~190 k HR +
                // 200 k R-R samples per 54 h night window). `runUnescalated(priority: .background)`
                // keeps that work below interactive UI QoS even though this class is `@MainActor`. Without a
                // suspension point the whole 21-day pass runs as one unbroken block and any view that
                // needs a second layout pass (Goal & Journey does) waits minutes for it. `Task.yield()`
                // costs nothing when the CPU is free and changes NO computed value — the loop body,
                // its inputs and its output are untouched.
                await Task.yield()
                // AI-34 + BIO-3: reuse a historical day's stored capture UTC offset when present in
                // `dayScanFingerprint`, otherwise evaluate the day's own DST rules (`localDay`).
                let (day, dayStart, dayTzOffset) = Self.resolveScanDay(
                    daysBefore: offset,
                    nowLocalMidnight: nowLocalMidnight,
                    nowOffset: tzOffset,
                    resolvedTzByDay: resolvedTzByDay
                )
                // Read a generous window around the night that ends on `day`; the stager finds the span.
                let (from, to) = Self.sleepReadWindow(dayStart: dayStart, nowLocalMidnight: nowLocalMidnight, now: now)

                // I2: pick the single device that owns this day, and read ITS streams below. With one device
                // this resolves to `deviceId` (active strap, has data → priority 0), so nothing changes; with
                // multiple sources the day is scored from exactly one (active strap > other live straps >
                // imports, or a locked override). Falls back to `deviceId` if the registry is unreadable.
                let owner = await Self.resolveDayOwner(day: day, from: from, to: to, store: store,
                                                       devices: regDevices, activeId: regActiveId,
                                                       registry: registry, fallbackDeviceId: ownerFallbackId)
                let skinFamily = Self.skinTempFamily(forOwner: owner, devices: regDevices)
                // A repair/import caller may know the exact UTC span it changed. Preserve all existing
                // reconciliation semantics while avoiding raw-stream reads for days whose read window
                // cannot intersect that span. A missing persisted row still falls through and scans.
                if !again, let affectedUTCInterval,
                   (to < affectedUTCInterval.lowerBound || from >= affectedUTCInterval.upperBound),
                   let row = persistedRowsByDay[day] {
                    // Its Recovery is worked out once more from the nights before it, but only when this recipe scored the day. Any
                    // other day outside the span stays: its readings were gone when its turn came, or its turn is still to come.
                    let signature = storedFingerprints[day]?.semanticSignature
                    if signature?.contains("|recipe=\(AnalysisRecipe.currentVersion)|") == true, signature?.hasSuffix(StoredDays.mark) != true {
                        reusedDays.append(day)
                    } else {
                        kept.append(storedDays.untouched(row, offsetSec: dayTzOffset))
                    }
                    return true
                }

                // WHOOP 4.0 converts ADC values against the owner's worn median over its newest 21 days in the window.
                // A distant insert can change that calibration while this day's revisions stay equal. The offset belongs
                // to the strap, so a longer window takes no more: the history would be read whole, and every length of
                // window would have an offset of its own.
                if skinFamily == .whoop4, skinAnchorByOwner[owner] == nil {
                    let newest = (try? await store.latestHRSampleTs(deviceId: owner)) ?? nil
                    let anchorTo = min(skinAnchorScanTo, (newest ?? skinAnchorScanTo) + 1)
                    let anchorFrom = max(skinAnchorScanFrom, anchorTo - 21 * 86_400 - StreamReadCap.lookbackSeconds)
                    guard let windowSkin = try? await store.skinTempSamples(deviceId: owner, from: anchorFrom,
                                                                            to: anchorTo, limit: Int.max) else { return false }
                    skinAnchorByOwner[owner] = Whoop4SkinTemp.deviceAnchorRaw(windowSkin.map(\.raw)) ?? Whoop4SkinTemp.anchorRaw
                }
                let skinAnchorRaw = skinAnchorByOwner[owner]
                // App writers stamp aux/sleepState inserts and host mutations. The in-window oldest
                // retained R18 row additionally detects contiguous prunes without invalidating other days.
                let vitalsAuxFloor = try? await store.minV18AuxTimestamp(deviceId: owner, from: from, to: to)

                let inputSignature = vitalsAuxFloor.map { floor in
                    semanticSignature(day, dayTzOffset, from, to) + (skinAnchorRaw.map { "|skinAnchor=\($0.bitPattern)" } ?? "")
                        + "|w52Aux=\(floor)"
                }

                // ── The skip. Everything below this point is the expensive part of the pass ──────────
                // One indexed MAX over at most three UTC-day revision rows decides
                // whether the ~950 k-row read + staging that follows can be replaced by the row this day
                // already has. Reuse requires ALL of:
                //   • a stored fingerprint whose inputs match (same owner, same HR count, same newest ts),
                //   • a persisted computed row to rebuild the day's pass-2 state from,
                //   • a non-forced pass (a forced one exists precisely to re-derive).
                // Any miss falls through to the full scan, which is the only safe default: a fingerprint we
                // do not have, or do not trust, must never mean "this day is fine".
                // Probed UNCONDITIONALLY, not just when a stored fingerprint exists: a day that gets
                // scanned has to record what it was scanned FROM, or it could never be skipped later. Two
                // indexed aggregates over an index this read path already walks — the cheapest thing in
                // this loop by orders of magnitude.
                let ownerProbe = try? await store.analysisInputRevision(deviceId: owner, from: from, to: to)
                let computedProbe = try? await store.analysisInputRevision(deviceId: computedId,
                                                                            from: from, to: to)
                let probe: AnalysisInputRevision? = ownerProbe.flatMap { ownerRevision in
                    computedProbe.map { computedRevision in AnalysisInputRevision(
                        inputRevision: max(ownerRevision.inputRevision,
                                           computedRevision.inputRevision),
                        deviceRevision: max(ownerRevision.deviceRevision,
                                            computedRevision.deviceRevision)) }
                }
                // D1: the reuse decision, and WHY. Restructured from one `if` into an explicit branch so
                // every rejected day can name the condition that rejected it. The verdict is unchanged —
                // `inputsMatch` is now literally `reuseMisses(_:).isEmpty`, so the explanation cannot
                // drift from the decision. `reuseMissesByDay` is carried out of this detached loop and
                // replayed through `host.diagnostic` on the main actor, exactly like `skippedDayLines`.
                if reuseAllowed, !again {
                    // The resting rate is not one of the inputs above: a day without a night takes it from the days around. A day that
                    // stays takes nothing any more.
                    let stays = storedFingerprints[day]?.semanticSignature?.hasSuffix(StoredDays.mark) == true
                    let given = nightInputs.nightsAround.rate(for: day)?.bpm
                    let signature = inputSignature.map {
                        $0 + (stays ? StoredDays.mark : Self.restingMark(night: persistedRowsByDay[day]?.restingHr, given: given))
                    }
                    if let probe, let signature, let stored = storedFingerprints[day], let row = persistedRowsByDay[day] {
                        let current = DayScanFingerprint(day: day, ownerId: owner,
                                                         hrCount: 0, hrMaxTs: 0,
                                                         nightlySkinC: nil, traits: traitSignature(day),
                                                         inputRevision: probe.inputRevision,
                                                         deviceRevision: probe.deviceRevision,
                                                         scoringVersion: scoringVersion,
                                                         semanticSignature: signature)
                        let misses = stored.reuseMisses(current)
                        if misses.isEmpty {
                            if stays { kept.append(storedDays.untouched(row, offsetSec: dayTzOffset)) } else { reusedDays.append(day) }
                            return true
                        }
                        if misses.contains(.semanticSignature), firstSemanticMismatch == nil {
                            firstSemanticMismatch = (day: day, stored: stored.semanticSignature ?? "", current: signature)
                        }
                        reuseMissesByDay.append((day: day, misses: misses.map(\.rawValue)))
                    } else {
                        // Not a condition mismatch: there was nothing to compare against. Recorded
                        // separately so it can never be mistaken for a real invalidation.
                        let why = probe == nil ? "noProbe"
                            : (storedFingerprints[day] == nil ? "noStoredFingerprint" : "noPersistedRow")
                        reuseMissesByDay.append((day: day, misses: [why]))
                    }
                }

                guard let hr = try? await store.hrSamples(deviceId: owner, from: from, to: to, limit: Int.max) else { return false }
                /// The day as `StoredDays` judges it. A day that stays is noted with what it was judged by.
                func judged(_ scored: AnalyticsEngine.DayResult?) async throws -> StoredDays.Verdict {
                    var verdict = try await storedDays.judge(day, offsetSec: dayTzOffset, habitualMidsleepSec: nightInputs.habitualMidsleepSec,
                                                             hr: hr, owner: owner, scored: scored, store: store)
                    if let probe, let inputSignature {
                        verdict.stays?.seen = StoredDays.Seen(owner: owner, probe: probe, signature: inputSignature)
                    }
                    return verdict
                }
                guard hr.count >= Self.minHrSamples else {
                    // Need real raw data, not a stray sample. The skipped day gets no DayScan, so its
                    // diagnostic is carried in `skippedDayLines` and replayed through `host.diagnostic`
                    // on the main actor below (upstream #714 fix — a bare `diag()` doesn't exist in Swift).
                    if !again {
                        skippedDayLines.append("sleep day=\(day) SKIPPED hrSamples=\(hr.count) (need ≥\(Self.minHrSamples))")
                        do { if let stays = try await judged(nil).stays { kept.append(stays) } } catch { return false }
                    }
                    return true
                }
                guard var scan = await Self.scanNight(store: store, inputs: nightInputs,
                                                      owner: owner,
                                                      skinFamily: skinFamily, skinAnchorRaw: skinAnchorRaw,
                                                      vitalsAuxFloor: vitalsAuxFloor,
                                                      inputSignature: inputSignature, probe: probe, day: day,
                                                      dayStart: dayStart, dayTzOffset: dayTzOffset, from: from,
                                                      to: to, hr: hr, offset: offset) else { return false }
                let verdict: StoredDays.Verdict
                do { verdict = try await judged(scan.result) } catch { return false }
                scan.lostSleeps = verdict.lost
                if again {
                    out.removeAll { $0.result.daily.day == day }
                    if reusedDays.contains(day) {
                        reusedDays.removeAll { $0 == day }
                        reuseMissesByDay.append((day: day, misses: ["restingAround"]))
                    }
                }
                if let stays = verdict.stays { kept.append(stays) } else { out.append(scan) }
                return true
            }
            for offset in 0..<maxDays {
                // A data delete is waiting for this pass, which will write nothing.
                if abandon.isRaised { break }
                // Published here and not at the end of a day: a day can end early (affected-interval miss, fingerprint
                // reuse, too-few-HR skip), and a step that only fired on the full path would look stalled through a run
                // of reused days — exactly the case where the pass is moving fastest.
                publishScanStep(offset, reusedDays.count)
                if offset > 0 { await host.paceIfBackgrounded(since: &paceMark) }
                guard await walk(offset, inputs: nightInputs) else { return nil }
            }
            // A day without a night of its own rests on the nights around it, and only now are those known: this pass
            // measured some for the first time and found others gone. A day whose rate moved is scored here with the new
            // one. Otherwise it would keep a rate that no night gives any more, and the next pass would do it over.
            var settledInputs = nightInputs
            settledInputs.nightsAround = nightInputs.nightsAround.replacing(out.map(\.result.daily))
            for offset in 0..<maxDays {
                if abandon.isRaised { break }
                let day = Self.resolveScanDay(daysBefore: offset, nowLocalMidnight: nowLocalMidnight, nowOffset: tzOffset,
                                              resolvedTzByDay: resolvedTzByDay).day
                let used: Double?
                if let scan = out.first(where: { $0.result.daily.day == day }) {
                    guard scan.result.daily.restingHr == nil else { continue }
                    used = scan.restingGiven
                } else if reusedDays.contains(day), let row = persistedRowsByDay[day], row.restingHr == nil {
                    used = nightInputs.nightsAround.rate(for: day)?.bpm
                } else {
                    continue
                }
                guard settledInputs.nightsAround.rate(for: day)?.bpm != used else { continue }
                await host.paceIfBackgrounded(since: &paceMark)
                guard await walk(offset, inputs: settledInputs, again: true) else { return nil }
            }
            // Newest first, as the days were walked.
            out.sort { $0.result.daily.day > $1.result.daily.day }
            return (out, skippedDayLines, reusedDays, reuseMissesByDay, firstSemanticMismatch, kept)
        }
    }

    typealias ScoredNight = (daily: DailyMetric, cachedSleep: [CachedSleepSession], nightlySkin: Double?,
                            sessionMotion: [Int: [Double]],
                            sessionSleepState: [Int: [Int]],
                            hrvDiag: String?)

    struct ReplayedNights {
        let scoredNights: [ScoredNight]
        let nightlyHrvByDay: [String: Double?]
        let nightlyRhrByDay: [String: Double?]
        let nightlyRespByDay: [String: Double?]
        let nightlySkinByDay: [String: Double?]
        let readOwnerByDay: [String: (owner: String, hrRows: Int)]
        var resolvedScoreOwnerByDay: [String: String]
        let spo2CandidateByDay: [String: Int]
        let hrvOverCountByDay: [String: Bool]
        let primarySessionRHRByDay: [String: Double]
        let primarySessionRHRCoverageByDay: [String: PrimarySessionRestingHR.Coverage]
        let scannedDays: Set<String>
        let reusedDaySet: Set<String>
        let keptDays: [StoredDays.Kept]
        /// What this pass counted in the nights it scanned.
        let countedNights: [String: NightReadings]
    }

    func replayNights(store: WhoopStore, computedId: String, maxDays: Int, progressStartedAt: Date,
                      scanned: [DayScan], skippedDayLines: [String], reusedDays: [String], keptDays: [StoredDays.Kept],
                      storedFingerprints: [String: DayScanFingerprint], persistedRowsByDay: [String: DailyMetric],
                      reuseMissesByDay: [(day: String, misses: [String])],
                      firstSemanticMismatch: (day: String, stored: String, current: String)?) async -> ReplayedNights? {
        // Keep each night's small result (daily metrics + sessions), NOT the raw streams , every field
        // except recovery is baseline-independent, so pass 2 only re-scores the cheap recovery
        // composite. The hr/rr/resp/gravity arrays go out of scope each iteration (memory stays bounded).
        var scoredNights: [ScoredNight] = []
        // Nightly values harvested in pass 1, keyed by day, to seed the pass-2 baseline.
        var nightlyHrvByDay: [String: Double?] = [:]
        var nightlyRhrByDay: [String: Double?] = [:]
        // On-device RSA respiration + wear-gated skin-temp means (baseline-independent), harvested to
        // seed resp/skin-temp baselines the same way avgHrv seeds the HRV baseline.
        var nightlyRespByDay: [String: Double?] = [:]
        var nightlySkinByDay: [String: Double?] = [:]

        // #714: replay each skipped day's diagnostic now that we're back on the main actor (`host.diagnostic`
        // is MainActor-bound). Always-on , not gated behind a test mode, mirroring the Kotlin `diag` sink.
        for line in skippedDayLines { host.diagnostic(line, domain: nil) }

        // CAPTURE-B (#814/#799): per-day resolved READ owner + that owner's HR-row count, keyed by day, so
        // the second pass (which has the provenance sets) can emit the universal `dayOwner …` line. The
        // owner is the id this day was actually scored/read from; the registry active id is what the WRITE
        // side uses; when they DIVERGE on a day that has data, that's the #814 read/write split made
        // visible in every export.
        var readOwnerByDay: [String: (owner: String, hrRows: Int)] = [:]
        var resolvedScoreOwnerByDay: [String: String] = [:]
        // #103: SpO₂ candidate @82 nightly mean per day, carried from pass 1 for metricSeries persistence.
        var spo2CandidateByDay: [String: Int] = [:]
        // #1118: per-day HRV over-count flag, carried from pass 1 for metricSeries persistence. nil (absent)
        // for a night with no in-sleep R-R; otherwise true/false, so a re-score always overwrites the row.
        var hrvOverCountByDay: [String: Bool] = [:]
        // #1169: primary-session mean RHR shadow metric per day, carried from pass 1 for metricSeries persistence.
        var primarySessionRHRByDay: [String: Double] = [:]
        // #1169: its coverage inputs (valid-sample count + primary-session duration), same lifetime as the mean.
        var primarySessionRHRCoverageByDay: [String: PrimarySessionRestingHR.Coverage] = [:]

        // Back on the main actor: fold the off-actor results into the pass-2 state in the SAME order the
        // loop produced them. Pure assignment / appends , no further store reads , so this is cheap and the
        // main actor was free during the heavy enumeration above.
        for scan in scanned {
            if scan.hrvDiagDeepSweep { currentPassIncrementalStats.hrvDiagDeepSweeps += 1 }
            if scan.hrvDiagFastPathSkipped { currentPassIncrementalStats.hrvDiagFastPathSkips += 1 }
            let res = scan.result
            readOwnerByDay[res.daily.day] = (scan.readOwner, scan.hrRows)
            resolvedScoreOwnerByDay[res.daily.day] = scan.readOwner
            nightlyHrvByDay[res.daily.day] = res.daily.avgHrv
            nightlyRhrByDay[res.daily.day] = res.daily.restingHr.map(Double.init)
            nightlyRespByDay[res.daily.day] = res.daily.respRateBpm
            nightlySkinByDay[res.daily.day] = res.nightlySkinTempC
            // #103: carry the SpO₂ candidate @82 nightly mean into pass 2 for metricSeries persistence.
            // nil when the toggle is OFF or the night had no in-band @82 readings.
            if let cand = scan.spo2Candidate {
                spo2CandidateByDay[res.daily.day] = cand
            }
            // #1118: carry the HRV over-count flag into pass 2 for metricSeries persistence.
            if let oc = scan.hrvOverCounted {
                hrvOverCountByDay[res.daily.day] = oc
            }
            // #1169: carry the primary-session mean RHR shadow metric into pass 2 for persistence.
            if let v = scan.primarySessionRHR {
                primarySessionRHRByDay[res.daily.day] = v
            }
            if let cov = scan.primarySessionRHRCoverage {
                primarySessionRHRCoverageByDay[res.daily.day] = cov
            }
            if let line = scan.rhrLine { host.diagnostic(line, domain: nil) }
            if let line = scan.rhrBinLine { host.diagnostic(line, domain: nil) }
            if let line = scan.respLine { host.diagnostic(line, domain: nil) }
            // Sleep & Rest test mode (E5): replay this day's gate-trace + Rest lines tagged `.sleep` so they
            // land under the profile tag in the export. Empty unless the mode is active.
            for line in scan.sleepTrace { host.diagnostic(line, domain: .sleep) }
            // HRV test mode (#141): replay this day's nightly per-window RMSSD + summary tagged `.hrv`.
            // Empty unless the HRV mode is active, so the default path emits zero `.hrv` lines here.
            for line in scan.hrvTrace { host.diagnostic(line, domain: .hrv) }
            scoredNights.append((daily: res.daily, cachedSleep: res.cachedSleep,
                                 nightlySkin: res.nightlySkinTempC,
                                 sessionMotion: res.sessionMotionByStart,
                                 sessionSleepState: res.sessionSleepStateByStart,
                                 hrvDiag: scan.hrvDiag))
        }

        // The day loop is done; everything below (persist, baseline re-fold, window reconciliation) is
        // real work on a deep library, so the card must not sit at "day 21 of 21" through it.
        analysisProgress = AnalysisProgress(stage: .finishing, completedDays: maxDays,
                                            reusedDays: reusedDays.count, totalDays: maxDays,
                                            startedAt: progressStartedAt, lastStepAt: Date())

        // ── Reused days (#launch-rescore) ────────────────────────────────────────────────────────────
        // A day whose raw inputs have not moved was not re-derived above. It still has to take part in
        // everything that follows, because every later day's baseline folds its night (AI-34) and pass 2
        // re-scores recovery for every day in the window: leaving reused days out would make those baselines
        // — and therefore every score folded off them — depend on which days happened to be skipped, which
        // is the one thing this optimisation must never do.
        //
        // Their state comes from the row they already have. `nightlySkin` comes from the FINGERPRINT, not
        // from the row: `dailyMetric` stores the skin DEVIATION, and the skin baseline folds the nightly
        // MEAN, so the mean is carried in the fingerprint precisely so a reused day re-seeds it identically.
        //
        // `cachedSleep` and the per-session maps are deliberately EMPTY. The persist phase below
        // treats those as "what this pass produced", and a reused day produced nothing — its sleep rows
        // are already stored and must be left exactly where they are. That is also why
        // the reconciliation below is scoped to `scannedDays` rather than the whole window.
        for day in reusedDays {
            guard let row = persistedRowsByDay[day] else { continue }   // preloaded above; belt-and-braces
            let fp = storedFingerprints[day]
            readOwnerByDay[day] = (fp?.ownerId ?? deviceId, 0)
            resolvedScoreOwnerByDay[day] = fp?.ownerId ?? deviceId
            nightlyHrvByDay[day] = row.avgHrv
            nightlyRhrByDay[day] = row.restingHr.map(Double.init)
            nightlyRespByDay[day] = row.respRateBpm
            nightlySkinByDay[day] = fp?.nightlySkinC
            scoredNights.append((daily: row, cachedSleep: [],
                                 nightlySkin: fp?.nightlySkinC,
                                 sessionMotion: [:], sessionSleepState: [:], hrvDiag: nil))
        }
        // A day that stays has a strap, and one whose night was deleted is written without it.
        for kept in keptDays where kept.nightDeleted {
            resolvedScoreOwnerByDay[kept.row.day] = storedFingerprints[kept.row.day]?.ownerId ?? deviceId
        }
        // The days this pass actually re-derived. Every window-wide cleanup below is scoped to these,
        // because each of them deletes-then-reinserts and a reused day has nothing to re-insert.
        let scannedDays = Set(scanned.map { $0.result.daily.day })
        // A killed pass may have replaced rows or sidecars before writing the new fingerprints.
        // Retire old proof first, so even an edit followed by undo cannot revive it.
        let obsolete = scanned.compactMap { scan -> String? in
            let day = scan.result.daily.day
            guard let previous = storedFingerprints[day] else { return nil }
            // A newer monotone raw revision has already invalidated the previous snapshot.
            if let probe = scan.inputProbe,
               previous.inputRevision != probe.inputRevision || previous.deviceRevision != probe.deviceRevision {
                return nil
            }
            return day
        }
        if !obsolete.isEmpty {
            do {
                try await store.deleteDayScanFingerprints(days: Set(obsolete), deviceId: computedId)
            } catch {
                host.diagnostic("score persistence failed", domain: nil)
                return nil
            }
        }
        let reusedDaySet = Set(reusedDays)
        host.diagnostic("re-score: scanned \(scannedDays.count) day(s), reused \(reusedDays.count) "
            + "unchanged day(s) from their stored scores", domain: nil)
        // The energy of these days is owed again: their readings moved, or their sleep and workouts did, which stamp no input
        // revision. The oldest one says from where, and the refresh after the pass goes back to it. A rebuild has a step for the
        // whole energy history, after its last piece.
        if !isRebuildingHistory, let oldest = scannedDays.min(), let midnight = HostTimeZone.startOfDayEpoch(forDayKey: oldest) {
            await repo.noteEnergyInputsRederived(midnight: midnight)
        }

        // D1: WHY each day was re-derived rather than reused. `day-skip` above reports the COUNT, which
        // on a real device was indistinguishable between "the cache is broken" and "a scoring input
        // legitimately moved". Five of the six conditions are pass-global — they pass for every day or
        // fail for every day — so the summary's shape names the cause outright: 20 misses on a
        // pass-global condition is a global invalidation, 1–2 on `inputRevision` is ordinary new data.
        for entry in reuseMissesByDay {
            host.diagnostic("reuse day=\(entry.day) reuse=false miss=\(entry.misses.joined(separator: ","))", domain: nil)
        }
        if !reuseMissesByDay.isEmpty {
            var missCounts: [String: Int] = [:]
            for entry in reuseMissesByDay {
                for miss in entry.misses { missCounts[miss, default: 0] += 1 }
            }
            // Sorted by count then name so two runs of the same shape print identically and a diff of
            // two logs shows what actually moved.
            let breakdown = missCounts.sorted { ($0.value, $1.key) > ($1.value, $0.key) }
                .map { "\($0.key)=\($0.value)" }.joined(separator: " ")
            // `walked` is the whole window; `recomputed` is what actually cost anything. The first
            // draft of this line printed `scanned=` for the re-derived count AND `recomputed=` for the
            // same number, which read as if two different things happened to agree.
            let line = "reuse summary: walked=\(maxDays) reused=\(reusedDays.count) "
                + "recomputed=\(scannedDays.count) | miss: \(breakdown)"
            host.diagnostic(line, domain: nil)
            // The same first-miss diff as the early NSLog above, repeated into the shareable strap log —
            // which the detached loop cannot reach, the sink being main-actor bound. Named with its day,
            // since `weight` makes the signature partly per-day.
            if let firstSemanticMismatch {
                let diff = Self.semanticSignatureDiff(
                    stored: firstSemanticMismatch.stored,
                    current: firstSemanticMismatch.current)
                let detail = diff.isEmpty ? "(no field differs — parse failure?)" : diff.joined(separator: ", ")
                let semanticLine = "reuse semantic diff (first miss, day=\(firstSemanticMismatch.day)): \(detail)"
                host.diagnostic(semanticLine, domain: nil)
            }
        }
        return ReplayedNights(scoredNights: scoredNights, nightlyHrvByDay: nightlyHrvByDay,
                              nightlyRhrByDay: nightlyRhrByDay, nightlyRespByDay: nightlyRespByDay,
                              nightlySkinByDay: nightlySkinByDay, readOwnerByDay: readOwnerByDay,
                              resolvedScoreOwnerByDay: resolvedScoreOwnerByDay,
                              spo2CandidateByDay: spo2CandidateByDay, hrvOverCountByDay: hrvOverCountByDay,
                              primarySessionRHRByDay: primarySessionRHRByDay,
                              primarySessionRHRCoverageByDay: primarySessionRHRCoverageByDay,
                              scannedDays: scannedDays, reusedDaySet: reusedDaySet, keptDays: keptDays,
                              countedNights: Dictionary(scanned.map { ($0.result.daily.day, $0.result.nightReadings) },
                                                        uniquingKeysWith: { _, last in last }))
    }
}
