import Foundation
import WhoopProtocol
import WhoopStore

/// Pure helper: correlate the strap's monotonic device clock to wall time.
/// REALTIME_DATA timestamps are a device monotonic epoch; the server/app maps them to
/// unix time using the (device, wall) pair captured at connect via GET_CLOCK + now.
/// No CoreBluetooth, no I/O — fully unit-testable.
public enum ClockCorrelation {
    /// What a sync can say about the strap's clock. Without `read` its records keep the time they say. Whether a sync
    /// waits while it is `notReadYet` is the phone's decision.
    public enum Reading: String, Codable, Sendable { case read, notReadYet, noAnswer }

    /// `timesAsked` counts every request on this connection, the one at connect too.
    public static func reading(_ ref: ClockRef?, timesAsked: Int) -> Reading {
        if ref?.source == .strapAnswer { return .read }
        return BackfillContinuation.asksForClock(isRead: false, timesAsked: timesAsked) ? .notReadYet : .noAnswer
    }

    /// The strap's clock from its answer to GET_CLOCK, on either family; nil when `frame` is damaged or no such answer.
    /// A WHOOP 5 or MG says SUCCESS (1) with a clock. While it says PENDING (2) the answer is still to come.
    public static func clockRef(from frame: [UInt8], family: DeviceFamily, wall: Int) -> ClockRef? {
        let parsed = parseFrame(frame, family: family)
        guard family == .whoop5 else { return clockRef(from: parsed, wall: wall) }
        // 8 packet type, 10 command, 11 our number coming back, 12 result, 13 to 16 the seconds, then the CRC.
        guard parsed.ok, frame.count >= 21, frame[8] == 36 || frame[8] == 38, frame[10] == 11, frame[12] == 1
        else { return nil }
        let device = frame[13..<17].reversed().reduce(0) { $0 << 8 | Int($1) }
        return ClockRef(device: device, wall: wall)
    }

    /// Build a `ClockRef` from a decoded GET_CLOCK COMMAND_RESPONSE frame and the wall
    /// time observed when the response arrived. Returns nil unless the frame is INTACT and carries a
    /// `clock` value.
    ///
    /// `ok` is the verifier's full verdict — header checksum, payload CRC32 and structural length
    /// together — so one condition now covers what the two-part check used to. The stake is why this
    /// gate is worth stating plainly: the anchor set here converts every live device timestamp into wall
    /// time, and until it is set the Collector and the Backfiller both hold their rows. An anchor taken
    /// from a damaged frame does not block persistence, it timestamps everything wrongly, which is worse
    /// — so an unverifiable frame leaves the anchor unset and the downstream storage blocked.
    ///
    /// The `crcOK` condition is kept for parse results that did not come from a fresh parse: a
    /// `ParsedFrame` decoded from a capture written before the verdict widened carries the old constant
    /// `ok: true` beside a false `crcOK`.
    public static func clockRef(from parsed: ParsedFrame, wall: Int) -> ClockRef? {
        guard parsed.ok, parsed.crcOK != false,
              let device = parsed.parsed["clock"]?.intValue else { return nil }
        // A WHOOP 4.0 may leave the result at 0 and give a clock all the same. These two say that there is none.
        if let result = parsed.parsed["result"]?.stringValue, ["PENDING(2)", "UNSUPPORTED(3)"].contains(result) {
            return nil
        }
        return ClockRef(device: device, wall: wall)
    }
}
