import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

@MainActor
private var activeRebuildPublicationContexts: [ObjectIdentifier: DailyAnalysis.RebuildPublicationContext] = [:]

extension DailyAnalysis {
    struct RebuildPublicationContext: Sendable {
        let target: Int
        let today: String
        let zone: TimeZone
        let daysTotal: Int
    }

    enum RebuildDayPublicationKind: Int, Sendable {
        case scoredOrKept = 1
        case skippedNoRow = 2
        case foldedImport = 3
    }

    nonisolated static let dayPublishedCursorPrefix = "noopai:dayPublished:"

    nonisolated static func dayPublishedCursorName(computedId: String, day: String) -> String {
        "\(dayPublishedCursorPrefix)\(computedId):\(day)"
    }

    nonisolated static func encodeDayPublicationValue(
        recipe: Int,
        kind: RebuildDayPublicationKind,
        inputRevision: Int
    ) -> Int {
        let clampedRev = min(max(inputRevision, 0), 999_999_999)
        return (recipe * 10 + kind.rawValue) * 1_000_000_000 + clampedRev
    }

    nonisolated static func decodeDayPublicationValue(
        _ value: Int
    ) -> (recipe: Int, kind: RebuildDayPublicationKind, inputRevision: Int)? {
        guard value > 0 else { return nil }
        let header = value / 1_000_000_000
        let rev = value % 1_000_000_000
        guard let kind = RebuildDayPublicationKind(rawValue: header % 10) else { return nil }
        let recipe = header / 10
        guard recipe > 0 else { return nil }
        return (recipe, kind, rev)
    }

    nonisolated static func verifiedContiguousRebuildDays(
        in store: WhoopStore,
        computedId: String? = nil,
        preferredComputedId: String? = nil,
        target: Int,
        today: String,
        maxDays: Int
    ) async throws -> Int {
        guard maxDays > 0 else { return 0 }
        return try await store.verifiedContiguousRebuildDaysSnapshot(
            dayPublishedCursorPrefix: dayPublishedCursorPrefix,
            computedId: computedId,
            preferredComputedId: preferredComputedId,
            resolveComputedIdForActive: { active in
                StoreReader.resolveSourceIDs(
                    for: .computed, activeDeviceId: active, registeredWhoopIds: []
                ).first?.value
            },
            target: target,
            today: today,
            maxDays: maxDays,
            oldestCandidate: HealthspanWindow.dayKey(today, plus: -(maxDays - 1)),
            dayAtOffset: { offset in HealthspanWindow.dayKey(today, plus: -offset) },
            decodePublication: { raw in
                decodeDayPublicationValue(raw).map { ($0.recipe, $0.kind.rawValue, $0.inputRevision) }
            }
        )
    }

    var activeRebuildPublicationContext: RebuildPublicationContext? {
        get { activeRebuildPublicationContexts[ObjectIdentifier(self)] }
        set { activeRebuildPublicationContexts[ObjectIdentifier(self)] = newValue }
    }

    /// Works the stored scores out again when they were made by an older recipe, and writes the recipe down.
    ///
    /// `CoreAnalysis.runWithOutcome` calls it after every pass, so no phone can forget it. With `budgetSeconds`
    /// or `until` (one shared monotonic `ProcessInfo.processInfo.systemUptime` deadline) it does a slice: at least
    /// one piece of work, then as many as fit, and leaves the rest owed. Every piece is written down when
    /// it is done, so a phone that stops the app in the middle loses that piece only. The answer is true when nothing is
    /// owed any more.
    @discardableResult
    package func prepareAnalysisRecipe(budgetSeconds: TimeInterval = .infinity,
                                      until deadline: TimeInterval? = nil) async -> Bool {
        if Task.isCancelled {
            analysisMaintenancePhase = .paused
            return false
        }
        if let analysisMaintenanceTask { return await analysisMaintenanceTask.value }
        guard let store = await repo.storeHandle() else { return false }
        let monotonicDeadline = deadline ?? (budgetSeconds.isFinite
            ? ProcessInfo.processInfo.systemUptime + max(0, budgetSeconds)
            : .infinity)
        analysisMaintenancePhase = .checking
        do {
            try Task.checkCancellation()
            // Stored-value migration for recipe v8. Its own cursor is committed only after the row keys
            // and projections succeed in one transaction, so an interrupted launch retries safely.
            _ = try await store.migrateLegacyPercentLabMarkerKeys()
            try Task.checkCancellation()
            let stored = try await AnalysisRecipe.anchoredVersion(store)
            analysisRecipeVersion = stored
            guard case .migrate(let from, let to) = AnalysisRecipe.decision(storedVersion: stored) else {
                analysisMaintenancePhase = .idle
                return true
            }
            return await runRebuildTask(store: store, from: from, to: to, until: monotonicDeadline)
        } catch is CancellationError {
            analysisMaintenancePhase = .paused
            return false
        } catch {
            analysisMaintenancePhase = .failed(error.localizedDescription)
            host.diagnostic("rebuild: not started, \(error.localizedDescription)", domain: nil)
            return false
        }
    }

