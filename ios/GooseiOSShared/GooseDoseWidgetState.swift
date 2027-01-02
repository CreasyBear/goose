import CryptoKit
import Darwin
import Foundation
import GooseBiohack
import GooseAppState

/// Why a Take, a Snooze or an Undo outside the app did nothing, for the card that was tapped. It names no compound and no amount, so a locked phone says it too.
enum GooseTakeNotice: String, Codable, Sendable, CaseIterable {
    /// The plan has another dose than the card showed, or the card is from before an update and does not say which it showed.
    case outOfDate
    case notDue, alreadyLogged
    /// The core refused the dose for another reason, which the app can show.
    case refused
    /// The journal was in use, or did not open.
    case notRead
    /// Undo: the dose was changed in the app since, and taking it back would lose that.
    case changedSince
    /// Undo: its 15 minutes were over, or the journal was in use or did not open.
    case undoIsOver, undoNotRead
    /// Snooze: the dose is not due any more, or the journal was in use or did not open.
    case notSnoozed, snoozeNotRead
    /// Reminder scheduling failed or notifications are off after a widget commit while the host app is closed.
    case snoozeReminderUnavailable, snoozeReminderFailed
    case reminderUnavailable, reminderFailed
    /// Command committed durably to SQLite, but post-commit marker finalization failed; host recovery will finish.
    case savedNeedsSync, snoozedNeedsSync, undoneNeedsSync
    /// A staged Take failed with an uncertain error and could not be confirmed absent from SQLite.
    case takeVerificationNeeded

    var text: String {
        switch self {
        case .outOfDate: "Nothing was logged. This card was out of date. Check the dose and try again."
        case .notDue: "Nothing was logged. That dose is not due any more."
        case .alreadyLogged: "That dose is logged already."
        case .refused: "Nothing was logged. Open Goose to log this dose."
        case .notRead: "Nothing was logged. Goose could not open your doses. Try again."
        case .changedSince: "Not undone. That dose was changed since. Open Goose to change it."
        case .undoIsOver: "Not undone. The 15 minutes are over. Open Goose to delete the dose."
        case .undoNotRead: "Not undone. Goose could not open your doses. Try again."
        case .notSnoozed: "Not snoozed. That dose is not due any more."
        case .snoozeNotRead: "Not snoozed. Goose could not open your doses. Try again."
        case .snoozeReminderUnavailable: "Snoozed, but notifications are off. Allow reminders in Settings."
        case .snoozeReminderFailed: "Snoozed, but the reminder could not be scheduled. Open Goose to check."
        case .reminderUnavailable: "Notifications are off. Allow reminders in Settings."
        case .reminderFailed: "A reminder could not be scheduled. Open Goose to check."
        case .savedNeedsSync: "Logged. Open Goose to finish updating your doses."
        case .snoozedNeedsSync: "Snoozed. Open Goose to finish updating your doses."
        case .undoneNeedsSync: "Undone. Open Goose to finish updating your doses."
        case .takeVerificationNeeded: "Could not confirm if this dose was logged. Open Goose to check."
        }
    }
}

/// A notice and when it goes.
struct GooseTakeNoticeShown: Codable, Sendable, Equatable {
    let notice: GooseTakeNotice
    let endsAtMs: Int64
}

/// The dose-loop settings and state both processes share through the App Group defaults (Android `DoseLoopPrefs`).
/// `@unchecked Sendable`: its one stored property is a `UserDefaults`, which Apple documents as thread-safe but this SDK
/// does not annotate; drop the attribute once `UserDefaults` is `Sendable` in the SDK.
struct GooseDosePrefs: @unchecked Sendable {
    /// Under the app's `goose.prefs.` prefix, so More's toggle and the widget read one value.
    static let hideCompoundNamesKey = "goose.prefs.hide_dose_names"
    static let oldSnoozesKey = "goose.doses.snoozes"
    static let receiptKey = "goose.doses.undo_receipt"
    static let noticeKey = "goose.doses.take_notice"
    /// How long a card says that a tap stored nothing.
    static let noticeLastsMs: Int64 = 5 * 60_000
    static let snapshotKey = "goose.widget.doses"
    /// 32 random bytes per install, the key of `scheduleToken`.
    static let tokenSaltKey = "goose.doses.token_salt"
    /// The dose widget's WidgetKit kind, reloaded by the app and by every intent.
    static let widgetKind = "goose.doses"

