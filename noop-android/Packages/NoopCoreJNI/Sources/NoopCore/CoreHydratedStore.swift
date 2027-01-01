import Foundation
import WhoopStore

/// Read-only hydrated store RPCs (`store.*`) serving Android's typed store readers and
/// `ClaspAgreementReader` transparently across both hot tables and `coldHourBlock`.
enum CoreHydratedStore {
    static let ops: Set<String> = [
        "store.hrSamples",
        "store.hrBuckets",
        "store.hrBucketsForNights",
        "store.hrWindowStats",
        "store.timedSamples",
        "store.rrIntervals",
        "store.sensorSamples",
        "store.stepQuery",
        "store.meta",
    ]

    private static func bucketWire(_ rows: [HRBucket]) -> [[Any]] {
        rows.map { [$0.ts, $0.bpm, $0.minBpm, $0.maxBpm] }
    }

    static func run(_ op: String, args: [String: Any], store: WhoopStore) async -> String {
        func str(_ k: String) -> String { args[k] as? String ?? "" }
        func int(_ k: String, _ fallback: Int = 0) -> Int { (args[k] as? NSNumber)?.intValue ?? fallback }
        func bool(_ k: String, _ fallback: Bool = false) -> Bool { args[k] as? Bool ?? fallback }

        do {
            switch op {
            case "store.hrSamples":
                let rows = try await store.daoHrSamples(
                    deviceId: str("deviceId"),
                    from: int("from"),
                    to: int("to"),
                    limit: int("limit", 200_000),
                    includePpg: bool("includePpg", true)
                )
                return json(["rows": rows.map { [$0.ts, $0.bpm, $0.synced] }])

            case "store.hrBuckets":
                let rows = try await store.hrBuckets(
                    deviceId: str("deviceId"),
                    from: int("from"),
                    to: int("to"),
                    bucketSeconds: int("bucketSeconds", 300)
                )
                return json(["rows": bucketWire(rows)])

            case "store.hrBucketsForNights":
                guard let windows = args["windows"] as? [[Int]], windows.allSatisfy({ $0.count == 2 }) else {
                    return #"{"error":"invalidWindows"}"#
                }
                let id = str("deviceId")
                let width = int("bucketSeconds", 900)
                var nights: [[[Any]]] = []
                for window in windows {
                    let rows = try await store.hrBuckets(deviceId: id, from: window[0], to: window[1], bucketSeconds: width)
                    nights.append(bucketWire(rows))
                }
                return json(["nights": nights])

            case "store.hrWindowStats":
                let stats = try await store.hrWindowStats(
                    primaryId: str("primaryId"),
                    secondaryId: str("secondaryId"),
                    from: int("from"),
                    to: int("to")
                )
                var out: [String: Any] = ["n": stats.n]
                if let avg = stats.avg { out["avg"] = avg } else { out["avg"] = NSNull() }
                if let max = stats.max { out["max"] = max } else { out["max"] = NSNull() }
                return json(out)

            case "store.timedSamples":
                let stream = str("stream")
                let deviceId = str("deviceId")
                let from = int("from")
                let to = int("to")
                let limit = int("limit", 200_000)
                switch stream {
                case "hr":
                    let rows = try await store.daoHrTimed(deviceId: deviceId, from: from, to: to, limit: limit)
                    return json(["rows": rows.map { r -> [Any] in
                        [r.ts, r.bpm, r.tsSource, r.recvMs.map { NSNumber(value: $0) } ?? NSNull(), r.alt]
                    }])
                case "rr":
                    let rows = try await store.daoRrTimed(deviceId: deviceId, from: from, to: to, limit: limit)
                    return json(["rows": rows.map { r -> [Any] in
                        [r.ts, r.rrMs, r.tsSource, r.recvMs.map { NSNumber(value: $0) } ?? NSNull()]
                    }])
                case "claspRr":
                    let rows = try await store.daoClaspRr(deviceId: deviceId, from: from, to: to)
                    return json(["rows": rows.map { r -> [Any] in
                        [r.ts, r.rrMs, r.srcChannel, r.tsSource]
                    }])
                default:
                    return #"{"error":"invalidStream"}"#
                }

            case "store.rrIntervals":
                let rows = try await store.daoRrIntervals(
                    deviceId: str("deviceId"),
                    from: int("from"),
                    to: int("to"),
                    limit: int("limit", 200_000),
                    mode: str("mode").isEmpty ? "scored" : str("mode")
                )
                return json(["rows": rows.map { r -> [Any] in
                    [
                        r.ts, r.rrMs, r.seq, r.synced,
                        r.ord ?? NSNull(), r.srcChannel ?? NSNull(), r.tsSuspect ?? NSNull(),
                    ]
                }])

            case "store.sensorSamples":
                let stream = str("stream")
                let deviceId = str("deviceId")
                let from = int("from")
                let to = int("to")
                let limit = int("limit", 200_000)
                switch stream {
                case "gravity":
                    let rows = try await store.daoGravitySamples(deviceId: deviceId, from: from, to: to, limit: limit)
                    return json(["rows": rows.map { r -> [Any] in
                        [r.ts, r.x, r.y, r.z, r.synced, r.dynAccel ?? NSNull()]
                    }])
                case "skinTemp":
                    let rows = try await store.daoSkinTempSamples(deviceId: deviceId, from: from, to: to, limit: limit)
                    return json(["rows": rows.map { r -> [Any] in
                        [r.ts, r.raw, r.synced, r.aux1Raw ?? NSNull(), r.aux2Raw ?? NSNull()]
                    }])
                case "sleepState":
                    let rows = try await store.sleepStateSamples(deviceId: deviceId, from: from, to: to, limit: limit)
                    return json(["rows": rows.map { r -> [Any] in
                        [r.ts, r.state, r.rawByte ?? NSNull()]
                    }])
                case "steps":
                    let rows = try await store.stepSamples(deviceId: deviceId, from: from, to: to, limit: limit)
                    return json(["rows": rows.map { r -> [Any] in
                        [r.ts, r.counter, r.activityClass ?? NSNull()]
                    }])
                default:
                    return #"{"error":"invalidStream"}"#
                }

            case "store.stepQuery":
                let kind = str("kind")
                let deviceId = str("deviceId")
                switch kind {
                case "page":
                    let rows = try await store.stepSamplesPage(
                        deviceId: deviceId,
                        afterExclusive: int("afterExclusive"),
                        endExclusive: int("endExclusive"),
                        limit: int("limit", 50_000)
                    )
                    return json(["rows": rows.map { r -> [Any] in
                        [r.ts, r.counter, r.activityClass ?? NSNull()]
                    }])
                case "before":
                    if let row = try await store.stepSampleBefore(deviceId: deviceId, before: int("onset")) {
                        return json(["row": [row.ts, row.counter, row.activityClass ?? NSNull()] as [Any]])
                    }
                    return json(["row": NSNull()])
                case "hasActivityClasses":
                    let has = try await store.hasStepActivityClasses(
                        deviceId: deviceId, from: int("onset"), to: int("endExclusive")
                    )
                    return json(["value": has])
                case "coverage":
                    let cov = try await store.stepTimestampCoverage(
                        deviceId: deviceId, from: int("onset"), to: int("endExclusive")
                    )
                    return json([
                        "first": nullable(cov.first),
                        "last": nullable(cov.last),
                    ])
                default:
                    return #"{"error":"invalidKind"}"#
                }

            case "store.meta":
                let kind = str("kind")
                switch kind {
                case "analysisFingerprint":
                    let fp = try await store.analysisFingerprint()
                    return json(["value": fp])
                case "dayStreamFingerprint":
                    let fp = try await store.dayStreamFingerprint(
                        deviceId: str("deviceId"), from: int("from"), to: int("to")
                    )
                    return json(["value": fp])
                case "hrFingerprint":
                    let fp = try await store.hrFingerprint()
                    return json(["count": fp.count, "maxTs": fp.maxTs])
                case "hrFingerprintWindow":
                    let fp = try await store.hrFingerprint(
                        deviceId: str("deviceId"), from: int("from"), to: int("to")
                    )
                    return json(["count": fp.count, "maxTs": fp.maxTs])
                case "gravityFingerprintWindow":
                    let fp = try await store.gravityFingerprint(
                        deviceId: str("deviceId"), from: int("from"), to: int("to")
                    )
                    return json(["count": fp.count, "maxTs": fp.maxTs])
                case "hasHrInWindow":
                    let has = try await store.hasHrInWindow(
                        deviceId: str("deviceId"), from: int("from"), to: int("to")
                    )
                    return json(["value": has])
                case "streamPresence":
                    let p = try await store.streamPresence(
                        deviceId: str("deviceId"), from: int("from"), to: int("to")
                    )
                    return json(["hr": p.hr, "rr": p.rr, "gravity": p.gravity, "steps": p.steps])
                case "rawCountsByDevice":
                    let rows = try await store.rawSampleCountsByDevice(from: int("from"), to: int("to"))
                    return json(["rows": rows.map { [$0.0, $0.1] as [Any] }])
                case "latestHrTs":
                    let ts = try await store.latestHRSampleTs(deviceId: str("deviceId"))
                    return json(["value": nullable(ts)])
                case "latestHr":
                    if let row = try await store.daoLatestHr(deviceId: str("deviceId")) {
                        return json(["row": [row.ts, row.bpm, row.synced]])
                    }
                    return json(["row": NSNull()])
                case "hrDifferingSeconds":
                    let n = try await store.hrDifferingSeconds(
                        deviceId: str("deviceId"), from: int("from"), to: int("to")
                    )
                    return json(["value": n])
                case "rrPolicyMeta":
                    let deviceId = str("deviceId")
                    switch str("query") {
                    case "hasWhoop5":
                        return json(["value": try await store.daoHasWhoop5RrSource(deviceId: deviceId)])
                    case "hasWhoop4Historical":
                        return json(["value": try await store.daoHasWhoop4HistoricalRrSource(deviceId: deviceId)])
                    case "legacyWithheld":
                        return json(["value": try await store.daoLegacyWhoop5RrWithheld(
                            deviceId: deviceId, from: int("from"), to: int("to")
                        )])
                    case "firstScorableWhoop5":
                        let ts = try await store.firstLabelledWhoop5RRTimestamp(deviceId: deviceId)
                        return json(["value": nullable(ts)])
                    case "firstRecorded":
                        let ts = try await store.firstRecordedRRTimestamp(deviceId: deviceId)
                        return json(["value": nullable(ts)])
                    default:
                        return #"{"error":"invalidQuery"}"#
                    }
                case "storageCounts":
                    let c = try await store.daoStorageCounts()
                    return json([
                        "hr": c.hr,
                        "rr": c.rr,
                        "skinTemp": c.skinTemp,
                        "steps": c.steps,
                        "sleepState": c.sleepState,
                        "gravity": c.gravity,
                        "coldHourBlock": c.coldHourBlock,
                    ])
                default:
                    return #"{"error":"invalidKind"}"#
                }

            default:
                return #"{"error":"unknownOp"}"#
            }
        } catch {
            return json(["error": "storeReadFailed", "detail": String(describing: error)])
        }
    }

    private static func nullable<T>(_ v: T?) -> Any {
        if let v { return v }
        return NSNull()
    }

    private static func json(_ object: Any) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]),
              let text = String(data: data, encoding: .utf8) else {
            return #"{"error":"encodeFailed"}"#
        }
        return text
    }
}
