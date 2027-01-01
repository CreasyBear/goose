import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

public enum CoreWrite {
    private struct Written: Encodable {
        var ok: Bool = true
        let changed: Bool
        var dailyInserted: Bool? = nil
        var rowids: [String: [Int64]]? = nil
        var count: Int? = nil
        var deleted: [DeletedSleep]? = nil
        /// For `undo.run`.
        var undoId: String? = nil
    }

    private struct Failure: Error, Codable {
        let error: String
        let field: String?

        init(_ error: String, field: String? = nil) {
            self.error = error
            self.field = field
        }
    }

    private struct Ingest: Codable {
        struct HR: Codable {
            let ts, bpm: Int
            let tsSource: WriteClock
            let recvMs: Int64?
            let synced: Int?
        }
        struct RR: Codable {
            let ts, rrMs: Int
            let tsSource: WriteClock
            let recvMs: Int64?
            let srcChannel: RRSourceChannel?
            let transport: RRTransport?
            let seq, ord, tsSuspect, synced: Int?
        }
        struct Optical: Codable { let ts, red, ir: Int; let synced: Int? }
        struct Thermal: Codable { let ts, raw: Int; let aux1Raw, aux2Raw, synced: Int? }
        struct Gravity: Codable { let ts: Int; let x, y, z: Double; let dynAccel: Double?; let synced: Int? }

        let deviceId: String
        let hrSamples: [HR]?
        let rrIntervals: [RR]?
        let gravitySamples: [Gravity]?
        let skinTempSamples: [Thermal]?
        let spo2Samples: [Optical]?
        let stepsSamples: [StepSample]?
        let sleepStateSamples: [SleepStateSample]?
        let batterySamples: [BatterySample]?
        let events: [WhoopEvent]?
        let liveSession: LiveSessionRow?
        let waveformPrunes: WaveformPrunes?
        let returnRowids: Bool?
    }

    private struct HealthDay: Codable, Sendable {
        struct Sleep: Codable, Sendable {
            struct StageMinutes: Codable, Sendable {
                let stage: String
                let min: Double
            }
            let startTs, endTs: Int
            let stages: [StageSegment]?
            let stageMinutes: [StageMinutes]?
        }
        struct Workout: Codable, Sendable {
            let startTs, endTs: Int
            let sport, source: String
            let durationS, energyKcal, strain, distanceM: Double?
            let avgHr, maxHr, steps: Int?
            let zonesJSON, notes, routePolyline: String?
        }
        let deviceId, day: String
        let externalDeviceId: String?
        // Explicit external measurement provenance. A computed source is never a calibrated provider.
        let calibratedSpo2SourceId: String?
        let dailyMetric: DailyMetric?
        let sleepSessions: [Sleep]?
        let metricSeries: [MetricPoint]?
        let workouts: [Workout]?
    }

    private struct SleepMutation: Decodable, Sendable {
        enum Action: String, Decodable, Sendable { case stages, motion, sleepState, deleteByRef, editByRef }
        let deviceId: String?
        let startTs: Int?
        let action: Action
        let stages: [StageSegment]?
        let motion: [Double]?
        let states: [Int]?
        let nightRef: NightRef?
        let newStartTs, newEndTs: Int?
        let method: String?
        let motionAwareWake: Bool?

        private enum CodingKeys: String, CodingKey {
            case deviceId, startTs, action, stages, motion, states, nightRef, newStartTs, newEndTs, method, motionAwareWake
        }

        init(from decoder: Decoder) throws {
            let fields = try decoder.container(keyedBy: CodingKeys.self)
            deviceId = try fields.decodeIfPresent(String.self, forKey: .deviceId)
            startTs = try fields.decodeIfPresent(Int.self, forKey: .startTs)
            action = try fields.decode(Action.self, forKey: .action)
            stages = try fields.decodeIfPresent([StageSegment].self, forKey: .stages)
            motion = try fields.decodeIfPresent([Double].self, forKey: .motion)
            states = try fields.decodeIfPresent([Int].self, forKey: .states)
            nightRef = try fields.decodeIfPresent(NightRef.self, forKey: .nightRef)
            newStartTs = try fields.decodeIfPresent(Int.self, forKey: .newStartTs)
            newEndTs = try fields.decodeIfPresent(Int.self, forKey: .newEndTs)
            method = try fields.decodeIfPresent(String.self, forKey: .method)
            motionAwareWake = try fields.decodeIfPresent(Bool.self, forKey: .motionAwareWake)
            switch action {
            case .stages: try CoreWrite.require(stages != nil, "stages")
            case .motion: try CoreWrite.require(fields.contains(.motion), "motion")
            case .sleepState: try CoreWrite.require(fields.contains(.states), "states")
            case .deleteByRef, .editByRef: break
            }
        }
    }

    private struct Custody: Codable {
        enum Action: String, Codable { case unpair, clearRecordings, deleteDeviceData, adoptSerial }
        let action: Action
        let deviceId: String
        let serialId, peripheralId: String?
    }

