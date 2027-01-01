import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

/// Journal: Doses, Food and Behaviours under one header and tab switch, each owning its `GooseJournalPage` layout directly.
struct JournalScreen: View {
    @Binding var segment: GooseJournalSegment

    var body: some View {
        switch segment {
        case .doses: DosesScreen(segment: $segment)
        case .food: FoodDayHostView(segment: $segment)
        case .behaviours: BehavioursDayHostView(segment: $segment)
        }
    }
}

/// What stands over all three pages of Journal: the title, the strap, and Journal's own day.
@MainActor
enum JournalHeader {
    static func of(_ model: GooseAppModel, _ navigator: GooseNavigator?, _ strap: GooseStrapNow?, _ openURL: OpenURLAction) -> GooseHeader {
        let bundle = model.pageRead.bundle, time = model.sessionSnapshot()
        let openStrap: (() -> Void)? = navigator.map { nav in
            { if let strap { strap.open(nav, openURL) } else { nav.open(.strapHubAndDevices) } }
        }
        return GooseHeader(
            title: "Journal", trailing: .strap(strap?.state ?? .nonePaired, open: openStrap),
            day: .of(model.pageDay, today: model.today, syncedAt: strap?.syncedAt, now: time.epochSeconds,
                     zone: bundle?.inputs.today.zone.pkZone ?? .timeZone(time.zone),
                     select: { model.stepPage($0.epochDay - model.pageDay.epochDay) },
                     openCalendar: { navigator?.modal = .calendar(.page) })
        )
    }
}

struct JournalTabs: View {
    @Binding var segment: GooseJournalSegment

    var body: some View {
        GooseChoice(options: GooseJournalSegment.allCases.map { GooseChoiceOption(id: $0.accessibilityId, label: $0.rawValue) },
                    selected: segment.accessibilityId) { id in
            if let next = GooseJournalSegment.allCases.first(where: { $0.accessibilityId == id }) { segment = next }
        }
        .accessibilityIdentifier("journal.tabs")
    }
}
