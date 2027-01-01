import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import GooseScreenInterfaces
import SwiftUI
import Testing
import UIKit
import WhoopStore
@testable import GooseiOS

@MainActor
struct GooseDoseWidgetRouteTests {
    private func gate(_ generation: UInt64 = 3, live: Bool = true, consent: Bool = true,
                      unlocked: Bool = true, free: Bool = true) -> GooseLaunchAdmission {
        .init(generation: generation, live: live, consent: consent, unlocked: unlocked, unobstructed: free)
    }

    @Test func onlyCanonicalDestinationsSurviveTwoReopens() throws {
        let suite = "goose.widget.route.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let links = GooseLaunchLinks(defaults: defaults)
        let url = try #require(WidgetSnapshot.dosesURL)
        #expect(url.absoluteString == "goose://journal/doses")
        #expect(WidgetSnapshot.todayURL?.absoluteString == "goose://today")
        for raw in ["goose://journal/doses?take=1", "goose://journal/doses#undo",
                    "goose://journal/doses/id", "other://journal/doses"] {
            links.accept(try #require(URL(string: raw)))
        }
        #expect(links.queue.isEmpty)
        links.accept(url)
        links.accept(url)
        links.accept(try #require(WidgetSnapshot.todayURL))
        links.accept(try #require(URL(string: "goose://shortcut/dose")))
        let first = GooseLaunchLinks(defaults: defaults)
        #expect(first.queue == [.journalDoses, .today, .dose])
        for held in [gate(live: false), gate(consent: false), gate(unlocked: false), gate(free: false)] {
            #expect(first.pending(held, source: 1) == nil)
        }
        let second = GooseLaunchLinks(defaults: defaults)
        let ready = gate()
        #expect(second.take(ready, current: ready) == .journalDoses)
        #expect(second.take(ready, current: ready) == .today)
        #expect(second.take(ready, current: ready) == .dose)
        #expect(GooseLaunchLinks(defaults: defaults).queue.isEmpty)
    }

    @Test func dosePushSurvivesOverlappingEditorsAndRequiresCurrentAdmissionAfterDismissal() async throws {
        let suite = "goose.widget.dosePush.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, store: GooseStoreCoordinator.inert,
                                  readHealth: { .notRequested }, ownPages: defaults)
        let nav = GooseNavigator()
        let detail = DoseRoute(compoundId: "caffeine", doseId: "synthetic-dose")
        nav.openJournal(.doses)
        nav.path.append(detail)
        let links = model.launchLinks
        let source = model.liveSourceGeneration
        let url = try #require(WidgetSnapshot.dosesURL)
        links.accept(url)
        let scheduled = try #require(links.pending(gate(), source: source))

        // The shell may have scheduled the link just before the editor appeared.
        let doseEditor = UUID(), otherEditor = UUID()
        links.setJournalEditor(doseEditor, visible: true)
        links.open(scheduled, current: gate(), model: model, navigator: nav)
        #expect(nav.path.count == 1 && links.queue == [.journalDoses])
        links.setJournalEditor(otherEditor, visible: true)
        links.setJournalEditor(doseEditor, visible: false)
        links.accept(url)
        #expect(links.pending(gate(), source: source) == nil)
        links.setJournalEditor(otherEditor, visible: false)

        let locked = gate(4, unlocked: false)
        #expect(links.pending(locked, source: source) == nil)
        links.open(scheduled, current: gate(4), model: model, navigator: nav)
        #expect(nav.path.count == 1 && links.queue == [.journalDoses])
        let current = try #require(links.pending(gate(4), source: source))
        links.open(current, current: gate(4), model: model, navigator: nav)
        #expect(nav.path.isEmpty && links.queue.isEmpty && nav.modal == nil)
        nav.path.append(detail)
        links.open(current, current: gate(4), model: model, navigator: nav)
        #expect(nav.path.count == 1)

        // Only the widget link resets Journal. The other routes keep its pushed dose.
        links.accept(try #require(WidgetSnapshot.todayURL))
        links.accept(try #require(URL(string: "goose://shortcut/dose")))
        let today = try #require(links.pending(gate(4), source: source))
        links.open(today, current: gate(4), model: model, navigator: nav)
        #expect(nav.tab == .today && nav.modal == nil)
        let shortcut = try #require(links.pending(gate(4), source: source))
        links.open(shortcut, current: gate(4), model: model, navigator: nav)
        #expect(nav.modal == .capture(GooseCaptureRequest(target: .present(.live), mode: .dose)))
        #expect(nav.path(for: .journal).wrappedValue.count == 1 && links.queue.isEmpty)
        await model.settle()
    }

    @Test func warmTapRechecksAdmissionAndOpensCurrentJournalWithoutLogging() async throws {
        let suite = "goose.widget.route.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let scratch = try GooseBackupExportTests.Scratch()
        let journal = try scratch.journal()
        try await journal.logDose(try GooseBackupExportTests.dose("seed", "caffeine", 75, .mg, at: 1_793_694_600))
        let revision = try await journal.journalRevision()
        let ledger = GooseOffloadLedger { scratch.root.appendingPathComponent("revision.json") }
        let store = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: scratch.corePath) },
                                          openBiohack: { journal }, offloadLedger: ledger,
                                          admission: GooseWriterAdmission(), revisions: GooseStoreRevisions(),
                                          clock: { Date(timeIntervalSince1970: 1_796_083_200) })
        let paths = GooseArchiveRestore.Paths(core: URL(fileURLWithPath: scratch.corePath),
                                              journal: URL(fileURLWithPath: scratch.journalPath))
        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, store: store, readHealth: { .notRequested },
                                  analysis: GooseAnalysisRunner(store: store, ledger: ledger), archivePaths: paths,
                                  backupStagingRoot: scratch.staging, ownPages: defaults,
                                  sampleRoot: scratch.root.appendingPathComponent("sample", isDirectory: true))
        let nav = GooseNavigator()
        nav.openJournal(.food)
        nav.open(.foodWeek)
        nav.select(.more)
        nav.open(.aboutLicences)
        model.stepDay(-1)
        model.stepPage(-1)
        let priorDay = model.selectedDay
        let priorPage = model.pageDay
        #expect(priorPage < priorDay && priorDay < model.journalToday)

        let links = model.launchLinks
        let url = try #require(WidgetSnapshot.dosesURL)
        links.accept(url)
        let ready = gate(store.admission.generation)
        let source = model.liveSourceGeneration
        let pending = try #require(links.pending(ready, source: source))
        let stale = try #require(links.pending(ready, source: source &+ 1))
        links.open(stale, current: ready, model: model, navigator: nav)
        for held in [gate(ready.generation &+ 1), gate(ready.generation, live: false),
                     gate(ready.generation, unlocked: false), gate(ready.generation, consent: false)] {
            links.open(pending, current: held, model: model, navigator: nav)
        }
        let draft = GooseShellModal.capture(GooseCaptureRequest(target: .present(.live), mode: .dose))
        nav.modal = draft
        links.open(pending, current: ready, model: model, navigator: nav)
        #expect(nav.modal == draft)
        nav.modal = nil
        let dayNote = UUID(), defaultsSheet = UUID()
        links.setJournalEditor(dayNote, visible: true)
        links.setJournalEditor(defaultsSheet, visible: true)
        links.setJournalEditor(dayNote, visible: false)
        #expect(links.pending(ready, source: source) == nil)
        links.open(pending, current: ready, model: model, navigator: nav)
        #expect(links.queue == [.journalDoses])
        #expect(nav.tab == .more && nav.journalSegment == .food)
        #expect(model.pageDay == priorPage)

        links.setJournalEditor(defaultsSheet, visible: false)
        #expect(links.pending(ready, source: source) == pending)
        links.open(pending, current: gate(ready.generation, unlocked: false), model: model, navigator: nav)
        #expect(links.queue == [.journalDoses])
        links.open(pending, current: ready, model: model, navigator: nav)
        #expect(nav.tab == .journal && nav.journalSegment == .doses)
        #expect(nav.path.isEmpty && nav.modal == nil)
        #expect(nav.path(for: .more).wrappedValue.count == 1)
        #expect(model.pageDay == model.journalToday && model.selectedDay == priorDay)
        #expect(links.queue.isEmpty)

        // Today can already be current while Journal alone is showing an older day.
        model.resetToday()
        model.stepPage(-1)
        #expect(model.pageDay < model.journalToday)
        links.accept(url)
        let next = try #require(links.pending(ready, source: model.liveSourceGeneration))
        links.open(next, current: ready, model: model, navigator: nav)
        await model.settle()
        #expect(model.pageDay == model.journalToday)
        #expect(nav.modal == nil && model.receipts.isEmpty && !model.writing)
        #expect(try await journal.journalRevision() == revision)
        let ids = try await journal.listAllDoses().map(\.id)
        #expect(ids == ["seed"])
    }

