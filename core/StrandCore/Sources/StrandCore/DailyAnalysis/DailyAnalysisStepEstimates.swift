import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// Metric-series keys for the cached per-day motion volume the WHOOP-4 steps calibration fits on, and
    /// the two revisions it was folded against.
    ///
    /// Stored beside the `steps_est` the same block writes, under the same computed id and the same
    /// `MetricPoint` mechanism, so this needs no schema of its own. Three rows per day for a 60-day window
    /// replace an unbounded gravity read per day — measured at 28.93 s of a 31.83 s post-loop phase, on
    /// every pass, for a value that only moves when that day's raw does.
    ///
    /// The revisions are the cache key, not a timestamp: `analysisInputRevision` already records exactly
    /// when a day's streams changed, and reusing it means this cache can never be staler than the per-day
    /// scan reuse built on the same signal. Both halves are kept — `deviceRevision` is what a wipe or a
    /// re-point moves, and ignoring it would serve a volume folded from a stream that has since re-homed.
    package static let stepsMotionKey = "steps_motion_day"
    package static let stepsMotionInputRevKey = "steps_motion_day_input_rev"
    package static let stepsMotionDeviceRevKey = "steps_motion_day_device_rev"
    /// The same from midnight to midnight, before recipe 40. A revision cannot tell the one kind of day from the other.
    static let retiredMotionKeys = ["steps_motion", "steps_motion_input_rev", "steps_motion_device_rev"]

    func persistStepEstimates(store: WhoopStore, computedId: String, newestDay: String,
                              registry: DeviceRegistryStore, regDevices: [PairedDevice],
                              regActiveId: String, stepsTraceActive: Bool, dailies: [DailyMetric]) async {
        // ── Steps ESTIMATE (WHOOP 4.0) , DAILY, keyed to each strap-only day ────────────────────────
        // A WHOOP 4.0 sends no step count over BLE, so for days the phone DIDN'T also count steps we
        // estimate them: calibrate the strap's daily MOTION VOLUME against the phone's real step count
        // on the days both exist, then apply that personal coefficient to the strap-only days. Engine =
        // StepsEstimateEngine (StrandAnalytics), fully unit-tested; this block is pure orchestration ,
        // gather points, fit, store under the same "-noop" source, mirror to ProfileStore for the UI.
        //
        // Idempotent: re-upserts the same (computedId, day, "steps_est") rows. Inert until there's a
        // calibration , a single-source / no-phone user sees no estimate until they set a manual `k`.
        //
        // Calibration window: a generous 60 days (not just the 7 the weekly engines use) so enough
        // both-have days accumulate to fit. Reference steps = the apple-health daily `steps` value
        // (the same source the dashboard's `steps` metric reads, Repository.swift). Motion = the gravity
        // volume of the day (`GooseDay`), the window the daily totals use. The phone's count is of the date: what
        // is moved between midnight and 04:00 is little, and the fit is a median.
        let stepsCalDays = 60
        guard let newest = GooseDay(iso: newestDay), let calOldest = newest.adding(-(stepsCalDays - 1))?.iso else { return }
        // ── FIX 2 (main-actor jank): hoist the 60-day steps-calibration STORE READS off the main actor ──
        // Same residual stall FIX 1 fixed, smaller scale: this class is `@MainActor`, so each `await store.…`
        // below resumes its continuation ON the main actor , the apple-health read + the per-day
        // owner-resolve/gravity reads add 60+ read-resumes of main-actor contention every analyzeRecent.
        // The reads touch NO `@Published`/`profile`/`registry`-isolated state , only the captured immutable
        // inputs (calOldest/newestDay/regDevices/regActiveId/the incoming motion
        // cache), the `WhoopStore` actor, the nonisolated `registry`, the nonisolated-static
        // `resolveDayOwner`, and the pure static `StepsEstimateEngine.dayMotionIntensity`. So we hoist the
        // whole gather into ONE `Task.detached(priority:.utility)` whose continuations resume OFF the main
        // actor, returning plain value types only: two `[String: Double]`, the updated
        // `[String: (key: String, motion: Double)]` motion cache, and its log line. All fully Sendable ,
        // tuples of Sendable elements, the same shape the day loop already returns its `dayScanCache` in.
        // The pure `StepsEstimateEngine.calibrate/estimate/status` fit + the `profile.*` assignments stay on
        // the main actor below, consuming those dictionaries. Same per-day inputs (same window, same owner
        // resolution, same `m > 0` / `steps > 0` filters), same outputs , only the executor the reads resume
        // on changes, and — since the motion cache — which days need their gravity read at all. Bind
        // `deviceId` (a MainActor instance `let`) to a local Sendable `String` so the @Sendable detached
        // closure captures the VALUE, never `self`, exactly as FIX 1's `ownerFallbackId`.
        let stepsFallbackId = deviceId
        // The 60 gravity reads below were the single most expensive thing in the whole post-loop phase:
        // 28.93 s of a 31.83 s measured total, every pass, while the ten other phases together cost 2.90 s.
        // On a worn library that is ~9 million rows re-read to re-derive a number that cannot have moved —
        // and it is why the phase did NOT scale with days re-derived: it always reads the same 60 days.
        //
        // `dayMotionIntensity` is a pure fold over ONE day's gravity stream, so its result changes exactly
        // when that day's raw changes — which the database already records, in the same
        // `analysisInputRevision` the per-day scan reuse is built on. So the volume is cached beside the
        // `steps_est` it feeds, under the same computed id and the same MetricPoint mechanism, and a day is
        // re-folded only when its revision moved. Three small indexed reads replace one unbounded one.
        //
        // Both revisions are kept, not just the input one: `deviceRevision` is what a wipe or a re-point
        // moves, and a cache that ignored it would serve a volume folded from a stream that has since been
        // re-homed. A missing or mismatched entry falls through to the full fold, so the slow path stays the
        // fallback rather than the norm.
        let cachedMotion = Dictionary(
            (((try? await store.metricSeries(deviceId: computedId, key: Self.stepsMotionKey,
                                             from: calOldest, to: newestDay)) ?? [])
                .map { ($0.day, $0.value) }), uniquingKeysWith: { _, last in last })
        if cachedMotion.isEmpty {
            for key in Self.retiredMotionKeys { _ = try? await store.deleteMetricSeries(deviceId: computedId, key: key) }
        }
        let cachedMotionInputRev = Dictionary(
            (((try? await store.metricSeries(deviceId: computedId, key: Self.stepsMotionInputRevKey,
                                             from: calOldest, to: newestDay)) ?? [])
                .map { ($0.day, $0.value) }), uniquingKeysWith: { _, last in last })
        let cachedMotionDeviceRev = Dictionary(
            (((try? await store.metricSeries(deviceId: computedId, key: Self.stepsMotionDeviceRevKey,
                                             from: calOldest, to: newestDay)) ?? [])
                .map { ($0.day, $0.value) }), uniquingKeysWith: { _, last in last })
        let (refStepsByDay, motionByDay, freshMotion, _):
            ([String: Double], [String: Double], [(day: String, motion: Double, input: Int, device: Int)], Int) =
            await runUnescalated(priority: .background) {
            // Phone reference steps per day, from the apple-health daily rows (steps > 0 only).
            // #693: read `appleDaily`, NOT `dailyMetrics`. Apple-Health import writes the phone step count into
            // `appleDaily.steps` (Int?), never into a dailyMetric `steps` row , so the old `dailyMetrics` read
            // was always empty and the calibration never advanced past "Need 3 more days" (Android already reads
            // appleDaily here, DailyAnalysis.kt:676). `store.appleDaily(deviceId:from:to:)` already exists.
            let appleRows = (try? await store.appleDaily(deviceId: MetricResolver.appleHealthSource,
                                                         from: calOldest, to: newestDay)) ?? []
            var refSteps: [String: Double] = [:]
            for r in appleRows { if let s = r.steps, s > 0 { refSteps[r.day] = Double(s) } }
            // Per-day motion volume over the calibration window, read from the owner-resolved strap streams.
            // (Owner resolution mirrors the scoring loop; one device installs resolve to `deviceId`.)
            //
            // Each day is re-folded only when its own gravity witness moved. The fold is pure over that one
            // stream, so an unchanged witness means an unchanged volume — see `StepsMotionCache`. The
            // fingerprint is a COUNT/MAX aggregate over the same `(deviceId, ts)` index the read walks, so a
            // hit replaces a read capped at 200,000 rows with one that returns a single row.
            var motion: [String: Double] = [:]
            var fresh: [(day: String, motion: Double, input: Int, device: Int)] = []
            var reused = 0
            for off in 0..<stepsCalDays {
                guard let day = newest.adding(-off), let span = day.span else { continue }
                let dayKey = day.iso, dayStart = span.lowerBound, dayEnd = span.upperBound - 1
                let owner = await Self.resolveDayOwner(day: dayKey, from: dayStart, to: dayEnd, store: store,
                                                       devices: regDevices, activeId: regActiveId,
                                                       registry: registry, fallbackDeviceId: stepsFallbackId)
                // One indexed MAX over a handful of revision rows, the same probe the day scan uses. It
                // decides whether the unbounded gravity read below can be skipped.
                let probe = try? await store.analysisInputRevision(deviceId: owner, from: dayStart, to: dayEnd)
                if let probe,
                   let cached = cachedMotion[dayKey],
                   let cachedInput = cachedMotionInputRev[dayKey],
                   let cachedDevice = cachedMotionDeviceRev[dayKey],
                   Int(cachedInput) == probe.inputRevision,
                   Int(cachedDevice) == probe.deviceRevision {
                    if cached > 0 { motion[dayKey] = cached }
                    reused += 1
                    continue
                }
                // nil is a FAILED read; `[]` is a day that genuinely banked nothing. Collapsing both to
                // zero costs one pass when it is a read error — but CACHING that zero costs every pass
                // until the day's gravity happens to move, and this cache is persisted, so the stale zero
                // would outlive the process that made it. Fold either way; store only the successful read.
                let gravRead = try? await store.gravitySamples(deviceId: owner, from: dayStart, to: dayEnd,
                                                               limit: Int.max)
                let m = StepsEstimateEngine.dayMotionIntensity(day.only(gravRead ?? []) { $0.ts })
                if m > 0 { motion[dayKey] = m }
                // Cached even when the fold produced 0 (an unworn day). Storing only the positive ones
                // would leave every gap re-reading its whole stream forever to rediscover that it is empty.
                // A zero that only means "we could not look" (`gravRead == nil`) is not cached.
                if let probe, gravRead != nil {
                    fresh.append((day: dayKey, motion: m,
                                  input: probe.inputRevision, device: probe.deviceRevision))
                }
            }
            return (refSteps, motion, fresh, reused)
        }
        if !freshMotion.isEmpty {
            var points: [MetricPoint] = []
            points.reserveCapacity(freshMotion.count * 3)
            for row in freshMotion {
                points.append(MetricPoint(day: row.day, key: Self.stepsMotionKey, value: row.motion))
                points.append(MetricPoint(day: row.day, key: Self.stepsMotionInputRevKey,
                                          value: Double(row.input)))
                points.append(MetricPoint(day: row.day, key: Self.stepsMotionDeviceRevKey,
                                          value: Double(row.device)))
            }
            _ = try? await store.upsertMetricSeries(points, deviceId: computedId)
        }
        // #1816: persist whether the strap has banked ANY motion in the calibration scan window, so the
        // Today tile can distinguish "Need N more phone-step days" (motion exists, phone half missing)
        // from "No motion synced yet" (the motion half is the blocker, and no number of phone-step days
        // will move the estimate or the fit). A step estimate is `motion * coefficient`, so with the
        // motion half missing the caption that names only the phone half is a lie — it sent a field
        // reporter to enter Apple Health steps by hand expecting calibration to start, which it cannot.
        profile.stepsHasBankedMotion = !motionByDay.isEmpty
        // Build calibration points only for days with BOTH a motion volume and a real phone step count.
        let calPoints = motionByDay.compactMap { (day, motion) -> StepsEstimateEngine.CalibrationPoint? in
            guard let s = refStepsByDay[day] else { return nil }
            return StepsEstimateEngine.CalibrationPoint(motion: motion, steps: s)
        }
        if let cal = StepsEstimateEngine.calibrate(calPoints, manualOverride: profile.stepsManualOverride) {
            // Estimate + upsert for each recent scored day that has motion but NO real phone step count.
            // (Days the phone DID count keep their real value , surfaced directly by the Today tile, not
            // overwritten by an estimate.) This runs AFTER any timestamp-heal upstream, so the motion it
            // reads is the healed-day motion, never pre-heal.
            var estPts: [MetricPoint] = []
            for dm in dailies where refStepsByDay[dm.day] == nil {
                guard let motion = motionByDay[dm.day],
                      let est = StepsEstimateEngine.estimate(motion: motion, calibration: cal) else { continue }
                estPts.append(MetricPoint(day: dm.day, key: "steps_est", value: Double(est)))
            }
            if !estPts.isEmpty { _ = try? await store.upsertMetricSeries(estPts, deviceId: computedId) }
            // Mirror the fit into ProfileStore so the Settings/Steps screen can show + adjust it.
            profile.stepsCalibrationCoefficient = cal.coefficient
            profile.stepsCalibrationSampleDays = cal.sampleDays
            profile.stepsCalibrationConfidence = cal.confidence
            profile.stepsCalibrationManual = cal.manual
        } else {
            // Not yet calibrated (too few overlapping phone-counted days, no manual override). Classify the
            // STATE (#589) and persist the PROGRESS so the Today tile/Settings can say how many more days are
            // needed rather than going silently blank. `status` uses the SAME usable-day filter the fit does.
            // Coefficient stays 0 (the "not calibrated" gate the UI already keys off); sampleDays carries the
            // usable-day count so the message can compute "need N more".
            let stepsStatus = StepsEstimateEngine.status(calPoints, manualOverride: profile.stepsManualOverride)
            if case let .needsMoreDays(have, _) = stepsStatus {
                profile.stepsCalibrationCoefficient = 0
                profile.stepsCalibrationSampleDays = have
                profile.stepsCalibrationConfidence = 0
                profile.stepsCalibrationManual = false
            }
        }

        // Steps test mode: emit the WHOOP-4 motion-volume calibration trace (per-day points + the fitted /
        // manual / withheld calibration state) and a per-day estimate line, tagged `.steps`. Only when the
        // mode is on (the gate was read once before the scan loop), so the default path emits zero `.steps`
        // lines here. The trace reuses StepsEstimateEngine.calibrate/estimate VERBATIM, so it cannot diverge
        // from the coefficient + steps_est just written above.
        if stepsTraceActive {
            for line in StepsEstimateEngine.calibrationTrace(points: calPoints,
                                                             manualOverride: profile.stepsManualOverride) {
                host.diagnostic(line, domain: .steps)
            }
            if let cal = StepsEstimateEngine.calibrate(calPoints, manualOverride: profile.stepsManualOverride) {
                for dm in dailies where refStepsByDay[dm.day] == nil {
                    guard let motion = motionByDay[dm.day],
                          let est = StepsEstimateEngine.estimate(motion: motion, calibration: cal) else { continue }
                    host.diagnostic("stepsEst day=\(dm.day) steps=\(est) "
                        + "motion=\((motion * 100).rounded() / 100) (motion-volume estimate)", domain: .steps)
                }
            }
        }

    }
}
