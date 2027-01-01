import Foundation
import GRDB
import enum StrandCore.CoreAnalysis

// When the dose journal does not open: why, what the user is told, and what they can do. Both phones ask here, and neither
// writes a word of it. The ways out themselves are in `JournalFile`.

/// Why the journal stays shut, as one card on both phones: the title, the text, and what can be done, in this order.
public struct JournalHold: Codable, Sendable, Hashable {
    public enum Way: String, Codable, Sendable {
        case tryAgain, restoreBackup, saveFile

        fileprivate var label: String {
            switch self {
            case .tryAgain: "Try again"
            case .restoreBackup: "Restore a backup"
            case .saveFile: "Save the journal file"
            }
        }
    }

    public struct Choice: Codable, Sendable, Hashable {
        public let way: Way
        public let label: String
    }

    /// Over the page that the card stands on.
    public let page: String
    public let title: String
    public let message: String
    public let choices: [Choice]
    /// This one ends by itself: another part of Goose had the file for a moment. Whoever meets it asks the file again
    /// rather than keeping it, and only the ways out of the others need the wearer.
    public let opensByItself: Bool
    /// For a widget and a reminder, which offer nothing while the journal is shut.
    public let outsideTitle: String
    public let outsideMessage: String

    fileprivate init(_ title: String, _ message: String, opensByItself: Bool = false, _ ways: Way...) {
        page = "Dose journal"
        self.title = title
        self.message = message
        self.opensByItself = opensByItself
        choices = ways.map { Choice(way: $0, label: $0.label) }
        outsideTitle = "Dose journal not open"
        outsideMessage = "Open Goose"
    }
}

extension BiohackStoreError: LocalizedError {
    /// What the user is told when this keeps the journal shut. Nil for an error that does not.
    ///
    /// "Nothing in the journal has changed" stands only where the open is known not to have written: it stopped before the
    /// update, or the update was one transaction and was taken back. A way out that cannot help is left out. A full phone has
    /// no room to unpack a backup either, trying again does not make this Goose newer, and a journal in use opens by itself.
    public var hold: JournalHold? {
        switch self {
        case .schemaUpgradeDiskFull(let needBytes):
            JournalHold("Not enough space", "Goose has to update your dose journal, and needs about \(Self.megabytes(needBytes)) MB free "
                + "for it. Nothing in the journal has changed. Free some space on this phone, then try again.", .tryAgain, .saveFile)
        case .journalNoSpace(let needBytes):
            JournalHold("Not enough space", "Goose needs about \(Self.megabytes(needBytes)) MB free to open your dose journal. "
                + "Free some space on this phone, then try again.", .tryAgain, .saveFile)
        case .journalCopyFailed:
            JournalHold("Journal not updated", "Goose copies your dose journal before it updates it, and the copy did not work. "
                + "Nothing in the journal has changed. Try again. If that does not help, restart this phone.",
                .tryAgain, .restoreBackup, .saveFile)
        case .journalUpdateFailed:
            JournalHold("Journal not updated", "A step in the update of your dose journal did not work, and Goose took the update back. "
                + "Nothing in the journal has changed. Try again. If that does not help, restore a backup.",
                .tryAgain, .restoreBackup, .saveFile)
        case .unsupportedSchemaVersion:
            JournalHold("Update Goose", "A newer version of Goose has updated this dose journal, so this version cannot open it. "
                + "Nothing in the journal has changed. Update Goose to open it.", .restoreBackup, .saveFile)
        case .journalDamaged:
            JournalHold("Journal damaged", "The file of your dose journal is damaged, and Goose cannot read it. Goose keeps the file. "
                + "A backup puts back the doses that are in it.", .tryAgain, .restoreBackup, .saveFile)
        case .journalInUse:
            JournalHold("Journal in use", "Another part of Goose has your dose journal open. Try again in a moment.",
                        opensByItself: true, .tryAgain)
        case .journalNotOpened, .schemaUpgradeRequired:
            JournalHold("Journal not opened", "Goose could not open your dose journal, and does not know why. Goose keeps the file. "
                + "Try again. If that does not help, restore a backup.", .tryAgain, .restoreBackup, .saveFile)
        default: nil
        }
    }

