import Foundation
import GooseAppState
import GooseBiohack
import Testing
@testable import GooseiOS

@MainActor
struct GooseTwinParityTests {
    @Test func steadyCardiacTicksTriggerOneVisualTransitionAtEightSeconds() async throws {
        let host = try await liveHost(zone4: 152)
        let baseline = host.redrawCount
        host.cardiacSample(153, wear: .settling, at: 0)
        host.cardiacSample(153, wear: .settling, at: 7999)
        #expect(host.plan?.state != .z4Z5Sprint)
        host.cardiacSample(153, wear: .settling, at: 8000)
        #expect(host.plan?.state == .z4Z5Sprint)
        for second in 9..<69 { host.cardiacSample(153, wear: .settling, at: Int64(second * 1000)) }
        #expect(host.redrawCount - baseline == 1)
        #expect(host.signal?.wearStatus == .settling)
        host.cardiacSample(125, wear: .settling, at: 69_000)
        host.cardiacSample(125, wear: .settling, at: 83_999)
        #expect(host.plan?.state == .z4Z5Sprint)
        host.cardiacSample(125, wear: .settling, at: 84_000)
        #expect(host.plan?.state != .z4Z5Sprint)
    }

    @Test func withoutTheCoresZonesTheGooseMakesNoZoneJudgement() async throws {
        let host = try await liveHost(zone4: nil)
        for second in 0...12 { host.cardiacSample(190, wear: .settling, at: Int64(second * 1000)) }
        #expect(host.signal?.liveBpm == 190 && host.signal?.z4ThresholdBpm == nil)
        #expect(host.plan?.state != .z4Z5Sprint)
    }

    /// The sample person's day at 14:00, with `zone4` as the core's answer.
    private func liveHost(zone4: Int?) async throws -> GooseTwinHost {
        let afternoon = SamplePerson.at(14)
        var bundle = try await SamplePerson.stores(now: afternoon).bundle(now: afternoon)
        bundle.twinContext = GooseTwinHost.Context(zone4Bpm: zone4)
        let host = GooseTwinHost()
        host.update(bundle: bundle)
        return host
    }

    @Test func dialSizeAndPhysicalDragSlopMatchTheLockedValues() {
        #expect(GooseTwinDialApertureView.stageSide >= 120)
        #expect(GooseTwinPressTracker.dragSlop == 12)
        var tracker = GooseTwinPressTracker(hasLongPress: true)
        tracker.down()
        #expect(tracker.moved(dx: 11.99, dy: 0, slop: GooseTwinPressTracker.dragSlop).isEmpty)
        #expect(!tracker.moved(dx: 12.01, dy: 0, slop: GooseTwinPressTracker.dragSlop).isEmpty)
    }

    @Test func sprintExpiresWhenCardiacSamplesStopArriving() async throws {
        let host = try await liveHost(zone4: 152)
        for second in 0...8 {
            host.cardiacSample(153, wear: .settling, at: Int64(second * 1000))
        }
        #expect(host.plan?.state == .z4Z5Sprint)
        #expect(host.cardiacDeadline(after: 8000) == 13_000)
        host.cardiacClockTick(at: 12_999)
        #expect(host.signal?.liveBpm == 153)
        host.cardiacClockTick(at: 13_000)
        #expect(host.signal?.liveBpm == nil)
        #expect(host.plan?.state == .z4Z5Sprint)
        let exit = try #require(host.cardiacDeadline(after: 13_000))
        #expect(exit == 28_000)
        host.cardiacClockTick(at: exit - 1)
        #expect(host.plan?.state == .z4Z5Sprint)
        host.cardiacClockTick(at: exit)
        #expect(host.plan?.state != .z4Z5Sprint)
    }

    @Test func samplePreferencesAndJournalWritesStayInTheSampleSession() async throws {
        let name = "goose.sample.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        defaults.set(true, forKey: "goose.prefs.demo_mode")
        let baseline = defaults.persistentDomain(forName: name) ?? [:]
        let store = GooseStoreCoordinator(openBiohack: { throw CocoaError(.fileWriteUnknown) })
        let model = GooseAppModel(arguments: [], defaults: defaults, store: store, readHealth: { .notRequested })
        #expect(model.mode == .live)
        model.prefs.demoMode = true
        await model.settle()
        let sample = try #require(model.presentBundle)
        #expect(model.mode == .demo && sample.storesId == model.store.id)
        model.prefs.pureOled.toggle()
        let record = GooseDoseRecord(id: "sample-dose", compoundId: PkCompoundCatalog.caffeine.id, amount: 25, unit: .mg,
                                     takenAtEpochSec: sample.today.nowEpochSec)
        let write = try #require(model.logDose(record, source: .demo))
        _ = await write.value
        await model.settle()
        #expect(model.presentBundle?.inputs.today.doses.contains { $0.id == record.id } == true)
        #expect((defaults.persistentDomain(forName: name) ?? [:]) as NSDictionary == baseline as NSDictionary)
        model.prefs.demoMode = false
        model.prefs.demoMode = true
        await model.settle()
        #expect(model.presentBundle?.inputs.today.doses.contains { $0.id == record.id } == false)
        #expect(!model.prefs.pureOled)
        #expect((defaults.persistentDomain(forName: name) ?? [:]) as NSDictionary == baseline as NSDictionary)
    }
}
