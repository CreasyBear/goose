import GooseAppState
import GooseBiohack
import GooseScreens
import Observation
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import ZIPFoundation

/// The four ways data reaches Goose, in the order Setup and More both list them. Each row names the source and, on its
/// second line, exactly what a tap will touch, so the scope is read before any system prompt can appear.
enum GooseSourceKind: String, CaseIterable, Identifiable, Sendable {
    case appleHealth, strap, archive, sample
    var id: Self { self }

    var title: String {
        switch self {
        case .appleHealth: "Apple Health"
        case .strap: "WHOOP Strap"
        case .archive: "Import archive"
        case .sample: "Try Sample Data"
        }
    }

    var scope: String {
        switch self {
        case .appleHealth: "Sleep, HRV, heart rate, SpO₂, workouts · 30 days"
        case .strap: "Bluetooth · scans only after you tap"
        case .archive: "WHOOP export or Goose backup · from Files"
        case .sample: "Isolated sandbox · nothing is saved"
        }
    }
}

/// One source row's live state, supplied by the screen that hosts the rows.
struct GooseSourceRowState: Equatable, Sendable {
    /// Trailing words: where the source stands now (`Available`, `Connected`, `28 nights imported`). Nil shows none.
    var status: String?
    /// A request for this source is in flight: the row stays visible and ignores taps, so a double tap asks once.
    var isBusy = false
    /// Why the host has switched this source off for now (sample data is showing). The row is dimmed, says this on its second
    /// line, has nothing at the right, and cannot be tapped.
    var unavailable: String?
    /// The source is already on (sample data is showing): the row says so in full ink and has nothing left to open.
    var isCurrent = false
}

/// What a tap on each row does, injected by the host. Nothing here runs until its row is tapped: no permission prompt,
/// Bluetooth scan or file read ever starts on appearance. A nil action is a source this build cannot offer; its row is
/// drawn dimmed, says so, and cannot be tapped.
struct GooseSourceActions {
    var appleHealth: (@MainActor () -> Void)?
    var strap: (@MainActor () -> Void)?
    var archive: (@MainActor () -> Void)?
    var sample: (@MainActor () -> Void)?

    subscript(kind: GooseSourceKind) -> (@MainActor () -> Void)? {
        switch kind {
        case .appleHealth: appleHealth
        case .strap: strap
        case .archive: archive
        case .sample: sample
        }
    }
}

/// How an archive import ended.
enum GooseArchiveImport: Equatable, Sendable {
    /// Stored; the words the row then shows (`1,204 records imported`).
    case imported(String)
    /// The file is a Goose backup and restoring it replaces what is on this phone. Nothing was changed; the owner must
    /// say yes before it is tried again with replacement allowed. `withoutDoses` is why the doses stay, when the backup has none.
    case needsConfirmation(withoutDoses: String?)
    /// Nothing was changed; why, as one of the fixed sentences.
    case failed(GooseSourceFailure)
}

/// The services behind the source rows and the backup export, set once at the app root (`GooseSourceServices.live`).
/// Every one is a closure a tap calls; none runs on appearance. A nil service is one this build cannot offer.
struct GooseSourceServices: Sendable {
    /// Asks for Apple Health and runs its bounded 30-day read. Nil back means the answer is in the status line only.
    var connectHealth: (@MainActor @Sendable () async -> GooseHealthLink.Connection?)?
    /// Starts the strap scan. The first call is what shows the system's Bluetooth prompt.
    var connectStrap: (@MainActor @Sendable () -> Void)?
    /// Imports the picked file. The flag is the owner's explicit yes to replacing local data with a backup.
    var importArchive: (@MainActor @Sendable (URL, _ replaceLocalData: Bool, _ writer: UInt64) async -> GooseArchiveImport)?
    var writerAdmission: GooseWriterAdmission?
    /// Stages a verified backup file for the export sheet. Whoever receives it must hand it to `discardBackup`.
    var exportBackup: (@MainActor @Sendable () async throws -> GooseBackupExport.Staged)?
    /// Releases a staged backup once the export sheet has ended, saved or cancelled.
    var discardBackup: (@MainActor @Sendable (GooseBackupExport.Staged) async -> Void)?
    /// Shows the sample person, on stores and settings of their own. Nothing done there reaches the user's.
    var startSample: (@MainActor @Sendable () -> Void)?
    /// Whether live data is showing and staying. While it is not (sample data is showing or has been asked for), no
    /// tap may ask Apple Health, open Files or stage a backup. Nil means always.
    var liveSourcesAllowed: (@MainActor @Sendable () -> Bool)?
    var liveSourceGeneration: (@MainActor @Sendable () -> UInt64)?
    /// Optional preflight check (e.g. Setup Terms acceptance) before starting a live source flow.
    var authorizeLiveSource: (@MainActor @Sendable () -> Bool)? = nil
}

private struct GooseSourceServicesKey: EnvironmentKey {
    static let defaultValue = GooseSourceServices()
}

extension EnvironmentValues {
    var gooseSourceServices: GooseSourceServices {
        get { self[GooseSourceServicesKey.self] }
        set { self[GooseSourceServicesKey.self] = newValue }
    }
}

/// Why an import or a backup export did not happen, as one of a fixed set of sentences. Every failure of either is put
/// through `GooseSourceFailure.of` before it is shown, so a screen only ever carries these words: never an error's own
/// description, a file path, a file name or a system error code.
enum GooseSourceFailure: String, CaseIterable, Sendable {
    case fileUnavailable = "That file is no longer available. Choose it again."
    case permissionDenied = "Goose was not allowed to read that file. Choose it again from Files."
    case unsupported = "Choose a WHOOP export, an Apple Health export, a vault, or a complete Goose backup."
    case damaged = "The file is incomplete or damaged. Nothing was changed."
    case conflicting = "The export contains conflicting records. Nothing was changed."
    case tooLarge = "The file is too large to import."
    case noSpace = "There is not enough free space on this iPhone."
    case storeBusy = "The store is busy right now. Try again in a moment."
    case storeUnavailable = "The store is not available right now. Try again."
    case unfinishedMeal = "A meal change is half done. Finish or undo it, then back up again."
    /// `GooseInSample.note`, written out because a raw value has to be.
    case sample = "Not in sample data"
    case cancelled = "Cancelled. Nothing was changed."
    case importFailed = "The import did not finish. Nothing was changed. Try again."
    case restoreFinishing = "The backup stores are restored. Remaining settings or reports will finish on reopen."
    case restoreReportConflict = "The backup stores are restored, and a report destination changed before finishing."
    case exportFailed = "The backup could not be made. Your data is still on this iPhone. Try again."

