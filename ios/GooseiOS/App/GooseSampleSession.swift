import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

/// The sample person while they show: two stores, settings, a running workout and the scoring.
///
/// They are the app's own `SqliteBiohackStore` and `WhoopStore` behind a second `GooseStoreCoordinator`, so every page reads and
/// writes them with the functions it uses for the user's data. The core fills them (`GooseSamplePerson`), with the file's day
/// moved to today in the phone's zone.
///
/// Nothing in here is the user's. The files are in a folder of their own and the settings in a suite of their own, both named by
/// one id, and the gate, the commits and the ledger are made here. When the user leaves, all of it is deleted (`close`). An app
/// that was stopped in the sample opens on the user's own data, and deletes what was left (`removeLeftOvers`).
@MainActor
final class GooseSampleSession {
    let store: GooseStoreCoordinator
    /// What the pages show and change as their settings (`GoosePrefsStore.showSample`).
    let settings: UserDefaults
    let runningWorkout: GooseRunningWorkout
    /// The core owes a scoring to every store that has just been given a body. This one gives it, with the sample's body.
    let scoring: GooseAnalysisRunner
    /// The day it was filled for. On the next one it is filled again.
    let day: PkLocalDate
    let variant: SampleVariant
    private let files: Files
    /// Everything of it that is a file is in here.
    var folder: URL { files.folder }
    private var hasScored = false

    /// The sample for `now`, filled and ready to show. `display` are the settings the user sees now, so that the sample looks like
    /// their own app. On a failure nothing is left behind.
    static func open(now: @escaping () -> Date, display: GooseAppPrefs, in root: URL,
                     variant: SampleVariant = .base) async throws -> GooseSampleSession {
        // What an earlier one left behind goes first, also when it could not be deleted at its end.
        removeLeftOvers(in: root)
        let files = Files(id: UUID().uuidString.lowercased(), root: root), clock = Clock(now: now)
        showing.insert(files.id)
        do {
            guard let settings = UserDefaults(suiteName: files.suite) else { throw CocoaError(.fileNoSuchFile) }
            let moment = now()
            let person = try await files.fill(at: moment, clock: clock, variant: variant)
            for (key, value) in person.pageSettings { settings.set(value, forKey: key) }
            settings.set(person.units, forKey: UnitPrefs.systemKey)
            display.save(to: settings)
            return GooseSampleSession(files: files, settings: settings, clock: clock,
                                      day: GooseStoreCoordinator.today(now: moment), variant: variant)
        } catch {
            files.remove()
            showing.remove(files.id)
            throw error
        }
    }

    private init(files: Files, settings: UserDefaults, clock: Clock, day: PkLocalDate, variant: SampleVariant) {
        let ledger = GooseOffloadLedger(file: { files.folder.appendingPathComponent("goose-offload-ledger.json") })
        let store = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle(open: { try await files.openStrap(clock) }),
            openBiohack: { try files.openJournal(clock) }, offloadLedger: ledger,
            admission: GooseWriterAdmission(), revisions: GooseStoreRevisions(), clock: { clock.now() })
        self.files = files
        self.settings = settings
        self.day = day
        self.variant = variant
        self.store = store
        runningWorkout = GooseRunningWorkout(store: { store })
        scoring = GooseAnalysisRunner(store: store, ledger: ledger, body: { GooseBody.entered([settings]) })
    }

    /// Asks for a scoring of the sample's own stores. Never while a pass over the user's stores runs: the core keeps some of a pass
    /// in the process for the next one, whichever stores that is for (`CoreAnalysis.passHRmax`). `forgetPasses` is between them.
    func score() {
        if !hasScored { Self.forgetPasses() }
        hasScored = true
        scoring.request()
    }

    private static func forgetPasses() { CoreAnalysis.clearInMemoryHostCache() }

    /// Ends the sample: what is being read, written or scored ends first, then everything that was done in it is deleted.
    func close() async {
        do { try await store.closeForGood() } catch {
            CoreAnalysis.PassLog.append("sample: its stores did not close: \(error)")
        }
        await scoring.settle()
        Self.forgetPasses()
        files.remove()
        Self.showing.remove(files.id)
    }

    // MARK: Left over

    /// Where the samples lie. In no backup: it is made again from a file in the app.
    nonisolated static var root: URL {
        (FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first ?? FileManager.default.temporaryDirectory)
            .appendingPathComponent("goose-sample", isDirectory: true)
    }

    /// The samples of this process, which are not left over.
    private static var showing: Set<String> = []

    /// Deletes every sample that is not showing: one that an earlier launch was stopped in, or whose files did not go at its end.
    /// At the app's start and before each new sample.
    static func removeLeftOvers(in root: URL) {
        guard FileManager.default.fileExists(atPath: root.path) else { return }
        do {
            for id in try FileManager.default.contentsOfDirectory(atPath: root.path) where !showing.contains(id) {
                Files(id: id, root: root).remove()
            }
        } catch {
            CoreAnalysis.PassLog.append("sample: what was left over could not be listed: \(error)")
        }
    }

    // MARK: Files

    /// The app's clock, for the journal to ask on its own thread. It is `Date()`, or one fixed moment for a gate.
    private struct Clock: @unchecked Sendable {
        let now: () -> Date
    }

    private struct Files: Sendable {
        let id: String
        let root: URL
        var folder: URL { root.appendingPathComponent(id, isDirectory: true) }
        var suite: String { "goose.sample.\(id)" }

        func openJournal(_ clock: Clock) throws -> SqliteBiohackStore {
            try SqliteBiohackStore(path: folder.appendingPathComponent(GooseStoreCoordinator.biohackFileName).path,
                                   zone: .timeZone(.autoupdatingCurrent), clock: { Int64(clock.now().timeIntervalSince1970) },
                                   observesSuspensionNotifications: true)
        }

        func openStrap(_ clock: Clock) async throws -> WhoopStore {
            try await WhoopStore(
                path: folder.appendingPathComponent("whoop_store.sqlite").path,
                clockNowMs: { Int64((clock.now().timeIntervalSince1970 * 1_000).rounded(.down)) }
            )
        }

        /// Fills both stores and closes them. The coordinator opens them again, as it opens the user's.
        func fill(at moment: Date, clock: Clock, variant: SampleVariant = .base) async throws -> Person {
            var made = self.folder
            try FileManager.default.createDirectory(at: made, withIntermediateDirectories: true)
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try? made.setResourceValues(values)
            let journal = try openJournal(clock)
            defer { try? journal.closeAllConnections() }
            let strap = try await openStrap(clock)
            defer { try? strap.close() }
            return try await GooseSampleSession.fill(
                journal: journal,
                strap: strap,
                clock: .phone(now: Int64(moment.timeIntervalSince1970), zone: .timeZone(.autoupdatingCurrent)),
                variant: variant
            )
        }

        /// The folder goes last. While it stands the next sweep finds it, and by its name the settings too.
        func remove() {
            UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite)
            UserDefaults.standard.removePersistentDomain(forName: suite)
            guard FileManager.default.fileExists(atPath: folder.path) else { return }
            do { try FileManager.default.removeItem(at: folder) } catch {
                CoreAnalysis.PassLog.append("sample: its files did not go, and the next sweep tries again: \(error)")
            }
        }
    }
}

