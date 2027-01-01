import Foundation
import GooseBiohack
import GooseScreenInterfaces
import StrandCore
import SwiftUI
import Testing
@testable import GooseiOS

@MainActor
struct FoodWeekNavigationTests {
    @Test func pagingHighlightsAndDatedLinksUseTheJournalStack() async throws {
        let suite = "goose.tests.week.\(UUID().uuidString)"
        let prefs = try #require(UserDefaults(suiteName: suite))
        defer { prefs.removePersistentDomain(forName: suite) }
        let zone = try #require(TimeZone(identifier: "Australia/Perth"))
        let clock = GooseClock.fixed(instant: Date(timeIntervalSince1970: 1_797_944_400), zone: zone)
        let model = GooseAppModel(arguments: [GooseAppModel.demoLaunchArgument], defaults: prefs,
                                  store: .inert, clock: clock, ownPages: prefs)
        let initial = try #require(PkLocalDate(iso: "2026-12-22"))
        let entry = try #require(GooseScreenInterfaces.LogicalDay.parse(isoDate: initial.description))
        let nav = GooseNavigator()
        nav.openJournal(.food)
        let route = GooseRoute.foodWeekDay(day: entry, origin: .journal)
        nav.open(route)
        var selection = FoodWeekNavigation()
        var dismissed = false
        @MainActor func window() -> FoodWeekNavigation.Window {
            selection.window(initial: initial, clock: model.sessionSnapshot())
        }
        @MainActor func send(_ action: PageAction, _ entity: String, day: String) {
            let intent = FoodWeekIntent(action: action, generation: Int64(model.sources.modeGeneration),
                                        dayISO: day, entityId: entity)
            let current = window()
            selection.handle(intent, window: current, origin: .journal, model: model, navigator: nav) {
                dismissed = true
            }
        }

        let current = window()
        #expect(current.days == (16...22).map { "2026-12-\($0)" })
        send(.selectDay, "highlight_day", day: "2026-12-21")
        #expect(window() == current)
        #expect(selection.highlightedDay == "2026-12-21")
        send(.selectDay, "previous_week", day: "2026-12-21")
        let previous = window()
        #expect(previous.days == ["2026-12-09"] + (10...15).map { "2026-12-\($0)" })
        #expect(previous.openDayISO == nil)
        #expect(selection.highlightedDay == nil)
        send(.selectDay, "next_week", day: "2026-12-15")
        #expect(window() == current)
        send(.selectDay, "next_week", day: "2026-12-22")
        #expect(window() == current)
        send(.selectWindow, "calendar", day: "2026-12-22")
        send(.selectWindow, "calendar", day: "2026-12-22")
        #expect(window().days == (21...27).map { "2026-12-\($0)" })
        send(.selectDay, "2026-12-23", day: "2026-12-23")
        #expect(nav.path == NavigationPath([route]))
        send(.selectDay, "previous_week", day: "2026-12-22")
        let calendar = window()
        #expect(calendar.calendarWeek)
        #expect(calendar.days == (14...20).map { "2026-12-\($0)" })
        send(.selectDay, "highlight_day", day: "2026-12-19")
        let selected = try #require(GooseScreenInterfaces.LogicalDay.parse(isoDate: "2026-12-19"))
        let links: [(String, GooseRoute)] = [
            ("diet_plan", .dietPlan(day: selected, origin: .journal)),
            ("food_energy", .foodEnergy(day: selected, origin: .journal)),
            ("diet_quality", .dietQuality(day: selected, origin: .journal))
        ]
        for (entity, destination) in links {
            send(.selectItem, entity, day: selected.isoDate)
            try #require(nav.path == NavigationPath([route, destination]))
            nav.path.removeLast()
            #expect(nav.path == NavigationPath([route]))
            #expect(window() == calendar)
            #expect(selection.highlightedDay == selected.isoDate)
        }
        send(.selectItem, "unknown", day: selected.isoDate)
        #expect(nav.path == NavigationPath([route]))
        #expect(model.pageDay == initial)
        #expect(model.pageOverride == nil)
        #expect(!dismissed)

        send(.selectDay, "next_week", day: selected.isoDate)
        #expect(window().days == (21...27).map { "2026-12-\($0)" })
        send(.selectWindow, "rolling", day: initial.description)
        #expect(window() == current)
        send(.selectDay, "2026-12-21", day: "2026-12-21")
        #expect(nav.tab == .journal && nav.journalSegment == .food && nav.path.isEmpty)
        #expect(model.pageDay.description == "2026-12-21")
        #expect(model.selectedDay == initial)
        await model.settle()
    }
}