    /// What was being done when it failed; it picks the sentence for a failure none of the rules name.
    enum Work: Sendable { case importing, exporting }

    var message: String { rawValue }

    /// Every sentence a source failure can show.
    static var copy: [String] { allCases.map(\.message) }

    /// Sentences about a file the owner picked. A backup export picks no file, so there they all read as the export's
    /// own failure.
    private static let aboutThePickedFile: Set<GooseSourceFailure> = [
        .fileUnavailable, .permissionDenied, .unsupported, .damaged, .conflicting, .tooLarge, .importFailed,
        .restoreFinishing, .restoreReportConflict,
    ]

    /// The sentence for `error`, after a line in the log that names only the error's type, domain and code (never its
    /// text, which can carry a path or a file name).
    static func report(_ error: Error, while work: Work) -> GooseSourceFailure {
        let ns = error as NSError
        GooseHost.diagnostic("source \(work) failed: \(type(of: error)) \(ns.domain) \(ns.code)")
        return of(error, while: work)
    }

    /// The sentence for `error`. Errors are matched by type and code only; nothing of the error's own text is kept.
    static func of(_ error: Error, while work: Work) -> GooseSourceFailure {
        let named = classify(error, fallback: work == .importing ? .importFailed : .exportFailed)
        return work == .exporting && aboutThePickedFile.contains(named) ? .exportFailed : named
    }

    private static func classify(_ error: Error, fallback: GooseSourceFailure) -> GooseSourceFailure {
        if error is CancellationError { return .cancelled }
        if error is GooseAppModel.SampleRefusal { return .sample }
        if error is GooseWriterAdmission.Refusal { return .storeBusy }
        if let failure = error as? GooseImportService.Failure {
            switch failure {
            case .unsupported: return .unsupported
            case .invalid: return .damaged
            case .oversized: return .tooLarge
            case .conflicting: return .conflicting
            }
        }
        if let failure = error as? GooseArchiveRestore.Failure {
            switch failure {
            case .invalidCore: return .damaged
            case .sidecars, .pending, .operationMismatch: return .storeBusy
            case .wrongStore: return .storeUnavailable
            case .committedPending, .committedUnfinished: return .restoreFinishing
            case .changedDestination: return .restoreReportConflict
            case .confirmReplacement: return fallback
            }
        }
        if let failure = error as? GooseBackupExport.Failure {
            switch failure {
            case .storeUnavailable: return .storeUnavailable
            case .unfinishedFoodWrite: return .unfinishedMeal
            case .foodChanged: return .storeBusy
            case .journalMissing, .coreExport, .unverified, .bloodworkUnreadable: return .exportFailed
            }
        }
        if let archive = error as? NoopBakArchive.ArchiveError {
            if case .oversize = archive { return .tooLarge }
            return .damaged
        }
        if error is Archive.ArchiveError { return .damaged }
        if let store = error as? GooseStoreError { return store == .unavailable ? .storeUnavailable : fallback }
        if let posix = error as? POSIXError { return of(posix: posix.code) ?? fallback }
        let ns = error as NSError
        switch ns.domain {
        case NSCocoaErrorDomain: return of(cocoa: ns.code) ?? fallback
        case NSPOSIXErrorDomain: return POSIXErrorCode(rawValue: Int32(truncatingIfNeeded: ns.code)).flatMap(of(posix:)) ?? fallback
        // SQLite busy or locked (codes 5 and 6), through GRDB's bridge: another save holds the store.
        case "GRDB.DatabaseError": return [5, 6].contains(ns.code & 0xff) ? .storeBusy : fallback
        default: return fallback
        }
    }

    private static func of(cocoa code: Int) -> GooseSourceFailure? {
        switch CocoaError.Code(rawValue: code) {
        case .fileNoSuchFile, .fileReadNoSuchFile, .fileReadInvalidFileName, .fileReadUnknown: .fileUnavailable
        case .fileReadNoPermission, .fileWriteNoPermission, .fileWriteVolumeReadOnly: .permissionDenied
        case .fileReadCorruptFile, .fileReadInapplicableStringEncoding, .fileReadUnknownStringEncoding,
             .fileReadUnsupportedScheme: .damaged
        case .fileReadTooLarge: .tooLarge
        case .fileWriteOutOfSpace: .noSpace
        case .userCancelled: .cancelled
        default: nil
        }
    }

    private static func of(posix code: POSIXErrorCode) -> GooseSourceFailure? {
        switch code {
        case .ENOENT, .ENOTDIR, .ESTALE: .fileUnavailable
        case .EACCES, .EPERM, .EROFS: .permissionDenied
        case .ENOSPC, .EDQUOT: .noSpace
        case .EBUSY, .EAGAIN: .storeBusy
        case .ECANCELED: .cancelled
        default: nil
        }
    }
}

/// A question a source tap must put to the owner before anything else happens.
enum GooseSourcePrompt: Equatable, Identifiable {
    /// Apple Health cannot be read directly on this install; its export file can be imported instead.
    case healthFile
    /// The picked file is a Goose backup: restoring it replaces what is on this phone. The doses stay when it is without them, and
    /// `withoutDoses` says why it is.
    case replaceLocalData(URL, withoutDoses: String? = nil)

    var id: String {
        switch self {
        case .healthFile: "healthFile"
        case .replaceLocalData(let url, _): "replace:\(url.absoluteString)"
        }
    }

    var title: String {
        switch self {
        case .healthFile: "Apple Health needs a file here"
        case .replaceLocalData: "Replace the data on this iPhone?"
        }
    }

    var message: String {
        switch self {
        case .healthFile:
            "This install cannot read Apple Health directly. In the Health app, export your data, then choose that file."
        case .replaceLocalData(_, let withoutDoses?):
            "Restoring a Goose backup replaces every meal and strap record stored here with the backup's. "
                + "\(GooseFormatter.restoreWithoutDoses(withoutDoses)) \(GooseAskFirstWords.cannotUndo)"
        case .replaceLocalData:
            "Restoring a Goose backup replaces every dose, meal and strap record stored here with the backup's. "
                + GooseAskFirstWords.cannotUndo
        }
    }

    var confirm: String {
        switch self {
        case .healthFile: "Choose file"
        case .replaceLocalData: "Replace"
        }
    }

    var decline: String {
        switch self {
        case .healthFile: "Not now"
        case .replaceLocalData: "Cancel"
        }
    }