    /// iOS prints this wherever it says why something failed.
    public var errorDescription: String? { hold?.message ?? description }

    /// `error`, which kept the journal from opening, as one that has a hold. The cause goes to the log and to nobody else.
    /// `path` is for the space the file needs. `updateWasTakenBack` is true when the journal is older than this version now, after
    /// the open has failed, so nothing of the update is in it.
    public static func keepingShut(_ error: any Error, path: String? = nil, updateWasTakenBack: Bool = false) -> BiohackStoreError {
        let why = "\(error)"
        CoreAnalysis.PassLog.append("biohack: the journal did not open: \(why)")
        if let known = error as? BiohackStoreError, known.hold != nil { return known }
        func noSpace() -> BiohackStoreError {
            let bytes = path.map(JournalFile.bytesForUpdate) ?? 1_048_576
            return updateWasTakenBack ? .schemaUpgradeDiskFull(needBytes: bytes) : .journalNoSpace(needBytes: bytes)
        }
        // The lock that a restore holds over both stores, from the iPhone's widget. Nobody has looked at the file.
        if let lock = error as? POSIXError, [.EAGAIN, .EBUSY].contains(lock.code) { return .journalInUse }
        if JournalFile.isOutOfSpace(error, near: path) { return noSpace() }
        if let code = (error as? DatabaseError)?.resultCode {
            if [.SQLITE_BUSY, .SQLITE_LOCKED].contains(code) { return .journalInUse }
            if [.SQLITE_CORRUPT, .SQLITE_NOTADB].contains(code) { return .journalDamaged(why) }
        }
        return updateWasTakenBack ? .journalUpdateFailed(why) : .journalNotOpened(why)
    }

    private static func megabytes(_ bytes: Int64) -> Int64 { (bytes + 999_999) / 1_000_000 }
}

/// Said wherever the words of a restore could be read as "nothing else changes". The doses that meals give follow the meals on the
/// phone, so one whose meal is not there goes, and one that a meal gives comes, once the app is open again.
let mealDosesFollowTheMeals = "Doses that Goose works out from your meals follow the meals on this phone."

/// What is asked before a restore, once the backup has been checked: which backup it is, and what is not in it.
public struct JournalRestoreOffer: Codable, Sendable, Hashable {
    public let title: String
    public let message: String
    public let confirm: String
    public let cancel: String

    /// `madeAtMs` is nil for a backup from before they carried their time.
    init(madeAtMs: Int64?, zone: PkZone, nowMs: Int64) {
        title = "Restore this backup?"
        let when = JournalRestoreDone.when(madeAtMs, zone: zone, nowMs: nowMs)
        message = (when.map { "The backup is from \($0). " } ?? "This backup does not say when it was made. ")
            + "Doses logged or changed after it are not in it. Nights, scores and meals stay as they are. " + mealDosesFollowTheMeals
        confirm = "Restore"
        cancel = "Cancel"
    }

    /// The same before the user goes back to a journal that Goose kept. `dosesSince` is how many doses are in the one in use that are not,
    /// or not the same, in `kept`, and nil when nobody can say.
    init(goingBackTo kept: JournalCopy, dosesSince: Int?, zone: PkZone, nowMs: Int64) {
        title = "Go back to this journal?"
        let when = JournalRestoreDone.when(kept.madeAtMs, zone: zone, nowMs: nowMs) ?? ""
        let others = "other changes, such as to a schedule or a vial"
        let since = switch dosesSince {
        case 0?: "No dose was logged or changed since then, but \(others), are not in it."
        case let count?: "\(GooseFormatter.counted(Int64(count), "dose")) logged or changed since then \(count == 1 ? "is" : "are") not in it, and "
            + "neither are \(others)."
        case nil: "Doses logged or changed since then are not in it, and neither are \(others)."
        }
        message = "Your dose journal becomes as it was on \(when). \(since) What you deleted since then comes back. Nights, scores and meals "
            + "stay as they are. \(mealDosesFollowTheMeals) Goose keeps the journal as it is now for 30 days."
        confirm = KeptJournals.goBack
        cancel = "Cancel"
    }
}