    static var group: GooseDosePrefs? {
        guard WidgetSnapshot.sharedContainer() != nil, let defaults = UserDefaults(suiteName: WidgetSnapshot.suiteName)
        else { return nil }
        return GooseDosePrefs(defaults: defaults)
    }

    let defaults: UserDefaults
    private let marker: URL?

    init(defaults: UserDefaults) {
        self.init(defaults: defaults, directory: WidgetSnapshot.sharedContainer())
    }

    init(defaults: UserDefaults, directory: URL?) {
        self.defaults = defaults
        marker = directory?.appendingPathComponent(".goose-widget-generation")
    }

    static let termsVersion = "2.0"
    static let consentVersionKey = "goose.consentVersion"

    static func hasConsent(_ defaults: UserDefaults) -> Bool {
        defaults.string(forKey: consentVersionKey) == termsVersion
    }

    var directory: URL? { marker?.deletingLastPathComponent() }

    // Only the host can attest that both native stores opened. Missing, unreadable
    // or corrupt evidence is closed, including before the first successful launch.
    private var accessFile: URL? { directory?.appendingPathComponent(".goose-widget-native") }
    var nativeAvailable: Bool {
        guard let accessFile else { return false }
        return (try? Data(contentsOf: accessFile)) == Data("1".utf8)
    }

    func setNativeAvailable(_ available: Bool) throws {
        guard let accessFile else { return }
        if available {
            if !nativeAvailable { try Self.publish(Data("1".utf8), to: accessFile) }
        } else {
            if unlink(accessFile.path) != 0 && errno != ENOENT { throw POSIXError(.EIO) }
        }
    }

    var restoreSettled: Bool {
        guard let directory else { return false }
        return GooseStoreFileLock.restoreSettled(in: directory)
    }

    var externalGeneration: Int64? {
        guard Self.hasConsent(defaults), nativeAvailable, restoreSettled, let directory,
              FileManager.default.isReadableFile(atPath: directory.appendingPathComponent(WidgetSnapshot.biohackFileName).path)
        else { return nil }
        return liveGeneration
    }

    static var mayShowNames: Bool {
        guard let prefs = group, prefs.externalGeneration != nil else { return false }
        return !prefs.hideCompoundNames
    }

    @TaskLocal static var excludeFromBackup: @Sendable (URL) throws -> Void = { file in
        var url = file
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try url.setResourceValues(values)
    }