    /// Every word a prompt can show.
    static var copy: [String] {
        [GooseSourcePrompt.healthFile, .replaceLocalData(URL(fileURLWithPath: "/"))]
            .flatMap { [$0.title, $0.message, $0.confirm, $0.decline] }
    }
}

/// Both phases use this private copy. The provider can change the URL's contents
/// between a prompt and a tap. The original URL is only the identity shown to the caller.
private final class ChosenArchive: Sendable {
    let id = UUID()
    let directory, file: URL

    init(_ source: URL) throws {
        let root = try GooseImportService.scratch(in: FileManager.default.temporaryDirectory)
        do {
            file = try GooseImportService.stage(source, in: root)
            directory = root
        } catch {
            try? FileManager.default.removeItem(at: root)
            throw error
        }
    }

    deinit { try? FileManager.default.removeItem(at: directory) }
}

/// The taps on the source rows and the backup export, as one state machine shared by Setup and More. It holds what a
/// screen shows between a tap and its end: which request is in flight, which question is waiting on the owner, the
/// staged backup the export sheet is showing. Nothing starts here except from a tap, and nothing that asks Apple Health
/// or opens Files starts or finishes while sample data is showing. A staged backup is always handed back to
/// `discardBackup`, whether the sheet saved it or was cancelled. Every export has its own identity, and a report from
/// the sheet is acted on only if it names the export that is current.
@MainActor
@Observable
final class GooseSourceFlow {
    nonisolated static let preparingBackup = "Preparing backup…"
    nonisolated static let backupSaved = "Backup saved"
    nonisolated static let backupNotSaved = "Backup not saved"
    nonisolated static let backupNotRestored = "Backup not restored"
    nonisolated static let importing = "Importing…"
    nonisolated static let notImported = "Not imported"

    /// Every fixed word the flow can put on a row or under the export row.
    nonisolated static var copy: [String] {
        [preparingBackup, backupSaved, backupNotSaved, backupNotRestored, importing, notImported] + GooseSourcePrompt.copy
            + GooseSourceFailure.copy
    }

    /// How long a closed export sheet may go without reporting how it ended before it counts as cancelled.
    @ObservationIgnored var exportGrace: Duration = .seconds(1)

    private(set) var healthBusy = false
    /// True once the owner has tapped Apple Health in this flow; Setup shows no Health status before that.
    private(set) var healthAsked = false
    /// The Files picker for an import. Only a tap sets it.
    var importerOpen = false
    private(set) var archiveBusy = false
    private(set) var archiveStatus: String?
    /// Why the last import stored nothing, as a sentence under the rows; the row itself only says `Not imported`.
    private(set) var archiveNotice: String?
    var prompt: GooseSourcePrompt?
    @ObservationIgnored private var pending: (question: GooseSourcePrompt, file: ChosenArchive, session: UInt64?, writer: UInt64)?
    var confirmationID: UUID? { pending?.file.id }
    struct Picker {
        let id = UUID()
        let session: UInt64?
    }
    private(set) var picker: Picker?
    /// One trip through the export sheet: a staged backup and the identity every report about it must carry.
    struct Export: Identifiable, Equatable, Sendable {
        let id: UUID
        let staged: GooseBackupExport.Staged
    }

    /// The export the sheet is showing, or whose sheet has closed without yet saying how; nil once handed back.
    private(set) var export: Export?
    /// The staged backup of the current export.
    var staged: GooseBackupExport.Staged? { export?.staged }
    /// The export sheet is up. Set when a backup is staged; cleared only by a report that names the current export.
    private(set) var exporterOpen = false
    private(set) var exportBusy = false
    private(set) var exportStatus: String?
    /// The request in flight, if any (tests await it).
    @ObservationIgnored private var work: Task<Void, Never>?
    /// The grace timer of one closed sheet, with the export it belongs to.
    @ObservationIgnored private var grace: (id: UUID, task: Task<Void, Never>)?
    /// The last export released by its grace timer alone. If its sheet reports a save after all, the status says so.
    @ObservationIgnored private var lapsed: UUID?

    @ObservationIgnored private var exportGeneration: UInt64 = 0

    private func liveAllowed(_ services: GooseSourceServices) -> Bool { services.liveSourcesAllowed?() ?? true }

    /// The four row actions for `services`; a row whose service is missing gets none.
    func actions(_ services: GooseSourceServices) -> GooseSourceActions {
        var actions = GooseSourceActions()
        if services.connectHealth != nil {
            actions.appleHealth = { [weak self] in
                guard services.authorizeLiveSource?() ?? true else { return }
                self?.tapHealth(services)
            }
        }
        if let connectStrap = services.connectStrap {
            actions.strap = {
                guard services.authorizeLiveSource?() ?? true else { return }
                connectStrap()
            }
        }
        if services.importArchive != nil {
            actions.archive = { [weak self] in
                guard services.authorizeLiveSource?() ?? true else { return }
                self?.tapArchive(services)
            }
        }
        if let startSample = services.startSample {
            actions.sample = { [weak self] in
                self?.liveSourcesEnded(services)
                startSample()
            }
        }
        return actions
    }

    /// Apple Health, on a tap. When this install cannot read Health directly the owner is offered the file import
    /// instead, with the reason, and never left at an error. In sample data the tap does nothing, and an answer that
    /// lands after sample data was asked for raises no question.
    func tapHealth(_ services: GooseSourceServices) {
        guard let connect = services.connectHealth, !healthBusy, liveAllowed(services) else { return }
        let session = services.liveSourceGeneration?()
        let generation = exportGeneration
        healthBusy = true
        healthAsked = true
        work = Task {
            let connection = await connect()
            healthBusy = false
            if connection == .importFile, !importerOpen, !archiveBusy, generation == exportGeneration,
               session == services.liveSourceGeneration?(), liveAllowed(services), pending == nil {
                prompt = .healthFile
            }
        }
    }

    /// Import archive, on a tap: the Files picker, on live data only.
    func tapArchive(_ services: GooseSourceServices) {
        guard services.importArchive != nil, !importerOpen, !archiveBusy, !exportBusy, export == nil, liveAllowed(services) else { return }
        pending = nil
        prompt = nil
        picker = Picker(session: services.liveSourceGeneration?())
        importerOpen = true
    }

    /// The owner picked a file. A backup is refused until they confirm the replacement.
    func picked(_ url: URL, _ services: GooseSourceServices) {
        guard !archiveBusy, !exportBusy, export == nil else { return }
        pending = nil
        prompt = nil
        importArchive(url, services: services)
    }

