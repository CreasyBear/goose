@testable import GooseiOS
import SwiftUI
import Testing
import UIKit

/// Typed work is lost when a sheet closes by itself, and a record is lost when one Undo runs twice.
@MainActor
struct GooseSheetAsksTests {
    /// UIKit closes a sheet after a swipe down or a tap outside, unless the delegate of its presentation says no.
    @Test func aSwipeDownOrATapOutsideAsksAndTheSheetStays() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let page = UIViewController()
        window.rootViewController = page
        window.isHidden = false
        defer { window.isHidden = true }

        var asked = 0
        let sheet = UIHostingController(rootView: GooseSheet(title: "Log", dismiss: { asked += 1 }) {
            Text(verbatim: "0.25")
        } footer: {
            EmptyView()
        })
        page.present(sheet, animated: false)
        try await Task.sleep(for: .milliseconds(330))

        let presentation = try #require(sheet.presentationController)
        let delegate = try #require(presentation.delegate)
        #expect(sheet.isModalInPresentation)
        #expect(delegate.presentationControllerShouldDismiss?(presentation) == false)
        delegate.presentationControllerDidAttemptToDismiss?(presentation)
        #expect(asked == 1)
        #expect(page.presentedViewController === sheet)
    }

    @Test func whileItAsksEveryWayOfClosingKeepsWhatWasTyped() {
        var dismissed = 0, kept = 0, discarded = 0
        let question = GooseSheetQuestion(title: "Close without logging?", sentences: ["Nothing was logged."], buttons: [
            GooseSheetButton(action: GooseAction(label: "Discard dose") { discarded += 1 }, kind: .destructive),
            GooseSheetButton(action: GooseAction(label: "Keep editing") { kept += 1 }, kind: .main),
        ])
        GooseSheetClosing(question: question, dismiss: { dismissed += 1 }).close()
        #expect(kept == 1 && dismissed == 0 && discarded == 0)

        GooseSheetClosing(question: nil, dismiss: { dismissed += 1 }).close()
        #expect(kept == 1 && dismissed == 1 && discarded == 0)
    }

    @Test func anUndoRunsOnceForEachTap() {
        var once = GooseUndoOnce()
        let first = once.start("take")
        let second = once.start("take")
        let other = once.start("delete")
        once.done()
        let next = once.start("delete")
        #expect(first)
        #expect(!second)
        #expect(!other)
        #expect(next)
    }
}
