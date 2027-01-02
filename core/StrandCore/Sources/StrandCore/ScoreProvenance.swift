import Foundation
import StrandAnalytics
import WhoopStore

/// How the name of a score's provider reads, the same on both phones. Which score a day shows, and whose it is, is
/// `CoreRead.scores`'s to say.
public enum ScoreProvenance {
    /// A provider's name: a brand or product name as is, or one of the few that each platform translates.
    public enum Label: Equatable, Hashable, Sendable {
        case name(String)
        case workoutFiles, nutrition, cached
    }

    /// The import source a workout file (GPX, FIT, TCX) lands under.
    public static let activityFileSource = "activity-file"
    static let whoopBrandName = "WHOOP"

    /// The hero names the provider that supplied the score inputs, not where NOOP ran the math. Registered
    /// device brands cover every live source; stable import ids cover providers without a paired registry row.
    /// Unknown ids remain visible rather than being falsely labelled as WHOOP.
    public static func label(sourceId: String, brand: String?) -> Label {
        let source = sourceId.lowercased()
        switch source {
        case MetricResolver.appleHealthSource: return .name("Apple Watch")
        case MetricResolver.healthConnectSource: return .name("Health Connect")
        case "oura-import", "oura-api": return .name("Oura")
        case "fitbit-import": return .name("Fitbit")
        case "garmin-import": return .name("Garmin")
        case "xiaomi-band": return .name("Mi Band")
        case activityFileSource: return .workoutFiles
        default: break
        }
        if let brand = brand?.trimmingCharacters(in: .whitespacesAndNewlines), !brand.isEmpty {
            return .name(brand.caseInsensitiveCompare("WHOOP") == .orderedSame ? whoopBrandName : brand)
        }
        if source == MetricResolver.whoopSource { return .name(whoopBrandName) }
        switch FusionSource(rawValue: sourceId) {
        case .nutritionCsv: return .nutrition
        case .localCache: return .cached
        case let known?: return .name(known.displayName)
        case nil: return .name(sourceId)
        }
    }
}