    // SwiftUI can lower the presentation flag before delivering a selection or cancellation.
    // Only the callback for this particular picker can consume its session.
    func pickerEnded(_ id: UUID?, url: URL?, _ services: GooseSourceServices) {
        guard let picker, picker.id == id else { return }
        self.picker = nil
        importerOpen = false
        guard let url, picker.session == services.liveSourceGeneration?(),
              services.authorizeLiveSource?() ?? true else { return }
        picked(url, services)
    }

    /// The owner said yes to `answered`. The prompt is passed in, not read back, so the answer holds whichever order
    /// the alert reports its button and its own dismissal in. A yes that arrives once sample data is showing is void.
    func confirm(_ answered: GooseSourcePrompt, _ services: GooseSourceServices) {
        guard liveAllowed(services), services.authorizeLiveSource?() ?? true else {
            pending = nil
            prompt = nil
            return
        }
        switch answered {
        case .healthFile:
            prompt = nil
            tapArchive(services)
        case .replaceLocalData(let url, _):
            guard let selected = pending, selected.question == answered,
                  selected.session == services.liveSourceGeneration?(),
                  (services.writerAdmission ?? .shared).isCurrent(selected.writer) else {
                decline(answered)
                return
            }
            pending = nil
            prompt = nil
            importArchive(url, confirmed: selected.file, confirmedWriter: selected.writer, services: services)
        }
    }

    /// The owner said no to `answered`: nothing happens, and a declined restore says so.
    func decline(_ answered: GooseSourcePrompt) {
        if case .replaceLocalData = answered {
            guard pending?.question == answered else { return }
            pending = nil
        }
        prompt = nil
        if case .replaceLocalData = answered { archiveStatus = Self.backupNotRestored }
    }

    /// Retire live presentations immediately and invalidate any backup still being staged.
    func liveSourcesEnded(_ services: GooseSourceServices) {
        exportGeneration &+= 1
        pending = nil
        picker = nil
        if archiveStatus != GooseAppModel.importRestored || !liveAllowed(services) {
            archiveNotice = nil
            archiveStatus = nil
        }
        prompt = nil
        importerOpen = false
        if let export { exportEnded(export.id, nil, services) }
        lapsed = nil
        exportStatus = nil
    }

    private func importArchive(_ url: URL, confirmed: ChosenArchive? = nil, confirmedWriter: UInt64? = nil, services: GooseSourceServices) {
        guard let importer = services.importArchive, !archiveBusy, liveAllowed(services) else { return }
        let session = services.liveSourceGeneration?()
        let generation = exportGeneration
        let admission = services.writerAdmission ?? .shared
        let writer = confirmedWriter ?? admission.generation
        archiveBusy = true
        lapsed = nil
        exportStatus = nil
        archiveStatus = Self.importing
        archiveNotice = nil
        work = Task {
            defer { archiveBusy = false }
            @MainActor func current() -> Bool {
                generation == self.exportGeneration && session == services.liveSourceGeneration?() && self.liveAllowed(services)
            }
            let chosen: ChosenArchive
            do {
                if let confirmed { chosen = confirmed }
                else { chosen = try await Task.detached { try ChosenArchive(url) }.value }
            } catch {
                guard current() else { return }
                archiveStatus = Self.notImported
                archiveNotice = GooseSourceFailure.report(error, while: .importing).message
                return
            }
            guard current(), admission.isCurrent(writer) else {
                archiveStatus = nil
                return
            }
            let result = await importer(chosen.file, confirmed != nil, writer)
            // A successful restore itself advances the store generation.
            let committed = result == .imported(GooseAppModel.importRestored) ||
                result == .failed(.restoreFinishing) || result == .failed(.restoreReportConflict)
            guard current() || (confirmed != nil && liveAllowed(services) && committed) else {
                archiveStatus = nil
                return
            }
            switch result {
            case .imported(let words): archiveStatus = words
            case .needsConfirmation(let withoutDoses):
                let question = GooseSourcePrompt.replaceLocalData(url, withoutDoses: withoutDoses)
                archiveStatus = nil
                pending = (question, chosen, session, writer)
                prompt = question
            case .failed(let why):
                archiveStatus = (why == .restoreFinishing || why == .restoreReportConflict)
                    ? GooseAppModel.importRestored
                    : Self.notImported
                archiveNotice = why.message
            }
        }
    }

    /// Stages a backup and opens the export sheet on it, under an identity of its own.
    func export(_ services: GooseSourceServices) {
        guard let stage = services.exportBackup, !importerOpen, !archiveBusy, pending == nil, !exportBusy, export == nil else { return }
        guard liveAllowed(services) else {
            exportStatus = GooseSourceFailure.sample.message
            return
        }
        let generation = exportGeneration
        let session = services.liveSourceGeneration?()
        func current() -> Bool {
            generation == exportGeneration && session == services.liveSourceGeneration?() && liveAllowed(services)
        }
        lapsed = nil
        archiveStatus = nil
        archiveNotice = nil
        exportBusy = true
        exportStatus = Self.preparingBackup
        work = Task {
            defer { exportBusy = false }
            do {
                guard current() else {
                    exportStatus = nil
                    return
                }
                let staged = try await stage()
                guard current() else {
                    await services.discardBackup?(staged)
                    exportStatus = nil
                    return
                }
                export = Export(id: UUID(), staged: staged)
                exportStatus = nil
                exporterOpen = true
            } catch {
                exportStatus = current() ? GooseSourceFailure.report(error, while: .exporting).message : nil
            }
        }
    }

    /// The sheet of export `id` ended: `result` is where the file went, a failure, or nil for a cancel. The identity is
    /// checked before anything else is touched: a report for an export that is no longer current (its sheet timed out,
    /// a newer backup is staged) changes no timer, no sheet and no file. The current export's staged copy is released
    /// on every ending, once.
    func exportEnded(_ id: UUID, _ result: Result<URL, Error>?, _ services: GooseSourceServices) {
        guard let ended = export, ended.id == id else {
            // The sheet of an export already released by its timer says it saved after all. Only the status of that
            // same export is corrected, and only while no newer one has taken the row.
            if lapsed == id, export == nil, !exportBusy, case .success = result { exportStatus = Self.backupSaved }
            return
        }
        if grace?.id == id {
            grace?.task.cancel()
            grace = nil
        }
        exporterOpen = false
        export = nil
        if case .success = result { exportStatus = Self.backupSaved } else { exportStatus = Self.backupNotSaved }
        work = Task { await services.discardBackup?(ended.staged) }
    }

