import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore

/// What the user corrects or records: nights, naps and workouts, for Android. An answer is the value, nothing stored
/// (`null` or an empty list), or `{"error": "<reason>"}` with the reason as the core gave it. Every write answers with `undoId`, the id of
/// its Undo in `undo.list`. A replay keeps that id even when `undoAvailable` is false.
enum CoreRecordOps {
    /// Nil for a name that is not one of these.
    static func run(_ op: String, args: [String: Any], reader: StoreReader, store: WhoopStore) async -> String? {
        let nowMs = store.clockNowMs()
        let seconds = Double(nowMs) / 1_000
        let now = Int(seconds), undoId = UndoTap.newId()
        do {
            switch op {
            case "sleep.checkWindow": return try await checkWindow(args, reader: reader, store: store, now: now)
            case "sleep.editNight":
                try await CoreSleepActions.editNight(try nightRef(args), start: try int(args, "start"), end: try int(args, "end"),
                                                     store: store, now: now, undoId: undoId)
            case "sleep.editStages":
                try await CoreSleepActions.editStages(try nightRef(args), stages: try record([StageSegment].self, args, "stages"),
                                                      store: store, now: now, undoId: undoId)
            case "sleep.undoEdit":
                try await CoreSleepActions.undoEdit(try nightRef(args), store: store, now: now, undoId: undoId)
            case "sleep.addNap":
                try await CoreSleepActions.addNap(strapId: reader.activeDeviceId, start: try int(args, "start"),
                                                  end: try int(args, "end"), store: store, now: now, undoId: undoId)
            case "sleep.tonightNeed":
                return CoreRead.json(try await CoreTonightNeed.read(reader: reader))
            case "sleep.bedtime":
                let asked = try whole(BedtimeArgs.self, args)
                guard let day = PkLocalDate(iso: asked.dayIso) else { throw MissingField(name: "dayIso") }
                return CoreRead.json(try await GooseBedtime.read(on: day, zone: asked.zone.pkZone, logged: asked.loggedEpochSec,
                                                                 planned: asked.plannedEpochSec, reader: reader))
            case "workout.saveRunning":
                try await CoreWrite.addToRunningWorkout(try whole(CoreWrite.RunningPart.self, args), store: store,
                                                        now: seconds)
            case "workout.readRunning":
                return CoreRead.json(try await CoreWrite.runningWorkout(store: store).map { Running($0, now: seconds) })
            case "workout.discardRunning":
                return CoreRead.json(["discarded": try await CoreWrite.discardRunningWorkout(store: store)])
            case "workout.finish":
                let saved = try await CoreWrite.finishWorkout(
                    store: store, deviceId: reader.activeDeviceId,
                    at: number(args, "end") ?? Double(now), body: body(args),
                    rating: number(args, "rating"), keepShort: args["keepShort"] as? Bool ?? false, now: now)
                return CoreRead.json(saved.map { Saved($0) })
            case "workout.save":
                let old = try (args["replacing"] as? [String: Any]).map { try key($0, reader) }
                return CoreRead.json(Saved(try await CoreWrite.saveWorkout(
                    try whole(CoreWrite.TypedWorkout.self, args), deviceId: old?.deviceId ?? reader.activeDeviceId, replacing: old,
                    keepOverlap: args["keepOverlap"] as? Bool ?? false, store: store, now: now, undoId: undoId), undoId: undoId))
            case "workout.rate":
                try await CoreWrite.rateWorkout(try key(args, reader), rating: number(args, "rating"), store: store, now: now, undoId: undoId)
            case "workout.delete":
                let workout = try key(args, reader)
                let actionId: String
                if let supplied = args["actionId"] {
                    guard let id = supplied as? String, !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    else { throw MissingField(name: "actionId") }
                    actionId = id
                } else {
                    actionId = UUID().uuidString
                }
                let revision = try CoreWrite.workoutDeleteRevision(store: store, actionId: actionId)
                let deletion = try await CoreWrite.deleteWorkout(workout, store: store, nowMs: nowMs, actionId: actionId,
                                                                 source: .live, expectedRevision: revision)
                // Keep the action's original id for reconciliation even after the Undo window closes.
                return CoreRead.json(DeletedWorkout(undoId: deletion.tap.id, replayed: deletion.replayed, undoAvailable: deletion.undoAvailable,
                                                    madeAtMs: deletion.tap.madeAtMs, endsAtMs: deletion.tap.endsAtMs))
            case "workout.readRating":
                return CoreRead.json(try await CoreWrite.workoutRating(startTs: try int(args, "startTs"), sport: args["sport"] as? String,
                                                                         store: store))
            case "live.read":
                return CoreRead.json(Live(readings: try record([LiveReading].self, args, "readings"),
                                          beats: args["beats"] == nil ? nil : try record([Beat].self, args, "beats"),
                                          now: number(args, "now") ?? seconds,
                                          seconds: number(args, "seconds") ?? 120))
            default: return nil
            }
            return CoreRead.json(Done(undoId: undoId))
        } catch let refusal as SleepWriteRefusal {
            return CoreRead.json(refusal)
        } catch let refusal as WorkoutWriteRefusal {
            return CoreRead.json(refusal)
        } catch CoreWrite.WorkoutDeleteError.conflictingActionId {
            return #"{"error":"conflictingActionId"}"#
        } catch CoreWrite.WorkoutDeleteError.staleRevision {
            return #"{"error":"staleRevision"}"#
        } catch CoreWrite.WorkoutDeleteError.invalidRevision {
            return #"{"error":"corrupt"}"#
        } catch let field as MissingField {
            return CoreRead.json(["error": "invalidArguments", "field": field.name])
        } catch {
            return CoreUndoOps.failure(error)
        }
    }