    private func runRebuildTask(store: WhoopStore, from: Int, to: Int, until deadline: TimeInterval) async -> Bool {
        analysisMaintenancePhase = .migrating(from: from, to: to)
        let task = Task { @MainActor [weak self] in
            guard let self else { return false }
            do {
                try await self.runRebuild(store: store, from: from, to: to, until: deadline)
            } catch is RebuildPaused {
                self.analysisMaintenancePhase = .paused
                return false
            } catch {
                // Why it stopped goes to the log and stays with the phase; what is left stays owed.
                let why = error is CancellationError ? "stopped" : (error as? RebuildUnfinished)?.why ?? error.localizedDescription
                self.host.diagnostic("rebuild \(AnalysisRecipe.label(to)): still owed, \(why)", domain: nil)
                self.analysisMaintenancePhase = .failed(why)
                return false
            }
            let finished = Date()
            self.host.store(finished.timeIntervalSince1970, forKey: Self.analysisLastRunKey)
            self.analysisMaintenancePhase = .completed(finished)
            return true
        }
        analysisMaintenanceTask = task
        let ok = await withTaskCancellationHandler { await task.value } onCancel: { task.cancel() }
        analysisMaintenanceTask = nil
        return ok
    }

    /// A rebuild step that ended without finishing its work; the step stays owed.
    private struct RebuildUnfinished: Error { let why: String }
    /// The time of this slice is up; the rest stays owed.
    private struct RebuildPaused: Error {}