    // Exclude the temporary inode before publishing it. A failed write, exclusion,
    // or rename must never expose a positive generation even briefly.
    static func publish(_ bytes: Data, to file: URL) throws {
        let temporary = file.deletingLastPathComponent().appendingPathComponent(".goose-widget-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: temporary) }
        try bytes.write(to: temporary, options: .withoutOverwriting)
        try excludeFromBackup(temporary)
        guard try temporary.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true,
              rename(temporary.path, file.path) == 0 else { throw POSIXError(.EIO) }
    }

    /// The original store has no marker. A disabled, corrupt or inaccessible
    /// marker must never be interpreted as the original live generation.
    var liveGeneration: Int64? {
        guard let marker else { return 0 }
        do {
            let bytes = try Data(contentsOf: marker)
            guard let value = Int64(String(decoding: bytes, as: UTF8.self)), value > 0 else { return nil }
            return value
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return 0
        } catch { return nil }
    }

    /// A session transition must not write Sample into live settings or replace
    /// the user's snapshot. The caller holds transition admission and must stop
    /// the transition on a failed publication. Ordinary launches retain the marker.
    @discardableResult
    func invalidateOffers(isLive: Bool) -> Bool {
        guard marker != nil else { return false }
        let value = isLive ? Int64.random(in: 1 ... .max) : -1
        do { try publishGeneration(value) } catch { return false }
        return true
    }

    func publishGeneration(_ value: Int64) throws {
        guard let marker else { throw POSIXError(.ENOENT) }
        if value > 0 {
            guard restoreSettled else { throw POSIXError(.EBUSY) }
            retireReceipts()
            guard defaults.synchronize() else { throw POSIXError(.EIO) }
        }
        try Self.publish(Data(String(value).utf8), to: marker)
    }

    func retireReceipts() {
        for key in [Self.receiptKey, Self.noticeKey] where defaults.object(forKey: key) != nil {
            defaults.removeObject(forKey: key)
        }
        clearPendingTake()
    }

    // Persist only opaque handles. The previous receipt fingerprint makes recovery
    // a compare-and-swap even if the clock moved back or two commits share a time.
    private struct PendingTake: Codable {
        let requestId: String
        let card: String
        let generation: Int64
        let previous: String?
    }

    private var pendingFile: URL? { directory?.appendingPathComponent(".goose-widget-take") }
    private var receiptIdentity: String? {
        storedReceipt.map { scheduleToken("\($0.doseId):\($0.committedAtMs):\($0.widgetRequestId ?? "")") }
    }

    func stageTake(_ id: String, card: String, generation: Int64) throws {
        guard let pendingFile, defaults.synchronize(), externalGeneration == generation else { throw BiohackStoreError.draftHashMismatch }
        let pending = PendingTake(requestId: id, card: card, generation: generation, previous: receiptIdentity)
        try Self.publish(JSONEncoder().encode(pending), to: pendingFile)
    }

    private func clearPendingTake() {
        if let pendingFile { _ = unlink(pendingFile.path) }
    }

    /// Whether a staged Take request exists on disk for `generation` (meaning a SQLite Take commit was attempted).
    func hasPendingTake(for generation: Int64) -> Bool {
        guard let pendingFile,
              let bytes = try? Data(contentsOf: pendingFile),
              let saved = try? JSONDecoder().decode(PendingTake.self, from: bytes)
        else { return false }
        return saved.generation == generation
    }

    /// Caller holds the same cross-process command lock as Take. No journal
    /// mutation, retry of the intent, or new deadline is involved.
    /// Returns the matched committed receipt if SQLite recorded the staged request, or nil when confirmed absent.
    func resolvePendingTake(in store: SqliteBiohackStore, nowMs: Int64) async throws -> IntakeUndoReceipt? {
        guard let pendingFile, let generation = externalGeneration else { return nil }
        let bytes: Data
        do { bytes = try Data(contentsOf: pendingFile) }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { return nil }
        guard let saved = try? JSONDecoder().decode(PendingTake.self, from: bytes), saved.generation == generation else {
            clearPendingTake()
            return nil
        }
        guard let receipt = try await store.pendingWidgetTake(requestId: saved.requestId, card: saved.card,
                                                              generation: generation, nowMs: nowMs) else {
            clearPendingTake()
            return nil
        }
        guard defaults.synchronize(), generation == externalGeneration else { throw BiohackStoreError.draftHashMismatch }
        if receiptIdentity == saved.previous || storedReceipt == nil {
            saveReceipt(outward(receipt))
            guard storedReceipt?.widgetRequestId == saved.requestId else { throw POSIXError(.EIO) }
        }
        // A crash before defaults reach disk leaves the request available on next open.
        guard defaults.synchronize() else { throw POSIXError(.EIO) }
        clearPendingTake()
        return receipt
    }

    /// Caller holds the same cross-process command lock as Take. No journal
    /// mutation, retry of the intent, or new deadline is involved.
    func recoverTake(in store: SqliteBiohackStore, nowMs: Int64) async throws {
        _ = try await resolvePendingTake(in: store, nowMs: nowMs)
    }

    func enforcePrivacy() {
        guard hideCompoundNames else { return }
        if snapshot?.hideCompoundNames == false { defaults.removeObject(forKey: Self.snapshotKey) }
        if let receipt = storedReceipt, receipt != receipt.privateReference { saveReceipt(receipt.privateReference) }
    }

    /// On by default: no compound name or amount on the widget or the Lock Screen until the owner opts in.
    var hideCompoundNames: Bool {
        get { defaults.object(forKey: Self.hideCompoundNamesKey) as? Bool ?? true }
        nonmutating set {
            defaults.set(newValue, forKey: Self.hideCompoundNamesKey)
            enforcePrivacy()
        }
    }

    /// The name a schedule goes by outside the store: in the widget snapshot, intent parameters, receipts and the
    /// Live Activity (D50 N2). Android ids read `sched_<compoundId>_<hex>`, so the id itself would name the compound; the
    /// token is a keyed SHA-256 of it, stable across snapshots (a timeline WidgetKit still holds keeps working) and resolved
    /// back to the schedule only inside `GooseWidgetActionRunner`, at tap time.
    func scheduleToken(_ scheduleId: String) -> String {
        var hash = SHA256()
        hash.update(data: salt)
        hash.update(data: Data(scheduleId.utf8))
        return "dose-" + hash.finalize().prefix(12).map { String(format: "%02x", $0) }.joined()
    }

    /// shortcut: two processes minting the first salt at once keep the last write, so the loser's tokens stop resolving
    /// until the next snapshot (one stale tap); mint it in the app at install if that ever shows up.
    private var salt: Data {
        if let salt = defaults.data(forKey: Self.tokenSaltKey), salt.count == 32 { return salt }
        var rng = SystemRandomNumberGenerator()
        let fresh = Data((0..<32).map { _ in UInt8.random(in: .min ... .max, using: &rng) })
        defaults.set(fresh, forKey: Self.tokenSaltKey)
        return fresh
    }

    /// Legacy slot tokens are used only to migrate already stored snoozes.
    func slotToken(_ slotKey: String) -> String { scheduleToken(slotKey) }

    /// When each snooze was to end, by token, as the builds before kept them here. The journal has them now
    /// (`GooseWidgetActionRunner.handOverOldSnoozes`).
    var oldSnoozes: [String: Int64] {
        get { ((defaults.dictionary(forKey: Self.oldSnoozesKey) as? [String: NSNumber]) ?? [:]).mapValues(\.int64Value) }
        nonmutating set { defaults.set(newValue.isEmpty ? nil : newValue.mapValues { NSNumber(value: $0) }, forKey: Self.oldSnoozesKey) }
    }

    /// The last surface Taken while it can still be undone (stored as `outward` made it).
    func receipt(nowMs: Int64) -> IntakeUndoReceipt? {
        storedReceipt.flatMap { $0.isUndoable(nowMs: nowMs) ? $0 : nil }
    }

    /// Drops a receipt whose Undo window has closed, so it does not sit in the App Group defaults past its use.
    func pruneExpiredReceipt(nowMs: Int64) {
        if let stored = storedReceipt, nowMs >= stored.committedAtMs, !stored.isUndoable(nowMs: nowMs) { clearReceipt(matching: stored) }
    }

    func clearReceipt(matching receipt: IntakeUndoReceipt) {
        guard let current = storedReceipt, current.doseId == receipt.doseId,
              current.widgetRequestId == receipt.widgetRequestId, current.committedAtMs == receipt.committedAtMs else { return }
        saveReceipt(nil)
    }

    var storedReceipt: IntakeUndoReceipt? {
        defaults.data(forKey: Self.receiptKey).flatMap { try? JSONDecoder().decode(IntakeUndoReceipt.self, from: $0) }
    }

    /// A just-committed receipt as it may be stored: the schedule as its token, and no name or amount (`creditedStock` 0)
    /// while names are hidden. Undo binds the request to its persisted owner and issue time.
    /// The journal alone knows how much supply to credit.
    func outward(_ receipt: IntakeUndoReceipt) -> IntakeUndoReceipt {
        let token = scheduleToken(receipt.scheduleId)
        let hide = hideCompoundNames
        let dayIso = receipt.slotKey.split(separator: ":").last.map(String.init) ?? ""
        return IntakeUndoReceipt(doseId: receipt.doseId, slotKey: DoseDueSlots.slotKey(scheduleId: token, dayIso: dayIso),
                                 scheduleId: token, compoundId: hide ? "" : receipt.compoundId,
                                 compoundName: hide ? GooseDoseWidgetSnapshot.hiddenName : receipt.compoundName,
                                 creditedStock: hide ? 0 : receipt.creditedStock, committedAtMs: receipt.committedAtMs,
                                 widgetRequestId: receipt.widgetRequestId)
    }

    func saveReceipt(_ receipt: IntakeUndoReceipt?) {
        if let receipt, let data = try? JSONEncoder().encode(receipt) {
            defaults.set(data, forKey: Self.receiptKey)
        } else {
            defaults.removeObject(forKey: Self.receiptKey)
        }
    }

    /// The answer to the last tap on Take, Snooze or Undo: why it did nothing, or nil when it did what it was asked.
    func say(_ notice: GooseTakeNotice?, atMs: Int64) {
        let shown = notice.map { GooseTakeNoticeShown(notice: $0, endsAtMs: atMs + Self.noticeLastsMs) }
        defaults.set(shown.flatMap { try? JSONEncoder().encode($0) }, forKey: Self.noticeKey)
    }

    /// Nil once its time is over. A clock that was put back makes none last longer.
    func notice(nowMs: Int64) -> GooseTakeNoticeShown? {
        guard let data = defaults.data(forKey: Self.noticeKey), let shown = try? JSONDecoder().decode(GooseTakeNoticeShown.self, from: data)
        else { return nil }
        let (remaining, overflow) = shown.endsAtMs.subtractingReportingOverflow(nowMs)
        return !overflow && (1...Self.noticeLastsMs).contains(remaining) ? shown : nil
    }

    var snapshot: GooseDoseWidgetSnapshot? {
        defaults.data(forKey: Self.snapshotKey).flatMap { try? JSONDecoder().decode(GooseDoseWidgetSnapshot.self, from: $0) }
    }

    /// The stored one, for a widget that cannot read the stores just now. Once its time to change has come, or its day is over, it says so
    /// and offers nothing: it would show a dose as due that was taken, or none where one is due.
    func held(nowSec: Int64, zone: PkZone) -> GooseDoseWidgetSnapshot? {
        guard let generation = externalGeneration else { return nil }
        enforcePrivacy()
        guard let snapshot else { return nil }
        guard snapshot.shut == nil else { return snapshot }
        guard snapshot.generation == generation else { return GooseDoseWidgetSnapshot(outOfDate: hideCompoundNames) }
        let isCurrent = snapshot.dayIso == DoseDueSlots.logicalDay(nowSec: nowSec, zone: zone).description
            && snapshot.wakeAtSec.map { nowSec < $0 } ?? true
        return isCurrent ? snapshot : GooseDoseWidgetSnapshot(outOfDate: snapshot.hideCompoundNames)
    }

    /// Writes `next` and says whether anything changed, so an identical rebuild never asks WidgetKit for a new timeline.
    @discardableResult
    func save(_ next: GooseDoseWidgetSnapshot) -> Bool {
        enforcePrivacy()
        guard (next.hideCompoundNames || !hideCompoundNames), next.generation == nil || next.generation == externalGeneration,
              snapshot != next, let data = try? JSONEncoder().encode(next) else { return false }
        defaults.set(data, forKey: Self.snapshotKey)
        return true
    }
}

extension IntakeUndoReceipt {
    /// Intent parameters and hidden receipts never need a display label or a supply delta.
    var privateReference: IntakeUndoReceipt {
        IntakeUndoReceipt(doseId: doseId, slotKey: slotKey, scheduleId: scheduleId, compoundId: "",
                          compoundName: GooseDoseWidgetSnapshot.hiddenName, creditedStock: 0,
                          committedAtMs: committedAtMs, widgetRequestId: widgetRequestId)
    }
}

/// What the dose widgets draw, built where the store is open and read by the widget without touching SQLite. Schedules
/// appear only as `GooseDosePrefs.scheduleToken`s, never their ids (D50 N2), and with `hideCompoundNames` on (the
/// default) it carries no compound id, name or amount either, so nothing redacted can leak into the widget archive, the
/// Lock Screen or an intent parameter.
struct GooseDoseWidgetSnapshot: Codable, Sendable, Equatable {
    struct Dose: Codable, Sendable, Equatable {
        /// The schedule's token, which `TakeDoseIntent` carries back to the runner.
        let scheduleId: String
        /// Empty when names are hidden.
        let compoundId: String
        /// The compound's name, or `GooseDoseWidgetSnapshot.hiddenName` when names are hidden.
        let name: String
        /// The amount as the formatter takes it. Both are nil when names are hidden.
        let number: Double?
        let unit: DoseUnit?
        let atSec: Int64
        let overdue: Bool
        /// Its time has not come yet. The day's open doses are all in `due`, and only the others are due now.
        var comingUp: Bool? = nil
        /// While its reminder is put off. The dose is still due, and Take is still there.
        var snoozedUntilSec: Int64? = nil
        /// The revision-bound offer for Snooze. Only the displayed slot has one.
        var slot: String? = nil
        /// The dose this card stands for (`WidgetProjection.takeCard`), for Take to hand back. Only `takeable` has it.
        var card: String? = nil