    public static func run(_ op: String, json: String, store: WhoopStore) async -> String {
        let data = Data(json.utf8)
        let decoder = JSONDecoder()
        do {
            let written: Written
            switch op {
            case "write.ingestBatch":
                written = try await ingest(decoder.decode(Ingest.self, from: data), store: store)
            case "write.importHealthDay":
                written = try await importHealthDay(decoder.decode(HealthDay.self, from: data), store: store)
            case "write.sleepMutation":
                written = try await mutateSleep(decoder.decode(SleepMutation.self, from: data), store: store)
            case "write.custody":
                written = Written(changed: try await custody(decoder.decode(Custody.self, from: data), store: store))
            default: return CoreRead.json(Failure("unknownOperation"))
            }
            return CoreRead.json(written)
        } catch let error as Failure {
            return CoreRead.json(error)
        } catch let refusal as SleepWriteRefusal {
            return CoreRead.json(refusal)
        } catch let error as DecodingError {
            let path: [any CodingKey]
            switch error {
            case let .dataCorrupted(context), let .valueNotFound(_, context), let .typeMismatch(_, context):
                path = context.codingPath
            case let .keyNotFound(key, context): path = context.codingPath + [key]
            @unknown default: path = []
            }
            return CoreRead.json(Failure("invalidRequest", field: path.isEmpty ? nil : path.map(\.stringValue).joined(separator: ".")))
        } catch DeviceRegistryStore.SerialAdoptionError.pairingMismatch {
            return CoreRead.json(Failure("pairingMismatch", field: "peripheralId"))
        } catch DeviceRegistryStore.SerialAdoptionError.conflictingTarget {
            return CoreRead.json(Failure("conflictingTarget", field: "serialId"))
        } catch DeviceRegistryStore.SerialAdoptionError.conflictingUserEntries {
            return CoreRead.json(Failure("conflictingUserEntries", field: "serialId"))
        } catch {
            return CoreRead.json(Failure("writeFailed"))
        }
    }

    private static func require(_ valid: Bool, _ field: String) throws {
        guard valid else { throw Failure("invalidRequest", field: field) }
    }

    private static func identifier(_ id: String) -> Bool {
        !id.isEmpty && id == id.trimmingCharacters(in: .whitespacesAndNewlines) && !id.utf8.contains(0)
    }

    private static func timestamp(_ ts: Int) -> Bool { (1...253_402_300_799).contains(ts) }

    private static func receiptIsValid(_ ms: Int64?, source: WriteClock) -> Bool {
        ms.map { $0 > 0 } ?? (source != .phoneReceipt)
    }

    private static func ingest(_ request: Ingest, store: WhoopStore) async throws -> Written {
        try require(identifier(request.deviceId), "deviceId")
        let hr = request.hrSamples ?? [], rr = request.rrIntervals ?? []
        let gravity = request.gravitySamples ?? [], skin = request.skinTempSamples ?? [], spo2 = request.spo2Samples ?? []
        let steps = request.stepsSamples ?? [], sleep = request.sleepStateSamples ?? []
        let battery = request.batterySamples ?? [], events = request.events ?? []
        try require(hr.allSatisfy { timestamp($0.ts) && $0.bpm >= 0 && receiptIsValid($0.recvMs, source: $0.tsSource) }, "hrSamples")
        try require(rr.allSatisfy { timestamp($0.ts) && $0.rrMs > 0 && receiptIsValid($0.recvMs, source: $0.tsSource) }, "rrIntervals")
        try require(gravity.allSatisfy { timestamp($0.ts) }, "gravitySamples")
        try require(skin.allSatisfy { timestamp($0.ts) }, "skinTempSamples")
        try require(spo2.allSatisfy { timestamp($0.ts) && $0.red >= 0 && $0.ir >= 0 }, "spo2Samples")
        try require(steps.allSatisfy { timestamp($0.ts) && $0.counter >= 0 }, "stepsSamples")
        try require(sleep.allSatisfy { timestamp($0.ts) && (0...3).contains($0.state) }, "sleepStateSamples")
        try require(battery.allSatisfy { timestamp($0.ts) }, "batterySamples")
        try require(events.allSatisfy { timestamp($0.ts) && identifier($0.kind) }, "events")
        if let live = request.liveSession {
            let end = live.endTs ?? live.startTs
            try require(timestamp(live.startTs) && timestamp(end) && end >= live.startTs &&
                        live.inBandSec >= 0 && live.belowSec >= 0 && live.aboveSec >= 0 &&
                        live.pushCount >= 0 && live.easeCount >= 0, "liveSession")
        }
        if let prunes = request.waveformPrunes {
            try require([prunes.ppg, prunes.ecg, prunes.v18Aux].allSatisfy { ($0 ?? 1) > 0 }, "waveformPrunes")
        }
        let streams = Streams(
            hr: hr.map { HRSample(ts: $0.ts, bpm: $0.bpm, recvMs: $0.recvMs) },
            rr: rr.map { RRInterval(ts: $0.ts, rrMs: $0.rrMs, srcChannel: $0.srcChannel, transport: $0.transport, recvMs: $0.recvMs) },
            spo2: spo2.map { SpO2Sample(ts: $0.ts, red: $0.red, ir: $0.ir) },
            skinTemp: skin.map { SkinTempSample(ts: $0.ts, raw: $0.raw, aux1Raw: $0.aux1Raw, aux2Raw: $0.aux2Raw) },
            gravity: gravity.map { GravitySample(ts: $0.ts, x: $0.x, y: $0.y, z: $0.z, dynAccel: $0.dynAccel) },
            steps: steps, sleepState: sleep, events: events, battery: battery)
        let hotRows: IngestHotRows?
        if request.returnRowids == true {
            try require(rr.allSatisfy { ($0.seq ?? -1) >= 0 && $0.transport == nil }, "rrIntervals")
            try require(steps.isEmpty && sleep.isEmpty && battery.isEmpty && events.isEmpty &&
                        request.liveSession == nil && request.waveformPrunes == nil, "returnRowids")
            hotRows = IngestHotRows(hr: hr.map { $0.synced ?? 0 }, rr: rr.map {
                .init(seq: $0.seq ?? 0, ord: $0.ord, tsSuspect: $0.tsSuspect, synced: $0.synced ?? 0)
            }, spo2: spo2.map { $0.synced ?? 0 }, skinTemp: skin.map { $0.synced ?? 0 },
            gravity: gravity.map { $0.synced ?? 0 })
        } else {
            hotRows = nil
        }
        let result = try await store.ingestBatch(streams, deviceId: request.deviceId, hrClocks: hr.map(\.tsSource),
                                                rrClocks: rr.map(\.tsSource), liveSession: request.liveSession,
                                                prunes: request.waveformPrunes, hotRows: hotRows)
        return Written(changed: result.changed, rowids: result.rowids)
    }