    /// The sheet of export `id` closed. Its completion or cancellation normally reports in the same moment; if neither
    /// does, the staged copy is still released after a short grace, as a cancel. The timer belongs to this export
    /// alone: it releases nothing if another export is current when it fires.
    func exporterClosed(_ id: UUID, _ services: GooseSourceServices) {
        guard export?.id == id else { return }
        exporterOpen = false
        guard grace?.id != id else { return }
        let task = Task {
            try? await Task.sleep(for: exportGrace)
            guard !Task.isCancelled, grace?.id == id else { return }
            grace = nil
            guard export?.id == id else { return }
            lapsed = id
            exportEnded(id, nil, services)
        }
        grace = (id, task)
    }

    /// Waits for the request in flight (tests).
    func settle() async {
        while let task = work {
            await task.value
            if task == work { work = nil }
        }
    }
}

/// The four source rows as one slab: 66 pt rows parted by hairlines, each a full-width target with its scope on the
/// second line. Shared by More and Setup; the host supplies each row's state, action and identifier.
struct GooseSourceRows: View {
    nonisolated static let unavailableStatus = "Available locally"

    nonisolated static func defaultStatus(for kind: GooseSourceKind, isSample: Bool) -> String {
        switch kind {
        case .appleHealth: "Not connected"
        case .strap: GooseStrapState.nonePaired.text
        case .archive: "Local archive"
        case .sample: isSample ? "Active" : "Available"
        }
    }

    var states: [GooseSourceKind: GooseSourceRowState] = [:]
    let actions: GooseSourceActions
    var isSample = false
    var identifier: (GooseSourceKind) -> String = { "source.\($0.rawValue)" }

    @Environment(\.gooseTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    var body: some View {
        GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
            VStack(alignment: .leading, spacing: 0) {
                ForEach(GooseSourceKind.allCases) { kind in
                    if kind != GooseSourceKind.allCases.first {
                        Rectangle().fill(theme.color(.coreDivider))
                            .frame(height: 1 / max(displayScale, 1))
                            .padding(.leading, GooseSpacing.s16)
                            .accessibilityHidden(true)
                    }
                    row(kind)
                }
            }
        }
    }

    @ViewBuilder
    private func row(_ kind: GooseSourceKind) -> some View {
        let state = states[kind] ?? GooseSourceRowState()
        let action = actions[kind]
        let offered = action != nil && state.unavailable == nil
        let opens = offered && !state.isCurrent
        let fallback = Self.defaultStatus(for: kind, isSample: isSample)
        let candidate = action == nil ? fallback : (state.unavailable ?? state.status ?? fallback)
        let value = candidate == Self.unavailableStatus ? fallback : candidate
        let isSampleActive = (kind == .sample) && (state.isCurrent || isSample)
        let valueRole: GooseColorRole = if isSampleActive {
            .signalRecoveryHigh
        } else if kind == .appleHealth && value.localizedCaseInsensitiveContains("ready") {
            .signalLabActive
        } else {
            .contentSecondary
        }
        GooseRow(model: RowSpec(
            title: kind.title,
            subtitle: state.unavailable ?? kind.scope,
            accessory: opens ? .chevron : .none,
            action: CoreAction(identifier(kind), "\(kind.title), \(value)",
                               enabled: opens && !state.isBusy),
            minHeight: 66
        )) {
            EmptyView()
        } trailing: {
            if isSampleActive {
                let onePx = 1 / max(displayScale, 1)
                Text(value)
                    .gooseType(.coordinate, color: valueRole)
                    .fontWeight(.semibold)
                    .monospacedDigit()
                    .lineLimit(1)
                    .fixedSize(horizontal: true, vertical: false)
                    .padding(.horizontal, GooseSpacing.s12)
                    .padding(.vertical, 4)
                    .background(Capsule(style: .continuous).fill(theme.color(valueRole, opacity: 0.14)))
                    .overlay(Capsule(style: .continuous).strokeBorder(theme.color(valueRole, opacity: 0.42), lineWidth: onePx))
            } else if state.unavailable == nil {
                Text(value)
                    .gooseType(.coordinate, color: valueRole)
                    .fontWeight(.medium)
                    .monospacedDigit()
                    .lineLimit(1)
                    .fixedSize(horizontal: true, vertical: false)
                    .multilineTextAlignment(.trailing)
            }
        } send: { _ in
            if opens, !state.isBusy { action?() }
        }
        .accessibilityIdentifier(identifier(kind))
    }
}

/// What each source row says and whether it can be tapped, from the app's state. One rule for Setup and More.
enum GooseSourceLayout {
    static let sampleOn = "On"
    static let healthConnecting = "Connecting…"

    /// Every fixed word a source row can show beside its title and scope.
    static var copy: [String] {
        [sampleOn, healthConnecting, GooseSourceRows.unavailableStatus,
         GooseInSample.note]
    }

    /// - Parameters:
    ///   - sample: sample data is showing or has been asked for, so nothing here may touch a live source.
    ///   - strapConnectOffered: the strap row may start Bluetooth.
    ///   - strap: the strap as every page has it.
    ///   - health: the Apple Health status line, or nil to show none. While a request is in flight the row says so
    ///     instead, so an old answer never sits beside a new question.
    static func states(sample: Bool, strapConnectOffered: Bool, strap: GooseStrapStatus, health: String?, healthBusy: Bool,
                       archiveStatus: String?, archiveBusy: Bool) -> [GooseSourceKind: GooseSourceRowState] {
        let off = sample ? GooseInSample.note : nil
        return [
            .appleHealth: GooseSourceRowState(status: healthBusy ? healthConnecting : health, isBusy: healthBusy, unavailable: off),
            .strap: GooseSourceRowState(status: strap.linkWords, unavailable: strapConnectOffered ? nil : GooseInSample.note),
            .archive: GooseSourceRowState(status: archiveStatus, isBusy: archiveBusy, unavailable: off),
            .sample: GooseSourceRowState(status: sample ? sampleOn : nil, isCurrent: sample),
        ]
    }
}

