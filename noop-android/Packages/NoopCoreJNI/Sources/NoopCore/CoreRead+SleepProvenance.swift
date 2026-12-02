import Foundation
import GRDB
import StrandAnalytics
import StrandCore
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
    }

    struct SleepNapCandidatesResponse: Codable, Equatable, Sendable {
        public let day: String
        public let candidates: [SleepNapCandidate]
    }

    /// Read-only per-day sleep provenance (`read.sleepProvenance`).
    static func sleepProvenance(_ day: String, reader: StoreReader) async -> SleepNightProvenance {
        let list = await sleepProvenanceBatch(from: day, to: day, includeEmptySingleDay: day, reader: reader)
        return list.first ?? SleepNightProvenance(day: day, state: .none)
    }

    /// Read-only ascending sleep provenance range (`read.sleepProvenanceRange`), capped at 400 days.
    static func sleepProvenanceRange(from: String, to: String, reader: StoreReader) async -> [SleepNightProvenance] {
        guard let startNum = ChargeProvenanceKeys.isoEpochDay(from),
              let endNum = ChargeProvenanceKeys.isoEpochDay(to),
              startNum <= endNum else {
            return []
        }
        let cappedEndNum = min(endNum, startNum + SleepProvenanceConstants.rangeCapDays - 1)
        let cappedTo = ChargeProvenanceKeys.isoDay(fromEpochDay: cappedEndNum)
        return await sleepProvenanceBatch(from: from, to: cappedTo, includeEmptySingleDay: nil, reader: reader)
    }

    private static func sleepProvenanceBatch(
        from: String,
        to: String,
        includeEmptySingleDay: String?,
        reader: StoreReader
    ) async -> [SleepNightProvenance] {
        let ids = reader.rawComputedReadIds
        let keys = SleepProvenanceKeys.all
        let placeholders = Array(repeating: "?", count: keys.count).joined(separator: ",")
        let seriesByDay = (try? await reader.store.registryWriter.read { db -> [String: [String: [String: Double]]] in
            var selected: [String: [String: [String: Double]]] = [:]
            for id in ids {
                var lane: [String: [String: Double]] = [:]
                var args: [DatabaseValueConvertible?] = [id, from, to]
                args.append(contentsOf: keys)
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT day, key, value FROM metricSeries
                    WHERE deviceId = ? AND day BETWEEN ? AND ? AND key IN (\(placeholders))
                    """, arguments: StatementArguments(args))
                while let row = try rows.next() {
                    let day: String = row["day"]
                    let val: Double = row["value"]
                    guard val.isFinite else { continue }
                    let key: String = row["key"]
                    lane[day, default: [:]][key] = val
                }
                for (day, vals) in lane where vals["slp_schema"] != nil {
                    selected[day, default: [:]][id] = vals
                }
            }
            return selected
        }) ?? [:]

        let startEpoch = (HostTimeZone.startOfDayEpoch(forDayKey: from)
            ?? Int(WeightSeries.date(forDay: from)?.timeIntervalSince1970 ?? 0)) - 2 * 86_400
        let endEpoch = (HostTimeZone.startOfDayEpoch(forDayKey: to)
            ?? Int(WeightSeries.date(forDay: to)?.timeIntervalSince1970 ?? Date().timeIntervalSince1970)) + 2 * 86_400

        let computedSessions = await reader.unionComputedSleepSessions(from: startEpoch, to: endEpoch, limit: 4000)
        let allSessions = await reader.allSleepSessions(from: startEpoch, to: endEpoch)
        let computedByDay = Dictionary(grouping: computedSessions) { StoreReader.sleepEndDayKey($0.endTs) }
        let allByDay = Dictionary(grouping: allSessions) { StoreReader.sleepEndDayKey($0.endTs) }

        var allDays = Set(seriesByDay.keys).union(computedByDay.keys).union(allByDay.keys)
            .filter { $0 >= from && $0 <= to }
        if let single = includeEmptySingleDay { allDays.insert(single) }
        let sortedDays = allDays.sorted()

        var results: [SleepNightProvenance] = []
        results.reserveCapacity(sortedDays.count)
        for day in sortedDays {
            let compRows = (computedByDay[day] ?? []).filter { !SleepNight.isBinaryNap($0) }
            let dayAllRows = (allByDay[day] ?? []).filter { !SleepNight.isBinaryNap($0) }
            let selectedGroup = selectMainGroup(dayAllRows, store: reader.store)
            let selectedId = selectedGroup.first?.deviceId
            let dayMap: [String: Double]?
            if let selectedId {
                dayMap = seriesByDay[day]?[selectedId]
            } else {
                dayMap = ids.lazy.compactMap { seriesByDay[day]?[$0] }.first
            }

            if let dayMap,
               let decoded = SleepProvenanceKeys.decode(day: day, valuesByKey: dayMap) {
                let prov = decoded.provenance
                // Binding verification (Invariant I4): confirm (startTs, endTs, sig) still match stored rows.
                let group = selectedGroup
                if group.isEmpty {
                    results.append(prov.withState(.stale))
                } else {
                    let ordered = group.sorted { $0.startTs < $1.startTs }
                    let gStart = ordered.map(\.effectiveStartTs).min()
                    let gEnd = ordered.map(\.endTs).max()
                    let gSig = SleepProvenanceBuilder.groupSignature(ordered.map { $0.stagesJSON ?? "[]" })
                    if gStart == prov.startTs && gEnd == prov.endTs && gSig == decoded.signature
                        && group.allSatisfy({ $0.deviceId == selectedId }) {
                        results.append(prov)
                    } else {
                        results.append(prov.withState(.stale))
                    }
                }
                continue
            }

            if selectedId?.hasSuffix("-noop") == true || (selectedId == nil && !compRows.isEmpty) {
                let group = selectedGroup.isEmpty ? selectMainGroup(compRows, store: reader.store) : selectedGroup
                let ordered = group.sorted { $0.startTs < $1.startTs }
                results.append(SleepNightProvenance(
                    day: day, state: .legacy, originCode: ordered.contains(where: \.userEdited) ? 3 : 1,
                    startTs: ordered.map(\.effectiveStartTs).min(),
                    endTs: ordered.map(\.endTs).max(),
                    fragments: ordered.count
                ))
            } else if !dayAllRows.isEmpty {
                let group = selectMainGroup(dayAllRows, store: reader.store)
                let ordered = group.sorted { $0.startTs < $1.startTs }
                results.append(SleepNightProvenance(
                    day: day, state: .imported, originCode: 0,
                    startTs: ordered.map(\.effectiveStartTs).min(),
                    endTs: ordered.map(\.endTs).max(),
                    fragments: ordered.count,
                    clock: .imported
                ))
            } else {
                results.append(SleepNightProvenance(day: day, state: .none))
            }
        }
        return results
    }

    private static func selectMainGroup(_ rows: [CachedSleepSession], store: WhoopStore) -> [CachedSleepSession] {
        guard !rows.isEmpty else { return [] }
        let offset = rows.first.map { HostTimeZone.offsetSec(forEpoch: $0.endTs) } ?? HostTimeZone.currentOffsetSec()
        return SleepNight.mainGroup(rows, offsetSec: offset, habitualMidsleepSec: nil,
                                   splitMergeSessionIds: SleepNightOverrides.splitIDs(rows, store: store))
    }

    /// Read-only per-epoch columnar night payload (`read.sleepEpochs`).
    static func sleepEpochs(
        day: String,
        startTs: Int? = nil,
        includeFeatures: Bool = false,
        reader: StoreReader
    ) async throws -> SleepEpochsResponse {
        let dayStart = HostTimeZone.startOfDayEpoch(forDayKey: day)
            ?? Int(WeightSeries.date(forDay: day)?.timeIntervalSince1970 ?? 0)
        let sessions = try await reader.allSleepSessionsChecked(from: dayStart - 86_400, to: dayStart + 2 * 86_400)
            .filter { s in
                guard StoreReader.sleepEndDayKey(s.endTs) == day else { return false }
                guard let st = startTs else { return true }
                return s.startTs == st || s.effectiveStartTs == st
            }
            .sorted { $0.effectiveStartTs < $1.effectiveStartTs }

        let prov = await sleepProvenance(day, reader: reader)

        var outNights: [SleepEpochsResponse.Night] = []
        for s in sessions {
            let rowId = s.deviceId
            let computedId = rowId.flatMap { $0.hasSuffix("-noop") ? $0 : nil }
            let strapId = computedId.map { String($0.dropLast(5)) } ?? rowId ?? reader.activeDeviceId
            let isNap = SleepNight.isBinaryNap(s)
            let start = s.effectiveStartTs
            let end = s.endTs
            guard end > start else { continue }
            let n = max(1, (end - start + 29) / 30)
            let stagesJSON = s.stagesJSON ?? "[]"

            // Stage and posterior share the representative instant of each session-relative cell.
            let segments = (try? JSONDecoder().decode([StageSegment].self, from: Data(stagesJSON.utf8))) ?? []
            var stageArr = (0..<n).map { idx -> Int in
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
            let bindsNight = prov.state != .stale && (prov.startTs.map { start >= $0 } ?? false)
                && (prov.endTs.map { end <= $0 } ?? false) && !isNap
            var scMethod = isNap ? "nap2" : (bindsNight ? prov.method : nil)
            var scEngine = bindsNight ? prov.engine : nil

            if let text = rawSidecar {
                if let decoded = SleepEpochSidecar.decode(text, expectingStagesJSON: stagesJSON),
                   decoded.s == start, decoded.e == end, decoded.g == 30, decoded.n == n {
                    sidecarStatus = "ok"
                    let expanded = decoded.expand(hasConfidenceBasis: prov.confidenceBasis > 0 || decoded.m >= 2)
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
                if prov.state == .imported { return "imported" }
                if prov.state == .legacy { return "legacy" }
                if s.userEdited { return prov.originCode == 2 ? "edited_restaged" : "edited_reclipped" }
                return "detector"
            }()

            outNights.append(SleepEpochsResponse.Night(
                startTs: start, endTs: end, epochS: 30, n: n,
                source: sourceWire, method: scMethod, engine: scEngine,
                state: prov.state.rawValue, sidecar: sidecarStatus,
                stage: stageArr, kind: kindArr, confQ: confArr,
                motion: motionTrack, band: bandTrack, hr: hrTrack, rsa: rsaTrack, skinC: skinTrack
            ))
        }
        return SleepEpochsResponse(day: day, nights: outNights)
    }

    /// Read-only Phillips (2017) SRI & circular midsleep (`read.sleepRegularity`).
    static func sleepRegularity(day: String, windowDays: Int = 7, reader: StoreReader) async -> SleepRegularity {
        let clampedWindow = min(28, max(2, windowDays))
        let fromDay = HealthspanWindow.dayKey(day, plus: -(clampedWindow - 1))
        let fromStart = (HostTimeZone.startOfDayEpoch(forDayKey: fromDay)
            ?? Int(WeightSeries.date(forDay: fromDay)?.timeIntervalSince1970 ?? 0)) - 86_400
        let toEnd = (HostTimeZone.startOfDayEpoch(forDayKey: day)
            ?? Int(WeightSeries.date(forDay: day)?.timeIntervalSince1970 ?? Date().timeIntervalSince1970)) + 2 * 86_400

        let sessions = await reader.allSleepSessions(from: fromStart, to: toEnd)
        let byDay = Dictionary(grouping: sessions) { StoreReader.sleepEndDayKey($0.endTs) }

        // Outside staged windows, explicit worn Band wake/up is an observation; absent data is not.
        let strap = reader.activeDeviceId
        let firstActivity = HostTimeZone.startOfDayEpoch(forDayKey: fromDay) ?? fromStart + 86_400
        let nextDay = HealthspanWindow.dayKey(day, plus: 1)
        let lastActivity = HostTimeZone.startOfDayEpoch(forDayKey: nextDay) ?? toEnd - 86_400
        let events = (try? await reader.store.events(deviceId: strap, from: fromStart,
                                                     to: lastActivity, limit: 50_000)) ?? []
        let off = AnalyticsEngine.offWristIntervals(events: events, windowEnd: lastActivity)
        let wornCells = (try? await reader.store.registryWriter.read { db -> [Int: Bool] in
            var votes: [Int: (awake: Int, asleep: Int, absent: Bool)] = [:]
            if let hydratedSleepStates = try WhoopStore.hydrateSleepStateMap(
                db, deviceId: strap, from: firstActivity, toExclusive: lastActivity
            ) {
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT ts, fields FROM v18AuxSample
                    WHERE deviceId = ? AND ts >= ? AND ts < ?
                    """, arguments: [strap, firstActivity, lastActivity])
                while let row = try rows.next() {
                    let ts: Int = row["ts"]
                    let state: Int? = hydratedSleepStates[ts]
                    let epoch = ts / 30 * 30
                    switch OpticalContact(V18AuxCodec.unpack(row["fields"], ts: ts)) {
                    case .absent: votes[epoch, default: (0, 0, false)].absent = true
                    case .present:
                        if state == 0 || state == 3 { votes[epoch, default: (0, 0, false)].awake += 1 }
                        if state == 2 { votes[epoch, default: (0, 0, false)].asleep += 1 }
                    case .unknown: break
                    }
                }
            } else {
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT a.ts, s.state, a.fields FROM v18AuxSample a
                    LEFT JOIN sleepStateSample s ON s.deviceId = a.deviceId AND s.ts = a.ts
                    WHERE a.deviceId = ? AND a.ts >= ? AND a.ts < ?
                    """, arguments: [strap, firstActivity, lastActivity])
                while let row = try rows.next() {
                    let ts: Int = row["ts"], state: Int? = row["state"]
                    let epoch = ts / 30 * 30
                    switch OpticalContact(V18AuxCodec.unpack(row["fields"], ts: ts)) {
                    case .absent: votes[epoch, default: (0, 0, false)].absent = true
                    case .present:
                        if state == 0 || state == 3 { votes[epoch, default: (0, 0, false)].awake += 1 }
                        if state == 2 { votes[epoch, default: (0, 0, false)].asleep += 1 }
                    case .unknown: break
                    }
                }
            }
            var cells: [Int: Bool] = [:]
            for (ts, vote) in votes where !vote.absent && vote.awake >= 15 && vote.awake > vote.asleep {
                cells[ts] = !off.contains { $0.start < ts + 30 && $0.end > ts }
            }
            return cells
        }) ?? [:]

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
            let group = selectMainGroup(rows, store: reader.store)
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
                                && (s.deviceId == strap || s.deviceId == "\(strap)-noop") {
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
    static func sleepAbCompare(day: String, methods: [String], reader: StoreReader) async -> SleepAbComparison {
        let dayStart = HostTimeZone.startOfDayEpoch(forDayKey: day)
            ?? Int(WeightSeries.date(forDay: day)?.timeIntervalSince1970 ?? 0)
        let sessions = await reader.allSleepSessions(from: dayStart - 86_400, to: dayStart + 2 * 86_400)
            .filter { StoreReader.sleepEndDayKey($0.endTs) == day }
        let group = selectMainGroup(sessions, store: reader.store)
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

        let owner = ordered[0].deviceId ?? reader.activeDeviceId
        let strapId = owner.hasSuffix("-noop") ? String(owner.dropLast(5)) : owner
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

        let requested = methods.isEmpty ? ["v1", "v3", SleepStager.Challenger.hdczaWindow.rawValue] : methods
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
    static func sleepNapCandidates(
        day: String,
        dismissedIds: [String],
        config: NapDetector.Config,
        reader: StoreReader
    ) async -> SleepNapCandidatesResponse {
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
        let grav = (try? await reader.store.gravitySamples(deviceId: strapId, from: scanFrom, to: scanTo, limit: 200_000)) ?? []
        let hr = (try? await reader.store.hrSamples(deviceId: strapId, from: scanFrom, to: scanTo, limit: 200_000)) ?? []
        let sessions = await reader.allSleepSessions(from: dayStart - 86_400, to: dayStart + 2 * 86_400)
            .filter { StoreReader.sleepEndDayKey($0.endTs) == day }
        let mainGrp = selectMainGroup(sessions, store: reader.store)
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
        let anchorHr = (try? await reader.store.hrSamples(deviceId: strapId, from: cand.start - 14_400,
                                                           to: cand.start, limit: 200_000)) ?? []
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
