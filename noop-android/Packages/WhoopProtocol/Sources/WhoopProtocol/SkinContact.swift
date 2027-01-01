/// Whether the strap felt skin when it took a reading, and what its numbers are worth then. The one rule for both phones,
/// for live readings and for history, and for every score and chart: **without skin there is no heart rate and no beat.** A
/// strap on a table still measures something. It is the light of the table.
///
/// | Reading | What says it |
/// | --- | --- |
/// | The standard heart-rate service (0x2A37), of any strap | Flag bit 2: the strap can tell. Bit 1: it feels skin |
/// | WHOOP 4.0 history, layouts v24 and v12 | Byte 55: 0 is no skin |
/// | WHOOP MG history, layout v18 | Bytes 106 and 107, the two optical baselines: no skin when both are 0 |
/// | Everything else: the strap's own live frames, v5, v7, v9, v16, v25, v26 | Nothing |
///
/// Byte 81 of v18 has two bits that were named `onwrist`. They are 0 in the real records from a wrist and in the one from
/// a table, so they say nothing.
public enum SkinContact: Equatable, Sendable {
    case absent
    case present
    /// The reading does not say. It is believed.
    case unknown

    public init(_ said: StandardHRContact?) {
        switch said {
        case .supportedNotDetected: self = .absent
        case .supportedDetected: self = .present
        case .unsupported, nil: self = .unknown
        }
    }

    /// The optical baselines of a v18 record. One that is 0 alone, or missing, says nothing.
    public init(opticalBaselines a: Int?, _ b: Int?) {
        switch (a, b) {
        case (0, 0): self = .absent
        case let (a?, b?) where a > 0 && b > 0: self = .present
        default: self = .unknown
        }
    }

    public init(_ sample: V18AuxSample) {
        self.init(opticalBaselines: sample.opticalBaselineA, sample.opticalBaselineB)
    }

    /// A record of the strap's history, by the names the decoder gives. A WHOOP 4.0 layout that nobody has mapped is read
    /// as v24 when that fits, and nobody knows what its byte 55 is. So the layout is asked first.
    public init(record: [String: ParsedValue]) {
        switch record["hist_version"]?.intValue {
        case 12, 24:
            self = record["skin_contact"]?.intValue.map { $0 == 0 ? SkinContact.absent : .present } ?? .unknown
        case 18:
            self.init(opticalBaselines: record[V18AuxSlot.opticalBaselineA.decoderKey]?.intValue,
                      record[V18AuxSlot.opticalBaselineB.decoderKey]?.intValue)
        default:
            self = .unknown
        }
    }

    /// Whether the numbers of the reading are the wearer's: its heart rate, and its beats.
    public var hasHeart: Bool { self != .absent }
}
