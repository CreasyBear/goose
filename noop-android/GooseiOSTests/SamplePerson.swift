import Foundation
import GooseAppState
import GooseBiohack
import Testing
import WhoopStore
@testable import GooseiOS

/// The one sample person (`sample-person.json`) for a test, in two real stores of its own. The app's own function fills them
/// (`GooseSampleSession.fill`), so a test that needs somebody's day has the same one as every page.
///
/// It is Tue 22 December 2026, 21:00, by the clock of the phone the test runs on. So every time of day is the file's in any zone.
@MainActor
enum SamplePerson {
    nonisolated static let day = PkLocalDate(iso: "2026-12-22")!
    nonisolated static var now: Date { at(21) }

    /// A moment of the file's day.
    nonisolated static func at(_ hour: Int, _ minute: Int = 0) -> Date {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .current
        return calendar.date(from: DateComponents(year: 2026, month: 12, day: 22, hour: hour, minute: minute))!
    }

    struct Stores: Sendable {
        let whoop: WhoopStore
        let journal: SqliteBiohackStore
        let coordinator: GooseStoreCoordinator

        /// The page as the app reads it.
        func bundle(day: PkLocalDate? = nil, now: Date = SamplePerson.now) async throws -> GooseSnapshotBundle {
            try await coordinator.liveBundle(day: day, now: now, timeZone: .current)
        }
    }

    /// New stores, for a test that writes. `now` is their clock too.
    static func stores(now: Date = SamplePerson.now) async throws -> Stores {
        let whoop = try await WhoopStore.inMemory()
        let journal = try SqliteBiohackStore(path: nil, zone: .timeZone(.current), clock: { Int64(now.timeIntervalSince1970) })
        _ = try await GooseSampleSession.fill(journal: journal, strap: whoop,
                                              clock: .phone(now: Int64(now.timeIntervalSince1970), zone: .timeZone(.current)))
        let ledger = FileManager.default.temporaryDirectory.appendingPathComponent("goose-sample-ledger-\(UUID().uuidString).json")
        return Stores(whoop: whoop, journal: journal, coordinator: GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { whoop }, openBiohack: { journal }, offloadLedger: GooseOffloadLedger { ledger },
            admission: GooseWriterAdmission(), revisions: GooseStoreRevisions(), clock: { now }))
    }

    private static var page: Task<GooseSnapshotBundle, any Error>?

    /// Today's page, read once for all tests that only need something on a page.
    static func bundle() async throws -> GooseSnapshotBundle {
        if page == nil { page = Task { try await stores().bundle() } }
        return try await page!.value
    }

    /// The same page with something changed in what it is built from.
    static func bundle(_ change: (inout GooseScreenInputs) -> Void) async throws -> GooseSnapshotBundle {
        var inputs = try await bundle().inputs
        change(&inputs)
        return try GooseSnapshotBuilder.build(mode: .live, timeZone: .current, inputs: inputs)
    }

    /// The vials that a card shows for `slots`, as its Take passes them on.
    static func vials(for slots: [GooseDueCheckIn], in bundle: GooseSnapshotBundle) -> [String: IntakeLotDecision] {
        var out: [String: IntakeLotDecision] = [:]
        for slot in slots { if case .one(let lot)? = bundle.dueVials[slot.slotKey] { out[slot.scheduleId] = lot.decision } }
        return out
    }

    /// Waits until the scoring that a new sample asks for is over. It writes scores, and a page read before has others.
    static func scored(_ model: GooseAppModel) async throws {
        await model.settle()
        for _ in 0..<400 where model.analysis.requestCount == 0 { try await Task.sleep(for: .milliseconds(10)) }
        try #require(model.analysis.requestCount > 0, "nobody asked for a scoring of the sample")
        await model.analysis.settle()
        try #require(model.analysis.lastError == nil, "the scoring of the sample failed: \(model.analysis.lastError ?? "")")
        await model.settle()
    }

    /// The app in sample data, as a user or a gate's launch opens it.
    static func model(arguments: [String] = [], defaults: UserDefaults, now: @escaping () -> Date = { SamplePerson.now }) -> GooseAppModel {
        GooseAppModel(arguments: [GooseAppModel.demoLaunchArgument] + arguments, defaults: defaults, store: GooseStoreCoordinator.inert,
                      liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()), now: now,
                      readHealth: { .notRequested }, requestHealth: { .notRequested })
    }
}
