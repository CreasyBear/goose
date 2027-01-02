import XCTest
import WhoopProtocol

final class LeftOutTests: XCTestCase {
    /// A start that claims 65,539 bytes was thrown away without a trace, while one that claims too few was counted.
    func testALengthNoFrameHasIsCountedWhicheverWayItIsWrong() {
        let valid = frameFromPayload([0x09], type: 40)
        let reassembler = Reassembler()
        XCTAssertEqual(reassembler.feed([0xAA, 0xFF, 0xFF, 0x00] + valid), [valid])
        XCTAssertEqual(reassembler.leftOut.count(.badLength), 1)
        let before = reassembler.leftOut
        XCTAssertEqual(reassembler.feed([0xAA, 0x01, 0x00, 0x00] + valid), [valid])
        XCTAssertEqual(reassembler.leftOut.growth(since: before).count(.badLength), 1)
    }

    /// One lost piece can leave a start with a bad header, a length that is none and a rest without a start. That is one place.
    func testEachPlaceWhereSomethingGotLostIsCountedOnceWhateverWasDroppedThere() {
        let frame = frameFromPayload([1, 2, 3, 4], type: 47)
        func places(_ pieces: [[UInt8]]) -> Int {
            let reassembler = Reassembler()
            for piece in pieces { _ = reassembler.feed(piece) }
            return reassembler.leftOut.count(.badLength)
        }
        XCTAssertEqual(places([frame, frame]), 0)
        XCTAssertEqual(places([[0xAA, 0x64, 0x00, 0x00] + frame]), 1, "a header that is none")
        XCTAssertEqual(places([frame + [7] + frame]), 1, "a rest")
        XCTAssertEqual(places([frame, [7], [0xAA, 0xFF, 0xFF, 0x00, 8], [0xAA, 0x01, 0x00, 0x00], frame]), 1)
        XCTAssertEqual(places([[7], frame, [7], frame, [7]]), 3)
    }

    /// The live reader threw these away in silence.
    func testTheLiveReaderNamesABrokenFrameAndAReadingWithoutATime() {
        var broken = frameFromPayload([1, 2, 3, 4, 5, 6], type: 40)
        broken[broken.count - 1] ^= 0xFF
        let cut = frameFromPayload([1], type: 40)            // whole, and too short to hold its time
        let streams = extractStreams([broken, cut].map { parseFrame($0) }, deviceClockRef: 0, wallClockRef: 0)
        XCTAssertEqual(streams.leftOutFrames, [LeftOutFrame(index: 0, reason: .failedCheck),
                                               LeftOutFrame(index: 1, reason: .noTime)])
    }
}
