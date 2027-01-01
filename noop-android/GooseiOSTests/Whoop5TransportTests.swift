import CoreBluetooth
import WhoopProtocol
import XCTest
@testable import GooseiOS

final class Whoop5TransportTests: XCTestCase {
    func testInterleavedNotificationsReachTheirOwnReassemblers() {
        let data = CBUUID(string: "fd4b0005-cce1-4033-93ce-002d5875f58a")
        let events = CBUUID(string: "fd4b0004-cce1-4033-93ce-002d5875f58a")
        let history = puffinCommandFrame(cmd: 0, seq: 18, payload: Array(repeating: 0x55, count: 109), type: 0x2F)
        let event = puffinCommandFrame(cmd: 3, seq: 7, payload: Array(repeating: 0, count: 21), type: 0x30)
        let notifications = [(data, Array(history.prefix(64))), (events, event), (data, Array(history.dropFirst(64)))]
        let shared = Reassembler(family: .whoop5)
        let spliced = notifications.flatMap { shared.feed($0.1) }
        XCTAssertTrue(spliced.contains { !verifyFrame($0, family: .whoop5).ok })
        XCTAssertFalse(spliced.contains(event))

        var reassemblers: [CBUUID: Reassembler] = [:]
        let isolated = notifications.flatMap { characteristic, fragment in
            BLEManager.reassemble(fragment, characteristic: characteristic, family: .whoop5, using: &reassemblers)
        }
        XCTAssertEqual(isolated, [event, history])
        XCTAssertEqual(isolated.map { parseFrame($0, family: .whoop5).typeName }, ["EVENT", "HISTORICAL_DATA"])
        XCTAssertTrue(isolated.allSatisfy { verifyFrame($0, family: .whoop5).ok })
    }

    @MainActor
    func testHelloIdentityProbeReceivesEntire128ByteReplyBody() throws {
        var body = [UInt8](repeating: 0, count: 111)
        body[0] = 3
        body.replaceSubrange(14..<24, with: "5AMFAKE123".utf8)
        body.replaceSubrange(91..<98, with: [50, 44, 1, 0x34, 0x12, 0, 0])
        let frame = puffinCommandFrame(cmd: 0x91, seq: 7, payload: [1, 1] + body, type: 0x26)
        XCTAssertEqual(frame.count, 128)
        XCTAssertTrue(verifyFrame(frame, family: .whoop5).ok)
        let payload = try XCTUnwrap(FrameRouter.commandResponsePayload(in: frame, family: .whoop5))
        XCTAssertEqual(payload, body)
        XCTAssertTrue(HelloIdentityProbe.report(payload: payload, knownNameOffset: 14).contains("off=14 len=10 alnum"))

        let previousFirmware = UserDefaults.standard.object(forKey: "noop.lastFirmware")
        defer { UserDefaults.standard.set(previousFirmware, forKey: "noop.lastFirmware") }
        let state = LiveState()
        let router = FrameRouter(state: state)
        router.family = .whoop5
        router.handle(frame: frame)
        XCTAssertEqual(state.strapFirmware, "50.44.1.4660")
    }

    /// The strap came off and went back on, both live. A sync then brings the first of the two again.
    @MainActor
    func testAWristEventFromTheHistoryDoesNotUndoANewerOne() {
        let state = LiveState(), router = FrameRouter(state: state), at = 1_800_000_000
        router.family = .whoop5
        router.strapClockNow = { at + 20 }
        func wrist(on: Bool, _ ts: Int) -> [UInt8] {
            let time = (0..<4).map { UInt8((ts >> ($0 * 8)) & 0xFF) }
            return puffinCommandFrame(cmd: on ? 9 : 10, seq: 1, payload: [0] + time + [0, 0, 0, 0], type: 0x30)
        }
        router.handle(frame: wrist(on: false, at))
        XCTAssertFalse(state.worn)
        router.handle(frame: wrist(on: true, at + 10))
        router.dispatchLiveGestureIfFresh(frame: wrist(on: false, at), now: at + 20)
        XCTAssertTrue(state.worn)
        router.dispatchLiveGestureIfFresh(frame: wrist(on: false, at + 15), now: at + 20)
        XCTAssertFalse(state.worn)
    }

    func testRestoreSelectsPinnedPeripheralAndConsumesItOnlyWhenPoweredOn() {
        let first = UUID()
        let preferred = UUID()
        XCTAssertEqual(BLEManager.restoredPeripheralIndex([first, preferred], preferred: preferred), 1)
        XCTAssertEqual(BLEManager.restoredPeripheralIndex([first, preferred], preferred: nil), 0)
        XCTAssertNil(BLEManager.restoredPeripheralIndex([first], preferred: preferred))

        var pending: UUID? = preferred
        XCTAssertNil(BLEManager.takeRestoredPeripheral(&pending, centralState: .resetting))
        XCTAssertEqual(pending, preferred)
        XCTAssertEqual(BLEManager.takeRestoredPeripheral(&pending, centralState: .poweredOn), preferred)
        XCTAssertNil(BLEManager.takeRestoredPeripheral(&pending, centralState: .poweredOn))
    }

    func testEarlyRestoredHelloWaitsForCommandCharacteristic() {
        for type: UInt8 in [0x24, 0x26] {
            let hello = puffinCommandFrame(cmd: 0x91, seq: 1, type: type)
            XCTAssertFalse(BLEManager.shouldRouteWhoop5Notification(hello, commandReady: false))
            XCTAssertTrue(BLEManager.shouldRouteWhoop5Notification(hello, commandReady: true))
        }
        let event = puffinCommandFrame(cmd: 3, seq: 1, type: 0x30)
        XCTAssertTrue(BLEManager.shouldRouteWhoop5Notification(event, commandReady: false))
    }

    func testWhoop5BuzzAvoidsAlarmSlotAndClockCarriesFraction() {
        XCTAssertFalse(BLEManager.oneShotBuzzUsesAlarm(family: .whoop5))
        XCTAssertTrue(BLEManager.oneShotBuzzUsesAlarm(family: .whoop4))
        XCTAssertEqual(BLEManager.whoop5SetClockPayload(epochMs: 0x12345678 * 1000 + 500),
                       [0x78, 0x56, 0x34, 0x12, 0, 0x40, 0, 0])
    }
}
