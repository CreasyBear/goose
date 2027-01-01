import XCTest
import StrandAnalytics
import StrandCore
import WhoopStore
@testable import NoopCore

/// The sleep-debt ledger on Android (parity plan 2.3) words its card as `SleepDebtLedgerCard` does.
final class CoreSleepDebtTests: XCTestCase {
    /// A person's nights as the store has them: `count` nights of `slept` minutes, the last one on `last`.
    private func store(_ count: Int, slept: Double, last: String) async throws -> StoreReader {
        let store = try await WhoopStore.inMemory()
        _ = try await store.upsertMetricSeries((0..<count).map {
            MetricPoint(day: HealthspanWindow.dayKey(last, plus: -$0), key: RestTraitLookup.needKey, value: 480)
        }, deviceId: "my-whoop-noop")
        _ = try await store.upsertDailyMetrics((0..<count).map { back in
            DailyMetric(day: HealthspanWindow.dayKey(last, plus: -back), totalSleepMin: slept, efficiency: 0.9, deepMin: nil,
                        remMin: nil, lightMin: slept, disturbances: 0, restingHr: 52, avgHrv: 60, recovery: nil, strain: nil,
                        exerciseCount: 0)
        }, deviceId: "my-whoop-noop")
        return StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
    }

    /// None, six and seven nights, and then a break. No figure is ever given for too few, and nothing says "met".
    func testTheAnswerSaysWhatItRestsOn() async throws {
        let now = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: "2026-10-20")) + 12 * 3_600
        func read(_ reader: StoreReader, daysLater: Int = 0) async throws -> CoreSleepDebt.Output {
            try await CoreSleepDebt.readChecked(reader: reader, now: Date(timeIntervalSince1970: Double(now + daysLater * 86_400)))
        }
        for (count, reason) in [(0, CoreSleepDebt.Reason.noNights), (6, .tooFewNights)] {
            let few = try await read(try await store(count, slept: 420, last: "2026-10-20"))
            XCTAssertEqual(few.reason, reason)
            XCTAssertNil(few.balanceMin)
            XCTAssertFalse(few.onTarget)
            XCTAssertTrue(few.needIsDefault)
            XCTAssertEqual([few.nightCount, few.nightsWithoutData], [count, 14 - count])
            XCTAssertFalse(few.read.contains("met"), few.read)
            XCTAssertTrue(few.balanceByDay.isEmpty)
        }
        let person = try await store(12, slept: 420, last: "2026-10-20")
        let today = try await read(person)
        XCTAssertNil(today.reason)
        // Eleven nights before this one are too few for a need of the wearer's own since it takes fourteen. Seven were enough.
        XCTAssertTrue(today.needIsDefault)
        let known = try await read(try await store(16, slept: 420, last: "2026-10-20"))
        XCTAssertFalse(known.needIsDefault)
        XCTAssertEqual([today.firstDay, today.lastDay], ["2026-10-07", "2026-10-20"])
        XCTAssertTrue(today.read.contains("12 nights with data"), today.read)
        XCTAssertEqual(today.balanceByDay.last?.balanceMin, today.balanceMin)
        // Two nights without data: the same debt, and the last entry is still the figure shown.
        let gap = try await read(person, daysLater: 2)
        XCTAssertEqual(gap.balanceMin, today.balanceMin)
        XCTAssertEqual(gap.nightsWithoutData, 2)
        XCTAssertEqual(gap.balanceByDay.last?.day, "2026-10-22")
        XCTAssertEqual(gap.balanceByDay.last?.balanceMin, gap.balanceMin)
        let asOf = try await CoreSleepDebt.readChecked(
            reader: person, now: Date(timeIntervalSince1970: Double(now + 60 * 86_400)), day: "2026-10-20")
        XCTAssertEqual(asOf.balanceMin, today.balanceMin, "a past day keeps the figure it had")
        let late = try await read(person, daysLater: 60)
        XCTAssertEqual(late.reason, .noNights)
        XCTAssertNil(late.balanceMin)
    }

    func testAnEmptyStoreHasNoNightsAndADebtReadsAsOne() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let empty = await CoreSleepDebt.read(reader: reader)
        XCTAssertEqual(empty.nightCount, 0)
        XCTAssertEqual(empty.reason, .noNights)

        let short = (0..<14).map { (day: String(format: "2026-10-%02d", $0 + 1), totalSleepMin: Optional(360.0)) }
        let debt = CoreSleepDebt.output(SleepDebt.ledger(series: short, needHours: 8))
        XCTAssertTrue(debt.isDebt)
        XCTAssertEqual(debt.tag, "sleep debt")
        XCTAssertTrue(debt.headline.hasPrefix("≈"))
        XCTAssertTrue(debt.balanceText.hasPrefix("−"))
        XCTAssertEqual(debt.needText, "8h 0m")
        XCTAssertEqual(debt.deltas.count, 14)
        XCTAssertEqual(CoreSleepDebt.duration(45), "45m")
    }

    func testImportedSleepNeedResolvesNonEightHourTargetAndComputedSourcesTakePrecedence() async throws {
        let last = "2026-10-20"
        let nowEpoch = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: last)) + 12 * 3_600
        let now = Date(timeIntervalSince1970: Double(nowEpoch))

        // 1. Imported 450-minute (7h 30m) need under "my-whoop" with zero "-noop" rows resolves 450m, not cold-start 480m.
        let importedOnly = try await WhoopStore.inMemory()
        _ = try await importedOnly.upsertMetricSeries((0..<10).map {
            MetricPoint(day: HealthspanWindow.dayKey(last, plus: -$0), key: RestTraitLookup.needKey, value: 450)
        }, deviceId: "my-whoop")
        _ = try await importedOnly.upsertDailyMetrics((0..<10).map { back in
            DailyMetric(day: HealthspanWindow.dayKey(last, plus: -back), totalSleepMin: 432, efficiency: 0.9,
                        deepMin: nil, remMin: nil, lightMin: 432, disturbances: 0, restingHr: 52, avgHrv: 60,
                        recovery: nil, strain: nil, exerciseCount: 0)
        }, deviceId: "my-whoop")
        let importedReader = StoreReader(store: importedOnly, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let importedDebt = try await CoreSleepDebt.readChecked(reader: importedReader, now: now, day: last)
        XCTAssertEqual(importedDebt.needMin, 450, accuracy: 1e-9)
        XCTAssertEqual(importedDebt.needText, "7h 30m")

        // 2. Conflicting sources: active computed beats other computed, and other computed beats eligible imported;
        //    consistency keeps computed-only precedence so imported consistency never leaks onto computed nights.
        let multi = try await WhoopStore.inMemory()
        let dayA = "2026-10-20"
        let dayB = "2026-10-19"
        let dayC = "2026-10-18"
        _ = try await multi.upsertMetricSeries([
            MetricPoint(day: dayA, key: RestTraitLookup.needKey, value: 495),
        ], deviceId: "strap-active-noop")
        _ = try await multi.upsertMetricSeries([
            MetricPoint(day: dayA, key: RestTraitLookup.needKey, value: 510),
            MetricPoint(day: dayB, key: RestTraitLookup.needKey, value: 510),
            MetricPoint(day: dayB, key: RestTraitLookup.consistencyKey, value: 82),
        ], deviceId: "strap-older-noop")
        _ = try await multi.upsertMetricSeries([
            MetricPoint(day: dayA, key: RestTraitLookup.needKey, value: 450),
            MetricPoint(day: dayA, key: RestTraitLookup.consistencyKey, value: 91),
            MetricPoint(day: dayB, key: RestTraitLookup.needKey, value: 450),
            MetricPoint(day: dayC, key: RestTraitLookup.needKey, value: 450),
            MetricPoint(day: dayC, key: RestTraitLookup.consistencyKey, value: 77),
        ], deviceId: "my-whoop")
        let multiReader = StoreReader(
            store: multi,
            activeDeviceId: "strap-active",
            registeredWhoopIds: ["strap-active", "strap-older"]
        )
        let traits = try await multiReader.restTraitsChecked(from: dayC, to: dayA)
        XCTAssertEqual(traits.directNeedMin(forDay: dayA), 495)
        XCTAssertEqual(traits.directNeedMin(forDay: dayB), 510)
        XCTAssertEqual(traits.directNeedMin(forDay: dayC), 450)
        XCTAssertNil(traits.consistencyPctByDay[dayA])
        XCTAssertEqual(traits.consistencyPctByDay[dayB], 82)
        XCTAssertNil(traits.consistencyPctByDay[dayC])

        // 3. Stale/carried day and cold-start empty lookup return nil from directNeedMin (PICK-1 / OLD-1).
        XCTAssertNil(traits.directNeedMin(forDay: "2026-10-25"))
        XCTAssertNil(RestTraitLookup.empty.directNeedMin(forDay: dayA))
    }
}
