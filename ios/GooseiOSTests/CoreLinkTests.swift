import Foundation
import GooseAppState
import StrandAnalytics
import StrandCore
import Testing
import WhoopStore
@testable import GooseiOS

/// Direct typed Swift core contracts (`StrandCore`, `StrandAnalytics`, `WhoopStore`), against seeded temporary stores
/// (never the app's `whoop.sqlite`), with zero JSON-over-`CoreCall` indirection.
@Suite(.serialized)
final class CoreLinkTests: Sendable {
    private let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-link-\(UUID().uuidString)")

    deinit {
        try? FileManager.default.removeItem(at: dir)
    }

    private func tempStore(_ name: String = "whoop") async throws -> (WhoopStore, String) {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let path = dir.appendingPathComponent("\(name).sqlite").path
        #expect(path != (try? StorePaths.defaultDatabasePath()))
        return (try await WhoopStore(path: path), path)
    }

    private func makeReader(store: WhoopStore, deviceId: String = GooseStrapLink.canonicalDeviceId) -> StoreReader {
        let registry = store.deviceRegistry
        let registered = (try? registry.all())?.filter { $0.brand.caseInsensitiveCompare("WHOOP") == .orderedSame }
            .map(\.id) ?? []
        let active = deviceId == GooseStrapLink.canonicalDeviceId ? (try? registry.activeDeviceId()) ?? deviceId : deviceId
        return StoreReader(store: store, activeDeviceId: active, registeredWhoopIds: registered)
    }

    /// The demo history up to `daysBack` days ago (0: logical today).
    private func seededReader(daysBack: Int = 0, now: Date = Date()) async throws -> (WhoopStore, StoreReader, String) {
        let (store, _) = try await tempStore()
        let reader = makeReader(store: store)
        let calendar = HostTimeZone.calendar(at: now)
        let todayKey = LogicalDay.key(now)
        let noon = try #require(HostTimeZone.noon(forDayKey: todayKey, calendar: calendar))
        let seedDate = try #require(calendar.date(byAdding: .day, value: -daysBack, to: noon))
        let seeded = try await CoreDemo.seedIfEmpty(store: store, deviceId: reader.activeDeviceId, now: seedDate)
        #expect(seeded > 0)
        return (store, reader, LogicalDay.key(seedDate))
    }

