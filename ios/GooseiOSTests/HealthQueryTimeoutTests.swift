import os
import XCTest
@testable import GooseiOS

@MainActor
final class HealthQueryTimeoutTests: XCTestCase {
    func testFirstCallbackWinsWithoutStoppingTheQuery() async throws {
        let stopped = OSAllocatedUnfairLock(initialState: false)
        let answer: Int = try await withBoundedTimeout(.seconds(1)) { finish in
            finish(.success(42))
            finish(.success(0))
            return { stopped.withLock { $0 = true } }
        }
        XCTAssertEqual(answer, 42)
        XCTAssertFalse(stopped.withLock { $0 })
    }

    func testTimeoutStopsTheQueryOnceAndIgnoresLateCallbacks() async {
        let exited = expectation(description: "query returned without a callback")
        let query = Task { @MainActor in
            defer { exited.fulfill() }
            let stops = OSAllocatedUnfairLock(initialState: 0)
            var callback: (@Sendable (Result<Int, Error>) -> Void)?
            do {
                let _: Int = try await withBoundedTimeout(.milliseconds(10)) { finish in
                    callback = finish
                    return {
                        stops.withLock { $0 += 1 }
                        finish(.success(42)) // A callback racing with stop must not win.
                    }
                }
                XCTFail("the query must throw on timeout")
            } catch HealthQueryError.timedOut {
                XCTAssertEqual(stops.withLock { $0 }, 1)
                callback?(.success(99)) // Nor can a callback after the caller has already returned.
            } catch {
                XCTFail("unexpected error: \(error)")
            }
        }
        await fulfillment(of: [exited], timeout: 1)
        query.cancel()
    }
}
