import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

// CoreRead+SleepProvenance.swift — Read-only W5.3 sleep provenance, epoch tracks, regularity,
// A/B challenger comparison, and nap candidate RPCs (#67).
//
// Zero DB mutations, zero `CoreDefaults.save()`, zero network.

public extension CoreRead {
    /// Columnar per-epoch response for `read.sleepEpochs` (serves hypnogram overlays, 5-track panel, and CSV).
    struct SleepEpochsResponse: Codable, Equatable, Sendable {
        public struct Night: Codable, Equatable, Sendable {
            public let startTs: Int
            public let endTs: Int
            public let epochS: Int
            public let n: Int
            public let source: String
            public let method: String?
            public let engine: Int?
            public let state: String
            public let sidecar: String
            public let stage: [Int]        // 0 wake, 1 light, 2 deep, 3 rem, 4 none, 5 asleep
            public let kind: [Int]         // SleepEpochKind rawValue
            public let confQ: [Int]        // 0..1000, -1 = absent
            public let motion: [Double?]?
            public let band: [Int?]?
            public let hr: [Double?]?
            public let rsa: [Double?]?
            public let skinC: [Double?]?
        }
        public let day: String
        public let nights: [Night]
        public let nightRef: NightRef?
    }

    struct SleepProvenanceResponse: Encodable, Sendable {
        public let provenance: SleepNightProvenance
        public let nightRef: NightRef?
        public var state: SleepProvenanceState { provenance.state }

        public func encode(to encoder: Encoder) throws {
            try provenance.encode(to: encoder)
            var fields = encoder.container(keyedBy: CodingKeys.self)
            try fields.encodeIfPresent(nightRef, forKey: .nightRef)
        }

        private enum CodingKeys: String, CodingKey { case nightRef }
    }

    struct SleepNapCandidatesResponse: Codable, Equatable, Sendable {
        public let day: String
        public let candidates: [SleepNapCandidate]
    }

    /// Read-only per-day sleep provenance (`read.sleepProvenance`).
    public static func sleepProvenance(_ day: String, nightRef: NightRef? = nil, reader: StoreReader) async -> SleepProvenanceResponse {
        (try? await sleepProvenanceChecked(day, nightRef: nightRef, reader: reader))
            ?? SleepProvenanceResponse(provenance: SleepNightProvenance(day: day, state: .none), nightRef: nil)
    }

    /// `sleepProvenance`, throwing when the night could not be read: `none` then means that there is no night.
    public static func sleepProvenanceChecked(_ day: String, nightRef: NightRef? = nil,
                                              reader: StoreReader) async throws -> SleepProvenanceResponse {
        let target: SleepProjection?
        if let nightRef { target = try await addressedSleep(day: day, ref: nightRef, reader: reader) }
        else { target = nil }
        if nightRef != nil && target == nil {
            return SleepProvenanceResponse(provenance: SleepNightProvenance(day: day, state: .none), nightRef: nil)
        }
        let list = try await sleepProvenanceBatch(from: day, to: day, includeEmptySingleDay: day, reader: reader,
                                                  selected: target.map { [day: $0] })
        return list.first ?? SleepProvenanceResponse(provenance: SleepNightProvenance(day: day, state: .none), nightRef: nil)
    }

    private static func addressedSleep(day: String, ref: NightRef, reader: StoreReader) async throws -> SleepProjection? {
        guard ref.logicalDay == day else { return nil }
        let rows = try await reader.store.withSleepUndoRead { ctx in try sleepRows(ctx, for: ref) }
        guard !rows.isEmpty else { return nil }
        return SleepProjection(group: rows, main: nil, nightRef: ref, rows: rows, split: nil)
    }

    /// Read-only ascending sleep provenance range (`read.sleepProvenanceRange`), capped at 400 days.
    public static func sleepProvenanceRange(from: String, to: String, reader: StoreReader) async -> [SleepNightProvenance] {
        (try? await sleepProvenanceRangeChecked(from: from, to: to, reader: reader)) ?? []
    }

