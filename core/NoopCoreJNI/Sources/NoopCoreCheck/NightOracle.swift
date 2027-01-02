import Foundation
import GooseBiohack
import NoopCore
import StrandCore
import WhoopStore

private struct NightScenario: Decodable {
    struct Dose: Decodable {
        var id: String, compound: String, mg: Double, at: Date
    }
    var from: String, to: String, zone: String, asOf: Date
    var rollover: [String: Date]
    var doses: [Dose]
}

private struct NightOracleError: Error, CustomStringConvertible {
    let description: String

    init(_ description: String) { self.description = description }
}

func runNightOracle(_ args: [String]) async throws {
    guard args.count == 3, ["init", "read"].contains(args[0]) else {
        throw NightOracleError("expected (init|read) DIRECTORY SCENARIO")
    }
    let dir = URL(fileURLWithPath: args[1], isDirectory: true)
    let db = dir.appendingPathComponent("night.sqlite").path
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .iso8601
    let scenario = try decoder.decode(NightScenario.self, from: Data(contentsOf: URL(fileURLWithPath: args[2])))
    guard let timeZone = TimeZone(identifier: scenario.zone) else { throw NightOracleError("unknown zone \(scenario.zone)") }
    let zone = PkZone.timeZone(timeZone)
    let initializing = args[0] == "init"
    if initializing {
        let seeded = try await WhoopStore(path: db)
        try seeded.close()
    }
    let doses = try SqliteBiohackStore(path: db, zone: zone, clock: { Int64(scenario.asOf.timeIntervalSince1970) })
    if initializing {
        for seed in scenario.doses {
            try await doses.logDose(DoseEvent(seed.id, seed.compound, seed.compound, seed.mg,
                                              Int64(seed.at.timeIntervalSince1970), 0))
        }
        try await doses.close()
        return
    }
    let logged = try await doses.listAllDoses()
    try await doses.close()
    HostTimeZone.configure(tzId: scenario.zone)
    let store = try WhoopStore.readOnly(path: db)
    defer { try? store.close() }
    let registry = store.deviceRegistry
    guard let active = try registry.activeDeviceId(),
          let lo = HostTimeZone.dayBoundsEpoch(forDayKey: scenario.from)?.start,
          let hi = HostTimeZone.dayBoundsEpoch(forDayKey: scenario.to)?.end else {
        throw NightOracleError("missing active pairing or invalid fixture day bounds")
    }
    let reader = StoreReader(store: store, activeDeviceId: active,
                             registeredWhoopIds: try registry.all().filter { $0.brand == "WHOOP" }.map(\.id))
    let rows = await CoreRead.dailyRows(from: scenario.from, to: scenario.to, reader: reader)
    let nights = await CoreRead.nights(from: lo - 86_400, to: hi, reader: reader)
    // A displayed night can favor staged strap sleep even when the legacy session union drops it for an import.
    var blocks: [CachedSleepSession] = []
    for owner in reader.sourceIDs(for: .raw) + reader.sourceIDs(for: .computed) {
        blocks += try await store.sleepSessions(deviceId: owner.value, from: lo - 86_400, to: hi, limit: 4000)
    }
    let nightsByDay = Dictionary(grouping: nights) { HostTimeZone.dayKey(forEpoch: $0.endTs) }
    let blocksByStart = Dictionary(grouping: blocks, by: \.effectiveStartTs)
    var sources: [String: [String: String]] = [:]
    for key in ["hrv", "strain", "recovery"] {
        let resolved = await MetricResolver.resolve(store: store, key: key, preferredSource: MetricResolver.whoopSource,
                                                     actualWhoopSource: active, from: scenario.from, to: scenario.to,
                                                     suppressedSleepWakeDays: [])
        sources[key] = Dictionary(uniqueKeysWithValues: resolved.points.map { ($0.day, $0.source) })
    }
    let spo2Series = await CoreRead.series(.spo2, from: scenario.from, to: scenario.to, reader: reader)
    let oxygenByDay = Dictionary(uniqueKeysWithValues: spo2Series.map { ($0.day, $0) })
    sources["spo2"] = oxygenByDay.compactMapValues(\.spo2Source)
    func nullable<T>(_ value: T?) -> Any { value.map { $0 as Any } ?? NSNull() }
    func metric(_ value: Double?, _ source: String?) -> [String: Any] {
        ["value": nullable(value), "source": nullable(source)]
    }
    func write(_ value: [String: Any], to name: String) throws {
        try JSONSerialization.data(withJSONObject: value, options: [.sortedKeys]).write(to: dir.appendingPathComponent(name))
    }
    var days: [String: Any] = [:]
    for row in rows {
        let key = row.day
        guard let day = await CoreRead.day(key, reader: reader, now: scenario.asOf) else {
            throw NightOracleError("CoreRead.day returned no row for \(key)")
        }
        guard day.spo2 == oxygenByDay[key]?.value, day.spo2Source == oxygenByDay[key]?.spo2Source else {
            throw NightOracleError("CoreRead.day and series disagree on SpO2 for \(key)")
        }
        let night = nightsByDay[key]?.first
        guard day.nightRef == night?.nightRef else {
            throw NightOracleError("CoreRead.day and nights disagree on NightRef for \(key)")
        }
        let identity = try day.nightRef.map { try JSONSerialization.jsonObject(with: JSONEncoder().encode($0)) }
        let sleep: [String: Any] = ["minutes": nullable(day.sleepMinutes), "nightRef": nullable(identity),
                                    "startTs": nullable(night?.startTs), "endTs": nullable(night?.endTs),
                                    "source": nullable(night.flatMap { blocksByStart[$0.startTs]?.first?.deviceId })]
        days[key] = ["sleep": sleep, "hrv": metric(day.hrv, sources["hrv"]?[key]),
                     "strain": metric(day.effort, sources["strain"]?[key]),
                     "charge": metric(day.charge, sources["recovery"]?[key]),
                     "spo2": metric(day.spo2, day.spo2Source)]
    }
    let today = scenario.rollover.mapValues { now -> [String: Any] in
        let key = DoseDueSlots.logicalDay(nowSec: Int64(now.timeIntervalSince1970), zone: zone).description
        return ["day": nullable(rows.first { $0.day == key }?.day), "source": active]
    }
    let doseRows = Dictionary(uniqueKeysWithValues: logged.map {
        ($0.id, ["mg": $0.doseMg, "compound": $0.compoundId, "takenAt": $0.takenAtEpochSec] as [String: Any])
    })
    try write(["today": today, "days": days, "doses": doseRows], to: "swift.json")
    // Production RPC payload shapes, carried across the host boundary without an Android JNI library.
    try write(["rows": CoreRead.json(rows), "nights": CoreRead.json(nights),
               "blocks": CoreRead.json(["sessions": blocks]), "sources": sources], to: "wire.json")
}