    private static func importHealthDay(_ batch: HealthDay, store: WhoopStore) async throws -> Written {
        let id = batch.deviceId, external = batch.externalDeviceId ?? id
        try require(identifier(id), "deviceId")
        try require(identifier(external), "externalDeviceId")
        guard batch.day.utf8.count == 10,
              let midnight = HostTimeZone.utcMidnightEpoch(forDayKey: batch.day), timestamp(midnight),
              let bounds = HostTimeZone.dayBoundsEpoch(forDayKey: batch.day),
              HostTimeZone.dayKey(forEpoch: bounds.start + 43_200) == batch.day else {
            throw Failure("invalidRequest", field: "day")
        }
        // Health Connect keys records using the writer's recorded offset, not Android's current zone.
        let possibleDay = (midnight - 18 * 3_600)..<(midnight + 86_400 + 18 * 3_600)
        let suffix = DeviceRegistryStore.computedSuffix
        let calibrated = batch.calibratedSpo2SourceId.map {
            identifier($0) && !$0.lowercased().hasSuffix(suffix) &&
                $0 != "io.github.dx23876.noop" && !$0.hasPrefix("io.github.creasybear.goose")
        } ?? false
        let daily = batch.dailyMetric
        try require(daily == nil || daily?.day == batch.day, "dailyMetric.day")
        try require([daily?.totalSleepMin, daily?.deepMin, daily?.remMin, daily?.lightMin].allSatisfy { ($0 ?? 0) >= 0 },
                    "dailyMetric")
        let dayTimestamps: Set<Int> = [bounds.start, bounds.end - 1]
        let dailyWrite = daily.map { (row: $0, includeSpo2: calibrated && !id.lowercased().hasSuffix(suffix)) }
        var sleepWrites: [WhoopStore.ImportedHealthSleepWrite] = []
        for session in batch.sleepSessions ?? [] {
            try require(timestamp(session.startTs) && session.startTs < session.endTs &&
                        possibleDay.contains(session.endTs), "sleepSessions")
            let stages: String?
            if let minutes = session.stageMinutes {
                try require(session.stages == nil && minutes.allSatisfy { identifier($0.stage) && $0.min > 0 },
                            "sleepSessions.stageMinutes")
                stages = try stableJSON(minutes)
            } else {
                stages = try encodeStages(session.stages)
            }
            sleepWrites.append(.init(
                startTs: session.startTs,
                endTs: session.endTs,
                stagesJSON: stages,
                spanTimestamps: Array(daySpan(session.startTs, session.endTs))
            ))
        }
        var metricWrites: [MetricPoint] = []
        for point in batch.metricSeries ?? [] {
            try require(point.day == batch.day && identifier(point.key), "metricSeries")
            let key = point.key.lowercased()
            if key == "spo2_candidate" || (key == "spo2" &&
                (!calibrated || external.lowercased().hasSuffix(suffix) || !validSpo2(point.value))) { continue }
            metricWrites.append(point)
        }
        var workoutWrites: [WhoopStore.ImportedHealthWorkoutWrite] = []
        for workout in batch.workouts ?? [] {
            try require(possibleDay.contains(workout.startTs) && timestamp(workout.endTs) &&
                        workout.startTs < workout.endTs && (workout.durationS ?? 0) >= 0 &&
                        identifier(workout.sport) && identifier(workout.source), "workouts")
            workoutWrites.append(.init(
                startTs: workout.startTs, endTs: workout.endTs, sport: workout.sport, source: workout.source,
                durationS: workout.durationS, energyKcal: workout.energyKcal, avgHr: workout.avgHr,
                maxHr: workout.maxHr, strain: workout.strain, distanceM: workout.distanceM,
                zonesJSON: workout.zonesJSON, notes: workout.notes, routePolyline: workout.routePolyline,
                steps: workout.steps, spanTimestamps: Array(daySpan(workout.startTs, workout.endTs))
            ))
        }
        let outcome = try await store.importHealthDayTransaction(
            deviceId: id,
            externalDeviceId: external,
            dayTimestamps: dayTimestamps,
            daily: dailyWrite,
            sleepSessions: sleepWrites,
            metricPoints: metricWrites,
            workouts: workoutWrites
        )
        return Written(changed: outcome.changed, dailyInserted: outcome.dailyInserted)
    }

    private static func validSpo2(_ value: Double) -> Bool { value > 0 && value <= 100 }

    /// One moment in every UTC bucket of `analysisInputRevision` that the span touches. Not a day a user sees.
    static func daySpan(_ from: Int, _ to: Int) -> StrideThrough<Int> {
        stride(from: from - from % 86_400, through: to - to % 86_400, by: 86_400)
    }

