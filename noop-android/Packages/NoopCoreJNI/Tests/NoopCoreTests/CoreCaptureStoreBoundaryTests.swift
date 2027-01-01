import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
@testable import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

/// Focused synthetic regression coverage for `CoreCapture`, `CoreCall` WHOOP fold routes, `CoreStorePort`
/// device-registry delegation, and `CoreAnalysis.Background` pacing vs deferred-pass ownership — without
/// importing `GRDB` or accessing `WhoopStore.registryWriter`.
final class CoreCaptureStoreBoundaryTests: XCTestCase {

    private struct WireToken: Codable, Equatable {
        var id: UUID
        var timestamp: Int
        var recordRefs: [RecordRef]
    }

    private struct WireReply: Decodable {
        let error: String?
        let undoToken: WireToken?
        let undone: Bool?
        let updated: Bool?
        let deletedCount: Int?
        let recordRef: RecordRef?
        let meals: [String: RecordRef]?
        let recents: [CaptureRanker.Recent]?
    }

    private func withScratchDirectory<T>(_ body: (URL) async throws -> T) async throws -> T {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("noopcore-capture-boundary-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer {
            ShadowSession.stop()
            HostTimeZone.configure()
            try? FileManager.default.removeItem(at: dir)
        }
        return try await body(dir)
    }

