import Foundation
import os
import StrandCore
import Testing
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

@MainActor
struct LiveWaitingTests {
    private let directory = FileManager.default.temporaryDirectory.appendingPathComponent("live-waiting-\(UUID().uuidString)")

    private func reading(_ strap: String, _ bpm: Int) -> LiveWaiting.Reading {
        .init(strap: .link(strap), family: nil, atMs: Int64(bpm), content: .heartRate(bpm: bpm, rr: [], contact: .unsupported))
    }

    private func batch(_ id: String, _ bpms: [Int]) -> LiveWaiting.Reading {
        let rows = Streams(hr: bpms.map { HRSample(ts: $0, bpm: $0) })
        return .init(strap: .device(id), family: nil, atMs: 1000, content: .rows(rows, .phoneReceipt))
    }

    @Test func exactFileLimitKeepsLaterBatchesInOrderAcrossRefusedDrains() async throws {
        defer { try? FileManager.default.removeItem(at: directory) }
        let first = reading("A", 61), later = batch("two", [72, 73]), last = reading("A", 64)
        let limit = try JSONEncoder().encode(first).count + 1
        let waiting = LiveWaiting(directory: directory, byteLimit: limit, memoryLimit: 3)
        #expect(await waiting.keep(first) == .onDisk)
        #expect(await waiting.keep(later) == .inMemory)
        #expect(await waiting.keep(last) == .inMemory)
        // A new process can see the first reading only.
        var disk: [LiveWaiting.Reading] = []
        await LiveWaiting(directory: directory).drain(isKept: { true }) { disk += $0; return false }
        #expect(disk == [first])
        for _ in 0..<2 {
            var offered: [[LiveWaiting.Reading]] = []
            await waiting.drain(isKept: { true }) { offered.append($0); return false }
            #expect(offered == [[first], [later], [last]])
            #expect(waiting.takeLeftOut().total == 0)
        }
        var saved: [LiveWaiting.Reading] = []
        await waiting.drain(isKept: { true }) { saved += $0; return true }
        #expect(saved == [first, later, last])
        #expect(waiting.isEmpty && waiting.takeLeftOut().total == 0)
    }

    @Test func overflowingRowsNeverEvictAnOlderBatchEvenDuringAStoreForce() async {
        defer { try? FileManager.default.removeItem(at: directory) }
        let waiting = LiveWaiting(directory: directory, byteLimit: 0, memoryLimit: 3)
        let old = batch("one", [60, 61]), last = reading("B", 70)
        #expect(await waiting.keep(old) == .inMemory)
        #expect(await waiting.keep(batch("two", [80, 81])) == .omitted)
        #expect(await waiting.keep(last) == .inMemory)
        #expect(waiting.takeLeftOut().count(.storeNotReady) == 2)
        var refused: [LiveWaiting.Reading] = []
        await waiting.drain(isKept: {
            let result = await waiting.keep(self.batch("three", [90, 91, 92]))
            #expect(result == .omitted)
            return false
        }) { refused += $0; return true }
        #expect(refused == [old, last])
        var log: [String] = []
        waiting.add(reading("C", 78)) { log += waiting.takeLeftOut().logLines("HR-strap") }
        #expect(log == ["HR-strap: left out 4 that came while the store could not take them (storeNotReady)"])
        var saved: [LiveWaiting.Reading] = []
        await waiting.drain(isKept: { true }) { saved += $0; return true }
        #expect(saved == [old, last] && waiting.isEmpty)
        #expect(waiting.takeLeftOut().total == 0)
    }

    @Test func oneByteShortDoesNotStartALineOrLetANewerReadingPass() async throws {
        defer { try? FileManager.default.removeItem(at: directory) }
        let rows = batch("one", [71, 72]), next = reading("B", 76)
        let waiting = LiveWaiting(directory: directory, byteLimit: try JSONEncoder().encode(rows).count, memoryLimit: 3)
        #expect(await waiting.keep(rows) == .inMemory)
        #expect(await waiting.keep(next) == .inMemory)
        #expect(LiveWaiting(directory: directory).isEmpty)
        var offered: [[LiveWaiting.Reading]] = []
        await waiting.drain(isKept: { true }) { offered.append($0); return true }
        #expect(offered == [[rows], [next]])
        #expect(waiting.takeLeftOut().total == 0)
    }