    /// The one migration (`AnalysisRecipe.RebuildStep`): resumes at the first step the rebuild cursor still
    /// owes for `to`, records each finished step, and moves the recipe cursor only after the last one.
    ///
    /// Each step and the whole run leave a cost line in the log (wall time, process CPU, battery), always on: a
    /// rebuild runs once per recipe, and its cost on a phone is what decides whether a release can carry it.
    private func runRebuild(store: WhoopStore, from: Int, to: Int, until deadline: TimeInterval) async throws {
        let sessionNow = Date()
        let sessionZone = HostTimeZone.resolvedTimeZone(at: sessionNow)
        let sessionToday = StoreReader.localDayKey(sessionNow, timeZone: sessionZone)
        let first = AnalysisRecipe.firstOwedStep(target: to,
                                                 storedPosition: try await store.cursor(AnalysisRecipe.rebuildCursor))
        let label = AnalysisRecipe.label(to)
        let earliestRawDay = try await store.earliestHeartRateSampleTs()
            .map { StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval($0)), timeZone: sessionZone) }
        let days = AnalysisRecipe.rebuildDays(earliestRawDay: earliestRawDay, today: sessionToday)
        let startReading = host.costReading()
        let startUptime = ProcessInfo.processInfo.systemUptime
        let start = first.map { $0 == .legacyRepairs ? "start" : "resume at \($0)" } ?? "every step done"
        host.diagnostic("rebuild \(label): \(start) from "
            + "\(AnalysisRecipe.label(from)), \(days) days, raw from \(earliestRawDay ?? "none")"
            + Self.batteryText(startReading.batteryPercent), domain: nil)
        for step in AnalysisRecipe.RebuildStep.allCases where step.rawValue >= first?.rawValue ?? Int.max {
            try Task.checkCancellation()
            // The first step of a slice always runs, so a rebuild moves on however short the slices are.
            if step != first, ProcessInfo.processInfo.systemUptime >= deadline { throw RebuildPaused() }
            let stepReading = host.costReading()
            let stepUptime = ProcessInfo.processInfo.systemUptime
            try await runRebuildStep(step, store: store, from: from, to: to,
                                     sessionNow: sessionNow, sessionToday: sessionToday, sessionZone: sessionZone,
                                     until: deadline)
            // A step cut short by cancellation may have returned early; it stays owed.
            try Task.checkCancellation()
            try await store.setCursor(AnalysisRecipe.rebuildCursor,
                                      AnalysisRecipe.rebuildPosition(target: to, after: step))
            host.diagnostic("rebuild \(label): \(step) done, "
                + Self.costText(since: stepReading, uptime: stepUptime, now: host.costReading()), domain: nil)
        }
        try Task.checkCancellation()
        try await store.setCursor(AnalysisRecipe.cursor, to)
        analysisRecipeVersion = to
        let endReading = host.costReading()
        host.diagnostic("rebuild \(label): finished, " + Self.costText(since: startReading, uptime: startUptime,
                                                                      now: endReading)
            + Self.batteryText(startReading.batteryPercent, endReading.batteryPercent), domain: nil)
    }

    /// "412 s, cpu 380 s": wall time since `uptime` and process CPU between two readings (CPU left out when
    /// either reading has none).
    nonisolated static func costText(since start: (cpuSeconds: Double?, batteryPercent: Int?), uptime: TimeInterval,
                                     now: (cpuSeconds: Double?, batteryPercent: Int?)) -> String {
        let wall = Int((ProcessInfo.processInfo.systemUptime - uptime).rounded())
        guard let a = start.cpuSeconds, let b = now.cpuSeconds else { return "\(wall) s" }
        return "\(wall) s, cpu \(Int((b - a).rounded())) s"
    }

    /// ", battery 80 %" or ", battery 80 % to 71 %"; empty without a reading.
    nonisolated static func batteryText(_ start: Int?, _ end: Int? = nil) -> String {
        guard let start else { return "" }
        guard let end else { return ", battery \(start) %" }
        return ", battery \(start) % to \(end) %"
    }

    /// Every day with raw heart rate scored again where its signature moved, the rest reused: for a choice that
    /// changes only some days, such as the strength share of Effort (#2438). Paced like any pass.
    package func reanalyzeHistoryReusingUnchangedDays(allowDayReuse: Bool = true,
                                                     triggerLabel: String = "strength-effort") async {
        guard let store = await repo.storeHandle() else { return }
        let earliestRawDay: String?
        do {
            earliestRawDay = try await store.earliestHeartRateSampleTs()
                .map { StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval($0))) }
        } catch {
            // Not knowing how far back the history goes is not a history of 21 days: no pass runs, and what called for
            // this one stays owed.
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return
        }
        let days = AnalysisRecipe.rebuildDays(earliestRawDay: earliestRawDay, today: StoreReader.localDayKey(Date()))
        await analyzeRecent(maxDays: days, force: true, allowDayReuse: allowDayReuse, reason: .semanticChange,
                            triggerLabel: triggerLabel)
    }

    private func runRebuildStep(_ step: AnalysisRecipe.RebuildStep, store: WhoopStore, from: Int, to: Int,
                                sessionNow: Date, sessionToday: String, sessionZone: TimeZone,
                                until deadline: TimeInterval) async throws {
        let now = sessionNow
        let today = sessionToday
        let earliestRawDay = try await store.earliestHeartRateSampleTs()
            .map { StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval($0)), timeZone: sessionZone) }
        let days = AnalysisRecipe.rebuildDays(earliestRawDay: earliestRawDay, today: today)
        let firstDay = earliestRawDay ?? today
        let endTs = Int(now.timeIntervalSince1970) + 86_400
        switch step {
        case .legacyRepairs:
            for repair in AnalysisRecipe.legacyRepairs(from: from) {
                switch repair {
                case .healthProjections:
                    var batches = 0
                    while try await store.repairHealthProjectionsV1() == false {
                        batches += 1
                        try Task.checkCancellation()
                        if batches > 0, ProcessInfo.processInfo.systemUptime >= deadline { throw RebuildPaused() }
                    }
                }
            }
        case .healthspanReset:
            try await Self.deleteHealthspanWeeks(store: store, deviceId: deviceId)
        case .workoutPeaks:
            let wearer = StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
            let strapId = wearer.sourceIDs(for: .raw).first?.value ?? deviceId
            let computedId = wearer.sourceIDs(for: .computed).first?.value ?? (strapId + "-noop")
            try await bankWorkoutPeaks(store: store, strapId: strapId, computedId: computedId,
                                       fromDay: firstDay, toDay: today,
                                       tzOffset: sessionZone.secondsFromGMT(for: now))
            try await store.clearRebuildDayPublications(
                cursorPrefix: "\(Self.dayPublishedCursorPrefix)\(computedId):"
            )
        case .dailyHistory:
            try await runDailyHistoryPass(days: days, target: to, today: today, zone: sessionZone, until: deadline)
        case .weeklyScores:
            try await rebuildWeeklyScores(store: store, firstDay: firstDay, today: today)
        case .stressProxy:
            try await rebuildStressProxy(store: store, today: today)
        case .rhythmDays:
            let wearer = StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
            let strapId = wearer.sourceIDs(for: .raw).first?.value ?? deviceId
            let computedId = wearer.sourceIDs(for: .computed).first?.value ?? (strapId + "-noop")
            let tzOffset = sessionZone.secondsFromGMT(for: now)
            // How far the rhythm is ahead of an age says nothing without that age. The hours stay, so that the days are
            // scored again once there is one.
            if profile.age <= 0 {
                for id in wearer.sourceIDs(for: .computed) {
                    for key in [Self.rhythmAdvanceKey, Self.rhythmSDKey] {
                        _ = try await store.deleteMetricSeries(deviceId: id.value, key: key)
                    }
                }
            }
            for point in try await store.metricSeries(deviceId: computedId, key: Self.rhythmHoursKey,
                                                      from: "0000-01-01", to: today) {
                try Task.checkCancellation()
                try await Self.runRhythmAgePass(store: store, strapId: strapId, computedId: computedId,
                                            age: profile.age, sex: profile.sex, day: point.day,
                                            tzOffset: tzOffset, force: true)
            }
        case .workoutHeartRate:
            try Task.checkCancellation()
            _ = try await repo.fillAppleWorkoutHeartRate(from: 0, to: endTs)
            try Task.checkCancellation()
            try await WorkoutHeartRateFills.withdrawTooLittle(
                reader: StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds))
            try Task.checkCancellation()
            _ = try await repo.fillRecordedWorkoutHeartRate(from: 0, to: endTs)
        case .cardioLoad:
            try Task.checkCancellation()
            await repo.recomputeCardioLoadHistory()
            try Task.checkCancellation()
        case .energyHistory:
            try Task.checkCancellation()
            guard await repo.refreshWhoopEnergyModel(days: days, profile: profile.analyticsProfile()) else {
                throw RebuildUnfinished(why: "the energy history could not be refreshed")
            }
            try Task.checkCancellation()
        case .workoutEnergy:
            try Task.checkCancellation()
            guard try await repo.workOutStoredEnergyAgain(target: to, until: deadline) else { throw RebuildPaused() }
        case .publish:
            try Task.checkCancellation()
            await repo.refresh(days: 120)
            try Task.checkCancellation()
        }
    }

    /// Days a piece of the daily step adds. On a phone a day with much raw data takes 10 to 18 seconds.
    nonisolated static let rebuildChunkDays = 7

    /// The rebuild's daily step: every day scored again, and done only once the queue has drained.
    ///
    /// It goes back from today: the standard 21 days, then a week at a time. A pass writes its days at the end, so one
    /// pass over a year had to be done over whenever the phone stopped the app. Each piece is a pass over the history up
    /// to there that reads the raw data of its own days only. It works out the Charge of every newer day once more from
    /// the nights before it, so the last piece leaves the whole history as one pass would.
    ///
    /// A pass that heals duplicate sleep sessions queues one forced re-pass over the same window. The later
    /// steps read its result, so the step waits for it. Checking for a queued request after `analyzeRecent`
    /// returned never saw it: the queue resumes a pass's waiters and takes the next request in the same
    /// synchronous stretch, so by the time this ran the re-pass was already running, nothing was queued, and
    /// the later steps ran beside it. A pass that gave up without scoring leaves the step owed.
    private struct VerifiedRebuildResumePlan: Sendable {
        let contiguousDone: Int
        let pendingFullScanOffsets: Set<Int>
        let invalidatedPriorCommit: Bool
    }

    /// Reconciles committed `(computedId, day)` publication records against current raw/device/sleep-edit inputs,
    /// ignoring any stale count-only `rebuildDaysCursor`. Whenever an already-published day was mutated during a
    /// restart, deletes its stale fingerprint/publication record and invalidates its newer Charge descendants
    /// (`0 ..< mutatedOffset`) so both the mutated day and every Charge descendant converge to an uninterrupted pass.
    private func verifyAndReconcileRebuildResume(
        store: WhoopStore,
        computedId: String,
        ownerFallbackId: String,
        target: Int,
        today: String,
        zone: TimeZone,
        days: Int
    ) async throws -> VerifiedRebuildResumePlan {
        guard days > 0 else {
            return VerifiedRebuildResumePlan(contiguousDone: 0, pendingFullScanOffsets: [], invalidatedPriorCommit: false)
        }
        let nowEpoch = Int(Date().timeIntervalSince1970)
        let tzOffset = zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(nowEpoch)))
        let nowLocalMidnight = Self.civilDayBounds(forDayKey: today, timeZone: zone)?.lowerBound
            ?? Self.midnightLocal(nowEpoch, offsetSec: tzOffset)
        let oldestDay = HealthspanWindow.dayKey(today, plus: -(days - 1))
        let preloadFrom = HealthspanWindow.dayKey(oldestDay, plus: -1)
        let preloadTo = HealthspanWindow.dayKey(today, plus: 1)

        let registry = store.deviceRegistry
        let regDevices = try registry.all()
        let regActiveId = try registry.activeDeviceId() ?? ownerFallbackId
        let sleepInputs = try await SleepAnalysisInputs.read(
            store: store,
            deviceIds: [deviceId] + repo.sleepAnalysisDeviceIds,
            from: nowLocalMidnight - (days + 3) * 86_400,
            to: nowEpoch + 86_400,
            settingsDismissals: repo.dismissedSleepWindows()
        )
        let storedFingerprints = try await store.dayScanFingerprints(
            deviceId: computedId, from: preloadFrom, to: preloadTo
        )
        let persistedRows = try await store.dailyMetrics(
            deviceId: computedId, from: preloadFrom, to: preloadTo
        )
        let persistedByDay = Dictionary(persistedRows.map { ($0.day, $0) }, uniquingKeysWith: { _, b in b })
        let resolvedTzByDay: [String: Int] = storedFingerprints.reduce(into: [:]) { out, entry in
            if let recorded = Self.recordedTzOffset(fromSemanticSignature: entry.value.semanticSignature) {
                out[entry.key] = recorded
            }
        }

        let prefix = "\(Self.dayPublishedCursorPrefix)\(computedId):"
        let cursorRows = try await store.cursorRows(withPrefix: prefix)
        var publishedByDay: [String: (kind: RebuildDayPublicationKind, inputRevision: Int)] = [:]
        for r in cursorRows {
            guard r.name.hasPrefix(prefix),
                  let decoded = Self.decodeDayPublicationValue(r.value),
                  decoded.recipe == target else { continue }
            publishedByDay[String(r.name.dropFirst(prefix.count))] = (decoded.kind, decoded.inputRevision)
        }

        var dirtyMutatedOffsets: [Int] = []
        var pendingFullOffsets: Set<Int> = []
        let recipeTag = "|recipe=\(target)|"

        for offset in 0..<days {
            let resolved = Self.resolveScanDay(
                daysBefore: offset,
                nowLocalMidnight: nowLocalMidnight,
                nowOffset: tzOffset,
                resolvedTzByDay: resolvedTzByDay
            )
            let day = resolved.day
            let (from, to) = Self.sleepReadWindow(
                dayStart: resolved.dayStart,
                nowLocalMidnight: nowLocalMidnight,
                now: nowEpoch
            )
            let owner = await Self.resolveDayOwner(
                day: day, from: from, to: to, store: store,
                devices: regDevices, activeId: regActiveId,
                registry: registry, fallbackDeviceId: ownerFallbackId
            )
            let ownerProbe = try await store.analysisInputRevision(deviceId: owner, from: from, to: to)
            let computedProbe = try await store.analysisInputRevision(deviceId: computedId, from: from, to: to)
            let currentInputRev = max(ownerProbe.inputRevision, computedProbe.inputRevision)
            let currentDeviceRev = max(ownerProbe.deviceRevision, computedProbe.deviceRevision)
            let sleepSigTag = "|sleepEdits=\(sleepInputs.signature(day: day, from: from, to: to))|"

            if let pub = publishedByDay[day] {
                var stillValid = false
                switch pub.kind {
                case .scoredOrKept:
                    if persistedByDay[day] != nil,
                       let fp = storedFingerprints[day],
                       fp.ownerId == owner,
                       fp.inputRevision == currentInputRev,
                       fp.deviceRevision == currentDeviceRev,
                       let sig = fp.semanticSignature,
                       sig.contains(recipeTag),
                       (sig + "|").contains(sleepSigTag) {
                        stillValid = true
                    }
                case .foldedImport:
                    stillValid = persistedByDay[day] != nil
                case .skippedNoRow:
                    stillValid = persistedByDay[day] == nil && pub.inputRevision == currentInputRev
                }
                if !stillValid {
                    dirtyMutatedOffsets.append(offset)
                    pendingFullOffsets.insert(offset)
                }
                continue
            }

            if let fp = storedFingerprints[day],
               persistedByDay[day] != nil,
               fp.ownerId == owner,
               fp.inputRevision == currentInputRev,
               fp.deviceRevision == currentDeviceRev,
               let sig = fp.semanticSignature,
               sig.contains(recipeTag),
               (sig + "|").contains(sleepSigTag) {
                continue
            }

            let enoughHr = try await store.hrSamples(
                deviceId: owner, from: from, to: to, limit: Self.minHrSamples
            )
            if enoughHr.count >= Self.minHrSamples || persistedByDay[day] != nil {
                pendingFullOffsets.insert(offset)
            }
        }

        var invalidatedPriorCommit = false
        if let maxMutatedOffset = dirtyMutatedOffsets.max() {
            invalidatedPriorCommit = true
            let dirtyDays = Set(dirtyMutatedOffsets.map { offset in
                Self.resolveScanDay(
                    daysBefore: offset, nowLocalMidnight: nowLocalMidnight,
                    nowOffset: tzOffset, resolvedTzByDay: resolvedTzByDay
                ).day
            })
            let invalidatedCursorNames = (0...maxMutatedOffset).map { offset in
                let day = Self.resolveScanDay(
                    daysBefore: offset, nowLocalMidnight: nowLocalMidnight,
                    nowOffset: tzOffset, resolvedTzByDay: resolvedTzByDay
                ).day
                return Self.dayPublishedCursorName(computedId: computedId, day: day)
            }
            try await store.invalidateDirtyRebuildDaysTransaction(
                computedId: computedId,
                dirtyDays: dirtyDays,
                invalidatedCursorNames: invalidatedCursorNames,
                dayPublishedCursorPrefix: Self.dayPublishedCursorPrefix,
                target: target,
                today: today,
                maxDays: days,
                oldestCandidate: oldestDay,
                dayAtOffset: { offset in HealthspanWindow.dayKey(today, plus: -offset) },
                decodePublication: { raw in
                    Self.decodeDayPublicationValue(raw).map { ($0.recipe, $0.kind.rawValue, $0.inputRevision) }
                },
                rebuildDaysCursor: AnalysisRecipe.rebuildDaysCursor,
                rebuiltPositionForCount: { count in
                    AnalysisRecipe.rebuiltDaysPosition(target: target, days: count)
                }
            )
        }

        let verifiedDone = try await store.recordVerifiedRebuildDaysTransaction(
            computedId: computedId,
            dayPublishedCursorPrefix: Self.dayPublishedCursorPrefix,
            target: target,
            today: today,
            maxDays: days,
            oldestCandidate: oldestDay,
            dayAtOffset: { offset in HealthspanWindow.dayKey(today, plus: -offset) },
            decodePublication: { raw in
                Self.decodeDayPublicationValue(raw).map { ($0.recipe, $0.kind.rawValue, $0.inputRevision) }
            },
            rebuildDaysCursor: AnalysisRecipe.rebuildDaysCursor,
            rebuiltPositionForCount: { count in
                AnalysisRecipe.rebuiltDaysPosition(target: target, days: count)
            }
        )
        return VerifiedRebuildResumePlan(
            contiguousDone: verifiedDone,
            pendingFullScanOffsets: pendingFullOffsets,
            invalidatedPriorCommit: invalidatedPriorCommit
        )
    }

    func runDailyHistoryPass(days: Int, target: Int = AnalysisRecipe.currentVersion,
                             today capturedToday: String? = nil,
                             zone capturedZone: TimeZone? = nil,
                             until deadline: TimeInterval = .infinity) async throws {
        guard let store = await repo.storeHandle() else { throw RebuildUnfinished(why: "no store") }
        let now = Date()
        let sessionZone = capturedZone ?? HostTimeZone.resolvedTimeZone(at: now)
        let sessionToday = capturedToday ?? StoreReader.localDayKey(now, timeZone: sessionZone)
        let wearer = StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
        let ownerFallbackId = wearer.sourceIDs(for: .raw).first?.value ?? deviceId
        let computedId = wearer.sourceIDs(for: .computed).first?.value ?? (ownerFallbackId + "-noop")

        isRebuildingHistory = true
        activeRebuildPublicationContext = RebuildPublicationContext(
            target: target, today: sessionToday, zone: sessionZone, daysTotal: days
        )
        defer {
            activeRebuildPublicationContext = nil
            isRebuildingHistory = false
        }

        let plan = try await verifyAndReconcileRebuildResume(
            store: store,
            computedId: computedId,
            ownerFallbackId: ownerFallbackId,
            target: target,
            today: sessionToday,
            zone: sessionZone,
            days: days
        )
        var done = plan.contiguousDone
        guard done < days else { return }

        var dirtyPrefixNeedsRefold = plan.invalidatedPriorCommit
        var didWorkInSlice = false
        var observedDayCount = 0
        var predictedDayCost: TimeInterval = 0

        repeat {
            try Task.checkCancellation()
            // Retain 21 then +7 as maximum scan windows.
            let windowCap = min(days, done < 21 ? 21 : done + Self.rebuildChunkDays)
            let pendingInWindow = plan.pendingFullScanOffsets
                .filter { $0 >= done && $0 < windowCap }
                .sorted()

            if pendingInWindow.isEmpty {
                if didWorkInSlice, ProcessInfo.processInfo.systemUptime >= deadline {
                    throw RebuildPaused()
                }
                try Task.checkCancellation()
                let unfinishedBefore = unfinishedPasses
                let span = dirtyPrefixNeedsRefold
                    ? nil
                    : Self.readSpan(from: windowCap - 1, to: done, today: sessionToday, zone: sessionZone)
                await analyzeRecent(
                    maxDays: windowCap,
                    force: true,
                    allowDayReuse: true,
                    reason: .semanticChange,
                    affectedUTCInterval: span,
                    triggerLabel: "rebuild"
                )
                await waitForAnalysisQueueToDrain()
                try Task.checkCancellation()
                if unfinishedPasses != unfinishedBefore {
                    throw RebuildUnfinished(why: "a pass over \(windowCap) days gave up")
                }
                dirtyPrefixNeedsRefold = false
                didWorkInSlice = true
                let verified = try await Self.verifiedContiguousRebuildDays(
                    in: store, computedId: computedId, target: target, today: sessionToday, maxDays: days
                )
                guard verified >= windowCap else {
                    throw RebuildUnfinished(why: "verified commits reached \(verified) of \(windowCap) days")
                }
                done = verified
                host.diagnostic("rebuild \(AnalysisRecipe.label(target)): \(done) of \(days) days", domain: nil)
                if done < days, ProcessInfo.processInfo.systemUptime >= deadline {
                    throw RebuildPaused()
                }
                continue
            }

            for pendingOffset in pendingInWindow {
                try Task.checkCancellation()
                if didWorkInSlice, deadline.isFinite {
                    let remaining = deadline - ProcessInfo.processInfo.systemUptime
                    let publicationReserve = min(2.0, predictedDayCost * 0.10)
                    if remaining <= 0 || remaining < predictedDayCost + publicationReserve {
                        throw RebuildPaused()
                    }
                }
                let dayDispatchUptime = ProcessInfo.processInfo.systemUptime
                let targetMaxDays = pendingOffset + 1
                let unfinishedBefore = unfinishedPasses
                let span = dirtyPrefixNeedsRefold
                    ? nil
                    : Self.readSpan(from: pendingOffset, to: done, today: sessionToday, zone: sessionZone)
                await analyzeRecent(
                    maxDays: targetMaxDays,
                    force: true,
                    allowDayReuse: true,
                    reason: .semanticChange,
                    affectedUTCInterval: span,
                    triggerLabel: "rebuild"
                )
                await waitForAnalysisQueueToDrain()
                try Task.checkCancellation()
                if unfinishedPasses != unfinishedBefore {
                    throw RebuildUnfinished(why: "a pass over \(targetMaxDays) days gave up")
                }
                let elapsedDay = max(0, ProcessInfo.processInfo.systemUptime - dayDispatchUptime)
                observedDayCount += 1
                predictedDayCost = observedDayCount == 1
                    ? elapsedDay
                    : (0.5 * predictedDayCost + 0.5 * elapsedDay)
                dirtyPrefixNeedsRefold = false
                didWorkInSlice = true
                let verified = try await Self.verifiedContiguousRebuildDays(
                    in: store, computedId: computedId, target: target, today: sessionToday, maxDays: days
                )
                guard verified >= targetMaxDays else {
                    throw RebuildUnfinished(why: "verified commits reached \(verified) of \(targetMaxDays) days")
                }
                done = verified
            }

            if done < windowCap {
                try Task.checkCancellation()
                if didWorkInSlice, ProcessInfo.processInfo.systemUptime >= deadline {
                    throw RebuildPaused()
                }
                let unfinishedBefore = unfinishedPasses
                let span = Self.readSpan(from: windowCap - 1, to: done, today: sessionToday, zone: sessionZone)
                await analyzeRecent(
                    maxDays: windowCap,
                    force: true,
                    allowDayReuse: true,
                    reason: .semanticChange,
                    affectedUTCInterval: span,
                    triggerLabel: "rebuild"
                )
                await waitForAnalysisQueueToDrain()
                try Task.checkCancellation()
                if unfinishedPasses != unfinishedBefore {
                    throw RebuildUnfinished(why: "a pass over \(windowCap) days gave up")
                }
                let verified = try await Self.verifiedContiguousRebuildDays(
                    in: store, computedId: computedId, target: target, today: sessionToday, maxDays: days
                )
                guard verified >= windowCap else {
                    throw RebuildUnfinished(why: "verified commits reached \(verified) of \(windowCap) days")
                }
                done = verified
            }

            host.diagnostic("rebuild \(AnalysisRecipe.label(target)): \(done) of \(days) days", domain: nil)
            if done < days, ProcessInfo.processInfo.systemUptime >= deadline {
                throw RebuildPaused()
            }
        } while done < days
    }

    /// The time that only the days from `oldest` to `newest` days ago read (`sleepReadWindow`): a day reads from 30 hours
    /// before it begins. nil for a piece that begins today, which is about its whole window.
    package nonisolated static func readSpan(from oldest: Int, to newest: Int, today: String, zone: TimeZone) -> Range<Int>? {
        guard newest > 0, oldest >= newest,
              let first = civilDayBounds(forDayKey: HealthspanWindow.dayKey(today, plus: -oldest), timeZone: zone)?.lowerBound,
              let after = civilDayBounds(forDayKey: HealthspanWindow.dayKey(today, plus: 1 - newest), timeZone: zone)?.lowerBound
        else { return nil }
        return (first - StreamReadCap.lookbackSeconds)..<(after - StreamReadCap.lookbackSeconds)
    }

    nonisolated static func readSpan(from oldest: Int, to newest: Int) -> Range<Int>? {
        let now = Date()
        let zone = HostTimeZone.resolvedTimeZone(at: now)
        let today = StoreReader.localDayKey(now, timeZone: zone)
        return readSpan(from: oldest, to: newest, today: today, zone: zone)
    }

    /// Writes the Saturday-keyed weekly scores for every week from the one holding `firstDay` through the
    /// current one, from the stored daily rows. A past week is keyed by its Saturday and reads the days
    /// through the Friday after it, which is what the last pass of that week saw; the current week reads
    /// through today, as the daily pass does.
    private func rebuildWeeklyScores(store: WhoopStore, firstDay: String, today: String) async throws {
        let wearer = StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
        let computedId = wearer.sourceIDs(for: .computed).first?.value ?? (deviceId + "-noop")
        // Without an age no week can have a Body Age, so the ones stored rest on an age nobody entered. All of them
        // go, also those older than the raw heart rate, which the loop below does not reach.
        if profile.age <= 0 {
            for id in wearer.sourceIDs(for: .computed) {
                for key in Self.vitalityKeys { _ = try await store.deleteMetricSeries(deviceId: id.value, key: key) }
            }
        }
        let readFrom = WeeklyDigestEngine.addDays(firstDay, -7)
        let computed = try await wearer.unionComputedDailyMetricsChecked(from: readFrom, to: today)
        var gateByDay: [String: DailyMetric] = [:]
        for row in await repo.dailyMetrics(fromDay: readFrom, toDay: today) { gateByDay[row.day] = row }
        for row in computed { gateByDay[row.day] = row }
        let gate = gateByDay.values.sorted { $0.day < $1.day }
        var saturdays: [String] = []
        var next = Self.saturdayKey(onOrBefore: firstDay)
        while next <= Self.saturdayKey(onOrBefore: today) {
            saturdays.append(next)
            next = WeeklyDigestEngine.addDays(next, 7)
        }
        let maxHR = try await maxHeartRates(on: saturdays.map { min(WeeklyDigestEngine.addDays($0, 6), today) },
                                            wearer: wearer)
        for saturday in saturdays {
            try Task.checkCancellation()
            let through = min(WeeklyDigestEngine.addDays(saturday, 6), today)
            let gate7 = Array(gate.filter { $0.day <= through }.suffix(7))
            let faPts = Self.fitnessAgeRows(
                gateDays: gate7, age: profile.age, sex: profile.sex, waistCm: profile.waistCm,
                heightCm: profile.heightCm, weightKg: profile.weightKg, computedId: computedId, satKey: saturday,
                maxHR: maxHR[through]?.bpm)
            try await Self.storeWeek(faPts, keys: Self.fitnessAgeKeys, satKey: saturday,
                                     provenance: Self.vo2MaxProvenance(points: faPts, waistCm: profile.waistCm),
                                     store: store, computedId: computedId)
            try await Self.storeVitality(last7: Array(computed.filter { $0.day <= through }.suffix(7)),
                                         age: profile.age, satKey: saturday, store: store, computedId: computedId)
        }
    }

    /// The maximum heart rate that was in force on each of `days`, resolved as the daily pass does it: the setting of
    /// that day, else the level measured on the days before it, else the age.
    private func maxHeartRates(on days: [String], wearer: StoreReader) async throws
        -> [String: MaxHeartRate.Resolved] {
        guard let last = days.max() else { return [:] }
        let journal = try await wearer.computedSeriesChecked(key: Self.hrmaxEffectiveKey, from: "0000-01-01", to: last)
            .map { (day: $0.day, value: Int($0.value.rounded())) }
        let peaks = try await wearer.computedSeriesChecked(key: Self.workoutPeakKey, from: "0000-01-01", to: last)
        let overrides = Self.hrmaxByDay(days: days, journal: journal, fallback: profile.hrMaxOverride)
        let measured = MaxHeartRate.measuredLevels(
            days: days, peaks: Dictionary(peaks.map { ($0.day, $0.value) }, uniquingKeysWith: { _, last in last }),
            age: Double(profile.age))
        return days.reduce(into: [:]) { out, day in
            out[day] = MaxHeartRate.resolve(overrideBpm: overrides[day] ?? profile.hrMaxOverride, age: Double(profile.age),
                                            measured: measured[day]?.bpm)
        }
    }

    /// Recomputes NOOP's own stress proxy rows over the whole daily history (`StressMath.proxyRebuild`):
    /// imported days keep their value, every other day takes the current reading or loses a stale one.
    private func rebuildStressProxy(store: WhoopStore, today: String) async throws {
        let computed = try await StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
            .unionComputedDailyMetricsChecked(from: "0000-01-01", to: today)
        var byDay: [String: DailyMetric] = [:]
        for row in await repo.dailyMetrics(fromDay: "0000-01-01", toDay: today) { byDay[row.day] = row }
        for row in computed { byDay[row.day] = row }
        let days = byDay.values.sorted { $0.day < $1.day }
        guard let first = days.first?.day else { return }
        let existing = Dictionary(
            try await store.metricSeries(deviceId: MetricResolver.whoopSource, key: "stress", from: first, to: today)
                .map { ($0.day, $0.value) }, uniquingKeysWith: { _, b in b })
        let imported = Set(try await store.dailyMetrics(deviceId: MetricResolver.whoopSource, from: first, to: today)
            .map(\.day))
        let cut = host.analysisSettings().stressCut
        let rebuild = await Task.detached(priority: .utility) {
            StressMath.proxyRebuild(days: days, cut: cut, existing: existing, importedDays: imported)
        }.value
        if !rebuild.upserts.isEmpty {
            _ = try await store.upsertMetricSeries(rebuild.upserts, deviceId: MetricResolver.whoopSource)
        }
        for day in rebuild.deletions {
            _ = try await store.deleteMetricSeriesPoint(deviceId: MetricResolver.whoopSource, day: day, key: "stress")
        }
    }


    /// UserDefaults flag guarding the one-shot #547 implausible-timestamp DB heal (below). Set once the
    /// heal completes so it never re-runs.
    package static let timestampHealFlagKey = "intelligence.timestampHeal.v547.done"

    /// #547 RE-POLLUTION re-arm: a one-shot heal isn't enough when a strap with a WANDERING clock keeps
    /// re-sending bad-dated records across syncs. Whenever a sync's ingest gate drops implausible records
    /// (the strap demonstrably has a bad clock THIS session), `BLEManager` sets this pending flag so the
    /// next analyze tick re-runs the purge , clearing any pollution that slipped in on an OLDER build whose
    /// gate was weaker, rather than permanently gating behind the one-shot `done` flag. Cleared once the
    /// re-heal runs. Pure UserDefaults so the BLE layer can set it without an engine reference.
    package static let timestampHealPendingKey = "intelligence.timestampHeal.v547.pending"


    /// One-shot, on-upgrade heal of a database polluted by a bad-clock strap (#547, pikapik). The ingest
    /// gate now keeps garbage-timestamped records out, but a user who synced on an older build already has
    /// rows dated to scattered garbage (far-past, a bogus 2027, FUTURE dates) , which made one ~12h block
    /// re-attribute to every day (the repeated totalSleepMin=721 across many days) and a future row surface
    /// as the Today "last night" carry-over. This purges those rows ONCE, then rescores from the surviving
    /// real raw data so the genuine days recompute cleanly. Idempotent (a clean DB deletes nothing) and
    /// re-running is harmless, but a persisted flag skips it on every later launch. Runs BEFORE the normal
    /// `analyzeRecent` loop so the rescore it triggers operates on an already-cleaned DB.
    package func runTimestampHealIfNeeded(historyDays: Int = 21) async {
        // Run when the one-shot heal hasn't run yet OR a sync just flagged a re-heal (#547 re-pollution): a
        // wandering-clock strap re-sends bad-dated records across syncs, so a single on-upgrade pass can't
        // be the only line of defence. The pending flag is cleared below once the re-heal completes.
        let pending = host.storedBool(Self.timestampHealPendingKey)
        guard pending || !host.storedBool(Self.timestampHealFlagKey) else { return }
        guard let store = await repo.storeHandle() else { return }   // no store yet → retry next launch
        let result: WhoopStore.TimestampHealResult
        do {
            result = try await store.healImplausibleTimestamps()
        } catch {
            NSLog("DailyAnalysis: timestamp heal (#547) FAILED , \(error); will retry next launch")
            return   // leave the flag unset so a transient failure retries
        }
        if result.didChange {
            host.diagnostic("Heal(#547): purged \(result.rawRowsDeleted) raw + \(result.computedRowsDeleted) computed row(s) with implausible (bad-clock) timestamps; rescoring the real days.", domain: nil)
            // Recompute the affected real days from the surviving raw rows so the polluted (e.g. 721)
            // blocks regenerate cleanly. The dashboard refresh happens inside analyzeRecent on persist.
            await analyzeRecent(maxDays: historyDays, reason: .timestampHeal,
                                affectedUTCInterval: result.affectedUTCInterval)
        }
        host.store(true, forKey: Self.timestampHealFlagKey)
        // Clear the re-pollution request now that this re-heal has run , a future bad-clock sync re-arms it.
        host.store(false, forKey: Self.timestampHealPendingKey)
    }
}
