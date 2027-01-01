import Combine
import Foundation
import StrandCore
import Testing
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

@MainActor
struct PlainStrapHandoffTests {
    @MainActor
    private final class Fixture {
        let directory: URL
        let store: WhoopStore
        let waiting: LiveWaiting
        var log: [String] = []
        var banked: [Int] = []
        var unavailable = false

        lazy var source = SourceCoordinator(
            live: LiveState(), storeHandle: { [weak self] in
                guard let self else { throw CocoaError(.fileWriteUnknown) }
                return try await self.handle()
            }, admission: GooseWriterAdmission(), plainWaiting: waiting,
            startWhoop: {}, stopWhoop: {}, setWhoopPreferredPeripheral: { _ in },
            setWhoopActiveDeviceId: { _ in }, connectedPeripheralUUID: Empty<String?, Never>().eraseToAnyPublisher(),
            straplog: { [weak self] in self?.log.append($0) })

        private func handle() throws -> WhoopStore {
            guard !unavailable else { throw CocoaError(.fileWriteUnknown) }
            return store
        }

        init(bytes: Int = 0, memory: Int = 2, persistentAt root: URL? = nil) async throws {
            let reopening: Bool
            if let root {
                try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
                let path = root.appendingPathComponent("strap.sqlite").path
                reopening = FileManager.default.fileExists(atPath: path)
                directory = root.appendingPathComponent("waiting")
                store = try await WhoopStore(path: path)
            } else {
                reopening = false
                directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
                store = try await WhoopStore.inMemory()
            }
            waiting = LiveWaiting(directory: directory, byteLimit: bytes, memoryLimit: memory)
            if reopening { return }
            for id in ["earlier", "last"] {
                try await store.upsertDevice(id: id, mac: nil, name: id)
                try store.deviceRegistry.add(.init(id: id, brand: "Polar", model: "H10", sourceKind: .liveBLE,
                                                   capabilities: [], status: .paired, addedAt: 1, lastSeenAt: 1))
            }
            let callback = try #require(source.callback())
            try #require(try await source.persist(Streams(), deviceId: "last", callback: callback))
        }

        func collector(_ id: String) -> Collector {
            Collector(store: source.makePlainStore(), deviceId: id,
                      policy: CollectorPolicy(maxFrames: .max, maxInterval: .infinity),
                      log: { [weak self] in self?.log.append($0) },
                      onBanked: { [weak self] in self?.banked.append($0.hr) })
        }

        func samples(_ id: String) async throws -> [Int] {
            try await store.hrSamples(deviceId: id, from: 0, to: 2_000_000_000, limit: 10).map(\.bpm)
        }

        func cleanUp() { try? FileManager.default.removeItem(at: directory) }
    }