    @Test func fullMemoryCanFlushOlderRowsWhenTheDiskReturnsBeforeTheNextSave() async throws {
        defer { try? FileManager.default.removeItem(at: directory) }
        try Data().write(to: directory)
        let waiting = LiveWaiting(directory: directory, memoryLimit: 2)
        let rows = batch("one", [60, 61]), later = reading("B", 80)
        #expect(await waiting.keep(rows) == .inMemory)
        try FileManager.default.removeItem(at: directory)
        #expect(await waiting.keep(later) == .onDisk)
        #expect(waiting.takeLeftOut().total == 0)
        var offered: [[LiveWaiting.Reading]] = []
        await LiveWaiting(directory: directory).drain(isKept: { true }) { offered.append($0); return true }
        #expect(offered == [[rows], [later]])
    }

    @Test func diskRecoveryPersistsUnknownOwnerAndRefusedRowsForRestart() async throws {
        defer { try? FileManager.default.removeItem(at: directory) }
        // A regular file prevents the queue from creating its directory.
        try Data().write(to: directory)
        let waiting = LiveWaiting(directory: directory, memoryLimit: 4)
        let unknown = reading("A", 65), accepted = reading("B", 66), rows = batch("two", [71, 72])
        #expect(await waiting.keep(unknown) == .inMemory)
        #expect(await waiting.keep(accepted) == .inMemory)
        #expect(await waiting.keep(rows) == .inMemory)
        try FileManager.default.removeItem(at: directory)
        await waiting.drain(isKept: { true }) { run in
            if run.first?.strap == .link("A") { return nil }
            return run.first?.strap == .link("B")
        }
        let next = reading("C", 74)
        #expect(await waiting.keep(next) == .onDisk)
        #expect(waiting.takeLeftOut().total == 0)
        var runs: [[LiveWaiting.Reading]] = []
        await LiveWaiting(directory: directory).drain(isKept: { true }) { runs.append($0); return true }
        #expect(runs == [[unknown], [rows], [next]])
        #expect(LiveWaiting(directory: directory).isEmpty)
    }

    @Test func failedFileForceRetainsOnlyOneOfferOfTheUnconfirmedSuffix() async {
        defer { try? FileManager.default.removeItem(at: directory) }
        let fail = OSAllocatedUnfairLock(initialState: false)
        let waiting = LiveWaiting(directory: directory, clock: .fixed(instant: Date(timeIntervalSince1970: 123)),
                                  memoryLimit: 3, forceFile: { descriptor in
            if fail.withLock({ $0 }) { throw POSIXError(.EIO) }
            try GooseDisk.force(descriptor)
        })
        let first = reading("A", 60), refused = batch("two", [70, 71]), next = reading("A", 62)
        #expect(await waiting.keep(first) == .onDisk)
        fail.withLock { $0 = true }
        #expect(await waiting.keep(refused) == .inMemory)
        fail.withLock { $0 = false }
        #expect(await waiting.keep(next) == .onDisk)
        for durable in [false, true] {
            var seen: [LiveWaiting.Reading] = []
            await waiting.drain(isKept: { durable }) { seen += $0; return true }
            #expect(seen == [first, refused, next])
            #expect(waiting.isEmpty == durable)
        }
        #expect(waiting.takeLeftOut().total == 0)
    }

    /// The app is stopped while readings wait. They are there again, each under its own strap, and stay until they are taken.
    @Test func readingsOutliveTheAppAndKeepTheirStrap() async {
        defer { try? FileManager.default.removeItem(at: directory) }
        let first = LiveWaiting(directory: directory)
        first.add(reading("A", 60)); first.add(reading("A", 61)); first.add(reading("B", 90))

        let second = LiveWaiting(directory: directory)
        var seen: [LiveWaiting.Reading] = []
        // The store takes A. Whose B is, nobody knows yet.
        await second.drain(isKept: { true }) { run in
            guard run[0].strap == .link("A") else { return nil }
            seen += run
            return true
        }
        #expect(seen == [reading("A", 60), reading("A", 61)] && !second.isEmpty)
        var later: [LiveWaiting.Reading] = []
        let third = LiveWaiting(directory: directory)
        await third.drain(isKept: { true }) { later += $0; return true }
        #expect(later == [reading("B", 90)] && third.isEmpty)
    }

