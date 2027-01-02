import Foundation
import GooseScreenInterfaces
import Observation
import SwiftUI

/// Only canonical destinations survive a restart. No captured form, date or store handle does.
@MainActor @Observable
final class GooseLaunchLinks {
    private static let key = "goose.pendingDestinations"
    private let defaults: UserDefaults
    private(set) var queue: [GooseLaunchDestination]
    /// Each local editor has its own lifetime, including overlapping dismissal and presentation.
    private var journalEditors: Set<UUID> = []

    func setJournalEditor(_ id: UUID, visible: Bool) {
        if visible { journalEditors.insert(id) }
        else { journalEditors.remove(id) }
    }

    init(defaults: UserDefaults) {
        self.defaults = defaults
        queue = (defaults.stringArray(forKey: Self.key) ?? []).suffix(4).compactMap(GooseLaunchDestination.init(rawValue:))
    }

    func accept(_ url: URL) {
        guard let destination = GooseLaunchDestination(rawValue: url.absoluteString), queue.last != destination else { return }
        save(Array((queue + [destination]).suffix(4)))
    }

    func take(_ shown: GooseLaunchAdmission, current: GooseLaunchAdmission) -> GooseLaunchDestination? {
        guard shown.ready, shown == current, let destination = queue.first else { return nil }
        save(Array(queue.dropFirst()))
        return destination
    }

    /// Only the destination persists. Each attempt belongs to the live source and writer
    /// that were ready when the shell scheduled it.
    struct Pending: Equatable {
        let destination: GooseLaunchDestination
        let admission: GooseLaunchAdmission
        let source: UInt64
    }

    func pending(_ admission: GooseLaunchAdmission, source: UInt64) -> Pending? {
        guard admission.ready, let destination = queue.first,
              destination != .journalDoses || journalEditors.isEmpty else { return nil }
        return Pending(destination: destination, admission: admission, source: source)
    }

    func open(_ pending: Pending, current: GooseLaunchAdmission, model: GooseAppModel, navigator: GooseNavigator) {
        guard !Task.isCancelled, navigator.modal == nil,
              self.pending(current, source: model.liveSourceGeneration) == pending,
              let destination = take(pending.admission, current: current) else { return }
        switch destination {
        case .journalDoses:
            // Journal has its own date override. Leave the other tabs' selected day and history intact.
            model.resetPage()
            navigator.openJournal(.doses)
        case .today, .dose:
            model.resetToday()
            navigator.select(.today)
            navigator.path = .init()
            if destination == .dose {
                navigator.modal = .capture(GooseCaptureRequest(target: .present(.live), mode: .dose))
            }
        }
    }

    private func save(_ next: [GooseLaunchDestination]) {
        defaults.set(next.map(\.rawValue), forKey: Self.key)
        queue = next
    }
}

/// Journal has editors outside the shell's modal binding. Opening its root would remove them.
struct GooseJournalEditorHold: ViewModifier {
    let visible: Bool
    @Environment(GooseAppModel.self) private var model
    @State private var id = UUID()

    func body(content: Content) -> some View {
        content
            .onChange(of: visible, initial: true) { _, shown in
                model.launchLinks.setJournalEditor(id, visible: shown)
            }
            .onDisappear { model.launchLinks.setJournalEditor(id, visible: false) }
    }
}
