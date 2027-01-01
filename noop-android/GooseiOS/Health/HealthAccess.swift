import Foundation
#if canImport(HealthKit)
import HealthKit
#endif

/// Fail-closed view of Apple Health for a sideloaded build (arch §4.6 rule 3). A free Apple ID may install
/// Goose without the HealthKit entitlement, and the user may deny access; either way this answers a status and
/// never crashes, and nothing in BLE, PK or Food waits on it.
enum HealthAccess {
    enum Status: Sendable, Equatable {
        /// The user granted Goose at least one Health share type. The only state in which Goose touches HealthKit data.
        case available
        /// The user turned Goose's Health sharing off.
        case denied
        /// Not asked yet. Also what a build without the HealthKit entitlement reports until a request throws.
        case notRequested
        /// No HealthKit on this device, or this signature lacks the entitlement.
        case unprovisioned
        case requestFailed

        var label: String {
            switch self {
            case .available: "Available"
            case .denied: "Denied in Settings"
            case .notRequested: "Not requested"
            case .unprovisioned: "Not provisioned"
            case .requestFailed: "Apple Health connection failed"
            }
        }
    }

    #if canImport(HealthKit)
    // The types Goose asks to share (moved from upstream `HealthKitBridge` so the bridge's request and this gate read one
    // list).
    /// The four nightly vitals `HealthKitBridge.writeVitals` writes back.
    static let quantityWriteIds: [HKQuantityTypeIdentifier] = [
        .restingHeartRate, .heartRateVariabilitySDNN, .oxygenSaturation, .respiratoryRate
    ]
    /// Identifiers that must NEVER enter a `requestAuthorization(toShare:)` set, filtered out of every
    /// write set below (#1366). HealthKit reserves some quantity types to Apple Watch —
    /// `.appleSleepingWristTemperature`, the only type that fits a worn wrist skin temperature, is one —
    /// and asking to SHARE such a type does not fail softly: it raises an uncatchable ObjC
    /// `NSInvalidArgumentException` ("Authorization to share the following types is disallowed") that
    /// terminates the app on launch (verified on device, iOS 27). Swift `try/catch` cannot intercept an
    /// `NSException`, so the ONLY defense is to keep read-only ids out of the share set. Filtering here
    /// makes that structural: a read-only id added to a write list by mistake is dropped from the ask
    /// instead of bricking launch, turning a ship-and-crash into a no-op.
    static let writeDenied: Set<HKQuantityTypeIdentifier> = [.appleSleepingWristTemperature]
    // High-res write-back shares: the continuous 1-minute HR stream, and the energy/distance samples
    // attached to written workouts. Kept separate from the four nightly-vital ids so the permission
    // expansion and each independently-authorized writer remain explicit.
    static let highResQuantityWriteIds: [HKQuantityTypeIdentifier] = [
        .heartRate, .activeEnergyBurned, .distanceWalkingRunning, .distanceCycling
    ]


    /// Every type `HealthKitBridge` asks to share: the vitals and high-res ids minus `writeDenied`, sleep, workouts.
    static var shareTypes: Set<HKSampleType> {
        var s = Set<HKSampleType>()
        for id in quantityWriteIds + highResQuantityWriteIds where !writeDenied.contains(id) {
            if let t = HKObjectType.quantityType(forIdentifier: id) { s.insert(t) }
        }
        if let sleep = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) { s.insert(sleep) }
        s.insert(HKObjectType.workoutType())
        return s
    }

    static var readTypes: Set<HKObjectType> {
        let ids: [HKQuantityTypeIdentifier] = [
            .heartRate, .restingHeartRate, .heartRateVariabilitySDNN, .oxygenSaturation, .respiratoryRate,
            .bodyTemperature, .stepCount, .activeEnergyBurned, .basalEnergyBurned, .vo2Max,
            .bodyMass, .bodyFatPercentage, .leanBodyMass, .bodyMassIndex
        ]
        var types = Set<HKObjectType>(ids.compactMap(HKObjectType.quantityType(forIdentifier:)))
        if let sleep = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) { types.insert(sleep) }
        types.insert(HKObjectType.workoutType())
        return types
    }

    static func authorizedTypes(in types: Set<HKSampleType>, store: HKHealthStore) async -> Set<HKSampleType> {
        await onStatusQueue { Set(types.filter { store.authorizationStatus(for: $0) == .sharingAuthorized }) }
    }
    #endif

    /// Blocking: `authorizationStatus(for:)` is a synchronous XPC round trip to the Health daemon, which can stall
    /// indefinitely when the daemon stops answering. Never call it on the main actor or a cooperative-pool thread; UI
    /// code awaits `currentStatus()` instead.
    static func status() -> Status {
        #if canImport(HealthKit)
        return status(for: shareTypes)
        #else
        return .unprovisioned
        #endif
    }

    #if canImport(HealthKit)
    /// The share status across `types`. HealthKit reports share (not read) status only.
    static func status(for types: Set<HKSampleType>) -> Status {
        guard HKHealthStore.isHealthDataAvailable() else { return .unprovisioned }
        let store = HKHealthStore()
        return status(for: types.map { store.authorizationStatus(for: $0) })
    }

    /// Any granted type makes Health available (upstream's "at least one write type" resume rule), so a partial grant
    /// still works; otherwise a denial, then never-asked, fail closed. No types at all is `.unprovisioned`.
    static func status(for authorizations: [HKAuthorizationStatus]) -> Status {
        if authorizations.contains(.sharingAuthorized) { return .available }
        if authorizations.isEmpty { return .unprovisioned }
        if authorizations.contains(.sharingDenied) { return .denied }
        if authorizations.allSatisfy({ $0 == .notDetermined }) { return .notRequested }
        return .unprovisioned
    }

    /// Only an explicit grant is `.available`; `.notDetermined` is what an unentitled build reports too.
    static func status(for authorization: HKAuthorizationStatus) -> Status {
        switch authorization {
        case .sharingAuthorized: return .available
        case .sharingDenied: return .denied
        case .notDetermined: return .notRequested
        @unknown default: return .unprovisioned
        }
    }
    #endif

    /// `status()` read on a private serial queue, never on the main actor or the cooperative pool, so a Health daemon
    /// that stops answering parks one dispatch thread (and queues later reads behind it) instead of freezing launch or
    /// starving Swift concurrency. Reads nothing but share-authorization status.
    static func currentStatus() async -> Status {
        await onStatusQueue { status() }
    }

    static func onStatusQueue<T: Sendable>(_ operation: @escaping @Sendable () -> T) async -> T {
        await withCheckedContinuation { continuation in
            statusQueue.async { continuation.resume(returning: operation()) }
        }
    }

    private static let statusQueue = DispatchQueue(label: "io.github.creasybear.goose.health-status", qos: .userInitiated)

    /// Ask to share `shareTypes`. A missing entitlement makes `requestAuthorization` throw, which maps to
    /// `.unprovisioned` instead of propagating.
    static func request() async -> Status {
        #if canImport(HealthKit)
        guard HKHealthStore.isHealthDataAvailable() else { return .unprovisioned }
        do {
            try await HKHealthStore().requestAuthorization(toShare: shareTypes, read: readTypes)
        } catch {
            return .requestFailed
        }
        return await currentStatus()
        #else
        return .unprovisioned
        #endif
    }
}
