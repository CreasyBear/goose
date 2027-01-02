import Foundation
import WhoopProtocol

public enum TimestampSource: String, CaseIterable, Codable, Sendable {
    case phoneReceipt        = "phone-receipt"
    case strapClockCorrected = "strap-clock-corrected"
    case strapClockRaw       = "strap-clock-raw"
    case imported            = "imported"
    case unknownLegacy       = "unknown-legacy"
}

public enum WriteClock: String, CaseIterable, Codable, Sendable {
    case phoneReceipt        = "phone-receipt"
    case strapClockCorrected = "strap-clock-corrected"
    case strapClockRaw       = "strap-clock-raw"
    case imported            = "imported"

    public var source: TimestampSource {
        switch self {
        case .phoneReceipt:        return .phoneReceipt
        case .strapClockCorrected: return .strapClockCorrected
        case .strapClockRaw:       return .strapClockRaw
        case .imported:            return .imported
        }
    }
}

public enum WriteClockError: Error, Equatable, Sendable {
    case missingReceiveTime
    case invalidReceiveTime(Int64)
}

extension WriteClock {
    func wireTag(clockAdjusted: Bool) -> String {
        self == .strapClockRaw && clockAdjusted ? Self.strapClockCorrected.rawValue : rawValue
    }

    func validateReceiveTimes(hr: [HRSample], rr: [RRInterval]) throws {
        switch self {
        case .phoneReceipt:
            for s in hr {
                guard let ms = s.recvMs else { throw WriteClockError.missingReceiveTime }
                guard ms > 0 else { throw WriteClockError.invalidReceiveTime(ms) }
            }
            for r in rr {
                guard let ms = r.recvMs else { throw WriteClockError.missingReceiveTime }
                guard ms > 0 else { throw WriteClockError.invalidReceiveTime(ms) }
            }
        case .strapClockCorrected, .strapClockRaw, .imported:
            for s in hr {
                if let ms = s.recvMs, ms <= 0 { throw WriteClockError.invalidReceiveTime(ms) }
            }
            for r in rr {
                if let ms = r.recvMs, ms <= 0 { throw WriteClockError.invalidReceiveTime(ms) }
            }
        }
    }
}