        var amount: GooseReadout? { number.map { GooseFormatter.amount($0, unit: unit) } }
    }

    static let hiddenName = "Scheduled"

    var generation: Int64?
    var sourceRevision: UInt64?
    var isHeld: Bool?
    let dayIso: String
    private(set) var due: [Dose]
    /// The one dose a single tap may log (the honest floor), if any. None while names are hidden: nobody takes a dose that the card
    /// does not show.
    private(set) var takeable: Dose?
    let next: Dose?
    /// The last surface Taken while its 15-minute Undo is open (names redacted like the rest).
    private(set) var undo: IntakeUndoReceipt?
    let hideCompoundNames: Bool
    /// When the widget must redraw on its own: a due time, an overdue flip, a snooze, an Undo window or a notice ending.
    let wakeAtSec: Int64?
    /// The dose journal does not open, or could not be read for too long: the words for it, and nothing to take.
    let shut: Shut?
    /// Why the last tap on Take stored nothing. It stands beside the dose and never in its place.
    var notice: GooseTakeNoticeShown? = nil

    struct Shut: Codable, Sendable, Equatable {
        let title: String
        let message: String
    }

    /// Nil when the journal is only in use. The next tap or read opens it.
    init?(shut error: BiohackStoreError, hideCompoundNames hide: Bool) {
        guard error != .journalInUse, let hold = error.hold else { return nil }
        self.init(says: Shut(title: hold.outsideTitle, message: hold.outsideMessage), hideCompoundNames: hide)
    }

