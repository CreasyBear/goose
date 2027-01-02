import XCTest
@testable import NoopCore
import WhoopProtocol
import WhoopStore

/// Both bridge fixtures write distinct HR seconds on UTC day zero. Each source also has one
/// analysisInputRevision row for that day, even when the canonical day already exists.
func assertWhoopFoldSteps(store: WhoopStore, identityFrom: String, chunk: Int,
                          canonical: [HRSample], sources: [String: [HRSample]]) async throws {
    struct Step: Decodable {
        let moved: Int
        let done: Bool
    }
    func next(_ args: String) async throws -> Step {
        let raw = await CoreCall.run("device.whoopMergeStep", args)
        return try JSONDecoder().decode(Step.self, from: Data(raw.utf8))
    }
    func readings(_ id: String) async throws -> [HRSample] {
        try await store.hrSamples(deviceId: id, from: 0, to: 86_399, limit: 100)
    }
    func revision(_ id: String) async throws -> AnalysisInputRevision {
        try await store.analysisInputRevision(deviceId: id, from: 0, to: 86_399)
    }

    let original = try await readings("my-whoop")
    XCTAssertEqual(original, canonical)
    let before = try await revision("my-whoop")
    XCTAssertEqual(before.inputRevision == 0, canonical.isEmpty)
    var revisions: [String: Int] = [:]
    for (id, expected) in sources {
        let samples = try await readings(id)
        XCTAssertEqual(samples, expected, id)
        let stamp = try await revision(id)
        XCTAssertGreaterThan(stamp.inputRevision, 0, id)
        revisions[id] = stamp.inputRevision
    }

    let sourceSamples = sources.values.flatMap { $0 }
    let expected = (canonical + sourceSamples).sorted { $0.ts < $1.ts }
    let expectedMoves = sourceSamples.count + revisions.count
    // A pre-existing canonical day wins a clash. With an empty target the sole source day moves intact.
    let keeperRevision = try XCTUnwrap(revisions[identityFrom])
    let expectedRevision = canonical.isEmpty ? keeperRevision : before.inputRevision
    let args = #"{"identityFrom":"\#(identityFrom)","chunk":\#(chunk)}"#
    var pending = sources
    var moved = 0
    // Every nonempty chunk yields. Allow at most one call per source row plus the retirement pass.
    for _ in 0...expectedMoves {
        let step = try await next(args)
        if step.done {
            XCTAssertEqual(step.moved, 0)
        } else {
            XCTAssertTrue((1...chunk).contains(step.moved))
        }
        moved += step.moved

        // Exactly one table on one source should lose rows per chunk, including day-key clashes.
        let merged = try await readings("my-whoop")
        var all = merged
        var changes: [Int] = []
        for (id, previous) in pending {
            let samples = try await readings(id)
            let stamp = try await revision(id)
            all += samples
            if samples != previous {
                XCTAssertTrue(samples.allSatisfy(previous.contains), id)
                changes.append(previous.count - samples.count)
                pending[id] = samples
            }
            if stamp.inputRevision == 0 {
                if revisions.removeValue(forKey: id) != nil { changes.append(1) }
            } else {
                XCTAssertEqual(stamp.inputRevision, revisions[id], id)
            }
            if step.done {
                XCTAssertTrue(samples.isEmpty, id)
                XCTAssertEqual(stamp.inputRevision, 0, id)
            }
        }
        XCTAssertEqual(all.sorted { $0.ts < $1.ts }, expected)
        XCTAssertEqual(changes, step.done ? [] : [step.moved])
        if step.done {
            XCTAssertEqual(moved, expectedMoves)
            XCTAssertEqual(merged, expected)
            let after = try await revision("my-whoop")
            XCTAssertEqual(after.inputRevision, expectedRevision)
            XCTAssertGreaterThan(after.deviceRevision, before.deviceRevision)

            // Re-enter without the retired identity. No samples or revisions should change.
            let again = try await next(#"{"chunk":\#(chunk)}"#)
            XCTAssertTrue(again.done)
            XCTAssertEqual(again.moved, 0)
            let replayed = try await readings("my-whoop")
            let unchanged = try await revision("my-whoop")
            XCTAssertEqual(replayed, expected)
            XCTAssertEqual(unchanged, after)
            return
        }
    }
    XCTFail("WHOOP fold did not finish within \(expectedMoves + 1) steps")
}

/// One WHOOP entry on Android: the Devices screen there asks the core for the offer, binds the keeper's
/// strap and then runs the fold a chunk at a time over this bridge, because a progress closure cannot
/// cross it. The loop must end with every reading under the one WHOOP id, nothing deleted, and a second
/// run must have nothing left to do.
final class CoreWhoopMergeTests: XCTestCase {
    private let oldStrap = "whoop-AA11"
    private let newStrap = "whoop-BB22"

    private func startSession() async throws -> WhoopStore {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("merge-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        addTeardownBlock {
            ShadowSession.stop()
            try? FileManager.default.removeItem(at: dir)
        }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("core.sqlite").path,
                                           deviceId: "my-whoop"), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.0)
        let registry = store.deviceRegistry
        try registry.add(PairedDevice(id: oldStrap, brand: "WHOOP", model: "5.0 MG", nickname: "Old strap",
                                      peripheralId: "AA:11", sourceKind: .liveBLE, capabilities: [.hr],
                                      status: .paired, addedAt: 100, lastSeenAt: 200))
        // The seeded entry is active on a fresh store; promoting `oldStrap` demotes `my-whoop` to `paired`
        // so `oldStrap` is the single active strap (invariant I1).
        try registry.setActive(oldStrap)
        try registry.touchLastSeen(oldStrap, at: 200)
        try registry.add(PairedDevice(id: newStrap, brand: "WHOOP", model: "MG", nickname: "New strap",
                                      peripheralId: "BB:22", sourceKind: .liveBLE, capabilities: [.hr],
                                      status: .paired, addedAt: 300, lastSeenAt: 300))
        try await store.insert(Streams(hr: [HRSample(ts: 1, bpm: 61)]), deviceId: "my-whoop", clock: .strapClockRaw)
        try await store.insert(Streams(hr: [2, 3, 4].map { HRSample(ts: $0, bpm: 60 + $0) }),
                               deviceId: oldStrap, clock: .strapClockRaw)
        try await store.insert(Streams(hr: [5, 6, 7].map { HRSample(ts: $0, bpm: 60 + $0) }),
                               deviceId: newStrap, clock: .strapClockRaw)
        return store
    }

    private func answer(_ op: String, _ json: String = "{}") async throws -> [String: Any] {
        let raw = await CoreCall.run(op, json)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
                             "\(op) answered \(raw)")
    }

    func testMergeStepsMoveEveryReadingOntoTheOneWhoopAndDeleteNothing() async throws {
        let store = try await startSession()

        let offer = try await answer("device.whoopMergeOffer")
        XCTAssertEqual(offer["needed"] as? Bool, true)
        XCTAssertEqual(offer["keeperId"] as? String, oldStrap)      // the active strap stays connected
        XCTAssertEqual(offer["keeperName"] as? String, "Old strap")
        let identity = try XCTUnwrap(offer["identityFrom"] as? String)
        XCTAssertEqual(identity, oldStrap)

        let bound = try await answer("device.whoopMergeBind", #"{"identityFrom":"\#(identity)"}"#)
        XCTAssertEqual(bound["ok"] as? Bool, true)
        // Bound before anything moved: the live strap already records under the surviving id.
        XCTAssertEqual(try store.deviceRegistry.all().first { $0.id == "my-whoop" }?.peripheralId, "AA:11")
        XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), "my-whoop")
        // Each extra strap contributes three HR rows and one day revision. The canonical pair stays put.
        try await assertWhoopFoldSteps(
            store: store, identityFrom: identity, chunk: 2,
            canonical: [HRSample(ts: 1, bpm: 61)],
            sources: [
                oldStrap: [HRSample(ts: 2, bpm: 62), HRSample(ts: 3, bpm: 63), HRSample(ts: 4, bpm: 64)],
                newStrap: [HRSample(ts: 5, bpm: 65), HRSample(ts: 6, bpm: 66), HRSample(ts: 7, bpm: 67)]
            ]
        )
        XCTAssertFalse(try store.deviceRegistry.whoopFoldOffer().needed)
        XCTAssertEqual(try store.deviceRegistry.all().map(\.id), ["my-whoop"])

        let settled = try await answer("device.whoopMergeOffer")
        XCTAssertEqual(settled["needed"] as? Bool, false)
        let keeper = try XCTUnwrap(store.deviceRegistry.all().first)
        XCTAssertEqual(keeper.id, "my-whoop")
        XCTAssertEqual(keeper.status, .active)
        XCTAssertEqual(keeper.peripheralId, "AA:11")
        XCTAssertEqual(keeper.model, "5.0 MG")
    }

    func testTakeOverPointsTheOneWhoopAtTheReplacingStrap() async throws {
        let store = try await startSession()
        let took = try await answer("device.whoopTakeOver",
                                    #"{"peripheralId":"CC:33","model":"4.0","nickname":"Spare","makeActive":true}"#)
        XCTAssertEqual(took["took"] as? Bool, true)
        XCTAssertEqual(took["retarget"] as? Bool, false)            // another row was active, so the id changes
        let canonical = try XCTUnwrap(store.deviceRegistry.all()
            .first { $0.id == WhoopRowFold.canonicalId })
        XCTAssertEqual(canonical.peripheralId, "CC:33")
        XCTAssertEqual(canonical.model, "4.0")
        XCTAssertEqual(canonical.nickname, "Spare")
        XCTAssertEqual(canonical.status, .active)

        // The same entry, another strap: nothing to activate, only the live link to re-point.
        let again = try await answer("device.whoopTakeOver",
                                     #"{"peripheralId":"DD:44","model":"4.0","makeActive":true}"#)
        XCTAssertEqual(again["retarget"] as? Bool, true)

        let refused = try await answer("device.whoopTakeOver", #"{"model":"4.0"}"#)
        XCTAssertEqual(refused["error"] as? String, "invalid")
    }
}