    private struct MissingField: Error { let name: String }

    private struct Done: Encodable { let ok = true, undoId: String }

    private struct DeletedWorkout: Encodable {
        let ok = true, undoId: String
        let replayed, undoAvailable: Bool
        let madeAtMs, endsAtMs: Int64
    }

    private static func int(_ args: [String: Any], _ name: String) throws -> Int {
        guard let value = (args[name] as? NSNumber)?.intValue else { throw MissingField(name: name) }
        return value
    }

    /// A record of the core's own type inside the arguments.
    private static func record<T: Decodable>(_ type: T.Type, _ args: [String: Any], _ name: String) throws -> T {
        guard let value = args[name], JSONSerialization.isValidJSONObject(value),
              let record = try? JSONDecoder().decode(type, from: JSONSerialization.data(withJSONObject: value))
        else { throw MissingField(name: name) }
        return record
    }

    /// The arguments themselves as one record of the core.
    private static func whole<T: Decodable>(_ type: T.Type, _ args: [String: Any]) throws -> T {
        do { return try JSONDecoder().decode(type, from: JSONSerialization.data(withJSONObject: args)) }
        catch let DecodingError.keyNotFound(key, _) { throw MissingField(name: key.stringValue) }
        catch { throw MissingField(name: "arguments") }
    }

    private static func nightRef(_ args: [String: Any]) throws -> NightRef { try record(NightRef.self, args, "nightRef") }

    /// `sleep.bedtime`: the two facts that only the phone has. The core reads the nights.
    private struct BedtimeArgs: Decodable {
        let dayIso: String
        let zone: GooseZoneRecord
        let loggedEpochSec, plannedEpochSec: Int64?
    }

    private struct Window: Encodable {
        let answer: String
        let overlaps: StoredWindow?
        let maxSeconds: Int?
    }

    /// `{kind, start, end}`, with `nightRef` when a night or a nap is being changed, and `workoutId` when a workout is.
    private static func checkWindow(_ args: [String: Any], reader: StoreReader, store: WhoopStore,
                                    now: Int) async throws -> String {
        guard let kind = (args["kind"] as? String).flatMap(TimeWindowKind.init(rawValue:)) else { throw MissingField(name: "kind") }
        var ref: NightRef?
        if args["nightRef"] != nil { ref = try nightRef(args) }
        let answer = try await CoreSleepActions.checkWindow(
            kind, start: try int(args, "start"), end: try int(args, "end"), strapId: reader.activeDeviceId,
            editing: ref, replacing: args["workoutId"] as? String, store: store, now: now).wire
        return CoreRead.json(Window(answer: answer.name, overlaps: answer.overlaps, maxSeconds: answer.maxSeconds))
    }

