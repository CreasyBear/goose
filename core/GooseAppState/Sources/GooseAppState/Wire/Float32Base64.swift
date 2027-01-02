import Foundation

/// IEEE-754 `Float32` arrays as base64 of their little-endian bytes, the one sample-array encoding R6 §2.4 allows.
/// Bit-exact on every host: `-0.0`, subnormals and NaN payloads survive. Kotlin reads it with
/// `ByteBuffer.wrap(Base64.decode(s)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()`.
package enum Float32Base64 {
    package enum DecodeError: Error, Equatable {
        case notBase64
        case byteCountNotMultipleOfFour(Int)
    }

    package static func encode(_ values: [Float]) -> String {
        var bytes: [UInt8] = []
        bytes.reserveCapacity(values.count * 4)
        for value in values {
            withUnsafeBytes(of: value.bitPattern.littleEndian) { bytes.append(contentsOf: $0) }
        }
        return Data(bytes).base64EncodedString()
    }

    package static func decode(_ base64: String) throws -> [Float] {
        guard let data = Data(base64Encoded: base64) else { throw DecodeError.notBase64 }
        guard data.count % 4 == 0 else { throw DecodeError.byteCountNotMultipleOfFour(data.count) }
        let bytes = [UInt8](data)
        var out = [Float]()
        out.reserveCapacity(bytes.count / 4)
        var i = 0
        while i < bytes.count {
            let bits = UInt32(bytes[i]) | UInt32(bytes[i + 1]) << 8 | UInt32(bytes[i + 2]) << 16 | UInt32(bytes[i + 3]) << 24
            out.append(Float(bitPattern: bits))
            i += 4
        }
        return out
    }
}

/// A sample array that crosses JNI as one `Float32Base64` string (never a JSON number array: decoding those cost
/// Kotlin ~12 ms per Today snapshot in the R6-02a bench). Equality is bitwise, so NaN gaps compare equal.
public struct Float32Samples: Codable, Sendable, Hashable, ExpressibleByArrayLiteral {
    public var values: [Float]

    public init(_ values: [Float]) { self.values = values }
    public init(_ values: [Double]) { self.values = values.map(Float.init) }
    public init(arrayLiteral elements: Float...) { values = elements }

    public init(from decoder: Decoder) throws {
        values = try Float32Base64.decode(try decoder.singleValueContainer().decode(String.self))
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(Float32Base64.encode(values))
    }

    public var count: Int { values.count }

    public static func == (a: Float32Samples, b: Float32Samples) -> Bool {
        a.values.count == b.values.count && zip(a.values, b.values).allSatisfy { $0.bitPattern == $1.bitPattern }
    }

    public func hash(into hasher: inout Hasher) {
        for v in values { hasher.combine(v.bitPattern) }
    }
}