    /// `sleepProvenanceRange`, throwing when the nights could not be read.
    public static func sleepProvenanceRangeChecked(from: String, to: String,
                                                   reader: StoreReader) async throws -> [SleepNightProvenance] {
        guard let startNum = ChargeProvenanceKeys.isoEpochDay(from),
              let endNum = ChargeProvenanceKeys.isoEpochDay(to),
              startNum <= endNum else {
            return []
        }
        let cappedEndNum = min(endNum, startNum + SleepProvenanceConstants.rangeCapDays - 1)
        let cappedTo = ChargeProvenanceKeys.isoDay(fromEpochDay: cappedEndNum)
        return try await sleepProvenanceBatch(from: from, to: cappedTo, includeEmptySingleDay: nil, reader: reader)
            .map(\.provenance)
    }

    private static func sleepProvenanceBatch(
        from: String,
        to: String,
        includeEmptySingleDay: String?,
        reader: StoreReader,
        selected: [String: SleepProjection]? = nil
    ) async throws -> [SleepProvenanceResponse] {
        let projected: [String: SleepProjection]
        if let selected { projected = selected }
        else { projected = try await projectedSleep(from: from, to: to, reader: reader) }
        let computedIds = reader.sourceIDs(for: .computed).map(\.value)
        let computedSet = Set(computedIds)
        let ids = selected == nil ? computedIds
            : Array(Set(projected.values.compactMap { $0.group.first?.deviceId }))
        let seriesByDay = try await reader.store.metricSeriesByDayAndDevice(
            deviceIds: ids,
            keys: SleepProvenanceKeys.all,
            requiredKey: "slp_schema",
            from: from,
            to: to
        )

        var allDays = Set(seriesByDay.keys).union(projected.keys)
        if let single = includeEmptySingleDay { allDays.insert(single) }
        return allDays.sorted().map { day in
            let sleep = projected[day]
            let group = sleep?.group ?? []
            let owner = group.first?.deviceId
            let start = group.map(\.effectiveStartTs).min(), end = group.map(\.endTs).max()
            let dayMap = if let owner { seriesByDay[day]?[owner] }
                         else { ids.lazy.compactMap { seriesByDay[day]?[$0] }.first }
            let provenance: SleepNightProvenance
            if sleep?.nightRef?.originKind == "manual" {
                provenance = SleepNightProvenance(day: day, state: .manual, originCode: 4,
                                                  startTs: start, endTs: end, fragments: group.count)
            } else if let dayMap, let decoded = SleepProvenanceKeys.decode(day: day, valuesByKey: dayMap) {
                let prov = decoded.provenance
                if !group.isEmpty && (start != prov.startTs || end != prov.endTs) {
                    provenance = SleepNightProvenance(day: day, state: .stale, startTs: start, endTs: end,
                                                      fragments: group.count)
                } else {
                    let signature = SleepProvenanceBuilder.groupSignature(
                        group.sorted { $0.startTs < $1.startTs }.map { $0.stagesJSON ?? "[]" })
                    provenance = !group.isEmpty && signature == decoded.signature ? prov : prov.withState(.stale)
                }
            } else if let owner {
                let computed = computedSet.contains(owner) || owner.hasSuffix("-noop")
                provenance = SleepNightProvenance(
                    day: day, state: computed ? .legacy : .imported,
                    originCode: computed ? (group.contains(where: \.userEdited) ? 3 : 1) : 0,
                    startTs: start, endTs: end, fragments: group.count, clock: computed ? .unknownLegacy : .imported)
            } else {
                provenance = SleepNightProvenance(day: day, state: .none)
            }
            return SleepProvenanceResponse(provenance: provenance, nightRef: sleep?.nightRef)
        }
    }

