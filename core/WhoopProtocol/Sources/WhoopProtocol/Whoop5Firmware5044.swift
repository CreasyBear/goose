/// A 36-byte WHOOP 5/MG Live Steps packet from the opt-in 0xA0 stream.
package struct Whoop5LiveSteps: Equatable, Sendable {
    package let packetCounter: UInt32
    package let unixTime: UInt32
    package let headerWord: UInt16
    package let stepCount: UInt16
    package let status: UInt8

    package static func decode(frame: [UInt8]) -> Self? {
        guard frame.count == 36, Int(frame[8]) == PuffinPacketType.liveSteps,
              verifyFrame(frame, family: .whoop5).ok else { return nil }
        return decodeVerified(frame: frame)
    }

    static func decodeVerified(frame: [UInt8]) -> Self {
        Self(packetCounter: u32le(frame, 10), unixTime: u32le(frame, 14),
             headerWord: UInt16(u16le(frame, 18)), stepCount: UInt16(u16le(frame, 20)), status: frame[22])
    }
}

/// The mapped header of the 188-byte v22 historical record. Its sensor bytes still go to the raw archive.
package struct Whoop5R22Header: Equatable, Sendable {
    package static let historicalVersion = 22
    package let recordIndex: UInt32
    package let unix: UInt32
    package let headWordC: UInt16
    package let rawSensorBlob: [UInt8]

    package static func decode(frame: [UInt8]) -> Self? {
        guard frame.count == 188, frame[8] == 47, Int(frame[9]) == historicalVersion,
              verifyFrame(frame, family: .whoop5).ok else { return nil }
        return Self(recordIndex: u32le(frame, 11), unix: u32le(frame, 15),
                    headWordC: UInt16(u16le(frame, 19)), rawSensorBlob: Array(frame[21..<184]))
    }
}

/// Optional fw 50.44 event header words. The declared body length is reported as observed on wire.
package struct Whoop5EventHeader: Equatable, Sendable {
    package let eventCounter: UInt16?
    package let eventBodyLen: UInt16?

    package static func decode(frame: [UInt8]) -> Self? {
        guard verifyFrame(frame, family: .whoop5).ok, frame[8] == 48 else { return nil }
        let limit = frame.count - 4
        return Self(eventCounter: limit >= 18 ? UInt16(u16le(frame, 16)) : nil,
                    eventBodyLen: limit >= 20 ? UInt16(u16le(frame, 18)) : nil)
    }
}

/// Event codes observed on fw 50.44 whose meanings remain unverified.
package enum Whoop5ObservedEvent: UInt8, CaseIterable, Sendable {
    case observed0x6E = 110
    case observed0x74 = 116
    case observed0x78 = 120
}