    private static func encodeStages(_ rows: [StageSegment]?) throws -> String? {
        guard let rows else { return nil }
        try require(rows.allSatisfy { timestamp($0.start) && timestamp($0.end) && $0.end > $0.start &&
                                      identifier($0.stage) }, "stages")
        return try stableJSON(rows)
    }

    private static func stableJSON<T: Encodable>(_ value: T) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return String(decoding: try encoder.encode(value), as: UTF8.self)
    }

    private static func mutateSleep(_ request: SleepMutation, store: WhoopStore) async throws -> Written {
        switch request.action {
        case .deleteByRef, .editByRef:
            guard let ref = request.nightRef else { return Written(changed: false, count: 0) }
            if request.action == .deleteByRef { return try await deleteSleep(ref, store: store) }
            return try await editSleep(ref, request: request, store: store)
        default: try require(request.nightRef == nil, "nightRef")
        }
        guard let deviceId = request.deviceId, identifier(deviceId) else { throw Failure("invalidRequest", field: "deviceId") }
        guard let startTs = request.startTs, timestamp(startTs) else { throw Failure("invalidRequest", field: "startTs") }
        let track: WhoopStore.SleepSessionTrackColumn
        let value: String?
        switch request.action {
        case .stages:
            (track, value) = (.editedStages, try encodeStages(request.stages))
        case .motion:
            try require(request.motion?.allSatisfy { $0 >= 0 } ?? true, "motion")
            (track, value) = (.motion, request.motion.map(CoreRead.json))
        case .sleepState:
            try require(request.states?.allSatisfy { (0...3).contains($0) } ?? true, "states")
            (track, value) = (.sleepState, request.states.map(CoreRead.json))
        case .deleteByRef, .editByRef:
            preconditionFailure("Handle-addressed mutation already dispatched")
        }
        let outcome = try await store.updateSleepSessionTrackTransaction(
            deviceId: deviceId,
            startTs: startTs,
            track: track,
            value: value
        )
        return Written(changed: outcome.changed, count: outcome.matched ? 1 : 0)
    }

    private static func deleteSleep(_ ref: NightRef, store: WhoopStore) async throws -> Written {
        let nowMs = store.clockNowMs()
        return try await store.withSleepUndoWrite { tx in
            let (tap, deleted) = try CoreSleepActions.delete(tx, ref, nowMs: nowMs)
            return Written(changed: !deleted.isEmpty, count: deleted.count, deleted: deleted.isEmpty ? nil : deleted, undoId: tap?.id)
        }
    }

    private static func editSleep(_ ref: NightRef, request: SleepMutation, store: WhoopStore) async throws -> Written {
        guard let start = request.newStartTs, let end = request.newEndTs, timestamp(start), timestamp(end)
        else { throw Failure("invalidRequest", field: "window") }
        let staging = EditedSleepHeal.Staging(method: .stored(request.method),
                                              motionAwareWake: request.motionAwareWake ?? false)
        do {
            let undoId = UndoTap.newId()
            let nowSec = Int(store.clockNowMs() / 1_000)
            let done = try await CoreSleepActions.edit(ref, start: start, end: end, staging: staging, store: store,
                                                       now: nowSec, undoId: undoId)
            return Written(changed: done.changed, count: done.parts, undoId: done.changed ? undoId : nil)
        } catch SleepWriteRefusal.sleepChanged {
            // Android reads a count of 0 as "this record is no longer available".
            return Written(changed: false, count: 0)
        }
    }

    private static func custody(_ request: Custody, store: WhoopStore) async throws -> Bool {
        try require(identifier(request.deviceId), "deviceId")
        let registry = store.deviceRegistry
        switch request.action {
        case .unpair: return try await registry.unpair(request.deviceId)
        case .clearRecordings: return try await registry.clearRecordings(request.deviceId)
        case .deleteDeviceData: return try await registry.forgetDevice(request.deviceId)
        case .adoptSerial:
            guard let serial = request.serialId, identifier(serial), !serial.hasSuffix(DeviceRegistryStore.computedSuffix) else {
                throw Failure("invalidRequest", field: "serialId")
            }
            guard let peripheral = request.peripheralId, identifier(peripheral) else {
                throw Failure("invalidRequest", field: "peripheralId")
            }
            return try await registry.adoptVerifiedSerial(from: request.deviceId, to: serial, peripheralId: peripheral)
        }
    }
}

// MARK: - Workouts: running, finished

/// Why a workout was not saved, or what the page has to ask first. The phone words it. Nothing was written.
public enum WorkoutWriteRefusal: Error, Equatable, Sendable, Encodable {
    /// Under a minute was recorded. The page asks, and `keepShort` saves it.
    case askShort(seconds: Int)
    /// Another workout is still running. It has to be finished or discarded first.
    case anotherRunning(startTs: Int)
    /// A workout of this sport starts in the same second already. One of the two has to start at another time.
    case sameStart(startTs: Int)
    /// This one was finished or discarded already.
    case alreadyEnded
    /// The record has no start or no sport, or it cannot be read. Discarding it is the only way on.
    case unreadable
    /// The times, as `SleepEditGuard` answers. `askOverlap` is a question: `keepOverlap` saves it.
    case window(TimeWindowAnswer)
    /// A typed value that cannot be one: the field, and what it may be.
    case outOfRange(field: String, low: Double, high: Double)
    /// The workout to change or to rate is not stored any more.
    case workoutGone
    /// The store did not take it. The text is for the log.
    case notSaved(String)

