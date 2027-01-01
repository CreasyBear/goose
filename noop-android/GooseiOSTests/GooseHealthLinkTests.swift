import Foundation
import HealthKit
import Testing
@testable import GooseiOS

@MainActor
struct GooseHealthLinkTests {
    @Test func readAttemptUsesExactlyThirtyLocalDatesWithoutShareAuthorization() async throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try #require(TimeZone(identifier: "America/New_York"))
        let now = try #require(calendar.date(from: DateComponents(year: 2026, month: 3, day: 28, hour: 11)))
        let expected = try #require(calendar.date(from: DateComponents(year: 2026, month: 2, day: 27)))
        var requests = [ClosedRange<Date>]()
        var writes = 0
        let link = GooseHealthLink(authorize: { .ready }, restore: { .ready }, hydrate: { window, cal in
            #expect(cal.timeZone == calendar.timeZone)
            requests.append(window)
            return true
        }, clock: { now }, calendar: { calendar }, flushWrites: { writes += 1 })
        #expect(await link.connect() == .ready)
        #expect(await link.foreground() == .ready)
        #expect(requests == [expected...now, expected...now])
        #expect(writes == 0)
        #expect(GooseHealthLink.readWindow(now: now, calendar: calendar, days: 90) == expected...now)
        #expect(requests.first?.lowerBound != now.addingTimeInterval(-30 * 86_400))
    }

    @Test func statusQueueDoesNotMakeTheMainActorWaitForSlowXpc() async {
        let started = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        let task = Task {
            await HealthAccess.onStatusQueue {
                #expect(!Thread.isMainThread)
                started.signal()
                _ = release.wait(timeout: .now() + 3)
                return HealthAccess.Status.available
            }
        }
        let queued = await withCheckedContinuation { continuation in
            DispatchQueue.global().async {
                continuation.resume(returning: started.wait(timeout: .now() + 2) == .success)
            }
        }
        #expect(queued)
        release.signal()
        #expect(await task.value == .available)
    }

    /// What Settings says goes to Apple Health: by the switch, and by each kind that Apple Health allows.
    @Test func whatIsSavedFollowsTheSwitchAndEachKind() throws {
        let all = Set(HealthAccess.shareTypes.map(\.identifier))
        let workout = HKObjectType.workoutType().identifier, sleep = HKCategoryTypeIdentifier.sleepAnalysis.rawValue
        func saves(_ choice: Bool?, _ allowed: Set<String>) -> HealthSaves { HealthSaves(choice: choice, allowed: allowed) }

        #expect(saves(nil, all).going == HealthSaves.Group.allCases && saves(nil, all).inPart.isEmpty && saves(nil, all).allowsAll)
        #expect(saves(false, all).going.isEmpty)
        #expect(saves(true, []).going.isEmpty)
        #expect(saves(true, [sleep]).going == [.sleep] && saves(true, [sleep]).inPart.isEmpty)
        #expect(saves(true, [workout]).going == [.workouts] && saves(true, [workout]).inPart == [.workouts])
        #expect(saves(true, [HKQuantityTypeIdentifier.restingHeartRate.rawValue]).inPart == [.recovery])
        // A distance goes inside a workout and never without one.
        #expect(saves(true, [HKQuantityTypeIdentifier.distanceCycling.rawValue]).going.isEmpty)

        let name = "goose.tests.health.\(UUID().uuidString)"
        let settings = try #require(UserDefaults(suiteName: name))
        defer { settings.removePersistentDomain(forName: name) }
        // Without a choice it is as it was before there was a switch.
        #expect(HealthSaves.isOn(in: settings))
        HealthSaves.choose(false, in: settings)
        #expect(!HealthSaves.isOn(in: settings))
        HealthSaves.choose(true, in: settings)
        #expect(HealthSaves.isOn(in: settings))
    }

    @Test func wristTemperatureIsStructurallyExcludedFromWriteRequests() throws {
        let wrist = try #require(HKObjectType.quantityType(forIdentifier: .appleSleepingWristTemperature))
        let sdnn = try #require(HKObjectType.quantityType(forIdentifier: .heartRateVariabilitySDNN))
        #expect(HealthAccess.writeDenied.contains(.appleSleepingWristTemperature))
        #expect(!HealthAccess.shareTypes.contains(wrist))
        #expect(HealthAccess.shareTypes.contains(sdnn) && HealthAccess.readTypes.contains(sdnn))
    }

    @Test func onlyConfirmedMissingEntitlementRoutesToImport() async throws {
        func profile(_ entries: [String: Any]) throws -> Data {
            try PropertyListSerialization.data(fromPropertyList: ["Entitlements": entries], format: .xml, options: 0)
        }
        let key = "com.apple.developer.healthkit"
        #expect(HealthKitBridge.parseEntitlement(try profile([key: true])) == .present)
        #expect(HealthKitBridge.parseEntitlement(try profile([key: false])) == .disabled)
        #expect(HealthKitBridge.parseEntitlement(try profile([:])) == .missing)
        #expect(HealthKitBridge.parseEntitlement(try profile([key: "false"])) == .malformed)
        #expect(HealthKitBridge.parseEntitlement(nil) == .unknown)

        var reads = 0
        let link = GooseHealthLink(authorize: { GooseHealthLink.connection(for: .entitlementMissing) },
                                   restore: { GooseHealthLink.connection(for: .requestFailed) },
                                   hydrate: { _, _ in reads += 1; return true })
        #expect(await link.connect() == .importFile)
        #expect(await link.foreground() == .failed)
        #expect(reads == 0)
    }
}