// MARK: - Filling

extension GooseSampleSession {
    /// What a phone keeps of the sample person as a setting.
    struct Person: Sendable {
        let sex: String
        /// `1996-05-14`. It stays the file's own while the sample moves to another day.
        let birthDate: String
        let birthYear: Int
        let ageYears: Int
        let heightCm: Double
        let weightKg: Double
        let maxHrBpm: Int?
        let wakeMinute: Int
        let units: String
        let variant: SampleVariant

        /// By the keys that Profile, `GooseBody` and the sleep planner read. The date and the year are both there because a page may
        /// have asked for the year alone.
        var pageSettings: [String: Any] {
            ["profile.sex": sex, "profile.dateOfBirth": birthDate, "profile.birthYear": birthYear, "profile.ageYears": ageYears,
             "profile.heightCm": heightCm, "profile.weightKg": weightKg, "profile.maxHrBpm": maxHrBpm ?? 0,
             "goose.sleepPlanner.wakeMinutes": wakeMinute, GooseSamplePerson.sampleVariantHostKey: variant.rawValue]
        }
    }

    /// The sample person's body, which the core's settings do not hold.
    private struct Body: Decodable {
        struct Person: Decodable {
            let sex: String
            let birthDate: String
            let heightCm: Double
            let weightKg: Double
        }

        let day: String
        let person: Person
    }

    /// Writes the sample person into two new stores, their body too, so that the first page already has it. The one way in: for the
    /// user, whose sample is moved to today, and for a gate's launch, which keeps the file's own day (`GooseThreePatientBoot`).
    nonisolated static func fill(journal: SqliteBiohackStore, strap: WhoopStore, clock: GooseSampleClock,
                                 variant: SampleVariant = .base) async throws -> Person {
        guard let file = Bundle.main.url(forResource: "sample-person", withExtension: "json") else { throw CocoaError(.fileNoSuchFile) }
        let json = try String(contentsOf: file, encoding: .utf8)
        let kept = try await GooseSamplePerson.seed(json: json, journal: journal, strap: strap, clock: clock, variant: variant)
        let body = try JSONDecoder().decode(Body.self, from: Data(json.utf8))
        let day: PkLocalDate? = switch clock {
        case .file: PkLocalDate(iso: body.day)
        case .phone(let now, let zone): DoseDueSlots.logicalDay(nowSec: now, zone: zone)
        }
        guard let born = PkLocalDate(iso: body.person.birthDate)?.components, let today = day?.components else {
            throw CocoaError(.coderReadCorrupt)
        }
        let hadBirthday = (today.month, today.day) >= (born.month, born.day)
        let person = Person(sex: body.person.sex, birthDate: body.person.birthDate, birthYear: born.year, ageYears: today.year - born.year - (hadBirthday ? 0 : 1),
                            heightCm: body.person.heightCm, weightKg: body.person.weightKg, maxHrBpm: kept.highestHeartRate,
                            wakeMinute: kept.wakeMinute, units: kept.units, variant: variant)
        try CoreAnalysis.saveBodyDetailsChecked(
            BodyDetails(weightKg: person.weightKg, heightCm: person.heightCm, ageYears: person.ageYears, sex: person.sex,
                        maxHeartRate: person.maxHrBpm), to: strap)
        return person
    }
}