/// What is said once the restored journal has opened.
public struct JournalRestoreDone: Codable, Sendable, Hashable {
    public let title: String
    public let message: String
    public let goOn: String

    /// `wentBack` when it is a journal that Goose kept, and not one out of a backup.
    init(madeAtMs: Int64?, wentBack: Bool, zone: PkZone, nowMs: Int64) {
        title = wentBack ? "Earlier journal is back" : "Backup restored"
        message = (Self.when(madeAtMs, zone: zone, nowMs: nowMs).map { "Your dose journal is as it was on \($0). " }
            ?? "Your dose journal is as it is in the backup. ") + mealDosesFollowTheMeals
            + " The journal \(wentBack ? "you went back from" : "that did not open") stays on this phone for 30 days."
        goOn = "Done"
    }

    static func when(_ madeAtMs: Int64?, zone: PkZone, nowMs: Int64) -> String? {
        madeAtMs.map {
            GooseFormatter.dateTime(PkLocalDate.floorDiv($0, 1_000), zone: zone,
                                    today: PkLocalDate(epochSec: PkLocalDate.floorDiv(nowMs, 1_000), zone: zone))
        }
    }
}

/// The journals that Goose keeps beside the one in use (`SqliteBiohackStore.journalCopies`), as the Backup page lists them on both
/// phones. The page writes no word of it.
public struct KeptJournals: Codable, Sendable, Hashable {
    public struct Row: Codable, Sendable, Hashable {
        /// The journal that the row is about.
        public let copy: JournalCopy
        public let title: String
        /// From when it is, what is or can be in it that is nowhere else, and the day it is kept until.
        public let message: String
        /// The button that asks for `JournalFile.checkCopy`. Nil for the journal in use.
        public let goBack: String?
    }

    static let goBack = "Go back"

    /// Over the rows. A page has neither when there are no rows.
    public let title: String
    /// What each row offers, and what stands beside that before anything is saved.
    public let save: String
    public let whoCanRead: String
    /// The journal in use first, when there is something to say of it, then the others, newest first.
    public let rows: [Row]

    /// `leftOut` is `SqliteBiohackStore.leftOutRows` of the journal at `path`, and 0 while it is not open.
    public init(_ copies: [JournalCopy], beside path: String = "", leftOut: Int = 0, zone: PkZone, nowMs: Int64) {
        func seconds(_ ms: Int64) -> Int64 { PkLocalDate.floorDiv(ms, 1_000) }
        let today = PkLocalDate(epochSec: seconds(nowMs), zone: zone)
        title = copies.isEmpty ? "Dose journal" : "Kept dose journals"
        save = "Save a copy"
        whoCanRead = JournalFilesToSave.whoCanRead
        let inUse = leftOut == 0 ? [] : [Row(
            copy: JournalCopy(path: path, kind: .inUse, version: BiohackSchema.version, madeAtMs: nowMs, endsAtMs: nowMs),
            title: "\(GooseFormatter.grouped(String(leftOut))) \(leftOut == 1 ? "entry" : "entries") that cannot be read",
            message: leftOut == 1
                ? "It is in no list. Goose keeps it in your dose journal as it is, and a backup has it."
                : "They are in no list. Goose keeps them in your dose journal as they are, and a backup has them.",
            goBack: nil)]
        rows = inUse + copies.map { copy in
            let made = GooseFormatter.dateTime(seconds(copy.madeAtMs), zone: zone, today: today)
            let until = GooseFormatter.shortDate(PkLocalDate(epochSec: seconds(copy.endsAtMs), zone: zone), today: today)
            let words: (title: String, message: String) = switch copy.kind {
            case .didNotOpen: ("Journal that did not open", "A backup took its place on \(made). It can hold doses that are not in the backup.")
            case .beforeVault: ("Journal from before a vault", "Your dose journal as it was on \(made), before you added a vault to it.")
            case .beforeGoingBack: ("Journal you went back from", "Your dose journal as it was on \(made), before you went back to an earlier one.")
            case .beforeUpdate, .inUse: ("Journal from before an update", "Your dose journal as it was on \(made), before Goose updated it. "
                                         + "Doses logged after that are not in it.")
            }
            return Row(copy: copy, title: words.title, message: "\(words.message) Kept until \(until).", goBack: Self.goBack)
        }
    }
}

