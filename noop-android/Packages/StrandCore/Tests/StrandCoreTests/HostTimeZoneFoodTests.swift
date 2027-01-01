import XCTest
@testable import StrandCore
import WhoopStore

/// R4 lane 8 (NUMBERS-AGREE item 20): Food clock times are wall-clock times in the host zone, not UTC.
/// Inside the Swift core on Android `Calendar.current` is UTC, so every default-calendar path must read `HostTimeZone`.
/// Red until lane 7 makes `HostTimeZone.calendar` the default calendar in `StrandCore/Food/**`.
final class HostTimeZoneFoodTests: XCTestCase {
    private var savedTZ: String?

    /// The process zone is forced to UTC, as it is inside the Swift core on Android, so the test means the same on any machine.
    override func setUp() {
        savedTZ = getenv("TZ").map { String(cString: $0) }
        setenv("TZ", "UTC", 1); tzset(); NSTimeZone.resetSystemTimeZone()
        HostTimeZone.configure(tzId: "Asia/Singapore")
    }
    override func tearDown() {
        HostTimeZone.configure()
        if let savedTZ { setenv("TZ", savedTZ, 1) } else { unsetenv("TZ") }
        tzset(); NSTimeZone.resetSystemTimeZone()
    }

    private func localParts(_ epoch: Int) -> (hour: Int, minute: Int) {
        let c = HostTimeZone.calendar(at: Date(timeIntervalSince1970: TimeInterval(epoch)))
            .dateComponents([.hour, .minute], from: Date(timeIntervalSince1970: TimeInterval(epoch)))
        return (c.hour ?? -1, c.minute ?? -1)
    }

    func testFoodWeekEndsOnTheChosenDateWhileDayStripKeepsItsHighlight() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        let today = "2026-12-22"
        func window(_ day: String, calendarWeek: Bool = false) -> [String] {
            FoodLog.weekWindow(shown: day, today: today, calendarWeek: calendarWeek, calendar: calendar)
        }
        XCTAssertEqual(window("2026-12-21"), (15...21).map { "2026-12-\($0)" })
        XCTAssertEqual(window(today), (16...22).map { "2026-12-\($0)" })
        XCTAssertEqual(window("2026-12-30"), window(today))
        XCTAssertEqual(window("2026-12-21", calendarWeek: true), (21...27).map { "2026-12-\($0)" })
        XCTAssertEqual(window("2026-12-30", calendarWeek: true), window(today, calendarWeek: true))
        XCTAssertEqual(FoodLog.weekDays(shown: "2026-12-21", today: today, calendar: calendar), window(today))
    }

    func testFoodWeekUsesCalendarDatesAcrossTheAutumnClockChange() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        let days = FoodLog.weekWindow(shown: "2026-11-03", today: "2026-11-04", calendarWeek: false, calendar: calendar)
        XCTAssertEqual(days, ["2026-10-28", "2026-10-29", "2026-10-30", "2026-10-31",
                              "2026-11-01", "2026-11-02", "2026-11-03"])
    }

    func testSeededBreakfastIsSevenThirtyLocalAndIsBreakfast() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("food-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = try await WhoopStore.inMemory()
        let catalog = FoodCatalog(directory: directory)
        let now = Date(timeIntervalSince1970: 1_796_000_000) // fixed instant; the seed's defaults pick the calendar
        let seeded = await FoodDemoSeed.seedIfEmpty(store: store, catalog: catalog, now: now)
        XCTAssertGreaterThan(seeded, 0)
        let all = try await store.foodLogEntries(from: "0000-00-00", to: "9999-99-99")
        let firstOfDay = Dictionary(grouping: all, by: \.day).values.compactMap { $0.min { $0.loggedAt < $1.loggedAt } }
        XCTAssertFalse(firstOfDay.isEmpty)
        for entry in firstOfDay {
            let t = localParts(entry.loggedAt)
            XCTAssertEqual(t.hour, 7, "\(entry.day) first meal at \(t.hour):\(t.minute) local")
            XCTAssertEqual(t.minute, 30)
            XCTAssertEqual(FoodLog.MealKind.around(Date(timeIntervalSince1970: TimeInterval(entry.loggedAt))), .breakfast)
        }
    }

    func testCopyingAnEntryToADayKeepsItOnThatDay() throws {
        // 07:30 on 4 Dec in Singapore is 23:30 UTC on 3 Dec.
        let at = try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-12-04T07:30:00+08:00"))
        let entry = FoodLog.quickEntry(name: "Breakfast", kcal: 400, at: at, meal: .breakfast)
        XCTAssertEqual(entry.day, "2026-12-04")
        let copies = FoodLog.copies(of: [entry], toDays: ["2026-12-05"])
        XCTAssertEqual(copies.map(\.day), ["2026-12-05"])
        let t = localParts(try XCTUnwrap(copies.first).loggedAt)
        XCTAssertEqual(t.hour, 7)
        XCTAssertEqual(t.minute, 30)
    }
}