    /// What was stored is over, and the stores could not be read for a new one (`GooseDosePrefs.held`).
    init(outOfDate hide: Bool) {
        self.init(says: Shut(title: "Doses not updated", message: "Open Goose to see what is due."), hideCompoundNames: hide)
    }

    private init(says words: Shut, hideCompoundNames hide: Bool) {
        shut = words
        dayIso = ""
        due = []
        takeable = nil
        next = nil
        undo = nil
        hideCompoundNames = hide
        wakeAtSec = nil
    }

    init(projection: WidgetProjection, receipt: IntakeUndoReceipt?, nowSec: Int64,
         token: (String) -> String, notice: GooseTakeNoticeShown? = nil) {
        let state = projection.state, hide = projection.hidden
        generation = projection.generation
        sourceRevision = projection.sourceRevision
        let snoozable = projection.snoozeTarget
        func dose(_ d: DueDose) -> Dose {
            Dose(scheduleId: token(d.scheduleId), compoundId: hide ? "" : d.compoundId, name: hide ? Self.hiddenName : d.compoundName,
                 number: hide ? nil : d.quantity.amount, unit: hide ? nil : d.quantity.unit, atSec: d.dueAtSec,
                 overdue: d.isOverdue(nowSec: nowSec), comingUp: d.phase(nowSec: nowSec) == .comingUp, snoozedUntilSec: d.snoozedUntilSec,
                 slot: d.slotKey == snoozable?.slotKey ? projection.snoozeSlot : nil)
        }
        dayIso = state.dayIso
        due = state.due.map(dose)
        takeable = hide ? nil : state.takeable.map { due in
            var shown = dose(due)
            shown.card = projection.takeCard
            return shown
        }
        next = state.next.map {
            Dose(scheduleId: token($0.scheduleId), compoundId: hide ? "" : $0.compoundId, name: hide ? Self.hiddenName : $0.compoundName,
                 number: hide ? nil : $0.quantity.amount, unit: hide ? nil : $0.quantity.unit, atSec: $0.atSec, overdue: false)
        }
        undo = hide ? receipt?.privateReference : receipt
        hideCompoundNames = hide
        shut = nil
        self.notice = notice
        let undoCloses = receipt.map { ($0.undoClosesAtMs + 999) / 1_000 }
        wakeAtSec = [state.wakeAtSec, undoCloses, notice.map { ($0.endsAtMs + 999) / 1_000 }].compactMap { $0 }.filter { $0 > nowSec }.min()
    }