    @MainActor @Test func vialRecipeAndCompoundFormSheetsHoldWarmWidgetTapUntilClosed() async throws {
        let now = Date(timeIntervalSince1970: 1_796_083_200)
        try await withCaptureTestSession(now: now, zone: .gmt) { model, _, journal in
            let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
            let window = UIWindow(windowScene: scene)
            window.isHidden = false
            defer {
                window.rootViewController = nil
                window.isHidden = true
            }

            let storedRecipe = try StackRecipeRecord(
                id: "morning-stack",
                name: "Morning Stack",
                items: [try StackRecipeItem(compoundId: "caffeine", doseAmount: 100, doseUnit: .mg, route: .oral)]
            )
            try await journal.saveStackRecipe(storedRecipe)
            let recipeDoses = try await RecipeDoses.look(storedRecipe, store: journal, atSec: 1_796_083_200, zone: .utc)
            let recipe = RecipesPage.Recipe(stored: storedRecipe, doses: recipeDoses)
            let caffeine = try #require(PkCompoundCatalog.findByIdOrAlias("caffeine"))

            let nav = GooseNavigator()
            let links = model.launchLinks
            let url = try #require(WidgetSnapshot.dosesURL)
            let ready = gate(model.store.admission.generation)
            let source = model.liveSourceGeneration

            @MainActor func assertFormSheetHoldsThenDelivers<Page: View>(_ page: Page, label: String, dirty: Bool = false) async throws {
                nav.openJournal(.doses)
                nav.path.append(VialsRoute())
                let host = UIHostingController(
                    rootView: page
                        .environment(model)
                        .environment(nav)
                        .environment(\.gooseTheme, model.theme)
                )
                window.rootViewController = host
                for _ in 0..<40 where host.presentedViewController?.isModalInPresentation != true {
                    try await Task.sleep(for: .milliseconds(50))
                }
                try await Task.sleep(for: .milliseconds(50))
                let presented = try #require(host.presentedViewController, "\(label) sheet must be presented")
                let presentation = try #require(presented.presentationController)

                links.accept(url)
                #expect(links.queue == [.journalDoses])
                #expect(links.pending(ready, source: source) == nil, "\(label) must hold warm .journalDoses link")
                #expect(nav.path.count == 1, "\(label) must preserve pushed Journal stack while open")

                if dirty {
                    // Attempted dismiss on a dirty draft shows confirmation and keeps both sheet and hold active.
                    presentation.delegate?.presentationControllerDidAttemptToDismiss?(presentation)
                    try await Task.sleep(for: .milliseconds(150))
                    #expect(host.presentedViewController === presented)
                    #expect(links.pending(ready, source: source) == nil, "\(label) discard prompt must keep hold active")
                    #expect(nav.path.count == 1)
                    presented.dismiss(animated: false)
                } else {
                    presentation.delegate?.presentationControllerDidAttemptToDismiss?(presentation)
                }
                for _ in 0..<40 {
                    if host.presentedViewController == nil, links.pending(ready, source: source) != nil {
                        break
                    }
                    try await Task.sleep(for: .milliseconds(50))
                }

                #expect(host.presentedViewController == nil, "\(label) sheet must finish dismissing")
                let released = try #require(links.pending(ready, source: source), "\(label) dismissal must release hold")
                links.open(released, current: ready, model: model, navigator: nav)
                #expect(nav.tab == .journal && nav.journalSegment == .doses)
                #expect(nav.path.isEmpty && links.queue.isEmpty)
            }

            try await assertFormSheetHoldsThenDelivers(VialsPage(initialOpened: .new), label: "VialForm")
            try await assertFormSheetHoldsThenDelivers(RecipesPage(initialEditing: recipe), label: "RecipeForm")
            try await assertFormSheetHoldsThenDelivers(CompoundsPage(initialOpened: .new(name: "")), label: "NewCompoundSheetClean")
            try await assertFormSheetHoldsThenDelivers(CompoundsPage(initialOpened: .new(name: "Taurine")), label: "NewCompoundSheetDirty", dirty: true)
            try await assertFormSheetHoldsThenDelivers(CompoundsPage(initialOpened: .compound(caffeine)), label: "CompoundSheet")

            // Negative control: VialsPage read-only site rotation panel does not hold Journal navigation.
            nav.openJournal(.doses)
            nav.path.append(VialsRoute())
            let sitesHost = UIHostingController(
                rootView: VialsPage(initialOpened: .sites)
                    .environment(model)
                    .environment(nav)
                    .environment(\.gooseTheme, model.theme)
            )
            window.rootViewController = sitesHost
            for _ in 0..<40 where sitesHost.presentedViewController == nil {
                try await Task.sleep(for: .milliseconds(50))
            }
            try await Task.sleep(for: .milliseconds(100))
            _ = try #require(sitesHost.presentedViewController)
            links.accept(url)
            let notHeld = try #require(links.pending(ready, source: source))
            links.open(notHeld, current: ready, model: model, navigator: nav)
            #expect(nav.path.isEmpty && links.queue.isEmpty)
            sitesHost.presentedViewController?.dismiss(animated: false)
        }
    }
}
