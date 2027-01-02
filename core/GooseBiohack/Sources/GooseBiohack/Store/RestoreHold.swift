import Foundation

/// Why Goose does not go on after a restore that stopped half way, as one card in place of the app: what happened, what is still
/// there, and what can be done, in this order.
///
/// A phone puts the data from before a restore back by itself, at every start. This is for a start in which that did not work.
/// Both stores stay closed then. The phone finds out what is there, and every word is written here.
package struct RestoreHold: Codable, Sendable, Hashable {
    package enum Way: String, Codable, Sendable {
        /// The next start puts the data from before the restore back, as this one tried to.
        case tryAgain
        /// The same, when what came out of the backup is in place and cannot be read.
        case goBack
        case saveFiles
        /// The files of the restore are set aside and kept, and Goose opens with the stores that are there. A strap's store that
        /// cannot be read is kept with them, so that the app does open.
        case openAsItIs

        fileprivate var label: String {
            switch self {
            case .tryAgain: "Try again"
            case .goBack: "Go back to your data from before"
            case .saveFiles: "Save the files"
            case .openAsItIs: "Open with what is there"
            }
        }
    }

    package struct Choice: Codable, Sendable, Hashable {
        package let way: Way
        package let label: String
    }

    /// Asked before `openAsItIs`, which leaves the data from before the restore behind.
    package struct Question: Codable, Sendable, Hashable {
        package let title: String
        package let message: String
        package let confirm: String
        package let cancel: String
    }

    /// Over the page that the card stands on.
    package let page: String
    package let title: String
    package let message: String
    package let choices: [Choice]
    package let beforeOpening: Question
    package let archiveName: String
    package let saved: String
    package let notSaved: String

    /// - Parameters:
    ///   - backupIsInPlace: both stores are the backup's, and were not found readable. False while it is not known whose they are.
    ///   - hasDataFromBefore: the images of both old stores are there and whole.
    ///   - needBytes: what the phone lacks to put them back. Nil when there is room.
    ///   - opensWithoutNights: the strap's store cannot be read, and neither can its old image.
    package init(backupIsInPlace: Bool, hasDataFromBefore: Bool, needBytes: Int64?, opensWithoutNights: Bool = false) {
        let ways: [Way]
        let megabytes = needBytes.flatMap { bytes -> String? in
            guard bytes > 0 else { return nil }
            return "\((bytes - 1) / 1_000_000 + 1) MB"
        }
        if !hasDataFromBefore, opensWithoutNights {
            message = "A restore stopped half way, and your data from before it is not whole any more. Goose cannot read the nights on this "
                + "phone. Open Goose without them, then restore a backup."
            ways = [.openAsItIs, .saveFiles]
        } else if !hasDataFromBefore {
            message = "A restore stopped half way, and your data from before it is not whole any more. The nights and the doses on this "
                + "phone may be from different times. Open Goose with what is there, then restore a backup."
            ways = [.openAsItIs, .saveFiles]
        } else if backupIsInPlace {
            message = "Goose restored your backup, but cannot read what came out of it. Goose still has your data from before the restore"
                + (megabytes.map { ", and needs about \($0) free to put it back. Free some space on this phone first." } ?? ".")
            ways = [.goBack, .saveFiles]
        } else if let megabytes {
            message = "A restore stopped half way. Goose still has your data from before it, and needs about "
                + "\(megabytes) free to put it back. Free some space on this phone, then try again."
            ways = [.tryAgain, .saveFiles]
        } else {
            message = "A restore stopped half way, and Goose could not put your data from before it back. Goose still has that data. "
                + "Try again. If that does not help, restart this phone."
            ways = [.tryAgain, .saveFiles, .openAsItIs]
        }
        page = "Restore"
        title = "Restore not finished"
        choices = ways.map { Choice(way: $0, label: $0.label) }
        beforeOpening = Question(
            title: opensWithoutNights ? "Open without your nights?" : "Open with what is there?",
            message: (hasDataFromBefore ? "Your data from before the restore does not come back then. " : "")
                + (opensWithoutNights ? "Nights, scores and meals start empty. " : "Your nights and your doses may be from different times. ")
                + mealDosesFollowTheMeals + " Goose keeps the files of the restore on this phone.",
            confirm: "Open", cancel: "Cancel")
        archiveName = "goose-restore-files.zip"
        saved = "The files are saved."
        notSaved = "The files were not saved."
    }
}
