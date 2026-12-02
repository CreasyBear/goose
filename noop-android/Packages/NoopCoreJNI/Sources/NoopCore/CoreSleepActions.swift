import Foundation
import StrandAnalytics
import StrandCore
import WhoopStore

enum CoreSleepActions {
    private struct Request: Decodable {
        let deviceId, nightDate: String
        let sessionId: String?
        let sessionIds: [String]?
    }

    private struct Confirmed: Encodable {
        let ok = true
        let deviceId, nightDate, sessionId: String
        let confirmedEndEpochMs: Int
    }

    private struct Merged: Encodable {
        let ok = true
        let deviceId, nightDate: String
        let sessionIds: [String]
        let gapMinutes: Double
    }

    private struct Overrides: Encodable {
        let wakeConfirm: SleepNightOverrides.WakeConfirm?
        let splitMerge: SleepNightOverrides.SplitMerge?

        enum CodingKeys: CodingKey { case wakeConfirm, splitMerge }
        func encode(to encoder: Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(wakeConfirm, forKey: .wakeConfirm)
            try values.encode(splitMerge, forKey: .splitMerge)
        }
    }

    static func run(_ op: String, json: String, store: WhoopStore) async -> String {
        guard json.utf8.count <= 65536 else { return #"{"error":"invalidArguments"}"# }
        let data = Data(json.utf8)
        let r: Request
        let endEpochMs: Int?
        do {
            endEpochMs = try SleepActionJSON.validatedWakeEpochMs(json)
            r = try JSONDecoder().decode(Request.self, from: data)
        } catch { return #"{"error":"invalidArguments"}"# }
        let now = Int(Date().timeIntervalSince1970 * 1000)
        do {
            let scope = try SleepNightOverrides(deviceId: r.deviceId, nightDate: r.nightDate)
            switch op {
            case "sleep.confirmWake":
                guard let id = r.sessionId, id.utf8.count <= 280, let end = endEpochMs else {
                    return #"{"error":"invalidArguments"}"#
                }
                try await scope.confirmWake(store: store, sessionId: id, endEpochMs: end, nowEpochMs: now)
                return CoreRead.json(Confirmed(deviceId: r.deviceId, nightDate: r.nightDate, sessionId: id,
                                               confirmedEndEpochMs: end))
            case "sleep.clearWakeConfirm", "sleep.unmergeSplit":
                let cleared = try scope.clear(op == "sleep.unmergeSplit" ? .splitMerge : .wakeConfirm, store: store)
                return CoreRead.json(["ok": true, "cleared": cleared])
            case "sleep.mergeSplit":
                guard let ids = r.sessionIds, ids.allSatisfy({ (1...280).contains($0.utf8.count) }) else {
                    return #"{"error":"invalidArguments"}"#
                }
                let group = try await scope.mergeSplit(store: store, sessionIds: ids, nowEpochMs: now)
                let ordered = group.compactMap(SleepNightOverrides.sessionId)
                let gap = SleepNightOverrides.wakeGaps(in: group).reduce(0) { $0 + $1.count }
                return CoreRead.json(Merged(deviceId: r.deviceId, nightDate: r.nightDate, sessionIds: ordered,
                                            gapMinutes: Double(gap) / 60))
            case "sleep.listOverrides":
                return CoreRead.json(Overrides(
                    wakeConfirm: try scope.readWakeConfirm(store: store),
                    splitMerge: try scope.readSplitMerge(store: store)))
            default: return #"{"error":"unknownOperation"}"#
            }
        } catch let error as SleepNightOverrides.ActionError {
            return CoreRead.json(["error": error.rawValue])
        } catch { return #"{"error":"storeFailed"}"# }
    }
}
