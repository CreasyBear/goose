import XCTest
@testable import WhoopProtocol

/// Records that a strap has really sent. Where one says "no skin" and none was ever captured, its byte is changed and its
/// checksum made to fit.
final class SkinContactTests: XCTestCase {
    /// WHOOP 4.0, layout v24: heart rate 109, beats of 555 and 564 ms, byte 55 is 64.
    static let worn4 = "aa6400a12f18054c1c0a023ed0266a5037805418016d022b0234020000000000006b07ff0085593c1f65cebed7b3e63eb85a5f3f000080401f65cebed7b3e63eb85a5f3f500264025d03640229014009010c020c00000000000f0001c4020000000000008fdeb278"
    /// WHOOP MG, layout v18: heart rate 102, beats of 602 and 613 ms, baselines 101 and 111.
    static let wornMG = "aa01740001003fb12f1280733d8401b69f266a66460066025a0265020000000000007b0a8d656463ff0012163cf6a439bf2924fd3ed763fe3e3200aa000000000000000000f7000901f10b0007010c020c00000000000000000000000000000000000000000000000100656f1e1e0000009d61a7c00000003e862817"
    /// The same strap off the wrist: no heart rate, no beat, both baselines 0.
    static let tableMG = "aa01740001003fb12f12803a3d84018889266a3d0a00000000000000000000000000000000000000000064c33b52b47d3fe1ba1dbda470ecbd000064000000000000000000e500e200c708000c010c020c0000000000000000000000000000000000000000000000010000008080000000000000000000009ffafe6c"

    static func bytes(_ hex: String) -> [UInt8] {
        let digits = Array(hex)
        return stride(from: 0, to: digits.count, by: 2).map { UInt8(String(digits[$0...($0 + 1)]), radix: 16)! }
    }

    /// `hex` with other bytes at some places. The body starts at 4 in a WHOOP 4.0 frame and at 8 in an MG's.
    static func frame(_ hex: String, _ family: DeviceFamily, changing: [Int: UInt8] = [:]) -> [UInt8] {
        var frame = bytes(hex)
        for (place, byte) in changing { frame[place] = byte }
        let sum = crc32(Array(frame[(family == .whoop4 ? 4 : 8)..<(frame.count - 4)]))
        frame.replaceSubrange((frame.count - 4)..., with: (0..<4).map { UInt8(truncatingIfNeeded: sum >> (8 * UInt32($0))) })
        return frame
    }

    private func contact(_ hex: String, _ family: DeviceFamily, changing: [Int: UInt8] = [:]) -> SkinContact {
        let parsed = parseFrame(Self.frame(hex, family, changing: changing), family: family)
        XCTAssertTrue(parsed.ok)
        return SkinContact(record: parsed.parsed)
    }

    func testWhatEachRecordSays() {
        XCTAssertEqual(contact(Self.worn4, .whoop4), .present)
        XCTAssertEqual(contact(Self.worn4, .whoop4, changing: [55: 0]), .absent)
        XCTAssertEqual(contact(Self.worn4, .whoop4, changing: [5: 12, 55: 0]), .absent, "v12 has the layout of v24")
        XCTAssertEqual(contact(Self.worn4, .whoop4, changing: [5: 99, 55: 0]), .unknown,
                       "a layout nobody has mapped is read as v24, and nobody knows what its byte 55 is")
        XCTAssertEqual(contact(Self.wornMG, .whoop5), .present)
        XCTAssertEqual(contact(Self.tableMG, .whoop5), .absent)
        XCTAssertEqual(contact(Self.wornMG, .whoop5, changing: [106: 0]), .unknown, "one baseline alone says nothing")
    }

    func testWhatTheStandardServiceSays() {
        XCTAssertEqual(SkinContact(StandardHRContact.fromMeasurementFlags(0x14)), .absent)
        XCTAssertEqual(SkinContact(StandardHRContact.fromMeasurementFlags(0x16)), .present)
        XCTAssertEqual(SkinContact(StandardHRContact.fromMeasurementFlags(0x10)), .unknown)
        XCTAssertEqual(SkinContact(nil as StandardHRContact?), .unknown)
    }

    private func rows(_ frames: [[UInt8]], _ family: DeviceFamily) -> Streams {
        extractHistoricalStreams(frames.map { parseFrame($0, family: family) }, deviceClockRef: 0, wallClockRef: 0, family: family)
    }

    /// The numbers of a record from a table are left out. What the strap measured besides them stays.
    func testHistoryFromATableHasNoHeartRateAndNoBeat() {
        let whoop4 = [Self.bytes(Self.worn4), Self.frame(Self.worn4, .whoop4, changing: [11: 0x3f, 55: 0])]
        let mg = [Self.bytes(Self.wornMG), Self.frame(Self.wornMG, .whoop5, changing: [15: 0xc0, 106: 0, 107: 0])]
        for (name, streams, bpm) in [("WHOOP 4.0", rows(whoop4, .whoop4), 109), ("MG", rows(mg, .whoop5), 102)] {
            XCTAssertEqual(streams.hr.map(\.bpm), [bpm], name)
            XCTAssertEqual(streams.rr.count, 2, name)
            XCTAssertEqual(streams.gravity.count, 2, name)
            XCTAssertEqual(streams.heartRatesWithoutSkin, 1, name)
        }
        let real = rows([Self.bytes(Self.tableMG)], .whoop5)
        XCTAssertEqual(real.gravity.count, 1)
        XCTAssertEqual(real.heartRatesWithoutSkin, 0, "a real one names no heart rate")
    }

    /// The strap's own live frames say nothing about contact, so they are told.
    func testALiveFrameThatCameWithoutSkinHasNoHeartRate() {
        let first = "aa1800ff28020f3de10100003c0000000000000000000000b7e67942"
        let second = "aa1800ff2802103de10100003b000000000000000000000048f73dee"
        var clock = LiveClock()
        let streams = extractStreams([first, second].map { parseFrame(Self.bytes($0)) }, receivedAt: [1_000_000, 1_000_001],
                                     clock: &clock, family: .whoop4, withoutSkin: [0])
        XCTAssertEqual(streams.hr, [HRSample(ts: 1_000_001, bpm: 59)])
        XCTAssertTrue(streams.leftOutFrames.isEmpty)
    }

    func testOnlyAReadingWithoutSkinHasNoHeart() {
        XCTAssertFalse(SkinContact.absent.hasHeart)
        XCTAssertTrue(SkinContact.present.hasHeart)
        XCTAssertTrue(SkinContact.unknown.hasHeart, "a strap that cannot tell is believed")
    }
}