    @MainActor
    private static func maxMainStall(_ work: @Sendable () async throws -> Void) async rethrows -> (Duration, Duration) {
        final class Worst { var value = Duration.zero }
        let worst = Worst()
        let clock = ContinuousClock()
        var last = clock.now, quietSince = last
        let settleBy = last + .seconds(5)
        while clock.now - quietSince < .milliseconds(250), clock.now < settleBy {
            try? await Task.sleep(for: .milliseconds(1))
            let now = clock.now
            if now - last >= .milliseconds(16) { quietSince = now }
            last = now
        }
        let ticker = Task { @MainActor in
            var last = clock.now
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(1))
                let now = clock.now
                worst.value = max(worst.value, now - last)
                last = now
            }
        }
        await Task.yield()
        let start = clock.now
        try await work()
        let wall = clock.now - start
        ticker.cancel()
        await ticker.value
        return (worst.value, wall)
    }

    private static func ms(_ d: Duration) -> Int64 {
        d.components.seconds * 1000 + d.components.attoseconds / 1_000_000_000_000_000
    }

    /// Off the main actor in fact: typed `StrandCore` reads stay off the main actor for < 16 ms.
    @MainActor @Test func coreReadsNeverStallTheMainActor() async throws {
        let (_, reader, today) = try await seededReader()
        let reads: [(String, @Sendable () async throws -> Void)] = [
            ("CoreStress.day personal", {
                let res = await CoreStress.day(reader: reader, personalBaseline: true, day: today)
                #expect(!res.windowSource.isEmpty)
            }),
            ("CoreStress.day", {
                let res = await CoreStress.day(reader: reader, personalBaseline: false, day: today)
                #expect(!res.windowSource.isEmpty)
            }),
            ("CoreRead.sleepEpochs", {
                let res = try await CoreRead.sleepEpochs(day: today, reader: reader)
                #expect(res.day == today)
            }),
            ("CoreRead.sleepProvenance", {
                let res = await CoreRead.sleepProvenance(today, reader: reader)
                #expect(res.provenance.day == today)
            }),
            ("CoreRead.chargeDrivers", {
                let res = await CoreRead.chargeDrivers(today, reader: reader)
                #expect(!res.confidence.isEmpty)
            }),
            ("CoreEnergyDetail.read", {
                let settings = CoreEnergyPlan.Settings(
                    profileSex: "male",
                    energyProfile: UserProfile(
                        weightKg: 70, heightCm: 175, age: 35, sex: "male", maxHR: 185, basalFormula: .mifflinStJeor
                    ),
                    energyCalibrationEnabled: false,
                    dismissedWorkoutSpans: []
                )
                let res = await CoreEnergyDetail.read(reader: reader, settings: settings, day: today, comparison: "sevenDay")
                #expect(res.day == today)
            }),
            ("CoreBody.snapshot", {
                let res = await CoreBody.snapshot(reader: reader, days: 30, comparisonDays: 7, equation: nil)
                #expect(!res.today.isEmpty)
            }),
            ("CoreRead.day", {
                let day = await CoreRead.day(today, reader: reader)
                #expect(day?.day == today)
            }),
        ]
        for (label, read) in reads {
            let (stall, _) = try await Self.maxMainStall(read)
            print("CORE-LINK-STALL \(label) \(Self.ms(stall)) ms")
            #expect(stall < .milliseconds(16), "\(label) held the main actor for \(stall)")
        }
    }

    @Test func logicalDayRolloverUses4amBoundary() async throws {
        let now = try #require(HostTimeZone.calendar.date(from: DateComponents(
            year: 2026, month: 12, day: 14, hour: 0, minute: 26)))
        let (_, reader, lastSeededDay) = try await seededReader(daysBack: 1, now: now)
        #expect(lastSeededDay == "2026-12-12")
        #expect(await CoreRead.day("2026-12-12", reader: reader) != nil)
        #expect(await CoreRead.day("2026-12-13", reader: reader) == nil)
    }

    @Test func registeredStrapNightCanBeReadAndDeletedByRef() async throws {
        let (store, _) = try await tempStore()
        let registry = store.deviceRegistry
        let strap = "whoop-1234"
        try registry.add(.init(id: strap, brand: "Whoop", model: "WHOOP 5.0", sourceKind: .liveBLE,
                               capabilities: [.sleep], status: .archived, addedAt: 1, lastSeenAt: 2))
        let owner = DeviceOrigin.computedId(for: strap)
        let day = "2025-02-05"
        let wake = try #require(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 7 * 3_600
        let start = wake - 8 * 3_600
        let stages = #"[{"stage":"light","start":\#(start),"end":\#(wake)}]"#
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: start, endTs: wake, efficiency: 1, restingHr: nil, avgHrv: nil, stagesJSON: stages)
        ], deviceId: owner)
        let importStart = start + 3_600
        let importEnd = importStart + 5_400
        let bare = #"[{"stage":"asleep","start":\#(importStart),"end":\#(importEnd)}]"#
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: importStart, endTs: importEnd, efficiency: 1, restingHr: nil,
                               avgHrv: nil, stagesJSON: bare)
        ], deviceId: GooseStrapLink.canonicalDeviceId)

        let reader = makeReader(store: store)
        let epochs = try await CoreRead.sleepEpochs(day: day, reader: reader)
        let ref = try #require(epochs.nightRef)
        #expect(ref == NightRef(ownerId: owner, startTs: start, endTs: wake,
                                originKind: OriginKind.computedFromStrap.rawValue, logicalDay: day,
                                groupStartTs: start, groupEndTs: wake))

        let provenance = await CoreRead.sleepProvenance(day, nightRef: ref, reader: reader)
        #expect(provenance.nightRef == ref)
        let selected = try await CoreRead.sleepEpochs(day: day, nightRef: ref, reader: reader)
        #expect(selected == epochs)

        let stale = NightRef(ownerId: ref.ownerId, startTs: start, endTs: wake - 60, originKind: ref.originKind,
                             logicalDay: day, groupStartTs: start, groupEndTs: wake - 60)
        let staleRead = try await CoreRead.sleepEpochs(day: day, nightRef: stale, reader: reader)
        #expect(staleRead.nights.isEmpty)

        func encodeMutation(_ action: String, ref: NightRef) throws -> String {
            let refData = try JSONEncoder().encode(ref)
            let refObj = try JSONSerialization.jsonObject(with: refData)
            let payload = try JSONSerialization.data(withJSONObject: ["action": action, "nightRef": refObj])
            return String(decoding: payload, as: UTF8.self)
        }

        let staleDeleteJSON = await CoreWrite.run("write.sleepMutation", json: try encodeMutation("deleteByRef", ref: stale), store: store)
        let staleDeleteObj = try #require(try JSONSerialization.jsonObject(with: Data(staleDeleteJSON.utf8)) as? [String: Any])
        #expect(staleDeleteObj["changed"] as? Bool == false)

        let deleteJSON = await CoreWrite.run("write.sleepMutation", json: try encodeMutation("deleteByRef", ref: ref), store: store)
        let deleteObj = try #require(try JSONSerialization.jsonObject(with: Data(deleteJSON.utf8)) as? [String: Any])
        #expect(deleteObj["count"] as? Int == 1)

        let afterDelete = try await CoreRead.sleepEpochs(day: day, nightRef: ref, reader: reader)
        #expect(afterDelete.nightRef == nil)
        let fallback = try await CoreRead.sleepEpochs(day: day, reader: reader)
        #expect(fallback.nightRef?.ownerId == GooseStrapLink.canonicalDeviceId)
        #expect(fallback.nightRef?.originKind == OriginKind.healthImport.rawValue)
    }

    @Test func typedCoreApisRejectInvalidValuesGracefully() async throws {
        let (store, reader, _) = try await seededReader()
        #expect(await CoreBody.logWeight(store: store, kg: .nan, at: Date(), note: nil) == false)
        #expect(await CoreBody.logWeight(store: store, kg: .infinity, at: Date(), note: nil) == false)
        #expect(await CoreBody.logWeight(store: store, kg: -5, at: Date(), note: nil) == false)
        for days in [1_000_000, -1, 0] {
            let out = await CoreBody.snapshot(reader: reader, days: days, comparisonDays: days, equation: nil)
            #expect(!out.today.isEmpty)
        }
    }
}
