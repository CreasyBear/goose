import Foundation
import WhoopProtocol
import WhoopStore
import XCTest
@testable import NoopCore

final class CoreHydratedHrRangeTests: XCTestCase {
    func testNightBatchPreservesWindowOrderAndSkipsBetweenNightSamples() async throws {
        let store = try await WhoopStore.inMemory()
        _ = try await store.insert(Streams(hr: [
            .init(ts: 100, bpm: 67), .init(ts: 500, bpm: 180), .init(ts: 900, bpm: 58),
        ]), deviceId: "strap", clock: .strapClockRaw)
        let json = await CoreHydratedStore.run("store.hrBucketsForNights", args: [
            "deviceId": "strap", "windows": [[900, 950], [100, 150], [200, 300]], "bucketSeconds": 100,
        ], store: store)
        let response = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
        let nights = try XCTUnwrap(response["nights"] as? [[[Double]]])
        XCTAssertEqual(nights, [[[900, 58, 58, 58]], [[100, 67, 67, 67]], []])
    }
}
