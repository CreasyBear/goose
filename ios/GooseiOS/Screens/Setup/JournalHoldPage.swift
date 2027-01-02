import GooseAppState
import GooseBiohack
import SwiftUI
import UIKit

/// Stands in place of the app while the dose journal does not open: a settings page with one card. The twin of
/// `JournalHoldPage.kt`. What it says and offers comes from the core, in the core's order. The first choice is the card's button,
/// the others are rows under it. What came of a choice stands on its row, and under the card when it was the card's.
struct JournalHoldPage: View {
    @Environment(GooseAppModel.self) private var model
    let hold: JournalHold

    @State private var files: JournalFilesToSave?
    @State private var offer: JournalRestoreOffer?
    @State private var restored: JournalRestoreDone?
    @State private var said: Said?
    @State private var working = false
    @State private var choosing = false
    @State private var saving = false

    /// What came of the last choice, and which one that was.
    private struct Said {
        let way: JournalHold.Way
        let text: String
        let isProblem: Bool
    }

    var body: some View {
        GooseSettingsPage(header: GooseHeader(title: hold.page), card: {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                card
                // The card's own choice has no row, and there are none while the card asks or says that a backup is restored.
                if let said, !rows.contains(where: { $0.way == said.way }) {
                    if said.isProblem { GooseProblemLine(text: said.text) } else { GooseText(said.text, role: .body) }
                }
            }
        }, sections: sections)
            // So that the row says what will be saved before it is tapped. The tap asks again, so nothing hangs on this answer.
            .task(id: hold) { if case .toSave(let found) = await model.wayOut(.askWhatToSave) { files = found } }
            .gooseArchiveImporter(isPresented: $choosing) { take(.check($0), for: .restoreBackup) }
            .sheet(isPresented: $saving) {
                if let files { JournalSaveSheet(paths: files.paths, ended: saved).ignoresSafeArea() }
            }
            .accessibilityIdentifier("arrival.journalShut")
    }

    @ViewBuilder private var card: some View {
        if let restored {
            GooseCard(title: restored.title, lines: [restored.message], buttons: [
                button(restored.goOn, .main) { take(.open, for: .tryAgain) },
            ], working: working)
        } else if let offer {
            GooseCard(title: offer.title, lines: [offer.message], buttons: [
                button(offer.cancel, .secondary) { take(.cancel, for: .restoreBackup) },
                button(offer.confirm, .main) { take(.restore, for: .restoreBackup) },
            ], working: working)
        } else {
            GooseCard(title: hold.title, lines: [hold.message], buttons: hold.choices.prefix(1).map { choice in
                button(choice.label, choice.way == .tryAgain ? .main : .secondary) { choose(choice.way) }
            }, working: working)
        }
    }

    private var rows: [JournalHold.Choice] { offer == nil && restored == nil ? Array(hold.choices.dropFirst()) : [] }

    private var sections: [GooseSettingsSection] {
        guard !rows.isEmpty else { return [] }
        return [GooseSettingsSection {
            ForEach(rows, id: \.self) { choice in
                let answer = said?.way == choice.way ? said : nil
                GooseListRow(title: choice.label, detail: choice.way == .saveFile ? files?.message : nil,
                             note: answer?.isProblem == false ? answer?.text : nil, kind: .link(nil), enabled: !working,
                             problem: answer?.isProblem == true ? answer?.text : nil, open: { choose(choice.way) })
            }
        }]
    }

    private func button(_ label: String, _ kind: GooseButtonKind, run: @escaping @MainActor () -> Void) -> GooseSheetButton {
        GooseSheetButton(action: GooseAction(label: label, run: run), kind: kind)
    }

    private func choose(_ way: JournalHold.Way) {
        guard !working else { return }
        switch way {
        case .tryAgain: take(.open, for: way)
        case .restoreBackup: choosing = true
        case .saveFile: take(.askWhatToSave, for: way)
        }
    }

    /// `step` is a part of the choice `way`. The task is not the page's, so a restore goes on when the page is gone.
    private func take(_ step: JournalStep, for way: JournalHold.Way) {
        guard !working else { return }
        working = true
        said = nil
        Task {
            let outcome = await model.wayOut(step)
            (offer, restored) = (nil, nil)
            switch outcome {
            case .opened, .stillShut: break  // the app comes back, or `hold` has the reason now
            case .toSave(let found):
                files = found
                if found.paths.isEmpty { said = Said(way: way, text: found.notSaved, isProblem: true) } else { saving = true }
            case .offer(let asked): offer = asked
            case .restored(let done): restored = done
            case .said(let text, let isProblem): said = Said(way: way, text: text, isProblem: isProblem)
            }
            working = false
        }
    }

    /// `count` is how many files the save sheet put down, or nil when the user closed it.
    private func saved(_ count: Int?) {
        saving = false
        guard let count, let files else { return }
        let whole = count == files.paths.count
        said = Said(way: .saveFile, text: whole ? files.saved : files.notSaved, isProblem: !whole)
    }
}

/// The system's save sheet for the journal's files, as they are. It makes copies, and the files stay where they are.
private struct JournalSaveSheet: UIViewControllerRepresentable {
    let paths: [String]
    let ended: @MainActor (Int?) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(ended) }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let sheet = UIDocumentPickerViewController(forExporting: paths.map { URL(fileURLWithPath: $0) }, asCopy: true)
        sheet.delegate = context.coordinator
        return sheet
    }

    func updateUIViewController(_ sheet: UIDocumentPickerViewController, context: Context) {}

    @MainActor final class Coordinator: NSObject, UIDocumentPickerDelegate {
        private let ended: @MainActor (Int?) -> Void

        init(_ ended: @escaping @MainActor (Int?) -> Void) { self.ended = ended }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) { ended(urls.count) }
        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { ended(nil) }
    }
}
