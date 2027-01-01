import GooseAppState
import GooseBiohack
import SwiftUI

/// Something the journal holds inside the timeline's window: a logged meal, or a logged dose of a compound the lane
/// above is not drawing.
struct GooseTimelineEvent: Identifiable, Equatable, Sendable {
    enum Kind: Equatable, Sendable { case dose, meal }

    let id: String
    let kind: Kind
    let epochSec: Int64
    let title: String
    let detail: String
    let compoundId: String?

    /// `Lunch, 620 kcal, 12:40`, for VoiceOver's list of the band.
    func spoken(_ timeZone: TimeZone) -> String { "\(title), \(detail), \(GooseFormat.clock24(epochSec, timeZone))" }
}

/// The band under the lane: one mark per logged event at its own instant, meals as ticks and doses as dots.
enum GooseTimelineEventsBand {
    static let height: CGFloat = 30

    /// Every meal and every dose inside `domain`, oldest first. Doses of `laneCompoundId` are left to the lane, which
    /// marks them on its own curve.
    static func events(doses: [GooseDoseRecord], meals: [GooseFoodEntry], laneCompoundId: String?,
                       domain: GooseTimelineDomain) -> [GooseTimelineEvent] {
        var out: [GooseTimelineEvent] = []
        for dose in doses where domain.range.contains(dose.takenAtEpochSec) && dose.doseUnknown != true && dose.amount > 0 {
            let id = PkCompoundCatalog.findByIdOrAlias(dose.compoundId)?.id ?? dose.compoundId
            guard id != laneCompoundId else { continue }
            out.append(GooseTimelineEvent(id: "dose-\(dose.id)", kind: .dose, epochSec: dose.takenAtEpochSec,
                                          title: GooseAppModel.compoundShortName(id), detail: GooseFormat.dose(dose.amount, dose.unit),
                                          compoundId: id))
        }
        for meal in meals where domain.range.contains(meal.loggedAtEpochSec) {
            let name = meal.name.trimmingCharacters(in: .whitespacesAndNewlines)
            out.append(GooseTimelineEvent(id: "meal-\(meal.id)", kind: .meal, epochSec: meal.loggedAtEpochSec,
                                          title: name.isEmpty ? "Meal" : name, detail: "\(GooseFormat.number(meal.kcal) ?? "0") kcal",
                                          compoundId: nil))
        }
        return out.keyed(by: \.id).map { keyed in
            GooseTimelineEvent(id: keyed.id, kind: keyed.row.kind, epochSec: keyed.row.epochSec, title: keyed.row.title,
                               detail: keyed.row.detail, compoundId: keyed.row.compoundId)
        }
        .sorted { ($0.epochSec, $0.id) < ($1.epochSec, $1.id) }
    }

    static func draw(_ gc: GraphicsContext, in rect: CGRect, events: [GooseTimelineEvent], domain: GooseTimelineDomain,
                     color: (GooseTimelineEvent) -> Color, theme: GooseSwiftUITheme) {
        let baseline = rect.midY
        gc.fill(Path(CGRect(x: rect.minX, y: baseline - 0.25, width: rect.width, height: 0.5)), with: .color(theme.color(.borderGraticuleFaint)))
        for event in events {
            let x = domain.x(event.epochSec, in: rect)
            switch event.kind {
            case .meal:
                gc.fill(Path(roundedRect: CGRect(x: x - 1, y: baseline - 7, width: 2, height: 14), cornerRadius: 1), with: .color(color(event)))
            case .dose:
                gc.fill(Path(ellipseIn: CGRect(x: x - 3.5, y: baseline - 3.5, width: 7, height: 7)), with: .color(color(event)))
            }
        }
    }
}