/// What is asked before a vault is added to the journal, once the file has been checked.
package struct VaultOffer: Codable, Sendable, Hashable {
    package let title: String
    package let message: String
    package let confirm: String
    package let cancel: String

    package init(_ json: String, zone: PkZone, nowMs: Int64) throws {
        let vault = try SqliteBiohackStore.vault(json).summary
        let made = GooseFormatter.dateTime(PkLocalDate.floorDiv(vault.exportedAtMs, 1_000), zone: zone,
                                           today: PkLocalDate(epochSec: PkLocalDate.floorDiv(nowMs, 1_000), zone: zone))
        title = "Add this vault?"
        message = "The vault is from \(made), with \(vault.contents). Goose adds what is not on this phone. Everything that is here stays as it "
            + "is, and a dose that you deleted stays deleted. A program or a note that you deleted since then comes back. Goose keeps the "
            + "journal as it is now for 30 days."
        confirm = "Add"
        cancel = "Cancel"
    }
}

/// A vault made of the journal, and what is said once the file is written.
public struct VaultExport: Sendable, Hashable {
    public let json: String
    public let said: String

    init(json: String, leftOut: Int) throws {
        let contents = try SqliteBiohackStore.vault(json).summary.contents
        self.json = json
        let without = leftOut == 0 ? "" : " \(GooseFormatter.grouped(String(leftOut))) \(leftOut == 1 ? "entry" : "entries") that Goose cannot "
            + "read \(leftOut == 1 ? "is" : "are") not in it."
        said = "Vault saved, with \(contents).\(without)"
    }
}

extension BiohackRestoreSummary {
    /// What is in the file: `120 doses and 34 other entries`
    var contents: String { Self.counted(doseCount + unreadableDoseCount, others: totalRecords - doseCount) }

    private static func counted(_ doses: Int, others: Int) -> String {
        GooseFormatter.counted(Int64(doses), "dose") + (others == 0 ? "" : " and \(entries(others, " other"))")
    }

    private static func entries(_ count: Int, _ kind: String = "") -> String {
        "\(GooseFormatter.grouped(String(count)))\(kind) \(count == 1 ? "entry" : "entries")"
    }

    /// Once a vault was read into the journal: what is new, and what stayed as it was here.
    public var said: String {
        let isUnchanged = stayed + deletedHere + dosesKeptUnread + presetsWithoutUnitCount == 0
        var parts = [addedDoses + addedOthers > 0 ? "Vault added: \(Self.counted(addedDoses, others: addedOthers))"
            : isUnchanged ? "Everything in this vault is here already" : "Nothing of this vault was added"]
        if stayed > 0 {
            parts.append("\(Self.entries(stayed)) \(stayed == 1 ? "is different on this phone and stays as it is" : "are different on this phone and stay as they are")")
        }
        if deletedHere > 0 { parts.append("\(GooseFormatter.counted(Int64(deletedHere), "dose")) that you deleted here \(deletedHere == 1 ? "stays" : "stay") deleted") }
        if dosesKeptUnread > 0 {
            parts.append("\(GooseFormatter.counted(Int64(dosesKeptUnread), "dose")) of it left out")
            parts.append("Goose cannot read what this phone has in \(dosesKeptUnread == 1 ? "its" : "their") place, so that stays as it is")
        }
        if presetsWithoutUnitCount > 0 {
            parts.append("\(GooseFormatter.counted(Int64(presetsWithoutUnitCount), "preset")) in it \(presetsWithoutUnitCount == 1 ? "has" : "have") no unit, so \(presetsWithoutUnitCount == 1 ? "it was" : "they were") left out")
        }
        if vialsWithWorkedOutLastDay > 0 {
            parts.append("The last day of \(GooseFormatter.counted(Int64(vialsWithWorkedOutLastDay), "vial")) is worked out, and can be off by one day")
        }
        return parts.joined(separator: ". ")
    }
}