    // MARK: - Live heart rate

    private struct Beat: Decodable { let ts, rrMs: Int }

    /// What every page that shows a live heart rate draws from: the number, the stretches of the chart, and the HRV.
    private struct Live: Encodable {
        struct Point: Encodable { let at: Double, bpm: Int }
        struct Variability: Encodable {
            var ms: Double?, beats, seconds, missing: Int?
            var noisy: Bool?
        }
        /// Nil when the last reading is too old, or the strap is off the wrist.
        let bpm: Int?
        let stretches: [[Point]]
        let hrv: Variability?

        init(readings: [LiveReading], beats: [Beat]?, now: Double, seconds: Double) {
            bpm = readings.max { $0.at < $1.at }?.value(now: now)
            stretches = LiveReading.stretches(readings, in: (now - max(0, seconds))...now)
                .map { $0.map { Point(at: $0.at, bpm: $0.bpm) } }
            hrv = beats.map { beats in
                switch LiveHRV.resolve(beats.map { RRInterval(ts: $0.ts, rrMs: $0.rrMs) }, now: now) {
                case let .value(ms, beats, seconds): Variability(ms: ms, beats: beats, seconds: seconds)
                case let .tooFew(missing): Variability(missing: missing)
                case .tooNoisy: Variability(noisy: true)
                }
            }
        }
    }

    // MARK: - Workouts

    /// `{weightKg, heightCm, age, sex, maxHR, restingHR}`, each only when it is known.
    private static func body(_ args: [String: Any]) -> WorkoutRecordingTimeline.Body {
        let maxHR = number(args, "maxHR")
        var profile: UserProfile?
        if let weight = number(args, "weightKg"), let height = number(args, "heightCm"), let age = number(args, "age") {
            profile = UserProfile(weightKg: weight, heightCm: height, age: age, sex: args["sex"] as? String ?? "nonbinary", maxHR: maxHR)
        }
        return .init(profile: profile, maxHR: maxHR, restingHR: number(args, "restingHR"))
    }

    private static func number(_ args: [String: Any], _ name: String) -> Double? { (args[name] as? NSNumber)?.doubleValue }

    /// `{startTs, sport}`, and `deviceId` when it is not the strap worn now.
    private static func key(_ args: [String: Any], _ reader: StoreReader) throws -> WorkoutKey {
        guard let sport = args["sport"] as? String, !sport.isEmpty else { throw MissingField(name: "sport") }
        return WorkoutKey(deviceId: args["deviceId"] as? String ?? reader.activeDeviceId, startTs: try int(args, "startTs"), sport: sport)
    }

    private struct Saved: Encodable {
        let deviceId: String, startTs: Int, sport: String, undoId: String?
        init(_ key: WorkoutKey, undoId: String? = nil) {
            deviceId = key.deviceId; startTs = key.startTs; sport = key.sport; self.undoId = undoId
        }
    }

    /// The running workout as a page needs it after a restart, with the clock worked out.
    private struct Running: Encodable {
        struct Beat: Encodable { let at: Double, bpm: Int, zone: Int? }
        let start: Double?
        let sport, deviceId, route: String?
        let pauses: [WorkoutRecordingTimeline.Pause]
        let paused: Bool
        let activeSeconds: Double?
        let readings: [Beat]
        let zoneSeconds: [Double]
        let distanceM: Double

        init(_ workout: WorkoutRecordingTimeline, now: Double) {
            let from = workout.startUnixSeconds, held = workout.pauses ?? []
            start = from
            sport = workout.sport; deviceId = workout.deviceId; route = workout.routePolyline
            pauses = held
            paused = workout.isPaused(atUnixSeconds: now)
            activeSeconds = workout.activeSeconds(atUnixSeconds: now)
            readings = workout.readings.map { beat in
                Beat(at: WorkoutRecordingEvents.wallTime(activeSeconds: beat.seconds, start: from ?? 0, pauses: held),
                     bpm: beat.bpm, zone: beat.zone)
            }
            zoneSeconds = workout.zoneSeconds(at: activeSeconds ?? 0)
            distanceM = workout.distanceM
        }
    }
}
