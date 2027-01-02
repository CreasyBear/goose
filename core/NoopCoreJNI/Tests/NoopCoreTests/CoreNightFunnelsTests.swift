import Foundation
import WhoopProtocol
import WhoopStore
import XCTest
@testable import NoopCore

final class CoreNightFunnelsTests: XCTestCase {
    func testFunnelsUseOnlyTheRequestedNightAndOwnerAndRetainRawTransportCount() async throws {
        let path = FileManager.default.temporaryDirectory.appendingPathComponent("night-funnels-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: path, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: path) }
        XCTAssertEqual(ShadowSession.start(path: path.appendingPathComponent("core.sqlite").path, deviceId: "my-whoop"), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.0)
        let start = 1_700_000_000
        _ = try await store.insert(Streams(
            hr: [.init(ts: start, bpm: 60), .init(ts: start - 1, bpm: 70)],
            rr: [.init(ts: start, rrMs: 990, srcChannel: .whoop5Historical),
                 .init(ts: start + 1, rrMs: 1_010, srcChannel: .whoop5Realtime)],
            skinTemp: [.init(ts: start, raw: 3_400)]
        ), deviceId: "my-whoop")
        _ = try await store.insert(Streams(gravity: [.init(ts: start, x: 0, y: 0, z: 1)]), deviceId: "other")
        let answer = await CoreCall.run("diagnostics.nightFunnels", """
            {"deviceId":"my-whoop","start":\(start),"end":\(start + 3600),
             "anchorFrom":\(start - 86400),"anchorTo":\(start + 3600),"whoop5":true}
            """)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        XCTAssertEqual(json["gravity"] as? Int, 0)
        XCTAssertEqual(json["heartRate"] as? Int, 1)
        XCTAssertEqual(json["rr"] as? Int, 2)
        XCTAssertEqual(json["skin"] as? Int, 1)
        XCTAssertTrue(try XCTUnwrap(json["skinTemp"] as? String).contains("skin"))
        XCTAssertEqual(json["spo2Candidate"] as? String, "SpO₂ candidate @82 (5/MG): no in-band readings inside this night's span.")
    }
}