    /// Read-only per-epoch columnar night payload (`read.sleepEpochs`).
    public static func sleepEpochs(
        day: String,
        startTs: Int? = nil,
        includeFeatures: Bool = false,
        nightRef: NightRef? = nil,
        reader: StoreReader
    ) async throws -> SleepEpochsResponse {
        let target: SleepProjection?
        if let nightRef { target = try await addressedSleep(day: day, ref: nightRef, reader: reader) }
        else { target = try await projectedSleep(from: day, to: day, reader: reader)[day] }
        guard let target else { return SleepEpochsResponse(day: day, nights: [], nightRef: nil) }
        // Keep the existing day-wide epoch list for legacy callers, including its ancillary naps.
        let sessions = target.rows.filter { row in
            startTs == nil || row.startTs == startTs || row.effectiveStartTs == startTs
        }.sorted { $0.effectiveStartTs < $1.effectiveStartTs }
        let prov = try await sleepProvenanceBatch(from: day, to: day, includeEmptySingleDay: day,
            reader: reader, selected: [day: target]).first?.provenance ?? SleepNightProvenance(day: day, state: .none)

        let rawIds = reader.sourceIDs(for: .raw).map(\.value)
        let computedIds = reader.sourceIDs(for: .computed).map(\.value)
        var outNights: [SleepEpochsResponse.Night] = []
        for s in sessions {
            let rowId = s.deviceId
            let computedId = rowId.flatMap { computedIds.contains($0) || $0.hasSuffix("-noop") ? $0 : nil }
            let strapId: String = {
                if let cid = computedId, let idx = computedIds.firstIndex(of: cid), idx < rawIds.count {
                    return rawIds[idx]
                }
                if let cid = computedId { return String(cid.dropLast(5)) }
                return rowId ?? rawIds.first ?? reader.activeDeviceId
            }()
            let isNap = SleepNight.isBinaryNap(s)
            let start = s.effectiveStartTs
            let end = s.endTs
            guard end > start else { continue }
            let n = max(1, (end - start + 29) / 30)
            let stagesJSON = s.stagesJSON ?? "[]"

            // Stage and posterior share the representative instant of each session-relative cell.
            let segments = (try? JSONDecoder().decode([StageSegment].self, from: Data(stagesJSON.utf8))) ?? []
            let stageArr = (0..<n).map { idx -> Int in
                let lo = start + idx * 30
                let t = lo + (min(30, end - lo) - 1) / 2
                switch segments.first(where: { $0.start <= t && t < $0.end })?.stage.lowercased() {
                case "wake", "awake": return 0
                case "light": return 1
                case "deep": return 2
                case "rem": return 3
                case "asleep": return 5
                default: return 4
                }
            }

            let rawSidecar = computedId.flatMap {
                reader.store.coreHostStateString(forKey: "sleep.epochs.v1:\($0):\(s.startTs)")
            }
            var sidecarStatus = "absent"
            var kindArr = stageArr.map { $0 == 4 ? SleepEpochKind.unscored.rawValue : SleepEpochKind.scored.rawValue }
            var confArr = [Int](repeating: -1, count: n)
            let inGroup = target.group.contains { $0.deviceId == rowId && $0.startTs == s.startTs }
            let bindsNight = inGroup && prov.state != .stale && (prov.startTs.map { start >= $0 } ?? false)
                && (prov.endTs.map { end <= $0 } ?? false) && !isNap
            var scMethod = isNap ? "nap2" : (bindsNight ? prov.method : nil)
            var scEngine = bindsNight ? prov.engine : nil

            if let text = rawSidecar {
                if let decoded = SleepEpochSidecar.decode(text, expectingStagesJSON: stagesJSON),
                   decoded.s == start, decoded.e == end, decoded.g == 30, decoded.n == n {
                    sidecarStatus = "ok"
                    let expanded = decoded.expand(hasConfidenceBasis: (bindsNight && prov.confidenceBasis > 0) || decoded.m >= 2)
                    let mCount = min(n, expanded.kinds.count)
                    for i in 0..<mCount where stageArr[i] != 4 || expanded.kinds[i].isExcluded {
                        kindArr[i] = expanded.kinds[i].rawValue
                        confArr[i] = expanded.confQ[i]
                    }
                    scMethod = SleepProvenanceKeys.methodName(decoded.m) ?? scMethod
                    scEngine = decoded.eng
                } else {
                    sidecarStatus = "mismatch"
                }
            }

            // Feature tracks when requested.
            var motionTrack: [Double?]? = nil
            var bandTrack: [Int?]? = nil
            var hrTrack: [Double?]? = nil
            var rsaTrack: [Double?]? = nil
            var skinTrack: [Double?]? = nil

            if includeFeatures {
                let hrRows = try await reader.store.hrSamples(deviceId: strapId, from: start - 330, to: end + 390, limit: Int.max)
                let gravRows = try await reader.store.gravitySamples(deviceId: strapId, from: start - 330, to: end + 390, limit: Int.max)
                let rrRows = try await reader.store.rrIntervals(deviceId: strapId, from: start - 330, to: end + 390, limit: Int.max)
                let skinRows = try await reader.store.skinTempSamples(deviceId: strapId, from: start, to: end, limit: Int.max)
                let bandRows = try await reader.store.sleepStateSamples(deviceId: strapId, from: start, to: end, limit: Int.max)

                if !hrRows.isEmpty {
                    var sums = [Double](repeating: 0, count: n)
                    var cnts = [Int](repeating: 0, count: n)
                    for h in hrRows where h.ts >= start && h.ts < end && (25...240).contains(h.bpm) {
                        let idx = (h.ts - start) / 30
                        if idx >= 0 && idx < n { sums[idx] += Double(h.bpm); cnts[idx] += 1 }
                    }
                    let arr: [Double?] = (0..<n).map { cnts[$0] > 0 ? sums[$0] / Double(cnts[$0]) : nil }
                    if arr.contains(where: { $0 != nil }) { hrTrack = arr }
                }

                if !gravRows.isEmpty {
                    var bySec: [Int: (Double, Double, Double)] = [:]
                    for g in gravRows where g.ts >= start && g.ts < end { bySec[g.ts] = (g.x, g.y, g.z) }
                    var arr = [Double?](repeating: nil, count: n)
                    for i in 0..<n {
                        let e0 = start + i * 30, e1 = min(end, e0 + 30)
                        var maxD: Double? = nil
                        for sec in e0..<(e1 - 1) {
                            if let a = bySec[sec], let b = bySec[sec + 1] {
                                let d = ((a.0 - b.0) * (a.0 - b.0) + (a.1 - b.1) * (a.1 - b.1) + (a.2 - b.2) * (a.2 - b.2)).squareRoot()
                                maxD = max(maxD ?? 0.0, d)
                            }
                        }
                        arr[i] = maxD
                    }
                    if arr.contains(where: { $0 != nil }) { motionTrack = arr }
                }

                if !rrRows.isEmpty {
                    let lattice = SleepStagerV2.stageLattice(start: start, end: end, grav: gravRows, hr: hrRows, rr: rrRows)
                    var arr = [Double?](repeating: nil, count: n)
                    for (idx, epStart) in lattice.epochStarts.enumerated() {
                        let cell = (epStart - start) / 30
                        if cell >= 0 && cell < n { arr[cell] = lattice.respReg[idx] }
                    }
                    if arr.contains(where: { $0 != nil }) { rsaTrack = arr }
                }

                if !skinRows.isEmpty {
                    var sums = [Double](repeating: 0, count: n)
                    var cnts = [Int](repeating: 0, count: n)
                    for t in skinRows where t.ts >= start && t.ts < end {
                        let c = Double(t.raw) / 100.0
                        guard c >= 5.0 && c <= 45.0 else { continue }
                        let idx = (t.ts - start) / 30
                        if idx >= 0 && idx < n { sums[idx] += c; cnts[idx] += 1 }
                    }
                    let arr: [Double?] = (0..<n).map { cnts[$0] > 0 ? sums[$0] / Double(cnts[$0]) : nil }
                    if arr.contains(where: { $0 != nil }) { skinTrack = arr }
                }

                if !bandRows.isEmpty {
                    var arr = [Int?](repeating: nil, count: n)
                    for b in bandRows.sorted(by: { $0.ts < $1.ts }) where b.ts >= start && b.ts < end {
                        let idx = (b.ts - start) / 30
                        if idx >= 0 && idx < n { arr[idx] = b.state }
                    }
                    if arr.contains(where: { $0 != nil }) { bandTrack = arr }
                }
                for i in 0..<n {
                    let kind = SleepEpochKind(rawValue: kindArr[i])
                    if kind == .unscored || kind?.isExcluded == true {
                        motionTrack?[i] = nil
                        bandTrack?[i] = nil
                        hrTrack?[i] = nil
                        rsaTrack?[i] = nil
                        skinTrack?[i] = nil
                    }
                }
            }

            let sourceWire: String = {
                if isNap { return "manual" }
                if computedId == nil { return "imported" }
                if bindsNight && prov.state == .imported { return "imported" }
                if !inGroup || prov.state == .legacy { return "legacy" }
                if s.userEdited { return bindsNight && prov.originCode == 2 ? "edited_restaged" : "edited_reclipped" }
                return "detector"
            }()

            outNights.append(SleepEpochsResponse.Night(
                startTs: start, endTs: end, epochS: 30, n: n,
                source: sourceWire, method: scMethod, engine: scEngine,
                state: inGroup ? prov.state.rawValue : (computedId == nil ? "imported" : "legacy"), sidecar: sidecarStatus,
                stage: stageArr, kind: kindArr, confQ: confArr,
                motion: motionTrack, band: bandTrack, hr: hrTrack, rsa: rsaTrack, skinC: skinTrack
            ))
        }
        return SleepEpochsResponse(day: day, nights: outNights, nightRef: target.nightRef)
    }

