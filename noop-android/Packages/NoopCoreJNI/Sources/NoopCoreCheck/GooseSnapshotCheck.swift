import Foundation
import GooseAppState
import NoopCore

/// R6-02b: the five `goose.*` snapshot ops over the bridge (`Bridge.call`, the path the JNI export takes), on the
/// 20-compound × 21-day demo scenario. Each answer must decode as its `GooseAppState` record, equal the snapshot built
/// directly in-process (so every base64 `Float32` array round-trips bit for bit), and `goose.todayCore` must fit
/// `today_snapshot_max_bytes`. A bad argument answers `{"error"}` instead of trapping.
func testGooseSnapshotOps() async throws {
    struct Failure: Error, CustomStringConvertible { let description: String }
    func check(_ ok: Bool, _ message: @autoclosure () -> String) throws { if !ok { throw Failure(description: message()) } }

    // `goose.doseDetailCore` and `goose.trends` ask the open store for the rest and sick days. The one that an earlier check left open is
    // no store of the demo, and its file is deleted: the ops then say that those days could not be read, and compare nothing.
    #if !os(Android)
    ShadowSession.detachReader()
    #endif
    let demo = GooseDemoScenario()
    let encoder = JSONEncoder()
    encoder.outputFormatting = .withoutEscapingSlashes
    let decoder = JSONDecoder()
    decoder.nonConformingFloatDecodingStrategy = .convertFromString(positiveInfinity: "Infinity", negativeInfinity: "-Infinity", nan: "NaN")

    func call<Input: Encodable, Output: Decodable>(_ op: String, _ input: Input, as: Output.Type) throws -> (Output, Int) {
        let args = String(decoding: try encoder.encode(input), as: UTF8.self)
        let answer = Bridge.call(op, args)
        try check(!answer.hasPrefix(#"{"error""#), "\(op): \(answer.prefix(300))")
        let bytes = answer.utf8.count
        return (try decoder.decode(Output.self, from: Data(answer.utf8)), bytes)
    }

    let (today, todayBytes) = try call("goose.todayCore", demo.today, as: CoreTodaySnapshot.self)
    let direct = try TodaySnapshot.answer(demo.today)
    try check(today == CoreTodaySnapshot(direct, onBoard: try GooseOnBoard.on(direct.snapshot, demo.today)), "goose.todayCore differs from the direct build")
    try check(todayBytes <= 98_304, "goose.todayCore payload \(todayBytes) B > today_snapshot_max_bytes 98304")
    try check(today.channels.count == 12 && today.channels.allSatisfy { $0.samples.count == 512 && $0.rawCanonicalSamples.count == 512 },
              "goose.todayCore channels: \(today.channels.map { $0.samples.count })")
    try check(today.dueCheckIns.allSatisfy { $0.slotKey.hasPrefix("sched:") }, "goose.todayCore slot keys")

    let (substances, substancesBytes) = try call("goose.substancesCore", demo.substances, as: CoreSubstancesSnapshot.self)
    try check(substances == CoreSubstancesSnapshot(try SubstancesSnapshot.answer(demo.substances)), "goose.substancesCore differs")
    try check(substances.rivers.count >= 12 && !substances.forecasts.isEmpty, "goose.substancesCore rivers/forecasts")

    let (dose, doseBytes) = try call("goose.doseDetailCore", demo.doseDetail, as: CoreDoseDetailSnapshot.self)
    try check(dose == CoreDoseDetailSnapshot(try DoseDetailSnapshot.build(demo.doseDetail)), "goose.doseDetailCore differs")
    try check(dose.tabs.map(\.metricKey) == ["hrv", "rhr", "sleep"] && dose.kdeGrid?.count == 128, "goose.doseDetailCore tabs/KDE")

    // foodDay: the op scores the AHEI week itself when given the week's entries.
    struct FoodArgs: Encodable {
        let day: FoodDayInputs
        let weekEntries: [GooseFoodEntry]
        func encode(to encoder: Encoder) throws {
            try day.encode(to: encoder)
            var c = encoder.container(keyedBy: Keys.self)
            try c.encode(weekEntries, forKey: .weekEntries)
            try c.encode(GooseZoneRecord.utc, forKey: .zone)
        }
        enum Keys: String, CodingKey { case weekEntries, zone }
    }
    let (food, foodBytes) = try call("goose.foodDay", FoodArgs(day: demo.foodDay, weekEntries: demo.weekFood), as: FoodDaySnapshot.self)
    var withoutScore = food
    withoutScore.aheiWeek = nil
    try check(withoutScore == (try FoodDaySnapshot.build(demo.foodDay)), "goose.foodDay differs from the direct build")
    try check((food.aheiWeek?.score ?? -1) >= 0 && food.aheiWeek?.loggedDays == 7, "goose.foodDay AHEI week: \(String(describing: food.aheiWeek))")
    let (plainFood, _) = try call("goose.foodDay", demo.foodDay, as: FoodDaySnapshot.self)
    try check(plainFood.aheiWeek == nil, "goose.foodDay without a week scores nothing")

    let (trends, trendsBytes) = try call("goose.trends", demo.trends, as: TrendsSnapshot.self)
    try check(trends == (try TrendsSnapshot.build(demo.trends)), "goose.trends differs from the direct build")
    // NaN gaps survive the base64 Float32 path bit for bit.
    try check(trends.series.contains { $0.values.values.contains { $0.isNaN } }, "goose.trends lost its NaN gaps")

    for op in ["goose.todayCore", "goose.substancesCore", "goose.doseDetailCore", "goose.foodDay", "goose.trends"] {
        try check(Bridge.call(op, "{}").hasPrefix(#"{"error":"invalid arguments"#), "\(op) with no inputs must answer an error")
        try check(CoreCall.pureReadOps.contains(op), "\(op) must be a pure read op")
    }
    try check(Bridge.call("goose.today", "{}").contains("error"), "an unknown goose op still answers an error")
    #if !NOOP_BENCH
    try check(!CoreCall.pureReadOps.contains("goose.benchSnapshot"), "goose.benchSnapshot only exists in bench builds")
    #endif
    print("goose ops bytes: todayCore=\(todayBytes) substancesCore=\(substancesBytes) doseDetailCore=\(doseBytes) "
        + "foodDay=\(foodBytes) trends=\(trendsBytes) (todayCore ceiling 98304)")
}