    private func encodeArgs(_ dict: [String: Any]) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: dict), as: UTF8.self)
    }

    private func wire(_ value: some Encodable) throws -> Any {
        try JSONSerialization.jsonObject(with: JSONEncoder().encode(value))
    }

    func testCoreCaptureReadOnlyStoreAllowsReadsAndRefusesAllMutationsWithoutPartialWrites() async throws {
        try await withScratchDirectory { dir in
            HostTimeZone.configure(tzId: "UTC")
            let path = dir.appendingPathComponent("capture-ro-boundary.sqlite").path
            let owner = "my-whoop"
            let day = "2026-08-20"
            let instant = try XCTUnwrap(CaptureInstant(
                utcSeconds: CivilDate(iso: day)!.utcMidnightEpochSeconds + 8 * 3_600,
                tzOffsetMinutes: 0
            ))
            let mealItem = CaptureMealItem(
                name: "Synthetic Yogurt",
                foodId: "syn-yogurt",
                grams: 150,
                per100g: ["energy_kcal": 120, "protein_g": 10]
            )

            let rwStore = try await WhoopStore(path: path)
            let rwReader = StoreReader(store: rwStore, activeDeviceId: owner, registeredWhoopIds: [owner])
            let seededRaw = await CoreCapture.run(
                "capture.quickLog",
                json: try encodeArgs(["kind": "meal", "items": try wire([mealItem]), "at": try wire(instant)]),
                reader: rwReader
            )
            let seeded = try JSONDecoder().decode(WireReply.self, from: Data(seededRaw.utf8))
            let token = try XCTUnwrap(seeded.undoToken)
            let ref = try XCTUnwrap(token.recordRefs.first)
            let seqBefore = try await rwStore.sensorWriteSeq()

            let roStore = try WhoopStore.readOnly(path: path)
            defer { try? roStore.close() }
            let roReader = StoreReader(store: roStore, activeDeviceId: owner, registeredWhoopIds: [owner])

            // 1. Both read operations succeed on a read-only store and produce the exact same RecordRef handle.
            let handlesRaw = await CoreCapture.run(
                "capture.dayHandles",
                json: try encodeArgs(["day": day]),
                reader: roReader
            )
            let handles = try JSONDecoder().decode(WireReply.self, from: Data(handlesRaw.utf8))
            XCTAssertEqual(handles.meals?.values.first, ref)

            let suggestionsRaw = await CoreCapture.run(
                "capture.suggestions",
                json: try encodeArgs(["day": day, "hourOfDay": 8.0, "limit": 5]),
                reader: roReader
            )
            let suggestions = try JSONDecoder().decode(WireReply.self, from: Data(suggestionsRaw.utf8))
            XCTAssertNil(suggestions.error)
            XCTAssertEqual(suggestions.recents?.count, 1)

            // 2. All three write operations return `storeFailed` on a read-only store and leave disk unchanged.
            let roQuickRaw = await CoreCapture.run(
                "capture.quickLog",
                json: try encodeArgs(["kind": "meal", "items": try wire([mealItem]), "at": try wire(instant)]),
                reader: roReader
            )
            let roQuick = try JSONDecoder().decode(WireReply.self, from: Data(roQuickRaw.utf8))
            XCTAssertEqual(roQuick.error, "storeFailed")

            let roNudgeRaw = await CoreCapture.run(
                "capture.nudgeTime",
                json: try encodeArgs(["recordRef": try wire(ref), "deltaMinutes": 15]),
                reader: roReader
            )
            let roNudge = try JSONDecoder().decode(WireReply.self, from: Data(roNudgeRaw.utf8))
            XCTAssertEqual(roNudge.error, "storeFailed")

            let roUndoRaw = await CoreCapture.run(
                "capture.undo",
                json: try encodeArgs(["undoToken": try wire(token)]),
                reader: roReader
            )
            let roUndo = try JSONDecoder().decode(WireReply.self, from: Data(roUndoRaw.utf8))
            XCTAssertEqual(roUndo.error, "storeFailed")

            let seqAfter = try await rwStore.sensorWriteSeq()
            XCTAssertEqual(seqAfter, seqBefore)
            let remainingEntries = try await rwStore.foodLogEntries(from: day, to: day)
            XCTAssertEqual(remainingEntries.count, 1)
            let calories = try await rwStore.metricSeries(
                deviceId: WhoopStore.foodLogSourceId,
                key: "calories_in",
                from: day,
                to: day
            )
            XCTAssertEqual(calories.map(\.value), [180])
            try rwStore.close()
        }
    }

    @MainActor
    func testTypedWhoopFoldRoutesAndPacingEntryPreserveRegistryAndDeferredPassOwnership() async throws {
        try await withScratchDirectory { dir in
            let wasBackground = CoreAnalysis.Background.isBackground
            CoreAnalysis.Background.resetForTesting(background: true)
            defer { CoreAnalysis.Background.resetForTesting(background: wasBackground) }

            let path = dir.appendingPathComponent("fold-routes.sqlite").path
            XCTAssertEqual(ShadowSession.start(path: path, deviceId: "my-whoop"), 0)
            let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)

            // Seed a second WHOOP strap through `store.deviceRegistry` (zero `registryWriter` usage) and verify
            // `CoreCall` fold routes (`whoopMergeOffer`, `whoopMergeBind`, `whoopMergeStep`, `whoopTakeOver`).
            try store.deviceRegistry.add(PairedDevice(
                id: "whoop-extra-1",
                brand: "WHOOP",
                model: "WHOOP 5.0",
                nickname: "Extra strap",
                peripheralId: "PIN-EXTRA-1",
                sourceKind: .liveBLE,
                capabilities: [.hr],
                status: .paired,
                addedAt: 100,
                lastSeenAt: 200
            ))
            _ = try await store.insert(
                Streams(hr: [HRSample(ts: 5_000, bpm: 62)]),
                deviceId: "whoop-extra-1",
                clock: .strapClockRaw
            )

            let offerJSON = await CoreCall.run("device.whoopMergeOffer", "{}")
            let offer = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(offerJSON.utf8)) as? [String: Any])
            XCTAssertEqual(offer["needed"] as? Bool, true)

            let bindJSON = await CoreCall.run("device.whoopMergeBind", #"{"identityFrom":"whoop-extra-1"}"#)
            let bind = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(bindJSON.utf8)) as? [String: Any])
            XCTAssertEqual(bind["ok"] as? Bool, true)

            XCTAssertEqual(try store.deviceRegistry.all().first { $0.id == "my-whoop" }?.peripheralId, "PIN-EXTRA-1")
            // Even with room for 100 rows, the day revision and HR sample move in separate calls.
            try await assertWhoopFoldSteps(
                store: store, identityFrom: "whoop-extra-1", chunk: 100,
                canonical: [], sources: ["whoop-extra-1": [HRSample(ts: 5_000, bpm: 62)]]
            )
            let folded = try store.deviceRegistry.all()
            XCTAssertEqual(folded.map(\.id), ["my-whoop"])
            XCTAssertEqual(folded.first?.peripheralId, "PIN-EXTRA-1")
            XCTAssertEqual(folded.first?.status, .active)
            XCTAssertFalse(try store.deviceRegistry.whoopFoldOffer().needed)

            let takeOverJSON = await CoreCall.run(
                "device.whoopTakeOver",
                #"{"peripheralId":"PIN-NEXT-2","model":"WHOOP MG","makeActive":true}"#
            )
            let takeOver = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(takeOverJSON.utf8)) as? [String: Any])
            XCTAssertEqual(takeOver["took"] as? Bool, true)
            XCTAssertEqual(takeOver["retarget"] as? Bool, true)
            XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), "my-whoop")
            XCTAssertEqual(try store.deviceRegistry.all().first?.peripheralId, "PIN-NEXT-2")

            // Verify Wave 7 pacing entry (`setPacing`) toggles `isBackground` without draining the Android owed pass.
            let started = Date(timeIntervalSince1970: 1_800_000_000)
            CoreAnalysis.Background.passWillWork(now: started)
            var settings = CoreAnalysis.Settings.standard
            settings.afterOffload = true
            let profile = CoreAnalysis.Profile(age: 35, sex: "", weightKg: 72, heightCm: 176, hrMaxOverride: 0)
            let deferredReq = AnalysisRuns.Request(profile: profile, settings: settings, deviceId: "my-whoop", days: 7)
            XCTAssertFalse(CoreAnalysis.Background.admit(deferredReq, now: started.addingTimeInterval(30)))

            CoreAnalysis.Background.setPacing(background: false)
            XCTAssertFalse(CoreAnalysis.Background.isBackground)
            CoreAnalysis.Background.setPacing(background: true)
            XCTAssertTrue(CoreAnalysis.Background.isBackground)

            let drained = try XCTUnwrap(CoreAnalysis.Background.set(background: false))
            XCTAssertEqual(drained.deviceId, "my-whoop")
            XCTAssertEqual(drained.days, 7)
            XCTAssertNil(CoreAnalysis.Background.set(background: false))
        }
    }
}