    @Test func fullQueueCountsOnlyTheLostDisconnectAndKeepsTheEarlierOwner() async throws {
        let f = try await Fixture(memory: 3)
        defer { f.cleanUp() }
        f.unavailable = true
        let earlier = f.collector("earlier")
        earlier.ingestStandardHR(hr: 61, rr: [], contact: .unsupported, atRecvMs: 1_800_000_000_000)
        await earlier.flushStandardHR(reason: .disconnect)
        #expect(f.log.contains("HR-strap: the refused save is waiting in memory."))
        let last = f.collector("last")
        last.ingestStandardHR(hr: 70, rr: [850], contact: .supportedDetected, atRecvMs: 1_800_000_001_000)
        last.ingestStandardHR(hr: 71, rr: [840], contact: .supportedDetected, atRecvMs: 1_800_000_002_000)
        await last.flushStandardHR(reason: .disconnect)
        await last.flushStandardHR(reason: .disconnect)
        await f.source.drainWaiting()
        #expect(!f.waiting.isEmpty)
        #expect(f.banked.isEmpty)
        #expect(!f.log.contains { $0.contains("flush-succeeded") || $0.contains("rebuffered-for-retry") })
        f.unavailable = false
        await f.source.drainWaiting()
        await last.flushStandardHR(reason: .disconnect)
        await f.source.drainWaiting()
        #expect(f.waiting.isEmpty && f.waiting.takeLeftOut().total == 0)
        #expect(try await f.samples("earlier") == [61])
        #expect(try await f.samples("last") == [])
        #expect(f.log.filter { $0.contains("left out") } == [
            "HR-strap: left out 2 that came while the store could not take them (storeNotReady)"
        ])
    }

    @Test func waitingFileOwnsTheDisconnectUntilReplayAndAnActualDuplicateCanBankZero() async throws {
        let f = try await Fixture(bytes: 8192)
        defer { f.cleanUp() }
        f.source.pauseIntake()
        let collector = f.collector("last")
        collector.ingestStandardHR(hr: 75, rr: [], contact: .unsupported, atRecvMs: 1_800_000_000_000)
        await collector.flushStandardHR(reason: .disconnect)
        #expect(f.log.contains("HR-strap: the refused save is on disk."))
        #expect(f.banked.isEmpty)
        #expect(!f.log.contains { $0.contains("flush-succeeded") })
        #expect(try await f.samples("last") == [])

        let reopened = LiveWaiting(directory: f.directory)
        var runs = 0
        await reopened.drain(isKept: { true }) { run in
            guard run.count == 1, let item = run.first, item.strap == .device("last"),
                  case let .rows(rows, clock) = item.content else { return false }
            runs += 1
            return (try? await f.store.insert(rows, deviceId: "last", clock: clock))?.hr == 1
        }
        #expect(runs == 1 && reopened.isEmpty)
        #expect(try await f.samples("last") == [75])
        f.source.resumeIntake()
        collector.ingestStandardHR(hr: 75, rr: [], contact: .unsupported, atRecvMs: 1_800_000_000_000)
        await collector.flushStandardHR(reason: .disconnect)
        #expect(f.banked == [0])
        #expect(f.log.filter { $0.contains("flush-succeeded") }.count == 1)
        #expect(try await f.samples("last") == [75])
    }

    @Test func queuedBeforeErasureCannotReturnUnderAReusedIDButFreshOlderTimesCan() async throws {
        let f = try await Fixture()
        defer { f.cleanUp() }
        let device = try #require(f.store.deviceRegistry.all().first { $0.id == "last" })
        let before = f.collector("last")
        f.unavailable = true
        before.ingestStandardHR(hr: 77, rr: [], contact: .unsupported, atRecvMs: 1_700_000_000_000)
        await before.flushStandardHR(reason: .disconnect)
        #expect(!f.waiting.isEmpty)
        try #require(try await f.store.deviceRegistry.forgetDevice("last"))
        try await f.store.upsertDevice(id: "last", mac: nil, name: "last")
        try f.store.deviceRegistry.add(device)
        f.unavailable = false
        await f.source.drainWaiting()
        #expect(f.waiting.isEmpty)
        let recovered = try await f.samples("last")
        #expect(recovered == [])

        let after = f.collector("last")
        after.ingestStandardHR(hr: 80, rr: [], contact: .unsupported, atRecvMs: 1_700_000_000_000)
        await after.flushStandardHR(reason: .disconnect)
        f.unavailable = true
        after.ingestStandardHR(hr: 79, rr: [], contact: .unsupported, atRecvMs: 1_600_000_000_000)
        await after.flushStandardHR(reason: .disconnect)
        f.unavailable = false
        await f.source.drainWaiting()
        let fresh = try await f.samples("last").sorted()
        #expect(fresh == [79, 80])
    }

    @Test func twoReopensRetireOnlyErasedWorkAndAcceptNewWorkUnderTheSameID() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        do {
            let f = try await Fixture(bytes: 8192, persistentAt: root)
            f.unavailable = true
            let collector = f.collector("last")
            collector.ingestStandardHR(hr: 72, rr: [], contact: .unsupported, atRecvMs: 1_700_000_000_000)
            collector.deviceId = "earlier"
            collector.ingestStandardHR(hr: 67, rr: [], contact: .unsupported, atRecvMs: 1_700_000_000_000)
            await collector.flushStandardHR(reason: .disconnect)
            #expect(f.banked.isEmpty)
            #expect(f.log.filter { $0.contains("refused save is on disk") }.count == 2)
            let device = try #require(f.store.deviceRegistry.all().first { $0.id == "last" })
            try #require(try await f.store.deviceRegistry.forgetDevice("last"))
            try await f.store.upsertDevice(id: "last", mac: nil, name: "last")
            try f.store.deviceRegistry.add(device)
            try f.store.close()
        }
        do {
            let f = try await Fixture(bytes: 8192, persistentAt: root)
            await f.source.drainWaiting()
            let erased = try await f.samples("last")
            let other = try await f.samples("earlier")
            #expect(erased == [])
            #expect(other == [67])
            #expect(f.waiting.isEmpty)
            #expect(f.log.filter { $0.contains("left out 1 from the waiting queue") }.count == 1)
            f.unavailable = true
            let fresh = f.collector("last")
            fresh.ingestStandardHR(hr: 78, rr: [], contact: .unsupported, atRecvMs: 1_700_000_000_000)
            await fresh.flushStandardHR(reason: .disconnect)
            #expect(f.log.contains("HR-strap: the refused save is on disk."))
            try f.store.close()
        }
        let f = try await Fixture(bytes: 8192, persistentAt: root)
        defer { try? f.store.close() }
        await f.source.drainWaiting()
        await f.source.drainWaiting()
        let fresh = try await f.samples("last")
        let other = try await f.samples("earlier")
        #expect(fresh == [78])
        #expect(other == [67])
        #expect(f.waiting.isEmpty)
        #expect(!f.log.contains { $0.contains("left out") })
    }

    @Test func removalIsCountedOnceEvenIfTheStoreForceFails() async throws {
        let f = try await Fixture()
        defer { f.cleanUp() }
        f.unavailable = true
        let collector = f.collector("last")
        collector.ingestStandardHR(hr: 0, rr: [], contact: .supportedNotDetected, atRecvMs: 1_700_000_000_000)
        await collector.flushStandardHR(reason: .disconnect)
        let failed = await f.waiting.drainAndCountRemoved(isKept: { false }) { _ in .removed }
        #expect(failed == 0 && !f.waiting.isEmpty)
        let retired = await f.waiting.drainAndCountRemoved(isKept: { true }) { _ in .removed }
        #expect(retired == 1 && f.waiting.isEmpty)
        let repeated = await f.waiting.drainAndCountRemoved(isKept: { true }) { _ in .removed }
        #expect(repeated == 0)
    }

    @Test func clearingRecordingsRetiresQueuedAndLateWorkWithoutLosingThePairing() async throws {
        let f = try await Fixture()
        defer { f.cleanUp() }
        let previous = f.collector("last")
        previous.ingestStandardHR(hr: 65, rr: [], contact: .unsupported, atRecvMs: 1_700_000_000_000)
        await previous.flushStandardHR(reason: .explicit)
        f.unavailable = true
        previous.ingestStandardHR(hr: 66, rr: [], contact: .unsupported, atRecvMs: 1_700_000_001_000)
        await previous.flushStandardHR(reason: .cadence)
        previous.ingestStandardHR(hr: 67, rr: [], contact: .unsupported, atRecvMs: 1_700_000_002_000)
        try #require(try await f.store.deviceRegistry.clearRecordings("last"))
        f.unavailable = false
        await f.source.drainWaiting()
        await previous.flushStandardHR(reason: .disconnect)
        let cleared = try await f.samples("last")
        #expect(cleared == [])
        #expect(f.waiting.isEmpty)
        #expect(f.banked == [1])
        let next = f.collector("last")
        next.ingestStandardHR(hr: 69, rr: [], contact: .unsupported, atRecvMs: 1_700_000_000_000)
        await next.flushStandardHR(reason: .disconnect)
        let current = try await f.samples("last")
        #expect(current == [69])
    }

    @Test func detachAndArchiveLeaveStoredDaysInPlace() async throws {
        let f = try await Fixture()
        defer { f.cleanUp() }
        let collector = f.collector("last")
        let registry = f.store.deviceRegistry
        try registry.setPeripheralId("last", peripheralId: UUID().uuidString)
        collector.ingestStandardHR(hr: 66, rr: [], contact: .unsupported, atRecvMs: 1_700_000_000_000)
        await collector.flushStandardHR(reason: .disconnect)
        try registry.setPeripheralId("last", peripheralId: nil)
        #expect(try await f.samples("last") == [66])
        collector.ingestStandardHR(hr: 68, rr: [], contact: .unsupported, atRecvMs: 1_700_000_001_000)
        await collector.flushStandardHR(reason: .disconnect)
        try registry.archive("last")
        #expect(try await f.samples("last").sorted() == [66, 68])
    }

    @Test func disconnectAfterForgettingDoesNotQueueForAReusedID() async throws {
        let f = try await Fixture()
        defer { f.cleanUp() }
        let collector = f.collector("last")
        collector.ingestStandardHR(hr: 75, rr: [], contact: .unsupported, atRecvMs: 1_800_000_000_000)
        let device = try #require(f.store.deviceRegistry.all().first { $0.id == "last" })
        try #require(try await f.store.deviceRegistry.forgetDevice("last"))
        await collector.flushStandardHR(reason: .disconnect)
        #expect(f.waiting.isEmpty)
        #expect(f.banked.isEmpty)
        try f.store.deviceRegistry.add(device)
        await collector.flushStandardHR(reason: .disconnect)
        await f.source.drainWaiting()
        #expect(try await f.samples("last") == [])
        #expect(!f.log.contains { $0.contains("flush-succeeded") || $0.contains("rebuffered-for-retry") })
    }
}
