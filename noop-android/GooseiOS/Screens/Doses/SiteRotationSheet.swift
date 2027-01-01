import GooseAppState
import GooseBiohack
import SwiftUI

/// Dose detail and Vials supply different histories, but present the same Sites sheet.
struct SiteRotationPanel<Rows: View>: View {
    let hasHistory: Bool
    let dismiss: () -> Void
    @ViewBuilder let rows: () -> Rows

    var body: some View {
        GooseSheet(title: "Sites", dismiss: dismiss) {
            if hasHistory {
                GooseRows(inSheet: true, rows: rows)
            } else {
                GooseEmptyState(title: "No sites yet", sentence: "A site is listed here once an injection is logged with one.")
                    .accessibilityIdentifier("siteRotation.empty")
            }
        } footer: {
            EmptyView()
        }
        // Contain the complete sheet, including its dismissal background, before naming it.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.siteRotation")
    }
}

/// Where the last injections went. The Site pane of the Log sheet takes its order and its words from here, and a dose's own page
/// opens this sheet to read them. The core counts the days and says which site rested longest.
struct SiteRotationSheet: View {
    let zones: [GooseSiteZoneSpec]
    let historyState: InjectionSiteHistoryState
    let onSelect: ((GooseSiteZoneSpec) -> Void)?

    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    init(zones: [GooseSiteZoneSpec] = [], cooldownDays _: Int = 7, historyState: InjectionSiteHistoryState = .none,
         onSelect: ((GooseSiteZoneSpec) -> Void)? = nil) {
        self.zones = zones
        self.historyState = historyState
        self.onSelect = onSelect
    }

    var body: some View {
        SiteRotationPanel(hasHistory: !zones.isEmpty && historyState == .known, dismiss: { dismiss() }) {
            ForEach(zones) { zone in row(zone) }
        }
    }

    @ViewBuilder private func row(_ zone: GooseSiteZoneSpec) -> some View {
        let site = (Self.sixZones + Self.imZones).first { $0.code == zone.code }?.site
        let name = GooseFormatter.site(site?.rawValue) ?? zone.name
        let detail = zone.daysSinceUsed.map { GooseFormatter.lastUsed(model.today.plusDays(-Int64($0)), today: model.today) } ?? Self.notUsed
        Group {
            if let onSelect {
                GooseListRow(title: name, detail: detail, kind: .pick(chosen: false), inSheet: true) {
                    onSelect(zone)
                    dismiss()
                }
            } else {
                GooseListRow(title: name, detail: detail, kind: .fact(), inSheet: true)
            }
        }
        .accessibilityIdentifier("siteRotation.site.\(site?.rawValue ?? zone.code)")
    }
}

// MARK: - The sites of a route

extension SiteRotationSheet {
    /// A site rests this long.
    nonisolated static let restDays = 7
    /// Further back than this nobody asks.
    nonisolated static let recentDays = 90
    nonisolated static let notUsed = "Not used in 90 days"

    /// The sites that are usual for an injection under the skin. One of them is suggested.
    nonisolated static let sixZones: [(site: InjectionSite, code: String, name: String)] = [
        (.abdomenUR, "UR", "Abdomen UR"),
        (.abdomenUL, "UL", "Abdomen UL"),
        (.abdomenLR, "LR", "Abdomen LR"),
        (.abdomenLL, "LL", "Abdomen LL"),
        (.rightQuad, "RQ", "Right Quad"),
        (.leftQuad, "LQ", "Left Quad"),
    ]

    nonisolated static let imZones: [(site: InjectionSite, code: String, name: String)] = [
        (.leftDelt, "LD", "Left Delt"),
        (.rightDelt, "RD", "Right Delt"),
        (.leftQuad, "LQ", "Left Quad"),
        (.rightQuad, "RQ", "Right Quad"),
        (.ventrogluteL, "VL", "Ventroglute L"),
        (.ventrogluteR, "VR", "Ventroglute R"),
        (.leftGlute, "LG", "Left Glute"),
        (.rightGlute, "RG", "Right Glute"),
    ]

    nonisolated static func zones(for route: Route) -> [(site: InjectionSite, code: String, name: String)] {
        route == .intramuscular ? imZones : sixZones
    }