    public var reason: String {
        switch self {
        case .askShort: "askShort"
        case .anotherRunning: "anotherRunning"
        case .sameStart: "sameStart"
        case .alreadyEnded: "alreadyEnded"
        case .unreadable: "unreadable"
        case let .window(answer): answer.wire.name
        case .outOfRange: "outOfRange"
        case .workoutGone: "workoutGone"
        case .notSaved: "notSaved"
        }
    }

    private enum CodingKeys: String, CodingKey { case error, seconds, startTs, overlaps, maxSeconds, field, low, high, detail }

    /// `{"error": "<reason>"}`, with what belongs to it beside it.
    public func encode(to encoder: Encoder) throws {
        var fields = encoder.container(keyedBy: CodingKeys.self)
        try fields.encode(reason, forKey: .error)
        switch self {
        case let .askShort(seconds): try fields.encode(seconds, forKey: .seconds)
        case let .anotherRunning(startTs), let .sameStart(startTs): try fields.encode(startTs, forKey: .startTs)
        case let .window(answer):
            try fields.encodeIfPresent(answer.wire.overlaps, forKey: .overlaps)
            try fields.encodeIfPresent(answer.wire.maxSeconds, forKey: .maxSeconds)
        case let .outOfRange(field, low, high):
            try fields.encode(field, forKey: .field)
            try fields.encode(low, forKey: .low)
            try fields.encode(high, forKey: .high)
        case let .notSaved(detail): try fields.encode(detail, forKey: .detail)
        case .alreadyEnded, .unreadable, .workoutGone: break
        }
    }
}

extension CoreWrite {
    /// What a phone hands over while a workout runs: all of it, or the readings since the last save.
    public struct RunningPart: Decodable, Sendable {
        let start: Double
        let sport: String
        let deviceId: String?
        let zoneLowerBPM, zoneUpperBPM: [Double]?
        let pauses: [WorkoutRecordingTimeline.Pause]?
        let readings: [WorkoutRecordingTimeline.TimedReading]?
        let distanceM: Double?
        let route: String?
    }

    /// Keeps the running workout, so that it is there after a restart. Called at the start, at a pause, and every few
    /// seconds. Refused while another one is running, and after this one was finished or discarded.
    public static func saveRunningWorkout(_ workout: WorkoutRecordingTimeline, store: WhoopStore) async throws {
        try await reported {
            let prepared = try validatedRunningPayload(workout)
            try await store.saveRunningWorkoutTransaction(startTs: prepared.startTs, payloadJSON: prepared.payloadJSON)
        }
    }

    /// The same for a phone that holds no record of its own: the store's is read, added to and kept, at once. The distance
    /// is the whole one at `now`.
    public static func addToRunningWorkout(_ part: RunningPart, store: WhoopStore, now: Double) async throws {
        try await reported {
            try await store.mutateRunningWorkoutTransaction { running in
                var workout: WorkoutRecordingTimeline
                guard part.start > 0, part.start < latest else { throw WorkoutWriteRefusal.unreadable }
                if let running, running.startTs == Int(part.start) {
                    workout = try decoded(running.payloadJSON)
                } else {
                    workout = WorkoutRecordingTimeline(zoneUpperBPM: part.zoneUpperBPM ?? [], zoneLowerBPM: part.zoneLowerBPM)
                    workout.startUnixSeconds = part.start
                }
                workout.sport = part.sport
                workout.deviceId = part.deviceId ?? workout.deviceId
                workout.routePolyline = part.route ?? workout.routePolyline
                workout.take(pauses: part.pauses ?? [], readings: part.readings ?? [])
                if let distance = part.distanceM { workout.recordDistance(distance, atUnixSeconds: now) }
                return try validatedRunningPayload(workout)
            }
        }
    }

    /// The workout that was running when the app stopped, or nil. A record that cannot be read is an error and not nil.
    public static func runningWorkout(store: WhoopStore) async throws -> WorkoutRecordingTimeline? {
        try await reported {
            try await store.runningWorkoutSnapshot().map { try decoded($0.payloadJSON) }
        }
    }

    /// Discards the running workout. False when none was running.
    @discardableResult
    public static func discardRunningWorkout(store: WhoopStore) async throws -> Bool {
        try await reported { try await store.discardRunningWorkoutTransaction() }
    }

