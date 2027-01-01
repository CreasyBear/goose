import Foundation
import HealthKit

/// What Goose saves to Apple Health now, group by group, from the switch on Settings and from what Apple Health allows. The twin of
/// `HealthConnectSaves.kt`: the page shows this, and every write asks the same switch first (`HealthKitBridge.hasWriteGrant`). Each
/// kind of record is written on its own, so one that is not allowed holds none of the others back. Logged meals are not written on the
/// iPhone.
struct HealthSaves: Equatable, Sendable {
    /// In the order the page names them.
    enum Group: CaseIterable, Sendable {
        case recovery, sleep, workouts

        fileprivate var types: Set<String> {
            switch self {
            case .recovery: Set(HealthAccess.quantityWriteIds.map(\.rawValue) + [HKQuantityTypeIdentifier.heartRate.rawValue])
            case .sleep: [HKCategoryTypeIdentifier.sleepAnalysis.rawValue]
            case .workouts: followers.union([HKObjectType.workoutType().identifier])
            }
        }

        /// They go inside a workout and never without one.
        fileprivate var followers: Set<String> {
            guard self == .workouts else { return [] }
            return Set([HKQuantityTypeIdentifier.activeEnergyBurned, .distanceWalkingRunning, .distanceCycling].map(\.rawValue))
        }
    }

    private static let key = "goose.health.save"

    /// The switch, or nil while nobody has touched it. Until then what the user allowed in Apple Health goes out, as it did before
    /// there was a switch.
    let choice: Bool?
    /// The identifiers of what Apple Health lets Goose write.
    let allowed: Set<String>

    /// Whether anything may be written at all. Every write asks this.
    static func isOn(in settings: UserDefaults) -> Bool { choice(in: settings) ?? true }

    static func choose(_ on: Bool, in settings: UserDefaults) { settings.set(on, forKey: key) }

    static func now(in settings: UserDefaults) async -> HealthSaves {
        let allowed = await HealthAccess.authorizedTypes(in: HealthAccess.shareTypes, store: HKHealthStore())
        return HealthSaves(choice: choice(in: settings), allowed: Set(allowed.map(\.identifier)))
    }

    private static func choice(in settings: UserDefaults) -> Bool? { settings.object(forKey: key) as? Bool }

    /// The groups of which something goes out.
    var going: [Group] {
        guard choice ?? true else { return [] }
        return Group.allCases.filter { !$0.types.subtracting($0.followers).isDisjoint(with: allowed) }
    }

    /// The groups that go only in part.
    var inPart: [Group] { going.filter { !$0.types.isSubset(of: allowed) } }

    var allowsAll: Bool { Group.allCases.allSatisfy { $0.types.isSubset(of: allowed) } }

    func choosing(_ on: Bool) -> HealthSaves { HealthSaves(choice: on, allowed: allowed) }
}