    /// Where the last injections went, whatever was in them: a site rests from the needle, not from one compound
    /// (DOSES-034).
    nonisolated static func rotation(route: Route, doses: [GooseDoseRecord], nowEpochSec: Int64) -> SiteRotationStatus {
        rotation(route: route, among: zones(for: route).map(\.site), doses: doses, nowEpochSec: nowEpochSec)
    }

    nonisolated private static func rotation(route: Route, among sites: [InjectionSite], doses: [GooseDoseRecord],
                                             nowEpochSec: Int64) -> SiteRotationStatus {
        InjectionSiteRotationAdvisor.rotationStatus(
            route: route, allowedSites: sites, history: JournalPage.doseEvents(doses), nowEpochSec: nowEpochSec, cooldownDays: restDays)
    }

    static func zones(from status: SiteRotationStatus?, route: Route = .subcutaneous) -> [GooseSiteZoneSpec] {
        guard let status else { return [] }
        let known = status.historyState == .known
        return zones(for: route).map { pair in
            let days = status.daysSinceBySite[pair.site.rawValue] ?? nil
            return GooseSiteZoneSpec(id: pair.code, code: pair.code, name: pair.name, daysSinceUsed: days, cooldownDays: max(1, status.cooldownDays),
                                     isReady: known ? (days.map { $0 >= max(1, status.cooldownDays) } ?? true) : false,
                                     isRecommended: known && status.recommendedSite == pair.site)
        }
    }

    // MARK: The Site pane

    /// All twelve sites, for every compound and every injected route: one that is left out cannot be recorded, and the next
    /// suggestion would then be wrong. In the order in which sites of equal rest stand.
    nonisolated static let allSites: [InjectionSite] = [
        .rightQuad, .leftQuad, .leftDelt, .rightDelt, .leftGlute, .rightGlute, .ventrogluteR, .ventrogluteL,
        .abdomenUL, .abdomenUR, .abdomenLR, .abdomenLL,
    ]

    /// A row of the Site pane.
    struct Row: Identifiable, Equatable {
        let site: InjectionSite
        let detail: String
        /// Used in the last 7 days.
        let isResting: Bool

        var id: String { site.rawValue }
    }

    struct Pane: Equatable {
        /// The one that rested longest of those usual for the route. Nothing while no injection has a site.
        let suggested: InjectionSite?
        /// The suggested one on top, then the one that rested longest first.
        let rows: [Row]

        func detail(of site: InjectionSite) -> Row? { rows.first { $0.site == site } }
    }

    nonisolated static func pane(route: Route, doses: [GooseDoseRecord], nowEpochSec: Int64, zone: PkZone) -> Pane {
        let usual = rotation(route: route, doses: doses, nowEpochSec: nowEpochSec)
        let all = rotation(route: route, among: allSites, doses: doses, nowEpochSec: nowEpochSec)
        let suggested = usual.historyState == .known ? usual.recommendedSite : nil
        let today = DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: zone)
        let order = suggested.map { first in [first] + all.candidateOrder.filter { $0 != first } } ?? all.candidateOrder
        return Pane(suggested: suggested, rows: order.map { site in
            let days = (all.daysSinceBySite[site.rawValue] ?? nil).flatMap { $0 <= recentDays ? $0 : nil }
            let last = days == nil ? nil : lastDay(site, doses: doses, nowEpochSec: nowEpochSec, zone: zone)
            let isResting = days.map { $0 < restDays } ?? false
            let detail: String
            if site == suggested {
                detail = GooseFormatter.siteSuggested(last, today: today)
            } else if let last {
                detail = isResting ? GooseFormatter.siteUsed(last, today: today) : GooseFormatter.lastUsed(last, today: today)
            } else {
                detail = notUsed
            }
            return Row(site: site, detail: detail, isResting: isResting)
        })
    }

    /// The day of the last injection at `site`, on the clock where it was taken.
    nonisolated static func lastDay(_ site: InjectionSite, doses: [GooseDoseRecord], nowEpochSec: Int64, zone: PkZone) -> PkLocalDate? {
        doses.filter { $0.injectionSite == site && $0.takenAtEpochSec <= nowEpochSec }
            .max { $0.takenAtEpochSec < $1.takenAtEpochSec }?.logicalDay(or: zone)
    }
}