/// The source rows bound to the app: the model's Health, strap and sample state, the flow's in-flight requests, and the
/// services behind each tap. Setup and More both draw this and nothing else for their sources.
struct GooseSourceSlab: View {
    let flow: GooseSourceFlow
    var identifier: (GooseSourceKind) -> String
    /// More always says where Apple Health stands. Setup says nothing about it until the owner has tapped the row.
    var healthStatusBeforeAsking = true

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseStrapNow.self) private var strapNow: GooseStrapNow?
    @Environment(\.gooseSourceServices) private var services

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            if let strapNow {
                GooseSourceRows(states: states(strapNow.status), actions: flow.actions(services), isSample: model.mode == .demo, identifier: identifier)
            } else if let strap = model.strap {
                GooseLinkedSourceRows(live: strap.live, states: states, actions: flow.actions(services), isSample: model.mode == .demo, identifier: identifier)
            } else {
                GooseSourceRows(states: states(.unlinked), actions: flow.actions(services), isSample: model.mode == .demo, identifier: identifier)
            }
            if let notice = flow.archiveNotice {
                Text(notice).gooseType(.coordinate, color: .contentSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, GooseSpacing.s16)
                    .accessibilityIdentifier("source.notice")
            }
        }
    }

    private func states(_ strap: GooseStrapStatus) -> [GooseSourceKind: GooseSourceRowState] {
        GooseSourceLayout.states(sample: !model.liveStrapControlsAllowed,
                                 strapConnectOffered: model.strapControls.contains(.connect),
                                 strap: strap,
                                 health: healthStatusBeforeAsking || flow.healthAsked ? model.healthStatusLabel : nil,
                                 healthBusy: flow.healthBusy,
                                 archiveStatus: flow.archiveStatus, archiveBusy: flow.archiveBusy)
    }
}

/// The rows in Setup, where the shell that follows the strap (`GooseStrapNow`) does not stand yet.
private struct GooseLinkedSourceRows: View {
    @ObservedObject var live: LiveState
    let states: (GooseStrapStatus) -> [GooseSourceKind: GooseSourceRowState]
    let actions: GooseSourceActions
    let isSample: Bool
    let identifier: (GooseSourceKind) -> String

    var body: some View {
        GooseSourceRows(states: states(.read(live)), actions: actions, isSample: isSample, identifier: identifier)
    }
}

/// The file kinds an archive import accepts: a WHOOP export (`.zip`, `.csv`), an Apple Health export (`.zip`, `.xml`), a vault
/// (`.json`) or a Goose backup. The backup's type is the one `Info.plist` declares for its file suffix.
enum GooseArchiveTypes {
    static let backupExtension = "noopbak"
    static let backupTypeIdentifier = "io.github.creasybear.goose.noopbak"
    static var backup: UTType { UTType(exportedAs: backupTypeIdentifier, conformingTo: .data) }
    static var importable: [UTType] { [.zip, .commaSeparatedText, .xml, .json, backup] }
}

extension View {
    /// Only a selected file reaches the importer. Dismissal releases the pending selection.
    func gooseArchiveImporter(isPresented: Binding<Bool>, onCancellation: @escaping () -> Void = {},
                              onPick: @escaping (URL) -> Void) -> some View {
        fileImporter(isPresented: isPresented, allowedContentTypes: GooseArchiveTypes.importable,
                     allowsMultipleSelection: false, onCompletion: { result in
            guard case .success(let files) = result, let url = files.first else { return onCancellation() }
            onPick(url)
        }, onCancellation: onCancellation)
    }

    /// Everything a source flow presents: the Files picker, the export sheet for a staged backup (the owner chooses
    /// where it goes and the staged file moves there), and the flow's questions.
    func gooseSourcePresentations(_ flow: GooseSourceFlow, services: GooseSourceServices) -> some View {
        modifier(GooseSourcePresentations(flow: flow, services: services))
    }

    func gooseDataSourcesSheet(isPresented: Binding<Bool>) -> some View {
        modifier(GooseDataSourcesPresentation(isPresented: isPresented))
    }
}

/// More, Settings and Devices present the same sheet. Only its content can present Files or an alert above it.
private struct GooseDataSourcesPresentation: ViewModifier {
    @Binding var isPresented: Bool
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseSourceServices) private var services
    @Environment(\.gooseTheme) private var theme
    @State private var flow = GooseSourceFlow()

    func body(content: Content) -> some View {
        content.sheet(isPresented: $isPresented, onDismiss: { flow.liveSourcesEnded(services) }) {
            GooseDataSourcesSheet(flow: flow, identifier: GooseMoreLayout.sourceId, onOpenPrivacy: {
                isPresented = false
                navigator?.open(.privacyHealthData)
            }, onClose: { isPresented = false })
            .gooseSourcePresentations(flow, services: services)
            .environment(\.gooseTheme, theme)
            .preferredColorScheme(.dark)
        }
    }
}

private struct GooseSourcePresentations: ViewModifier {
    let flow: GooseSourceFlow
    let services: GooseSourceServices
    @Environment(GooseAppModel.self) private var model

    func body(content: Content) -> some View {
        let confirmation = flow.confirmationID
        let pickerID = flow.picker?.id
        let picking = Binding(get: { pickerID != nil && flow.picker?.id == pickerID && flow.importerOpen },
                              set: { open in if flow.picker?.id == pickerID { flow.importerOpen = open } })
        let held = model.dataSettingsQuery.held
        content
            .gooseArchiveImporter(isPresented: picking, onCancellation: {
                flow.pickerEnded(pickerID, url: nil, services)
            }) { url in
                flow.pickerEnded(pickerID, url: model.dataSettingsQuery.held ? nil : url, services)
            }
            // The export sheet hangs on a hidden view of its own, one per export, so it never shares a presenter with
            // the picker and every report it makes carries the identity of the export it was opened for.
            .background {
                if !model.inSample, !held, let export = flow.export {
                    GooseBackupExportSheet(flow: flow, export: export, services: services).id(export.id)
                }
            }
            .alert(flow.prompt?.title ?? "", isPresented: Binding(get: { flow.prompt != nil }, set: { if !$0 { flow.prompt = nil } }),
                   presenting: flow.prompt) { prompt in
                Button(prompt.confirm, role: prompt == .healthFile ? nil : .destructive) {
                    guard confirmation == flow.confirmationID, !model.dataSettingsQuery.held else { return }
                    flow.confirm(prompt, services)
                }
                Button(prompt.decline, role: .cancel) {
                    if confirmation == flow.confirmationID { flow.decline(prompt) }
                }
            } message: { prompt in
                Text(prompt.message)
            }
            // The moment sample data is asked for, anything this flow had up about live data comes down.
            .onChange(of: model.liveSourceGeneration) { _, _ in flow.liveSourcesEnded(services) }
            .onChange(of: held) { _, closed in if closed { flow.liveSourcesEnded(services) } }
            .onDisappear { if model.inSample { flow.liveSourcesEnded(services) } }
    }
}