/// Why a backup was not restored. Every one of these is found before the journal on the phone is touched, and says so.
public enum JournalRestoreRefusal: Error, Codable, Sendable, Hashable, LocalizedError, CustomStringConvertible {
    case notABackup, noJournal, damaged, newerGoose, tooLarge, unfinishedMeal, mealsNotRead, noSpace, notReadable, chooseAgain
    /// About a journal that Goose kept, and no backup.
    case keptGone, keptNewerGoose, keptNoSpace, keptNotReadable

    /// The same when it was a kept journal that the user wanted back.
    var ofKept: JournalRestoreRefusal {
        switch self {
        case .newerGoose: .keptNewerGoose
        case .noSpace: .keptNoSpace
        case .mealsNotRead, .chooseAgain, .keptGone, .keptNewerGoose, .keptNoSpace, .keptNotReadable: self
        case .notABackup, .noJournal, .damaged, .tooLarge, .unfinishedMeal, .notReadable: .keptNotReadable
        }
    }

    public var errorDescription: String? { description }

    public var description: String {
        let why = switch self {
        case .keptGone: "Goose does not keep that journal any more."
        case .keptNewerGoose: "That journal is from a newer version of Goose. Update Goose, then go back to it."
        case .keptNoSpace: "There is not enough space on this phone to copy that journal."
        case .keptNotReadable: "Goose cannot read that journal. It is still kept."
        case .notABackup: "This file is not a Goose backup."
        case .noJournal: "This backup has no dose journal in it."
        case .damaged: "This backup is damaged, or its parts are from different backups."
        case .newerGoose: "This backup is from a newer version of Goose. Update Goose, then restore it."
        case .tooLarge: "A file in this backup is larger than Goose can restore."
        case .unfinishedMeal: "This backup was made in the middle of a change to a meal."
        case .mealsNotRead: "Goose could not read the meals on this phone."
        case .noSpace: "There is not enough space on this phone to unpack this backup."
        case .notReadable: "Goose could not read this backup."
        case .chooseAgain: "Choose it again."
        }
        return "Not restored. \(why) The journal on this phone is as it was."
    }
}

/// What "Save the journal file" hands over, as the files are on the phone, and what is said about it.
public struct JournalFilesToSave: Codable, Sendable, Hashable {
    /// The journal, then what belongs to it.
    public let paths: [String]
    /// Where one file has to hold them all.
    public let archiveName: String
    /// Beside the choice, before anything is saved.
    public let message: String
    public let saved: String
    public let notSaved: String

    static let whoCanRead = GooseFormatter.anyoneCanRead

    /// The journals that Goose keeps beside it: there are none, they are in the list, or nobody can read them.
    enum Earlier { case nothing, listed, notReadable }

    /// `isLost` when the journal itself is not there and something that belongs to it is.
    init(paths: [String], earlier: Earlier, isLost: Bool = false) {
        self.paths = paths
        archiveName = "Goose dose journal.zip"
        saved = "Journal file saved."
        guard !paths.isEmpty else {
            message = isLost ? "Goose cannot find the file of your dose journal." : "There is no dose journal on this phone yet."
            notSaved = message
            return
        }
        message = "Saves your dose journal exactly as it is on this phone\(earlier == .listed ? ", with the earlier ones that Goose keeps" : ""). "
            + (earlier == .notReadable ? "Goose cannot read the earlier ones that it keeps, so they are not in it. " : "") + Self.whoCanRead
        notSaved = "The journal file was not saved. It is still on this phone."
    }
}