    /// Ends the running workout at `end` and saves it once: row, recording and energy source, and the running record goes,
    /// all in one transaction. Nil when nothing is running, so a second Finish changes nothing.
    ///
    /// Its times have the limits of a typed workout: the end is after the start, not after `now`, and at most a day after the
    /// start. One left running for longer is refused as too long and keeps running, whole, until it is given an end inside
    /// that day or discarded: nothing in it says when the user stopped. Another workout in the same hours is not asked about,
    /// because this one was recorded. Under a minute is asked about. A rating is saved with it or not at all.
    ///
    /// It leaves no copy for `CoreUndo`: nobody can type a recording again, so what takes it back is a delete, and that can be undone.
    ///
    /// A workout without heart rate is stored without strain and without energy, and no energy source is written: an
    /// estimate is worked out when a page shows the workout (`CoreRead.workoutEnergy`), and is not kept as a fact.
    @discardableResult
    public static func finishWorkout(store: WhoopStore, deviceId: String, at end: Double, body: WorkoutRecordingTimeline.Body,
                                     rating: Double? = nil, keepShort: Bool = false,
                                     now: Int = Int(Date().timeIntervalSince1970)) async throws -> WorkoutKey? {
        try await reported {
            try require(rating, in: TrainingSessionRating.range, "rating")
            guard end > 0 else { throw WorkoutWriteRefusal.window(.endNotAfterStart) }
            guard end < latest else { throw WorkoutWriteRefusal.window(.endsInFuture) }
            let priced = try await EnergyCorrections.withCeiling(body, atUnixSeconds: end, store: store, deviceId: deviceId)
            return try await store.finishRunningWorkoutTransaction { running in
                var workout = try decoded(running.payloadJSON)
                // A pause that is still open lasts to the end.
                workout.endPause(atUnixSeconds: end)
                workout.endUnixSeconds = end
                guard let start = workout.startUnixSeconds, workout.sport?.isEmpty == false else { throw WorkoutWriteRefusal.unreadable }
                let answer = SleepEditGuard.check(.workout, start: Int(start), end: Int(end), now: now, stored: [])
                guard answer == .ok else { throw WorkoutWriteRefusal.window(answer) }
                guard let active = workout.activeSeconds(atUnixSeconds: end) else { throw WorkoutWriteRefusal.unreadable }
                guard keepShort || active >= Double(WorkoutSource.minManualSpanSeconds) else {
                    throw WorkoutWriteRefusal.askShort(seconds: Int(active))
                }
                guard let row = workout.workout(endingAt: end, body: priced) else { throw WorkoutWriteRefusal.unreadable }
                let owner = workout.deviceId ?? deviceId
                return WhoopStore.FinishedRunningWorkoutCommit(
                    row: row,
                    owner: owner,
                    payloadJSON: try encoded(workout),
                    routePolyline: workout.routePolyline,
                    energySource: workout.energy(atUnixSeconds: end, body: priced)?.provenance.mark,
                    rating: rating
                )
            }
        }
    }

    /// A workout the user typed in, or one they changed.
    public struct TypedWorkout: Decodable, Sendable {
        public var start, end: Int
        public var sport: String
        /// 0 to 21, as the pages show strain.
        public var strain: Double?
        public var avgHr: Int?
        public var energyKcal, distanceM: Double?
        public var notes: String?
        /// 1 to 10, how hard it was.
        public var rating: Double?
        /// The user took the rating away. It goes with the save, so a save that is refused leaves it.
        public var unrated: Bool?

        public init(start: Int, end: Int, sport: String, strain: Double? = nil, avgHr: Int? = nil, energyKcal: Double? = nil,
                    distanceM: Double? = nil, notes: String? = nil, rating: Double? = nil, unrated: Bool? = nil) {
            self.start = start; self.end = end; self.sport = sport; self.strain = strain; self.avgHr = avgHr
            self.energyKcal = energyKcal; self.distanceM = distanceM; self.notes = notes; self.rating = rating
            self.unrated = unrated
        }
    }

    /// Saves a typed workout and its rating, both or neither. With `replacing` it changes that one: a value that is not
    /// given stays as it was. Its times are checked inside the write, against the store. Over another workout it asks
    /// (`keepOverlap`), and one of the same sport with the same start it refuses (`sameStart`).
    @discardableResult
    public static func saveWorkout(_ typed: TypedWorkout, deviceId: String, replacing old: WorkoutKey? = nil,
                                   keepOverlap: Bool = false, store: WhoopStore, now: Int,
                                   undoId: String = UndoTap.newId()) async throws -> WorkoutKey {
        try await reported {
            let sport = typed.sport.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !sport.isEmpty else { throw WorkoutWriteRefusal.unreadable }
            try require(typed.strain, in: 0...21, "strain")
            try require(typed.rating, in: TrainingSessionRating.range, "rating")
            try require(typed.avgHr.map(Double.init), in: 25...250, "avgHr")
            try require(typed.energyKcal, in: 0...20_000, "energyKcal")
            try require(typed.distanceM, in: 0...1_000_000, "distanceM")
            let tapRecord = tap(
                old == nil ? .added : .changed,
                WorkoutKey(deviceId: deviceId, startTs: typed.start, sport: sport),
                id: undoId,
                now: now
            )
            return try await store.saveTypedWorkoutTransaction(
                deviceId: deviceId,
                start: typed.start,
                end: typed.end,
                sport: sport,
                replacing: old,
                tap: tapRecord,
                energyKcal: typed.energyKcal,
                avgHr: typed.avgHr,
                strainScaled: typed.strain.map { $0 / UnitFormatter.effortScaleFactor },
                distanceM: typed.distanceM,
                notes: typed.notes,
                rating: typed.rating,
                unrated: typed.unrated == true,
                now: now,
                namespacesForRegisteredWhoopIds: { registeredWhoops in
                    let rawIds = StoreReader.resolveSourceIDs(
                        for: .raw,
                        activeDeviceId: DeviceOrigin.physicalId(from: deviceId),
                        registeredWhoopIds: registeredWhoops
                    ).map(\.value)
                    return StoreReader.workoutNamespaces(rawIds: rawIds)
                },
                validateAndResolveDuration: { overlapping, dismissed, before, priorRecordingJSON in
                    let stored = overlapping.compactMap { entry -> StoredWindow? in
                        guard !WorkoutSource.isDismissed(entry.row, spans: dismissed) else { return nil }
                        return StoredWindow(
                            kind: .workout,
                            id: id(of: WorkoutKey(deviceId: entry.deviceId, startTs: entry.row.startTs, sport: entry.row.sport)),
                            start: entry.row.startTs,
                            end: entry.row.endTs
                        )
                    }
                    let answer = SleepEditGuard.check(
                        .workout,
                        start: typed.start,
                        end: typed.end,
                        now: now,
                        stored: stored.filter { $0.id != old.map(id(of:)) }
                    )
                    switch answer {
                    case .ok: break
                    case .askOverlap where keepOverlap: break
                    default: throw WorkoutWriteRefusal.window(answer)
                    }
                    if old != nil, before == nil {
                        throw WorkoutWriteRefusal.workoutGone
                    }
                    let length = before.flatMap {
                        activeLength(of: $0, priorRecordingJSON: priorRecordingJSON, from: typed.start, to: typed.end)
                    }
                    return length ?? Double(typed.end - typed.start)
                }
            )
        }
    }