/// The save sheet of one export. Its presentation flag, its completion, its cancellation and its dismissal all name
/// `export.id`, which never changes for the life of this view.
private struct GooseBackupExportSheet: View {
    let flow: GooseSourceFlow
    let export: GooseSourceFlow.Export
    let services: GooseSourceServices

    var body: some View {
        let id = export.id
        Color.clear
            .fileMover(isPresented: Binding(get: { flow.exporterOpen && flow.export?.id == id },
                                            set: { open in if !open { flow.exporterClosed(id, services) } }),
                       file: export.staged.url,
                       onCompletion: { flow.exportEnded(id, $0, services) },
                       onCancellation: { flow.exportEnded(id, nil, services) })
    }
}

extension GooseAppModel {
    /// Only cached launch facts. Never ask a closed store whether it can be opened.
    var dataSettingsQuery: DataSettingsQuery {
        let held: Bool = switch localDataStatus {
        case .lockedOrUnavailable, .journalShut: true
        case .available, .empty, nil: false
        }
        let sharing: DataSettingsQuery.Sharing = switch healthStatus {
        case .available: .someAllowed
        case .denied: .denied
        case .notRequested: .notRequested
        case .unprovisioned: .unavailable
        case .requestFailed: .failed
        case nil: .checking
        }
        return DataSettingsQuery(generation: liveSourceGeneration, sample: inSample, held: held,
                                 sharing: healthNeedsFileImport ? .unavailable : sharing)
    }
}