    /// The store took them, and a phone that dies now would lose them there. They stay here until it would not.
    @Test func nothingIsForgottenBeforeTheStoreHasItForGood() async {
        defer { try? FileManager.default.removeItem(at: directory) }
        let waiting = LiveWaiting(directory: directory)
        waiting.add(reading("A", 60)); waiting.add(reading("A", 61))
        await waiting.drain(isKept: { false }) { _ in true }
        var again: [LiveWaiting.Reading] = []
        await LiveWaiting(directory: directory).drain(isKept: { true }) { again += $0; return true }
        #expect(again == [reading("A", 60), reading("A", 61)] && waiting.isEmpty)
    }

    /// The strap's clock was set while its events waited. Those from before and from after are not read by one difference.
    @Test func aReadingKeepsHowFarTheClockWasOff() async {
        defer { try? FileManager.default.removeItem(at: directory) }
        var before = reading("A", 60), after = reading("A", 61)
        before.differenceSec = 7_200; after.differenceSec = 0
        // The two are handed over apart, so what the strap said about skin goes with each.
        after.contact = .init(contact: .supportedNotDetected, atMs: 60)
        let first = LiveWaiting(directory: directory)
        first.add(before); first.add(after)
        var runs: [[LiveWaiting.Reading]] = []
        await LiveWaiting(directory: directory).drain(isKept: { true }) { runs.append($0); return true }
        #expect(runs == [[before], [after]])
    }

    /// The store refuses what the strap sends live. It is on the disk when the save returns, also the last few, and the
    /// collector holds none of it. Refused rows are offered by themselves, so one the store never takes holds nothing else up.
    @Test func whatTheStoreRefusesIsKeptOnTheDisk() async throws {
        defer { try? FileManager.default.removeItem(at: directory) }
        let waiting = LiveWaiting(directory: directory)
        let writer = GooseStrapStoreWriter(store: try await WhoopStore.inMemory(), generation: .max, clockEpoch: { 0 },
                                           keepRefused: { rows, id, clock in
            let retention = await waiting.keep(.init(strap: .device(id), family: nil, atMs: 0, content: .rows(rows, clock)))
            #expect(retention == .onDisk)
        })
        let collector = Collector(store: writer, deviceId: "one")
        for second in [60, 61] {
            collector.ingestStandardHR(hr: second, rr: [], atRecvMs: Int64(second) * 1_000)
            await collector.flushStandardHR()
        }
        waiting.add(reading("one", 62))
        var runs: [[LiveWaiting.Reading]] = []
        await LiveWaiting(directory: directory).drain(isKept: { true }) { runs.append($0); return true }
        let bpm = runs.compactMap { run -> [Int]? in
            guard case .rows(let rows, .phoneReceipt)? = run.first?.content, run.count == 1, run[0].strap == .device("one") else { return nil }
            return rows.hr.map(\.bpm)
        }
        #expect(runs.count == 3 && bpm == [[60], [61]])
    }

    /// Only history keeps a sync going. The strap's events and its own text go on after the end, and a page would say "syncing".
    @Test func eventsAndDebugTextKeepNoSyncGoing() {
        func frame(_ type: UInt8, _ family: DeviceFamily) -> [UInt8] { [UInt8](repeating: 0, count: family == .whoop5 ? 8 : 4) + [type, 0] }
        for family in DeviceFamily.allCases {
            let going = (40...60).filter { WhoopOffloadCoordinator.isOfHistory(frame($0, family), isIntact: true, family: family) }
            #expect(going == [47, 49, 52, 56])
            #expect(WhoopOffloadCoordinator.isOfHistory(frame(48, family), isIntact: false, family: family))
        }
    }

    /// With two straps in the list, a reading of an unknown link goes to neither.
    @Test func aReadingIsNeverGivenToAnotherStrap() {
        func strap(_ id: String, _ link: String?) -> PairedDevice {
            PairedDevice(id: id, brand: "WHOOP", model: "WHOOP 4.0", nickname: nil, peripheralId: link, sourceKind: .historyBLE,
                         capabilities: [], status: id == "one" ? .active : .paired, addedAt: 1, lastSeenAt: 1)
        }
        let two = [strap("one", "A"), strap("two", "B")]
        #expect(WhoopOffloadCoordinator.owner(of: .link("b"), in: two, linked: nil) == "two")
        #expect(WhoopOffloadCoordinator.owner(of: .link("C"), in: two, linked: "C") == nil)
        #expect(WhoopOffloadCoordinator.owner(of: .link("C"), in: [strap("one", nil)], linked: "c") == "one")
        // Two straps were linked before the one entry took an address. Only the one that is linked now is it.
        #expect(WhoopOffloadCoordinator.owner(of: .link("D"), in: [strap("one", nil)], linked: "C") == nil)
    }
}