    public enum WorkoutDeleteError: Error, Equatable, Sendable {
        case emptyActionId
        case conflictingActionId
        case staleRevision(expected: UInt64, actual: UInt64)
        case invalidRevision
    }

    public struct WorkoutDeletion: Sendable {
        /// The original tap identifies the committed action even after Undo has been consumed or erased.
        public let tap: UndoTap
        public let revision: UInt64
        public let replayed: Bool
        public let undoAvailable: Bool
    }

    private struct StoredDeletion: Codable {
        let device: String
        let start: Int
        let sport: String
        let source: GooseClock.Mode
        let expected: UInt64?
        let committed: UInt64
        let tap: UndoTap
    }

    private static let workoutRevisionKey = "core.workout.delete.revision"

    private static func checkedRevision(_ value: String?) throws -> UInt64 {
        guard let value else { return 0 }
        guard let revision = UInt64(value) else { throw WorkoutDeleteError.invalidRevision }
        return revision
    }

    public static func workoutDeleteRevision(store: WhoopStore, actionId: String? = nil) throws -> UInt64 {
        if let actionId, let saved = try store.getThrowing(receiptKey(actionId.trimmingCharacters(in: .whitespacesAndNewlines))),
           let expected = try JSONDecoder().decode(StoredDeletion.self, from: Data(saved.utf8)).expected {
            return expected
        }
        return try checkedRevision(store.getThrowing(workoutRevisionKey))
    }

    private static func receiptKey(_ actionId: String) -> String {
        "core.workout.delete.action." + Data(actionId.utf8).base64EncodedString()
    }

    package static func hasWorkoutDeletion(_ actionId: String, store: WhoopStore) throws -> Bool {
        try store.getThrowing(receiptKey(actionId)) != nil
    }

    /// A receipt alone cannot establish availability. Use the same clock and snapshot as the Undo list.
    package static func openWorkoutDeletion(_ id: String, store: WhoopStore) async throws -> UndoTap? {
        try await CoreUndo.list(store: store).first {
            $0.id == id && $0.thing == .workout && $0.act == .deleted
        }
    }

    /// The receipt outlives the Undo copy. A retry after Undo must leave the restored row alone.
    public static func deleteWorkout(_ key: WorkoutKey, store: WhoopStore, nowMs: Int64, actionId: String,
                                     source: GooseClock.Mode, expectedRevision: UInt64?) async throws -> WorkoutDeletion {
        try await deleteWorkout(key, store: store, nowMs: nowMs, actionId: actionId, source: source,
                                expectedRevision: expectedRevision, sessionRevision: 0)
    }

    package static func deleteWorkout(_ key: WorkoutKey, store: WhoopStore, nowMs: Int64, actionId: String,
                                      source: GooseClock.Mode, expectedRevision: UInt64?,
                                      sessionRevision: UInt64) async throws -> WorkoutDeletion {
        let action = actionId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !action.isEmpty else { throw WorkoutDeleteError.emptyActionId }
        let slot = receiptKey(action)
        try Task.checkCancellation()
        let tap = UndoTap(.workout, .deleted, id: UndoTap.newId(), name: key.sport, moment: key.startTs,
                          day: HostTimeZone.dayKey(forEpoch: key.startTs), nowMs: nowMs)
        return try await reported {
            guard let outcome = try await store.deleteWorkoutWithReceiptTransaction(
                key: key,
                receiptSlotKey: slot,
                revisionHostKey: workoutRevisionKey,
                tap: tap,
                checkExistingReceipt: { value in
                    let saved = try JSONDecoder().decode(StoredDeletion.self, from: Data(value.utf8))
                    guard saved.source == source, saved.expected == expectedRevision,
                          saved.device.utf8.elementsEqual(key.deviceId.utf8), saved.start == key.startTs,
                          saved.sport.utf8.elementsEqual(key.sport.utf8),
                          saved.tap.act == .deleted, saved.tap.thing == .workout else {
                        throw WorkoutDeleteError.conflictingActionId
                    }
                    return (tap: saved.tap, revision: saved.committed)
                },
                verifyAndAdvanceRevision: { storedValue in
                    let revision = try max(sessionRevision, checkedRevision(storedValue))
                    if let expectedRevision, expectedRevision != revision {
                        throw WorkoutDeleteError.staleRevision(expected: expectedRevision, actual: revision)
                    }
                    guard revision < UInt64.max else { throw WorkoutDeleteError.invalidRevision }
                    let committed = revision + 1
                    let record = StoredDeletion(
                        device: key.deviceId, start: key.startTs, sport: key.sport, source: source,
                        expected: expectedRevision, committed: committed, tap: tap
                    )
                    let encodedReceipt = String(decoding: try JSONEncoder().encode(record), as: UTF8.self)
                    return (committedRevision: committed, encodedReceipt: encodedReceipt)
                }
            ) else {
                throw WorkoutWriteRefusal.workoutGone
            }
            // The initial commit wrote the tap and receipt together. Only a replay needs a fresh read.
            let available = outcome.replayed
                ? try await openWorkoutDeletion(outcome.tap.id, store: store) == outcome.tap
                : true
            return WorkoutDeletion(tap: outcome.tap, revision: outcome.revision, replayed: outcome.replayed,
                                   undoAvailable: available)
        }
    }