struct GooseBackupRestoreView: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    var onExport: (() -> Void)? = nil
    var onDismiss: (() -> Void)? = nil
    var exportStatus: String? = nil
    var archiveStatus: String? = nil
    var kept: KeptJournals? = nil
    var onGoBack: ((JournalCopy) -> Void)? = nil
    var onRestore: (() -> Void)? = nil
    var restriction: String? = nil
    var notice: String? = nil

    var body: some View {
        GooseCore14.GooseScreen(
            mode: .utility,
            top: {
                GooseBar(mode: .top(back: CoreAction("backup.back", "Back")),
                         title: .displayTitle(primary: "Backup", secondary: "& restore"),
                         leading: { EmptyView() }, trailing: { EmptyView() },
                         send: { _ in if let onDismiss { onDismiss() } else { dismiss() } })
            },
            hero: { EmptyView() },
            body: {
                BackupPage(read: .init(restriction: restriction, status: exportStatus ?? archiveStatus, notice: notice,
                                       canExport: onExport != nil, canRestore: onRestore != nil)) { intent in
                    switch intent {
                    case .export: onExport?()
                    case .restore: onRestore?()
                    }
                }
                if restriction == nil {
                    if let kept, !kept.rows.isEmpty {
                        sectionTitle(kept.title)
                        keptCard(kept.rows)
                    }
                    standaloneVaultCard
                }
            },
            dock: { EmptyView() }
        )
        .toolbar(.hidden, for: .navigationBar)
        .accessibilityIdentifier("screen.backupRestore")
    }

    private func sectionTitle(_ title: String) -> some View {
        Text(title.uppercased())
            .font(.system(size: 10.5, weight: .semibold, design: .monospaced))
            .tracking(1.0)
            .foregroundStyle(theme.core21Color(.oxygenBpc))
            .padding(.horizontal, 4)
    }

    /// The journals that Goose keeps beside the one in use, each with what it is and until when. `Save a copy` hands over the file as
    /// it lies on the phone, with what belongs to it, and moves nothing. `Go back` asks first. The row about the journal in use has no
    /// kept file, so it offers neither.
    private func keptCard(_ rows: [KeptJournals.Row]) -> some View {
        GooseSurface(tier: .slab, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreSlab) {
            VStack(alignment: .leading, spacing: 0) {
                ForEach(rows, id: \.copy.path) { row in
                    if row != rows.first { Rectangle().fill(theme.core21HairlineSoft).frame(height: 1) }
                    checkRow("clock.arrow.circlepath", row.title, row.message)
                    if let goBack = row.goBack, let onGoBack {
                        Button { onGoBack(row.copy) } label: {
                            GooseText(goBack, role: .button)
                                .frame(minHeight: GooseSpacing.touchTarget, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(GoosePressButtonStyle())
                        .accessibilityLabel("\(goBack), \(row.title)")
                        .accessibilityIdentifier("backup.kept.goBack")
                        .padding(.leading, 36)
                    }
                    if onGoBack != nil, row.goBack != nil, let files = try? JournalFile.toSave(row.copy.path), !files.paths.isEmpty {
                        ShareLink(items: files.paths.map { URL(fileURLWithPath: $0) }) {
                            GooseText("Save a copy", role: .button)
                                .frame(minHeight: GooseSpacing.touchTarget, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(GoosePressButtonStyle())
                        .accessibilityLabel("Save a copy, \(row.title)")
                        .accessibilityHint(files.message)
                        .accessibilityIdentifier("backup.kept.save")
                        .padding(.leading, 36)
                    }
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 4)
        }
    }

    private func checkRow(_ icon: String, _ title: String, _ detail: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: icon)
                .font(.system(size: 15, weight: .medium))
                .foregroundStyle(theme.core21Color(.recoveryMint))
                .frame(width: 24)
                .padding(.top, 2)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.system(size: 13.5, weight: .semibold))
                    .foregroundStyle(theme.inkPrimary)
                Text(detail)
                    .font(.system(size: 12))
                    .foregroundStyle(theme.inkSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 12)
    }

    private var standaloneVaultCard: some View {
        GooseSurface(tier: .instrument, wash: .active(.signalRecoveryHigh), cornerMark: false,
                            washTone: .mint, rimAccent: .mint) {
            VStack(alignment: .leading, spacing: 6) {
                Text("Standalone vault")
                    .font(.system(size: 16, weight: .bold))
                    .foregroundStyle(theme.inkPrimary)
                Text("A vault is one JSON file with the dose journal, trials and labs. Import backup takes it too, and adds what is not on this iPhone. Nothing that is here is replaced.")
                    .font(.system(size: 12.5))
                    .foregroundStyle(theme.inkSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(GooseSpacing.s16)
        }
    }
}

/// The native host retains the live source subscriptions and picker service.
struct GooseDataSourcesSheet: View {
    let flow: GooseSourceFlow
    let identifier: (GooseSourceKind) -> String
    let onOpenPrivacy: (() -> Void)?
    let onClose: () -> Void

    @Environment(GooseAppModel.self) private var model
    @Environment(\.gooseCoreTheme) private var theme

    var body: some View {
        GooseCore14.GooseScreen(
            mode: .utility,
            top: {
                GooseBar(
                    mode: .top(back: nil),
                    title: .displayTitle(primary: "Data", secondary: "Sources"),
                    leading: { EmptyView() },
                    trailing: {
                        GooseOrb(model: OrbSpec(kind: .action, glyph: .close, action: CoreAction("more.sources.close", "Close"))) { _ in
                            onClose()
                        }
                    },
                    send: { _ in }
                )
                .padding(.vertical, 6)
            },
            hero: { EmptyView() },
            body: {
                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                    let settings = DataSettingsProjection.project(model.dataSettingsQuery)
                    if settings.restriction == nil || model.inSample {
                        GooseSourceSlab(flow: flow, identifier: identifier)
                    }
                    SourcesPage(read: .init(restriction: settings.restriction,
                                            canOpenSettings: settings.canOpenSettings && onOpenPrivacy != nil)) { _ in
                        if DataSettingsProjection.project(model.dataSettingsQuery).canOpenSettings { onOpenPrivacy?() }
                    }
                }
                .padding(.bottom, 24)
            },
            dock: { EmptyView() }
        )
        .environment(\.gooseTheme, theme)
        .preferredColorScheme(.dark)
        .accessibilityIdentifier("sheet.dataSources")
    }
}

/// Live route wrapper for `.backupRestore`, wiring real `.noopbak` export and import actions.
struct GooseBackupRestoreRouteView: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(\.gooseSourceServices) private var services
    @State private var flow = GooseSourceFlow()
    @State private var kept: KeptJournals?
    /// What the core asks before it goes back to a kept journal, and what it says after a step.
    @State private var offer: JournalRestoreOffer?
    @State private var done: JournalRestoreDone?
    @State private var doneGeneration: UInt64?
    @State private var problem: String?
    @State private var working = false
    @State private var steps = 0

    var body: some View {
        let busy = working || flow.archiveBusy || flow.exportBusy || flow.export != nil
        let query = model.dataSettingsQuery
        let read = DataSettingsProjection.project(query)
        GooseBackupRestoreView(
            onExport: read.canExport && !busy ? { problem = nil; flow.export(services) } : nil,
            exportStatus: flow.exportStatus,
            archiveStatus: flow.archiveStatus,
            kept: read.restriction == nil ? kept : nil,
            onGoBack: read.canRestore && !busy ? { take(.checkKept($0.path)) } : nil,
            onRestore: read.canRestore && !busy ? { problem = nil; flow.tapArchive(services) } : nil,
            restriction: read.restriction, notice: problem ?? flow.archiveNotice
        )
        .task(id: "\(steps) \(query.generation) \(busy) \(query.sample) \(query.held)") {
            guard !busy, read.restriction == nil else { kept = nil; return }
            let rows = await model.sources.keptJournals()
            guard !Task.isCancelled, model.liveSourceGeneration == query.generation else { return }
            kept = rows
        }
        .onChange(of: query.generation) { _, current in
            offer = nil
            if doneGeneration != current { done = nil }
            problem = nil
        }
        .alert(offer?.title ?? "", isPresented: Binding(get: { offer != nil }, set: { if !$0 { offer = nil } }), presenting: offer) { asked in
            Button(asked.confirm) {
                guard query.generation == model.liveSourceGeneration else { return }
                take(.restore)
            }
            Button(asked.cancel, role: .cancel) { take(.cancel) }
        } message: { Text($0.message) }
        .alert(done?.title ?? "", isPresented: Binding(get: { done != nil }, set: { if !$0 { done = nil } }), presenting: done) {
            Button($0.goOn) {}
        } message: { Text($0.message) }
        .gooseSourcePresentations(flow, services: services)
    }

    /// One step on the way back to a kept journal. A journal that does not open afterwards has its card in place of the app.
    private func take(_ step: JournalStep) {
        guard !working, DataSettingsProjection.project(model.dataSettingsQuery).canRestore else { return }
        let generation = model.liveSourceGeneration
        working = true
        problem = nil
        Task {
            defer { working = false; steps += 1 }
            let result = await model.wayOut(step)
            guard !model.inSample else { return }
            if case .restored(let it) = result, model.liveSourceGeneration == generation &+ 1 {
                doneGeneration = model.liveSourceGeneration
                done = it
                return
            }
            guard model.liveSourceGeneration == generation else { return }
            switch result {
            case .offer(let asked): offer = asked
            case .restored: break
            case .said(let words, _): problem = words
            case .opened, .stillShut, .toSave: break
            }
        }
    }
}

/// iOS owns scene activation and the Settings URL. Read permissions stay private to HealthKit.
struct PrivacyHealthDataView: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var notice: String?
    @State private var loaded: DataSettingsProjection?

    var body: some View {
        let query = model.dataSettingsQuery
        let current = DataSettingsProjection.project(query)
        GooseCore14.GooseScreen(
            mode: .utility,
            top: {
                GooseBar(mode: .top(back: CoreAction("privacyHealth.navBack", "Back")),
                         title: .displayTitle(primary: "Apple", secondary: "Health"),
                         leading: { EmptyView() }, trailing: { EmptyView() }, send: { _ in dismiss() })
            },
            hero: { EmptyView() },
            body: {
                HealthPrivacyPage(read: .init(restriction: current.restriction,
                    status: loaded == current ? current.sharingStatus : "Checking", notice: notice,
                    canOpenSettings: current.canOpenSettings)) { intent in
                    switch intent {
                    case .back: dismiss()
                    case .settings:
                        guard DataSettingsProjection.project(model.dataSettingsQuery).canOpenSettings,
                              let url = URL(string: UIApplication.openSettingsURLString) else { return }
                        UIApplication.shared.open(url) { opened in
                            notice = opened ? nil : "Could not open Settings. Open it from your Home Screen."
                        }
                    }
                }
            },
            dock: { EmptyView() }
        )
        .task(id: query) { loaded = try? await DataSettingsProjection.load(query) }
        .task(id: phase) {
            if phase == .active && current.canOpenSettings { model.refreshHealthStatus() }
        }
        .toolbar(.hidden, for: .navigationBar)
        .accessibilityIdentifier("screen.privacyHealthData")
    }
}