    /// A cached snapshot may describe a recent read, but never issues an action.
    var readOnly: Self {
        var copy = self
        copy.isHeld = true
        copy.takeable = nil
        copy.undo = nil
        copy.due = due.map { var dose = $0; dose.slot = nil; dose.card = nil; return dose }
        return copy
    }

    /// The doses that are due by now, a snoozed one among them.
    var dueNow: [Dose] { due.filter { $0.comingUp != true } }

    /// The dose Snooze puts off: the first one that is due and not snoozed yet. Nil while there is none, and then there is no
    /// button.
    var snoozable: Dose? { dueNow.first { $0.slot != nil && $0.snoozedUntilSec == nil } }

    /// The widget's one line: "1 due · Scheduled", "Caffeine", "2 due", "Next Scheduled", "Nothing due". The amount is in the line
    /// under it (`when`).
    var headline: String {
        if let shut { return shut.title }
        let now = dueNow
        if let only = now.first, now.count == 1 {
            return hideCompoundNames ? "1 \(only.overdue ? "overdue" : "due") · \(Self.hiddenName)" : only.name
        }
        if !now.isEmpty { return "\(now.count) due" }
        if let soon = due.first ?? next { return "Next \(soon.name)" }
        return "Nothing due"
    }

    /// Under the headline, when the dose is due. With its amount it is the widget's own row: `250 µg, due since 21:30`, `250 µg,
    /// snoozed until 21:45`, `250 µg, next at 21:30`. Without one it has the words of a card: `Due since 21:30, snoozed until 21:45`.
    /// There is no amount with several due, when it speaks for the first that is not snoozed, nor on a locked screen, nor with names
    /// hidden.
    func when(zone: PkZone, locked: Bool) -> String? {
        if let shut { return shut.message }
        let now = dueNow, showsAmount = now.count < 2 && !locked
        if let dose = snoozable ?? now.first {
            if showsAmount, let amount = dose.amount {
                return GooseFormatter.widgetDose(amount, due: dose.atSec, overdue: dose.overdue, snoozedUntil: dose.snoozedUntilSec, zone: zone)
            }
            return dose.snoozedUntilSec.map { GooseFormatter.doseSnoozed(due: dose.atSec, until: $0, zone: zone) }
                ?? GooseFormatter.dueSince(dose.atSec, zone: zone, overdue: dose.overdue)
        }
        guard let dose = due.first ?? next, let today = PkLocalDate(iso: dayIso) else { return nil }
        if showsAmount, let amount = dose.amount {
            return GooseFormatter.widgetNext(amount, next: dose.atSec, zone: zone, today: today)
        }
        // The formatter has no sentence for a next dose without its amount.
        return DoseDueSlots.logicalDay(nowSec: dose.atSec, zone: zone) == today
            ? "Next at \(GooseFormatter.time(dose.atSec, zone: zone))"
            : "Next \(GooseFormatter.dateTime(dose.atSec, zone: zone, today: today))"
    }

    /// "Logged" with the name only when names are shown.
    var undoLabel: String? {
        guard let undo else { return nil }
        return hideCompoundNames || undo.compoundId.isEmpty ? "Logged" : "Logged \(undo.compoundName)"
    }

    /// The receipt as the `UndoDoseIntent` parameter.
    var undoPayload: String? { undo.flatMap { try? JSONEncoder().encode($0.privateReference) }.flatMap { String(data: $0, encoding: .utf8) } }
}