    /// Read-only Phillips (2017) SRI & circular midsleep (`read.sleepRegularity`).
    public static func sleepRegularity(day: String, windowDays: Int = 7, reader: StoreReader) async -> SleepRegularity {
        (try? await sleepRegularityChecked(day: day, windowDays: windowDays, reader: reader))
            ?? SleepRegularity(sri: nil, matchedPairs: 0, dayPairs: 0, midsleepMin: nil, midsleepMeanMin: nil, midsleepSdMin: nil)
    }

    /// `sleepRegularity`, throwing when the nights could not be read.
    public static func sleepRegularityChecked(day: String, windowDays: Int = 7,
                                              reader: StoreReader) async throws -> SleepRegularity {
        let clampedWindow = min(28, max(2, windowDays))
        let fromDay = HealthspanWindow.dayKey(day, plus: -(clampedWindow - 1))
        let fromStart = (HostTimeZone.startOfDayEpoch(forDayKey: fromDay)
            ?? Int(WeightSeries.date(forDay: fromDay)?.timeIntervalSince1970 ?? 0)) - 86_400
        let toEnd = (HostTimeZone.startOfDayEpoch(forDayKey: day)
            ?? Int(WeightSeries.date(forDay: day)?.timeIntervalSince1970 ?? Date().timeIntervalSince1970)) + 2 * 86_400

        let sessions = try await reader.allSleepSessionsChecked(from: fromStart, to: toEnd)
        let byDay = Dictionary(grouping: sessions) { StoreReader.sleepEndDayKey($0.endTs) }
        let nights = try await projectedSleep(from: fromDay, to: day, reader: reader)

        // Outside staged windows, explicit worn Band wake/up is an observation; absent data is not.
        let strap = reader.sourceIDs(for: .raw).first?.value ?? reader.activeDeviceId
        let strapComputed = reader.sourceIDs(for: .computed).first?.value ?? "\(strap)-noop"
        let firstActivity = HostTimeZone.startOfDayEpoch(forDayKey: fromDay) ?? fromStart + 86_400
        let nextDay = HealthspanWindow.dayKey(day, plus: 1)
        let lastActivity = HostTimeZone.startOfDayEpoch(forDayKey: nextDay) ?? toEnd - 86_400
        let off = try await OffWristTime.intervals(store: reader.store, deviceId: strap, from: fromStart, to: lastActivity)
        let votes = try await reader.store.wornAwakeEpochVotes(
            deviceId: strap,
            from: firstActivity,
            toExclusive: lastActivity
        )
        var wornCells: [Int: Bool] = [:]
        for (ts, vote) in votes where !vote.absent && vote.awake >= 15 && vote.awake > vote.asleep {
            wornCells[ts] = !off.contains { $0.start < ts + 30 && $0.end > ts }
        }

        var sriEpochs: [SleepRegularity.SriEpoch] = []
        var nightSpans: [SleepRegularity.NightSpan] = []
        var todayMid: Int? = nil
        var stagedIdx = 0
        let staged = sessions.sorted { $0.effectiveStartTs < $1.effectiveStartTs }
        for ts in wornCells.keys.sorted() where ts >= firstActivity && ts + 30 <= lastActivity && wornCells[ts] == true {
            while stagedIdx < staged.count && staged[stagedIdx].endTs <= ts { stagedIdx += 1 }
            if stagedIdx == staged.count || staged[stagedIdx].effectiveStartTs >= ts + 30 {
                sriEpochs.append(.init(ts: ts, asleep: false))
            }
        }

        for d in byDay.keys.sorted() where d >= fromDay && d <= day {
            guard let rows = byDay[d], !rows.isEmpty else { continue }
            let group = nights[d]?.group ?? []
            var asleepStart: Int? = nil
            var asleepEnd: Int? = nil
            for s in rows {
                if let stagesJSON = s.stagesJSON,
                   let data = stagesJSON.data(using: .utf8),
                   let arr = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]] {
                    for seg in arr {
                        guard let rawStart = (seg["start"] as? NSNumber)?.intValue,
                              let rawEnd = (seg["end"] as? NSNumber)?.intValue,
                              let name = seg["stage"] as? String else { continue }
                        let ss = max(s.effectiveStartTs, rawStart), ee = min(s.endTs, rawEnd)
                        guard ee > ss else { continue }
                        let stage = name.lowercased()
                        guard ["wake", "awake", "asleep", "light", "deep", "rem"].contains(stage) else { continue }
                        let isAsleep = !SleepStageVocabulary.isWake(stage)
                        let gridStart = SleepProvenanceMath.floorDiv(ss, 30) * 30
                        var t = gridStart
                        while t < ee {
                            if t >= ss && t + 30 <= ee && wornCells[t] != nil
                                && (s.deviceId == strap || s.deviceId == strapComputed) {
                                sriEpochs.append(SleepRegularity.SriEpoch(ts: t, asleep: isAsleep))
                            }
                            t += 30
                        }
                        if isAsleep && group.contains(where: { $0.deviceId == s.deviceId && $0.startTs == s.startTs }) {
                            if asleepStart == nil || ss < asleepStart! { asleepStart = ss }
                            if asleepEnd == nil || ee > asleepEnd! { asleepEnd = ee }
                        }
                    }
                }
            }
            if let aS = asleepStart, let aE = asleepEnd, aE > aS {
                nightSpans.append(SleepRegularity.NightSpan(day: d, asleepStartTs: aS, asleepEndTs: aE))
                if d == day {
                    todayMid = SleepRegularity.nightMidsleepMinute(
                        asleepStartTs: aS, asleepEndTs: aE, offsetSecFor: HostTimeZone.offsetSec(forEpoch:)
                    )
                }
            }
        }

        let sriRes = SleepRegularity.sri(epochs: sriEpochs)
        let midRes = SleepRegularity.midsleep(nights: nightSpans, offsetSecFor: HostTimeZone.offsetSec(forEpoch:))
        let times = Set(sriEpochs.map(\.ts))
        let dayPairs = Set(times.lazy.filter { times.contains($0 + 86_400) }.map { t in
            HostTimeZone.dayKey(forEpoch: t)
        }).count
        return SleepRegularity(
            sri: sriRes.sri,
            matchedPairs: sriRes.matchedPairs,
            dayPairs: dayPairs,
            midsleepMin: todayMid,
            midsleepMeanMin: midRes.meanMin,
            midsleepSdMin: midRes.sdMin,
            nightsUsed: midRes.nightsUsed
        )
    }

    /// Read-only A/B comparison across stager methods and challengers (`read.sleepAbCompare`).
    /// Never writes to SQLite or `coreHostState`.
    public static func sleepAbCompare(day: String, methods: [String], reader: StoreReader) async -> SleepAbComparison {
        let group = (try? await projectedSleep(from: day, to: day, reader: reader))?[day]?.group ?? []
        guard !group.isEmpty, let dailyWindow = DailyAnalysis.sleepReadWindow(forDay: day, now: Int(Date().timeIntervalSince1970)) else {
            return SleepAbComparison(day: day, state: "no_night", reference: nil, arms: [], deltas: [])
        }
        let ordered = group.sorted { $0.effectiveStartTs < $1.effectiveStartTs }
        let winStart = ordered.map(\.effectiveStartTs).min()!
        let winEnd = ordered.map(\.endTs).max()!
        let refSegments: [StageSegment] = ordered.flatMap { s -> [StageSegment] in
            guard let json = s.stagesJSON, let data = json.data(using: .utf8),
                  let decoded = try? JSONDecoder().decode([StageSegment].self, from: data) else { return [] }
            return decoded
        }
        func windowArm(_ method: String, _ segments: [StageSegment]) -> SleepAbComparison.Arm {
            var covered: [StageSegment] = []
            var cursor = winStart
            for seg in segments.sorted(by: { $0.start < $1.start }) {
                let start = max(cursor, seg.start), end = min(winEnd, seg.end)
                guard end > start else { continue }
                if start > cursor { covered.append(.init(start: cursor, end: start, stage: "unscored")) }
                covered.append(.init(start: start, end: end, stage: seg.stage))
                cursor = end
            }
            if cursor < winEnd { covered.append(.init(start: cursor, end: winEnd, stage: "unscored")) }
            return SleepAbComparison.arm(method: method, stages: covered)
        }
        let refArm = windowArm("stored", refSegments)
        let isEdited = ordered.contains(where: \.userEdited)

        let rawIds = reader.sourceIDs(for: .raw).map(\.value)
        let computedIds = reader.sourceIDs(for: .computed).map(\.value)
        let owner = ordered[0].deviceId ?? rawIds.first ?? reader.activeDeviceId
        let strapId: String = {
            if let idx = computedIds.firstIndex(of: owner), idx < rawIds.count { return rawIds[idx] }
            return owner.hasSuffix("-noop") ? String(owner.dropLast(5)) : owner
        }()
        // Decide which detector ordinary scoring uses before expanding around the reference
        // night. Motion after the daily cutoff cannot turn an HR-only night into a motion night.
        let dailyMotion = (try? await reader.store.gravitySamples(deviceId: strapId, from: dailyWindow.from, to: dailyWindow.to, limit: 2)) ?? []
        let hrOnlyWindow = dailyMotion.count < 2
        let lo = hrOnlyWindow ? dailyWindow.from : winStart - 3600
        let hi = hrOnlyWindow ? dailyWindow.to : winEnd + 3600
        let grav = hrOnlyWindow ? dailyMotion :
            (try? await reader.store.gravitySamples(deviceId: strapId, from: lo, to: hi, limit: Int.max)) ?? []
        let hr = (try? await reader.store.hrSamples(deviceId: strapId, from: lo, to: hi, limit: Int.max)) ?? []
        let rr = (try? await reader.store.rrIntervals(deviceId: strapId, from: lo, to: hi, limit: Int.max)) ?? []
        let events = (try? await reader.store.events(deviceId: strapId, from: lo, to: hi, limit: 50_000)) ?? []
        let band = (try? await reader.store.sleepStateSamples(deviceId: strapId, from: lo, to: hi, limit: Int.max)) ?? []
        let aux = (try? await reader.store.v18AuxSamples(deviceId: strapId, from: lo, to: hi, limit: Int.max)) ?? []
        let evidence = SleepEvidence(aux)
        let eligibleHR = evidence.admitHR(hr)
        let eligibleRR = evidence.admitRR(rr)
        let offWrist = evidence.offWristIntervals(events: events, windowEnd: hi, hr: hr)
        let states = band.map { (ts: $0.ts, state: $0.state) }

        if grav.isEmpty && hr.isEmpty {
            return SleepAbComparison(day: day, state: "raw_unavailable", reference: refArm, arms: [], deltas: [])
        }

        let requested = methods.isEmpty ? ["v2", "v3", SleepStager.Challenger.hdczaWindow.rawValue] : methods
        let offsetSec = HostTimeZone.offsetSec(forEpoch: winEnd)
        var arms: [SleepAbComparison.Arm] = []

        // A computed row defines the comparison window. Only the raw owner's stored stages
        // can supply the authoritative no-motion hypnogram used by ordinary day scoring.
        let noMotionSleep: [SleepSession]
        if hrOnlyWindow {
            let supplied = (try? await reader.store.sleepSessions(deviceId: strapId, from: lo, to: hi, limit: 4000)) ?? []
            let stages = supplied.compactMap { AnalyticsEngine.sleepSession(fromProvided: $0) }
            if stages.isEmpty {
                let resp = (try? await reader.store.respSamples(deviceId: strapId, from: lo, to: hi, limit: Int.max)) ?? []
                noMotionSleep = SleepStager.hrOnlySessions(day: day, hr: eligibleHR, rr: eligibleRR,
                    resp: OuraRespScale.forScoring(resp, deviceId: strapId), wristOff: offWrist)
            } else {
                noMotionSleep = strapId == MetricResolver.whoopSource ? [] : stages
            }
        } else {
            noMotionSleep = []
        }

        for m in requested {
            let candidates: [SleepSession]
            if let method = SleepStager.Method(rawValue: m) {
                candidates = hrOnlyWindow ? noMotionSleep : SleepStager.detectSleep(hr: eligibleHR, rr: eligibleRR, gravity: grav,
                    tzOffsetSeconds: offsetSec, wristOff: offWrist, bandSleepState: states, method: method)
            } else if let ch = SleepStager.Challenger(rawValue: m) {
                candidates = SleepStager.shadow(ch, hr: eligibleHR, rr: eligibleRR, gravity: grav, tzOffsetSeconds: offsetSec,
                                               wristOff: offWrist, bandSleepState: states)
            } else {
                continue
            }
            let admitted = candidates.flatMap { session in
                if hrOnlyWindow && !session.hrOnly { return session.stages }
                let cells = evidence.cells(start: session.start, end: session.end, hr: eligibleHR, gravity: grav,
                                           rr: eligibleRR, wristOff: offWrist)
                return SleepEpochConfidence.excludingR18Cells(session, masked: cells.masked).stages
            }
            arms.append(windowArm(m, admitted))
        }
        let deltas = SleepAbComparison.diff(reference: refArm, arms: arms)
        return SleepAbComparison(day: day, state: isEdited ? "edited" : "ok", reference: refArm, arms: arms, deltas: deltas)
    }

    /// Read-only daytime nap candidate evaluation (`read.sleepNapCandidates`).
    public static func sleepNapCandidates(
        day: String,
        dismissedIds: [String],
        config: NapDetector.Config,
        reader: StoreReader
    ) async -> SleepNapCandidatesResponse {
        (try? await sleepNapCandidatesChecked(day: day, dismissedIds: dismissedIds, config: config, reader: reader))
            ?? SleepNapCandidatesResponse(day: day, candidates: [])
    }

    /// `sleepNapCandidates`, throwing when the day could not be read.
    public static func sleepNapCandidatesChecked(
        day: String,
        dismissedIds: [String],
        config: NapDetector.Config,
        reader: StoreReader
    ) async throws -> SleepNapCandidatesResponse {
        let dayStart = HostTimeZone.startOfDayEpoch(forDayKey: day)
            ?? Int(WeightSeries.date(forDay: day)?.timeIntervalSince1970 ?? 0)
        // Local daytime scan window [10:00, 20:00).
        let offsetAtMidnight = HostTimeZone.offsetSec(forEpoch: dayStart)
        func daytime(_ hour: Int) -> Int {
            let guess = dayStart + hour * 3600
            return guess + offsetAtMidnight - HostTimeZone.offsetSec(forEpoch: guess)
        }
        let scanFrom = daytime(10), scanTo = daytime(20)
        let strapId = reader.activeDeviceId
        let grav = try await reader.store.gravitySamples(deviceId: strapId, from: scanFrom, to: scanTo, limit: 200_000)
        let hr = try await reader.store.hrSamples(deviceId: strapId, from: scanFrom, to: scanTo, limit: 200_000)
        let sessions = try await reader.allSleepSessionsChecked(from: dayStart - 86_400, to: dayStart + 2 * 86_400)
            .filter { StoreReader.sleepEndDayKey($0.endTs) == day }
        let mainGrp = try await projectedSleep(from: day, to: day, reader: reader)[day]?.group ?? []
        let mainStarts = Set(mainGrp.map(\.startTs))
        let acceptedWindows = sessions.filter { !mainStarts.contains($0.startTs) }
            .map { (start: $0.effectiveStartTs, end: $0.endTs) }
        let restingHr = mainGrp.compactMap(\.restingHr).min()

        var cfg = config
        cfg.enabled = true
        let decision = NapDetector.evaluate(gravity: grav, hr: hr, restingHr: restingHr, config: cfg)
        guard decision.verdict == .nap, let cand = decision.candidate else {
            return SleepNapCandidatesResponse(day: day, candidates: [])
        }
        guard !mainGrp.contains(where: { $0.effectiveStartTs < cand.end && $0.endTs > cand.start }) else {
            return SleepNapCandidatesResponse(day: day, candidates: [])
        }
        let anchorHr = try await reader.store.hrSamples(deviceId: strapId, from: cand.start - 14_400,
                                                        to: cand.start, limit: 200_000)
        let staging = SleepNapStaging.twoClass(start: cand.start, end: cand.end, gravity: grav,
                                             hr: anchorHr + hr.filter { $0.ts >= cand.start },
                                             allowNoRawFallback: false)
        guard staging.qualifiedSuggestion else { return SleepNapCandidatesResponse(day: day, candidates: []) }
        let dismissedWindows = dismissedIds.compactMap { id -> (start: Int, end: Int)? in
            let parts = id.split(separator: "|")
            guard parts.count == 2, let start = Int(parts[0]), let end = Int(parts[1]), start < end else { return nil }
            return (start, end)
        }
        let resolved = SleepNapCandidate.resolve(cand, acceptedWindows: acceptedWindows,
            dismissedIds: Set(dismissedIds), dismissedWindows: dismissedWindows)
        return SleepNapCandidatesResponse(day: day, candidates: [resolved])
    }
}