    @discardableResult
    public static func deleteWorkout(_ key: WorkoutKey, store: WhoopStore, now: Int) async throws -> UndoTap {
        try await deleteWorkout(key, store: store, nowMs: Int64(now) * 1_000, actionId: UUID().uuidString,
                                source: .live, expectedRevision: nil).tap
    }

    private static func tap(_ act: UndoTap.Act, _ key: WorkoutKey, id: String = UndoTap.newId(), now: Int) -> UndoTap {
        UndoTap(.workout, act, id: id, name: key.sport, moment: key.startTs, day: HostTimeZone.dayKey(forEpoch: key.startTs), nowMs: Int64(now) * 1_000)
    }

    /// How long a workout was under new times: without its pauses. The recording says when they were. Without one only their sum is
    /// known, and it stays, unless the new times leave no room for it.
    private static func activeLength(of row: WorkoutRow, priorRecordingJSON: String?, from: Int, to: Int) -> Double? {
        if (row.startTs, row.endTs) == (from, to) { return row.durationS }
        let span = Double(to - from)
        if let payload = priorRecordingJSON,
           let recording = try? JSONDecoder().decode(WorkoutRecordingTimeline.self, from: Data(payload.utf8)) {
            return max(1, span - recording.pausedSeconds(fromUnixSeconds: Double(from), to: Double(to)))
        }
        let paused = row.durationS.map { max(0, Double(row.endTs - row.startTs) - $0) } ?? 0
        return paused < span ? span - paused : nil
    }

    /// Rates a stored workout, or takes its rating away with nil.
    public static func rateWorkout(_ key: WorkoutKey, rating: Double?, store: WhoopStore, now: Int, undoId: String = UndoTap.newId()) async throws {
        try await reported {
            try require(rating, in: TrainingSessionRating.range, "rating")
            let found = try await store.rateStoredWorkoutTransaction(
                key: key,
                rating: rating,
                at: now,
                tap: tap(.changed, key, id: undoId, now: now)
            )
            guard found else { throw WorkoutWriteRefusal.workoutGone }
        }
    }

    /// The user's rating of a workout, nil when there is none. Without a sport it is that of any workout that starts then.
    public static func workoutRating(startTs: Int, sport: String? = nil, store: WhoopStore) async throws -> TrainingSessionRating? {
        try await reported { try await store.manualRating(startTs: startTs, sport: sport) }
    }

    /// `StoredWindow.id` of a workout.
    static func id(of key: WorkoutKey) -> String { "\(key.deviceId):\(key.startTs):\(key.sport)" }

    private static func require(_ value: Double?, in range: ClosedRange<Double>, _ field: String) throws {
        guard let value, !range.contains(value) else { return }
        throw WorkoutWriteRefusal.outOfRange(field: field, low: range.lowerBound, high: range.upperBound)
    }

    /// The last second a store takes, as `timestamp`.
    private static let latest = 253_402_300_799.0

    /// Only a record that `decoded` will read again is kept.
    private static func validatedRunningPayload(_ workout: WorkoutRecordingTimeline) throws -> (startTs: Int, payloadJSON: String) {
        guard workout.isValid, let start = workout.startUnixSeconds, start < latest, workout.sport?.isEmpty == false
        else { throw WorkoutWriteRefusal.unreadable }
        return (startTs: Int(start), payloadJSON: try encoded(workout))
    }

    private static func encoded(_ workout: WorkoutRecordingTimeline) throws -> String {
        String(decoding: try JSONEncoder().encode(workout), as: UTF8.self)
    }

    private static func decoded(_ payload: String) throws -> WorkoutRecordingTimeline {
        guard let workout = try? JSONDecoder().decode(WorkoutRecordingTimeline.self, from: Data(payload.utf8)), workout.isValid
        else { throw WorkoutWriteRefusal.unreadable }
        return workout
    }

    /// Every failure a phone gets has a reason. The store's own become `notSaved`.
    private static func reported<T>(_ work: () async throws -> T) async throws -> T {
        do { return try await work() }
        catch is CancellationError { throw CancellationError() }
        catch let error as WorkoutDeleteError { throw error }
        catch let refusal as WorkoutWriteRefusal { throw refusal }
        catch let WhoopStore.RunningWorkoutError.anotherRunning(startTs) { throw WorkoutWriteRefusal.anotherRunning(startTs: startTs) }
        catch let taken as WhoopStore.SameStart { throw WorkoutWriteRefusal.sameStart(startTs: taken.startTs) }
        catch WhoopStore.RunningWorkoutError.alreadyEnded { throw WorkoutWriteRefusal.alreadyEnded }
        catch { throw WorkoutWriteRefusal.notSaved(String(describing: error)) }
    }
}
