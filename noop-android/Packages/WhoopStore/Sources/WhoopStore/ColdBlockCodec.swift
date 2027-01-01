import CWhoopZlib
import Foundation
import GRDB
import WhoopProtocol

/// Errors thrown while encoding, decoding, verifying, or compacting cold-tier hourly biometric blocks.
public enum ColdBlockCodecError: Error, Equatable, Sendable {
    case invalidMagic
    case unsupportedCodecVersion(Int)
    case corruptPayload(String)
    case compressionFailed(Int32)
    case decompressionFailed(Int32)
    case checksumMismatch(expected: String, actual: String)
    case roundTripMismatch
    case timestampOutOfHour(ts: Int64, hourTs: Int64)
}

/// Lossless row snapshot for `hrSample`.
public struct ColdHrRow: Equatable, Sendable {
    public let ts: Int64
    public let bpm: Int64
    public let synced: Int
    public let tsSource: String
    public let recvMs: Int64?

    public init(ts: Int64, bpm: Int64, synced: Int = 0,
                tsSource: String = "unknown-legacy", recvMs: Int64? = nil) {
        self.ts = ts
        self.bpm = bpm
        self.synced = synced
        self.tsSource = tsSource
        self.recvMs = recvMs
    }
}

/// Lossless row snapshot for `gravitySample` (bit-exact IEEE-754 `Double` equality).
public struct ColdGravityRow: Equatable, Sendable {
    public let ts: Int64
    public let x: Double
    public let y: Double
    public let z: Double
    public let synced: Int
    public let dynAccel: Double?

    public init(ts: Int64, x: Double, y: Double, z: Double,
                synced: Int = 0, dynAccel: Double? = nil) {
        self.ts = ts
        self.x = x
        self.y = y
        self.z = z
        self.synced = synced
        self.dynAccel = dynAccel
    }

    public static func == (lhs: ColdGravityRow, rhs: ColdGravityRow) -> Bool {
        lhs.ts == rhs.ts
            && lhs.x.bitPattern == rhs.x.bitPattern
            && lhs.y.bitPattern == rhs.y.bitPattern
            && lhs.z.bitPattern == rhs.z.bitPattern
            && lhs.synced == rhs.synced
            && lhs.dynAccel?.bitPattern == rhs.dynAccel?.bitPattern
    }
}

/// Lossless row snapshot for `skinTempSample`.
public struct ColdSkinTempRow: Equatable, Sendable {
    public let ts: Int64
    public let raw: Int64
    public let synced: Int
    public let aux1Raw: Int64?
    public let aux2Raw: Int64?

    public init(ts: Int64, raw: Int64, synced: Int = 0,
                aux1Raw: Int64? = nil, aux2Raw: Int64? = nil) {
        self.ts = ts
        self.raw = raw
        self.synced = synced
        self.aux1Raw = aux1Raw
        self.aux2Raw = aux2Raw
    }
}

/// Lossless row snapshot for `sleepStateSample`.
public struct ColdSleepStateRow: Equatable, Sendable {
    public let ts: Int64
    public let state: Int64
    public let rawByte: Int64?

    public init(ts: Int64, state: Int64, rawByte: Int64? = nil) {
        self.ts = ts
        self.state = state
        self.rawByte = rawByte
    }
}

/// Lossless row snapshot for `stepSample`.
public struct ColdStepRow: Equatable, Sendable {
    public let ts: Int64
    public let counter: Int64
    public let activityClass: Int64?

    public init(ts: Int64, counter: Int64, activityClass: Int64? = nil) {
        self.ts = ts
        self.counter = counter
        self.activityClass = activityClass
    }
}

/// Lossless row snapshot for `rrInterval`.
public struct ColdRrRow: Equatable, Sendable {
    public let ts: Int64
    public let rrMs: Int64
    public let seq: Int64
    public let synced: Int
    public let ord: Int64?
    public let srcChannel: Int64?
    public let tsSuspect: Int64?
    public let transport: Int64?
    public let tsSource: String
    public let recvMs: Int64?

    public init(ts: Int64, rrMs: Int64, seq: Int64 = 0, synced: Int = 0,
                ord: Int64? = nil, srcChannel: Int64? = nil, tsSuspect: Int64? = nil,
                transport: Int64? = nil, tsSource: String = "unknown-legacy",
                recvMs: Int64? = nil) {
        self.ts = ts
        self.rrMs = rrMs
        self.seq = seq
        self.synced = synced
        self.ord = ord
        self.srcChannel = srcChannel
        self.tsSuspect = tsSuspect
        self.transport = transport
        self.tsSource = tsSource
        self.recvMs = recvMs
    }
}

/// Complete-hour lossless biometric archive spanning the 6 hot biometric tables for one `(deviceId, hourTs)`.
public struct ColdHourBlock: Equatable, Sendable {
    public let hourTs: Int64
    public let hr: [ColdHrRow]
    public let gravity: [ColdGravityRow]
    public let skinTemp: [ColdSkinTempRow]
    public let sleepState: [ColdSleepStateRow]
    public let steps: [ColdStepRow]
    public let rr: [ColdRrRow]

    public init(
        hourTs: Int64,
        hr: [ColdHrRow] = [],
        gravity: [ColdGravityRow] = [],
        skinTemp: [ColdSkinTempRow] = [],
        sleepState: [ColdSleepStateRow] = [],
        steps: [ColdStepRow] = [],
        rr: [ColdRrRow] = []
    ) {
        self.hourTs = hourTs
        self.hr = hr
        self.gravity = gravity
        self.skinTemp = skinTemp
        self.sleepState = sleepState
        self.steps = steps
        self.rr = rr
    }

    public var sampleCount: Int {
        hr.count + gravity.count + skinTemp.count + sleepState.count + steps.count
    }

    public var rrCount: Int { rr.count }
    public var isEmpty: Bool { sampleCount == 0 && rrCount == 0 }

    /// Return a canonically sorted copy (PK order per table) so encoding & SHA-256 are deterministic.
    public func canonicalized() -> ColdHourBlock {
        ColdHourBlock(
            hourTs: hourTs,
            hr: hr.sorted { $0.ts < $1.ts },
            gravity: gravity.sorted { $0.ts < $1.ts },
            skinTemp: skinTemp.sorted { $0.ts < $1.ts },
            sleepState: sleepState.sorted { $0.ts < $1.ts },
            steps: steps.sorted { $0.ts < $1.ts },
            rr: rr.sorted {
                if $0.ts != $1.ts { return $0.ts < $1.ts }
                if $0.rrMs != $1.rrMs { return $0.rrMs < $1.rrMs }
                return $0.seq < $1.seq
            }
        )
    }
}

/// Summary returned by `WhoopStore.compactColdHours`.
public struct ColdCompactionReport: Equatable, Sendable, Codable {
    public let hoursCompacted: Int
    public let hotRowsDeleted: Int
    public let compressedBytes: Int

    public init(hoursCompacted: Int, hotRowsDeleted: Int, compressedBytes: Int) {
        self.hoursCompacted = hoursCompacted
        self.hotRowsDeleted = hotRowsDeleted
        self.compressedBytes = compressedBytes
    }
}

/// Deterministic, 100% bit-for-bit lossless columnar zlib codec (`codecVersion = 1`) for `coldHourBlock`.
///
/// Uses `<zlib.h>` via `CWhoopZlib` (RFC 1950 zlib stream, identical across macOS, iOS, Linux, and
/// Android NDK arm64) and pure-Swift FIPS 180-4 SHA-256 over the canonical uncompressed columnar payload.
public enum ColdBlockCodec {
    public static let currentVersion: Int = 1
    public static let zlibLevel: Int32 = 6
    private static let magic: [UInt8] = [0x4E, 0x43, 0x42, 0x31] // "NCB1"
    /// Hard safety ceiling on decompressed payload length to guard against corrupt/malicious length headers.
    private static let maxUncompressedBytes: Int = 64 * 1024 * 1024

    // MARK: - Public API

    /// Encode `block` into a length-prefixed RFC 1950 zlib payload + deterministic SHA-256 hex digest
    /// of the canonical uncompressed payload.
    public static func encode(_ block: ColdHourBlock) throws -> (payload: Data, sha256: String) {
        let canonical = try packCanonical(block.canonicalized())
        let digest = sha256Hex(canonical)
        let compressed = try zlibCompressWithLength(canonical)
        return (payload: compressed, sha256: digest)
    }

    /// Decode a length-prefixed RFC 1950 zlib payload back into a `ColdHourBlock`, optionally verifying
    /// `expectedSha256` against the decompressed canonical payload.
    public static func decode(_ payload: Data, expectedSha256: String? = nil) throws -> ColdHourBlock {
        let canonical = try zlibDecompressWithLength(payload)
        if let expected = expectedSha256 {
            let actual = sha256Hex(canonical)
            guard actual == expected.lowercased() else {
                throw ColdBlockCodecError.checksumMismatch(expected: expected.lowercased(), actual: actual)
            }
        }
        return try unpackCanonical(canonical)
    }

    /// Pack a canonically sorted `ColdHourBlock` into deterministic uncompressed columnar binary bytes.
    public static func packCanonical(_ block: ColdHourBlock) throws -> Data {
        var writer = Writer()
        writer.appendBytes(magic)
        writer.appendU16(UInt16(currentVersion))
        writer.appendI64(block.hourTs)

        // 1. hrSample
        writer.appendU32(UInt32(block.hr.count))
        if !block.hr.isEmpty {
            try writer.appendTsOffsets(block.hr.map(\.ts), hourTs: block.hourTs)
            writer.appendDeltaI64(block.hr.map(\.bpm))
            writer.appendDeltaI64(block.hr.map { Int64($0.synced) })
            writer.appendTsSources(block.hr.map(\.tsSource))
            writer.appendOptionalDeltaI64(block.hr.map(\.recvMs))
        }

        // 2. gravitySample (bit-exact IEEE-754 Double via XOR-delta + 8-plane byte shuffle)
        writer.appendU32(UInt32(block.gravity.count))
        if !block.gravity.isEmpty {
            try writer.appendTsOffsets(block.gravity.map(\.ts), hourTs: block.hourTs)
            writer.appendShuffledDoubles(block.gravity.map(\.x))
            writer.appendShuffledDoubles(block.gravity.map(\.y))
            writer.appendShuffledDoubles(block.gravity.map(\.z))
            writer.appendDeltaI64(block.gravity.map { Int64($0.synced) })
            writer.appendOptionalShuffledDoubles(block.gravity.map(\.dynAccel))
        }

        // 3. skinTempSample
        writer.appendU32(UInt32(block.skinTemp.count))
        if !block.skinTemp.isEmpty {
            try writer.appendTsOffsets(block.skinTemp.map(\.ts), hourTs: block.hourTs)
            writer.appendDeltaI64(block.skinTemp.map(\.raw))
            writer.appendDeltaI64(block.skinTemp.map { Int64($0.synced) })
            writer.appendOptionalDeltaI64(block.skinTemp.map(\.aux1Raw))
            writer.appendOptionalDeltaI64(block.skinTemp.map(\.aux2Raw))
        }

        // 4. sleepStateSample
        writer.appendU32(UInt32(block.sleepState.count))
        if !block.sleepState.isEmpty {
            try writer.appendTsOffsets(block.sleepState.map(\.ts), hourTs: block.hourTs)
            writer.appendDeltaI64(block.sleepState.map(\.state))
            writer.appendOptionalDeltaI64(block.sleepState.map(\.rawByte))
        }

        // 5. stepSample
        writer.appendU32(UInt32(block.steps.count))
        if !block.steps.isEmpty {
            try writer.appendTsOffsets(block.steps.map(\.ts), hourTs: block.hourTs)
            writer.appendDeltaI64(block.steps.map(\.counter))
            writer.appendOptionalDeltaI64(block.steps.map(\.activityClass))
        }

        // 6. rrInterval
        writer.appendU32(UInt32(block.rr.count))
        if !block.rr.isEmpty {
            try writer.appendTsOffsets(block.rr.map(\.ts), hourTs: block.hourTs)
            writer.appendDeltaI64(block.rr.map(\.rrMs))
            writer.appendDeltaI64(block.rr.map(\.seq))
            writer.appendDeltaI64(block.rr.map { Int64($0.synced) })
            writer.appendOptionalDeltaI64(block.rr.map(\.ord))
            writer.appendOptionalDeltaI64(block.rr.map(\.srcChannel))
            writer.appendOptionalDeltaI64(block.rr.map(\.tsSuspect))
            writer.appendOptionalDeltaI64(block.rr.map(\.transport))
            writer.appendTsSources(block.rr.map(\.tsSource))
            writer.appendOptionalDeltaI64(block.rr.map(\.recvMs))
        }

        return writer.data
    }

    /// Unpack deterministic uncompressed columnar bytes back into a `ColdHourBlock`.
    public static func unpackCanonical(_ data: Data) throws -> ColdHourBlock {
        var reader = Reader(data)
        let hdr = try reader.readBytes(4)
        guard hdr == magic else { throw ColdBlockCodecError.invalidMagic }
        let version = Int(try reader.readU16())
        guard version == currentVersion else {
            throw ColdBlockCodecError.unsupportedCodecVersion(version)
        }
        let hourTs = try reader.readI64()

        // 1. hrSample
        let hrCount = try reader.readBoundedCount(minBytesPerRow: 1)
        var hr: [ColdHrRow] = []
        if hrCount > 0 {
            let ts = try reader.readTsOffsets(count: hrCount, hourTs: hourTs)
            let bpm = try reader.readDeltaI64(count: hrCount)
            let synced = try reader.readDeltaI64(count: hrCount)
            let tsSource = try reader.readTsSources(count: hrCount)
            let recvMs = try reader.readOptionalDeltaI64(count: hrCount)
            hr.reserveCapacity(hrCount)
            for i in 0..<hrCount {
                hr.append(ColdHrRow(
                    ts: ts[i], bpm: bpm[i], synced: Int(synced[i]),
                    tsSource: tsSource[i], recvMs: recvMs[i]
                ))
            }
        }

        // 2. gravitySample
        let gravCount = try reader.readBoundedCount(minBytesPerRow: 25)
        var gravity: [ColdGravityRow] = []
        if gravCount > 0 {
            let ts = try reader.readTsOffsets(count: gravCount, hourTs: hourTs)
            let xs = try reader.readShuffledDoubles(count: gravCount)
            let ys = try reader.readShuffledDoubles(count: gravCount)
            let zs = try reader.readShuffledDoubles(count: gravCount)
            let synced = try reader.readDeltaI64(count: gravCount)
            let dyn = try reader.readOptionalShuffledDoubles(count: gravCount)
            gravity.reserveCapacity(gravCount)
            for i in 0..<gravCount {
                gravity.append(ColdGravityRow(
                    ts: ts[i], x: xs[i], y: ys[i], z: zs[i],
                    synced: Int(synced[i]), dynAccel: dyn[i]
                ))
            }
        }

        // 3. skinTempSample
        let tempCount = try reader.readBoundedCount(minBytesPerRow: 3)
        var skinTemp: [ColdSkinTempRow] = []
        if tempCount > 0 {
            let ts = try reader.readTsOffsets(count: tempCount, hourTs: hourTs)
            let raw = try reader.readDeltaI64(count: tempCount)
            let synced = try reader.readDeltaI64(count: tempCount)
            let aux1 = try reader.readOptionalDeltaI64(count: tempCount)
            let aux2 = try reader.readOptionalDeltaI64(count: tempCount)
            skinTemp.reserveCapacity(tempCount)
            for i in 0..<tempCount {
                skinTemp.append(ColdSkinTempRow(
                    ts: ts[i], raw: raw[i], synced: Int(synced[i]),
                    aux1Raw: aux1[i], aux2Raw: aux2[i]
                ))
            }
        }

        // 4. sleepStateSample
        let sleepCount = try reader.readBoundedCount(minBytesPerRow: 2)
        var sleepState: [ColdSleepStateRow] = []
        if sleepCount > 0 {
            let ts = try reader.readTsOffsets(count: sleepCount, hourTs: hourTs)
            let state = try reader.readDeltaI64(count: sleepCount)
            let rawByte = try reader.readOptionalDeltaI64(count: sleepCount)
            sleepState.reserveCapacity(sleepCount)
            for i in 0..<sleepCount {
                sleepState.append(ColdSleepStateRow(ts: ts[i], state: state[i], rawByte: rawByte[i]))
            }
        }

        // 5. stepSample
        let stepCount = try reader.readBoundedCount(minBytesPerRow: 2)
        var steps: [ColdStepRow] = []
        if stepCount > 0 {
            let ts = try reader.readTsOffsets(count: stepCount, hourTs: hourTs)
            let counter = try reader.readDeltaI64(count: stepCount)
            let activityClass = try reader.readOptionalDeltaI64(count: stepCount)
            steps.reserveCapacity(stepCount)
            for i in 0..<stepCount {
                steps.append(ColdStepRow(ts: ts[i], counter: counter[i], activityClass: activityClass[i]))
            }
        }

        // 6. rrInterval
        let rrCount = try reader.readBoundedCount(minBytesPerRow: 5)
        var rr: [ColdRrRow] = []
        if rrCount > 0 {
            let ts = try reader.readTsOffsets(count: rrCount, hourTs: hourTs)
            let rrMs = try reader.readDeltaI64(count: rrCount)
            let seq = try reader.readDeltaI64(count: rrCount)
            let synced = try reader.readDeltaI64(count: rrCount)
            let ord = try reader.readOptionalDeltaI64(count: rrCount)
            let srcChannel = try reader.readOptionalDeltaI64(count: rrCount)
            let tsSuspect = try reader.readOptionalDeltaI64(count: rrCount)
            let transport = try reader.readOptionalDeltaI64(count: rrCount)
            let tsSource = try reader.readTsSources(count: rrCount)
            let recvMs = try reader.readOptionalDeltaI64(count: rrCount)
            rr.reserveCapacity(rrCount)
            for i in 0..<rrCount {
                rr.append(ColdRrRow(
                    ts: ts[i], rrMs: rrMs[i], seq: seq[i], synced: Int(synced[i]),
                    ord: ord[i], srcChannel: srcChannel[i], tsSuspect: tsSuspect[i],
                    transport: transport[i], tsSource: tsSource[i], recvMs: recvMs[i]
                ))
            }
        }

        guard reader.isAtEnd else {
            throw ColdBlockCodecError.corruptPayload("trailing \(reader.remaining) bytes")
        }
        return ColdHourBlock(
            hourTs: hourTs,
            hr: hr,
            gravity: gravity,
            skinTemp: skinTemp,
            sleepState: sleepState,
            steps: steps,
            rr: rr
        )
    }

    // MARK: - Cross-Platform RFC 1950 Zlib (CWhoopZlib / libz)

    static func zlibCompressWithLength(_ input: Data) throws -> Data {
        let srcLen = input.count
        guard srcLen <= maxUncompressedBytes else {
            throw ColdBlockCodecError.corruptPayload("uncompressed payload exceeds limit")
        }
        var dstLen = max(64, whoop_zlib_compress_bound(srcLen))
        var dst = [UInt8](repeating: 0, count: dstLen)
        let rc: Int32 = input.withUnsafeBytes { rawBuf in
            if let srcPtr = rawBuf.bindMemory(to: UInt8.self).baseAddress {
                return whoop_zlib_compress(srcPtr, srcLen, &dst, &dstLen, zlibLevel)
            } else {
                var dummy: UInt8 = 0
                return whoop_zlib_compress(&dummy, srcLen, &dst, &dstLen, zlibLevel)
            }
        }
        guard rc == 0 else { throw ColdBlockCodecError.compressionFailed(rc) }
        var out = Data(capacity: 4 + dstLen)
        let u = UInt32(srcLen)
        out.append(UInt8(u & 0xFF))
        out.append(UInt8((u >> 8) & 0xFF))
        out.append(UInt8((u >> 16) & 0xFF))
        out.append(UInt8((u >> 24) & 0xFF))
        out.append(contentsOf: dst[0..<dstLen])
        return out
    }

    static func zlibDecompressWithLength(_ input: Data) throws -> Data {
        guard input.count >= 4 else {
            throw ColdBlockCodecError.corruptPayload("payload shorter than 4-byte header")
        }
        let b0 = UInt32(input[input.startIndex])
        let b1 = UInt32(input[input.startIndex + 1]) << 8
        let b2 = UInt32(input[input.startIndex + 2]) << 16
        let b3 = UInt32(input[input.startIndex + 3]) << 24
        let expectedLen = Int(b0 | b1 | b2 | b3)
        guard expectedLen >= 0 && expectedLen <= maxUncompressedBytes else {
            throw ColdBlockCodecError.corruptPayload("uncompressed length \(expectedLen) out of bounds")
        }
        let compressed = input.dropFirst(4)
        var dst = [UInt8](repeating: 0, count: max(1, expectedLen))
        var outLen = expectedLen
        let rc: Int32 = compressed.withUnsafeBytes { rawBuf in
            guard let srcPtr = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return -3 }
            return whoop_zlib_uncompress(srcPtr, compressed.count, &dst, &outLen)
        }
        guard rc == 0 else { throw ColdBlockCodecError.decompressionFailed(rc) }
        guard outLen == expectedLen else {
            throw ColdBlockCodecError.corruptPayload("decompressed length \(outLen) != expected \(expectedLen)")
        }
        return Data(dst[0..<outLen])
    }

    // MARK: - Pure-Swift FIPS 180-4 SHA-256 (cross-platform, zero external crypto deps)

    private static let sha256K: [UInt32] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ]

    public static func sha256Hex(_ data: Data) -> String {
        var bytes = [UInt8](data)
        let bitLen = UInt64(bytes.count) &* 8
        bytes.append(0x80)
        while bytes.count % 64 != 56 {
            bytes.append(0x00)
        }
        for shift in stride(from: 56, through: 0, by: -8) {
            bytes.append(UInt8((bitLen >> shift) & 0xFF))
        }

        var h0: UInt32 = 0x6a09e667
        var h1: UInt32 = 0xbb67ae85
        var h2: UInt32 = 0x3c6ef372
        var h3: UInt32 = 0xa54ff53a
        var h4: UInt32 = 0x510e527f
        var h5: UInt32 = 0x9b05688c
        var h6: UInt32 = 0x1f83d9ab
        var h7: UInt32 = 0x5be0cd19

        @inline(__always) func rotr(_ x: UInt32, _ n: UInt32) -> UInt32 {
            (x >> n) | (x << (32 - n))
        }

        var w = [UInt32](repeating: 0, count: 64)
        for chunkStart in stride(from: 0, to: bytes.count, by: 64) {
            for i in 0..<16 {
                let j = chunkStart + i * 4
                w[i] = (UInt32(bytes[j]) << 24)
                    | (UInt32(bytes[j + 1]) << 16)
                    | (UInt32(bytes[j + 2]) << 8)
                    | UInt32(bytes[j + 3])
            }
            for i in 16..<64 {
                let s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3)
                let s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10)
                w[i] = w[i - 16] &+ s0 &+ w[i - 7] &+ s1
            }

            var a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7
            for i in 0..<64 {
                let s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)
                let ch = (e & f) ^ ((~e) & g)
                let temp1 = h &+ s1 &+ ch &+ sha256K[i] &+ w[i]
                let s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)
                let maj = (a & b) ^ (a & c) ^ (b & c)
                let temp2 = s0 &+ maj

                h = g; g = f; f = e
                e = d &+ temp1
                d = c; c = b; b = a
                a = temp1 &+ temp2
            }

            h0 = h0 &+ a; h1 = h1 &+ b; h2 = h2 &+ c; h3 = h3 &+ d
            h4 = h4 &+ e; h5 = h5 &+ f; h6 = h6 &+ g; h7 = h7 &+ h
        }

        let hexChars: [UInt8] = Array("0123456789abcdef".utf8)
        var out = [UInt8]()
        out.reserveCapacity(64)
        for word in [h0, h1, h2, h3, h4, h5, h6, h7] {
            for shift in stride(from: 28, through: 0, by: -4) {
                out.append(hexChars[Int((word >> shift) & 0xF)])
            }
        }
        return String(decoding: out, as: UTF8.self)
    }

    // MARK: - Columnar Binary Writer / Reader

    private static let knownTsSources: [String] = [
        "unknown-legacy",
        "phone-receipt",
        "strap-clock-corrected",
        "strap-clock-raw",
        "imported",
    ]

    private struct Writer {
        var data = Data()

        mutating func appendBytes(_ bytes: [UInt8]) { data.append(contentsOf: bytes) }

        mutating func appendU16(_ v: UInt16) {
            data.append(UInt8(v & 0xFF))
            data.append(UInt8((v >> 8) & 0xFF))
        }

        mutating func appendU32(_ v: UInt32) {
            data.append(UInt8(v & 0xFF))
            data.append(UInt8((v >> 8) & 0xFF))
            data.append(UInt8((v >> 16) & 0xFF))
            data.append(UInt8((v >> 24) & 0xFF))
        }

        mutating func appendI64(_ v: Int64) {
            let u = UInt64(bitPattern: v)
            for shift in stride(from: 0, to: 64, by: 8) {
                data.append(UInt8((u >> shift) & 0xFF))
            }
        }

        mutating func appendVarU64(_ value: UInt64) {
            var v = value
            while v >= 0x80 {
                data.append(UInt8((v & 0x7F) | 0x80))
                v >>= 7
            }
            data.append(UInt8(v))
        }

        mutating func appendZigZagI64(_ value: Int64) {
            let encoded = UInt64(bitPattern: (value << 1) ^ (value >> 63))
            appendVarU64(encoded)
        }

        mutating func appendTsOffsets(_ timestamps: [Int64], hourTs: Int64) throws {
            var prev: Int64 = 0
            for ts in timestamps {
                let offset = ts - hourTs
                guard offset >= 0 && offset < 3600 else {
                    throw ColdBlockCodecError.timestampOutOfHour(ts: ts, hourTs: hourTs)
                }
                appendZigZagI64(offset &- prev)
                prev = offset
            }
        }

        mutating func appendDeltaI64(_ values: [Int64]) {
            var prev: Int64 = 0
            for v in values {
                appendZigZagI64(v &- prev)
                prev = v
            }
        }

        mutating func appendBitset(_ present: [Bool]) {
            let byteCount = (present.count + 7) / 8
            var bits = [UInt8](repeating: 0, count: byteCount)
            for (i, isSet) in present.enumerated() where isSet {
                bits[i >> 3] |= (1 << (i & 7))
            }
            data.append(contentsOf: bits)
        }

        mutating func appendOptionalDeltaI64(_ values: [Int64?]) {
            appendBitset(values.map { $0 != nil })
            var prev: Int64 = 0
            for case let v? in values {
                appendZigZagI64(v &- prev)
                prev = v
            }
        }

        mutating func appendShuffledDoubles(_ values: [Double]) {
            let n = values.count
            guard n > 0 else { return }
            var xored = [UInt64]()
            xored.reserveCapacity(n)
            var prev: UInt64 = 0
            for v in values {
                let bits = v.bitPattern
                xored.append(bits ^ prev)
                prev = bits
            }
            // 8 byte planes (MSB plane first -> LSB plane last) for strong zlib compression.
            var planes = [UInt8](repeating: 0, count: n * 8)
            for b in 0..<8 {
                let shift = (7 - b) * 8
                let base = b * n
                for i in 0..<n {
                    planes[base + i] = UInt8((xored[i] >> shift) & 0xFF)
                }
            }
            data.append(contentsOf: planes)
        }

        mutating func appendOptionalShuffledDoubles(_ values: [Double?]) {
            appendBitset(values.map { $0 != nil })
            let present = values.compactMap { $0 }
            appendShuffledDoubles(present)
        }

        mutating func appendTsSources(_ values: [String]) {
            for s in values {
                if let idx = ColdBlockCodec.knownTsSources.firstIndex(of: s) {
                    data.append(UInt8(idx))
                } else {
                    data.append(0xFF)
                    let utf8 = Array(s.utf8)
                    appendVarU64(UInt64(utf8.count))
                    data.append(contentsOf: utf8)
                }
            }
        }
    }

    private struct Reader {
        let bytes: [UInt8]
        var offset: Int = 0

        init(_ data: Data) {
            self.bytes = [UInt8](data)
        }

        var isAtEnd: Bool { offset == bytes.count }
        var remaining: Int { bytes.count - offset }

        mutating func readByte() throws -> UInt8 {
            guard offset < bytes.count else {
                throw ColdBlockCodecError.corruptPayload("unexpected EOF")
            }
            let b = bytes[offset]
            offset += 1
            return b
        }

        mutating func readBytes(_ count: Int) throws -> [UInt8] {
            guard count >= 0 && offset + count <= bytes.count else {
                throw ColdBlockCodecError.corruptPayload("unexpected EOF reading \(count) bytes")
            }
            let slice = Array(bytes[offset..<(offset + count)])
            offset += count
            return slice
        }

        mutating func readU16() throws -> UInt16 {
            let b = try readBytes(2)
            return UInt16(b[0]) | (UInt16(b[1]) << 8)
        }

        mutating func readU32() throws -> UInt32 {
            let b = try readBytes(4)
            return UInt32(b[0])
                | (UInt32(b[1]) << 8)
                | (UInt32(b[2]) << 16)
                | (UInt32(b[3]) << 24)
        }

        mutating func readI64() throws -> Int64 {
            let b = try readBytes(8)
            var u: UInt64 = 0
            for i in 0..<8 {
                u |= UInt64(b[i]) << (i * 8)
            }
            return Int64(bitPattern: u)
        }

        mutating func readVarU64() throws -> UInt64 {
            var result: UInt64 = 0
            var shift: UInt64 = 0
            while true {
                let b = try readByte()
                if shift >= 64 || (shift == 63 && b > 1) {
                    throw ColdBlockCodecError.corruptPayload("varint overflow")
                }
                result |= UInt64(b & 0x7F) << shift
                if (b & 0x80) == 0 { return result }
                shift += 7
            }
        }

        mutating func readBoundedCount(minBytesPerRow: Int) throws -> Int {
            let raw = try readU32()
            guard let count = Int(exactly: raw) else {
                throw ColdBlockCodecError.corruptPayload("row count \(raw) overflows Int")
            }
            let minBytes = max(1, minBytesPerRow)
            guard count <= remaining / minBytes else {
                throw ColdBlockCodecError.corruptPayload(
                    "row count \(count) exceeds remaining payload (\(remaining) bytes)"
                )
            }
            return count
        }

        mutating func readZigZagI64() throws -> Int64 {
            let u = try readVarU64()
            return Int64(bitPattern: (u >> 1) ^ (0 &- (u & 1)))
        }

        mutating func readTsOffsets(count: Int, hourTs: Int64) throws -> [Int64] {
            var out = [Int64]()
            out.reserveCapacity(count)
            var prev: Int64 = 0
            for _ in 0..<count {
                let offset = prev &+ (try readZigZagI64())
                guard offset >= 0 && offset < 3600, hourTs <= Int64.max - offset else {
                    throw ColdBlockCodecError.timestampOutOfHour(ts: hourTs &+ offset, hourTs: hourTs)
                }
                prev = offset
                out.append(hourTs &+ offset)
            }
            return out
        }

        mutating func readDeltaI64(count: Int) throws -> [Int64] {
            var out = [Int64]()
            out.reserveCapacity(count)
            var prev: Int64 = 0
            for _ in 0..<count {
                prev = prev &+ (try readZigZagI64())
                out.append(prev)
            }
            return out
        }

        mutating func readBitset(count: Int) throws -> [Bool] {
            let byteCount = (count + 7) / 8
            let raw = try readBytes(byteCount)
            var out = [Bool]()
            out.reserveCapacity(count)
            for i in 0..<count {
                out.append((raw[i >> 3] & (1 << (i & 7))) != 0)
            }
            return out
        }

        mutating func readOptionalDeltaI64(count: Int) throws -> [Int64?] {
            let present = try readBitset(count: count)
            var out = [Int64?]()
            out.reserveCapacity(count)
            var prev: Int64 = 0
            for isPresent in present {
                if isPresent {
                    prev = prev &+ (try readZigZagI64())
                    out.append(prev)
                } else {
                    out.append(nil)
                }
            }
            return out
        }

        mutating func readShuffledDoubles(count: Int) throws -> [Double] {
            guard count > 0 else { return [] }
            let totalBytes = count * 8
            guard offset + totalBytes <= bytes.count else {
                throw ColdBlockCodecError.corruptPayload("unexpected EOF reading shuffled doubles")
            }
            let start = offset
            offset += totalBytes
            var out = [Double]()
            out.reserveCapacity(count)
            var prev: UInt64 = 0
            for i in 0..<count {
                var xored: UInt64 = 0
                for b in 0..<8 {
                    let byte = bytes[start + b * count + i]
                    xored |= UInt64(byte) << ((7 - b) * 8)
                }
                let bits = prev ^ xored
                prev = bits
                out.append(Double(bitPattern: bits))
            }
            return out
        }

        mutating func readOptionalShuffledDoubles(count: Int) throws -> [Double?] {
            let present = try readBitset(count: count)
            let nonNilCount = present.reduce(0) { $0 + ($1 ? 1 : 0) }
            let values = try readShuffledDoubles(count: nonNilCount)
            var out = [Double?]()
            out.reserveCapacity(count)
            var idx = 0
            for isPresent in present {
                if isPresent {
                    out.append(values[idx])
                    idx += 1
                } else {
                    out.append(nil)
                }
            }
            return out
        }

        mutating func readTsSources(count: Int) throws -> [String] {
            var out = [String]()
            out.reserveCapacity(count)
            for _ in 0..<count {
                let code = try readByte()
                if code == 0xFF {
                    let rawLen = try readVarU64()
                    guard let len = Int(exactly: rawLen), len <= remaining else {
                        throw ColdBlockCodecError.corruptPayload("ts_source length \(rawLen) exceeds remaining bytes")
                    }
                    let utf8 = try readBytes(len)
                    guard let s = String(bytes: utf8, encoding: .utf8) else {
                        throw ColdBlockCodecError.corruptPayload("invalid UTF-8 ts_source")
                    }
                    out.append(s)
                } else if Int(code) < ColdBlockCodec.knownTsSources.count {
                    out.append(ColdBlockCodec.knownTsSources[Int(code)])
                } else {
                    throw ColdBlockCodecError.corruptPayload("unknown ts_source code \(code)")
                }
            }
            return out
        }
    }
}

// MARK: - WhoopStore Cold-Tier Compaction & Transparent Reader Hydration

extension WhoopStore {
    static let coldTierHotTables = [
        "hrSample",
        "gravitySample",
        "skinTempSample",
        "sleepStateSample",
        "stepSample",
        "rrInterval",
    ]

    @inline(__always)
    static func floorHour(_ ts: Int64) -> Int64 {
        let r = ts % 3600
        return r >= 0 ? (ts - r) : (ts - r - 3600)
    }

    private struct CandidateHour: Hashable {
        let deviceId: String
        let hourTs: Int64
    }

    private struct RrPrimaryKey: Hashable {
        let ts: Int64
        let rrMs: Int64
        let seq: Int64
    }

    /// Compact complete UTC hours strictly older than `olderThanDays` days across the 6 hot biometric
    /// tables into `coldHourBlock`. Bounded to `maxHoursPerRun` hours per maintenance pass.
    ///
    /// For every hour:
    /// 1. Reads hot rows across all 6 tables + any existing `coldHourBlock` for `(deviceId, hourTs)`
    ///    and merges them losslessly (late-arriving backfill merges without dropping prior rows).
    /// 2. Encodes via `ColdBlockCodec` + SHA-256 and immediately round-trip decodes in memory,
    ///    asserting `decoded == original` AND SHA-256 parity BEFORE deleting any hot rows.
    /// 3. Commits `INSERT OR REPLACE INTO coldHourBlock` and deletes the compacted hot rows in ONE
    ///    atomic `dbWriter.write` transaction per hour.
    /// 4. Runs `incrementalVacuum(pages: 2000)` if any hours were compacted.
    @discardableResult
    public func compactColdHours(
        olderThanDays: Int = 14,
        maxHoursPerRun: Int = 48,
        nowSec: Int64 = Int64(Date().timeIntervalSince1970)
    ) async throws -> ColdCompactionReport {
        guard maxHoursPerRun > 0 else {
            return ColdCompactionReport(hoursCompacted: 0, hotRowsDeleted: 0, compressedBytes: 0)
        }
        let cutoffSec = nowSec - Int64(max(0, olderThanDays)) * 86_400
        let cutoffHourTs = Self.floorHour(cutoffSec)

        // 1. Discover up to `maxHoursPerRun` oldest complete UTC hours `< cutoffHourTs` using
        //    O(maxHoursPerRun * log N) index-skip seeks (never full-scanning hot tables).
        let candidates: [CandidateHour] = try syncRead { db in
            var found = Set<CandidateHour>()
            for table in Self.coldTierHotTables {
                let deviceIds = try String.fetchAll(db, sql: """
                    WITH RECURSIVE ids(id) AS (
                        SELECT MIN(deviceId) FROM \(table)
                        UNION ALL
                        SELECT (SELECT MIN(deviceId) FROM \(table) WHERE deviceId > ids.id) FROM ids
                        WHERE ids.id IS NOT NULL
                    )
                    SELECT id FROM ids WHERE id IS NOT NULL
                    """)
                for dev in deviceIds {
                    var nextTs = Int64.min
                    var perDeviceFound = 0
                    while perDeviceFound < maxHoursPerRun {
                        guard let ts = try Int64.fetchOne(
                            db,
                            sql: "SELECT ts FROM \(table) WHERE deviceId = ? AND ts >= ? AND ts < ? ORDER BY ts ASC LIMIT 1",
                            arguments: [dev, nextTs, cutoffHourTs]
                        ) else { break }
                        let h = Self.floorHour(ts)
                        found.insert(CandidateHour(deviceId: dev, hourTs: h))
                        perDeviceFound += 1
                        if h > Int64.max - 3600 { break }
                        nextTs = h + 3600
                    }
                }
            }
            return Array(found.sorted {
                if $0.hourTs != $1.hourTs { return $0.hourTs < $1.hourTs }
                return $0.deviceId < $1.deviceId
            }.prefix(maxHoursPerRun))
        }

        guard !candidates.isEmpty else {
            return ColdCompactionReport(hoursCompacted: 0, hotRowsDeleted: 0, compressedBytes: 0)
        }

        var hoursCompacted = 0
        var hotRowsDeleted = 0
        var compressedBytes = 0

        // 2. Compact one hour per atomic transaction so late writers cannot race between read and
        //    delete, and readers/live writers interleave cleanly between hours.
        for candidate in candidates {
            let outcome: (compacted: Bool, deleted: Int, bytes: Int) = try syncWrite { db in
                let hStart = candidate.hourTs
                let hEnd = hStart + 3600
                let dev = candidate.deviceId

                let hotBlock = try Self.readHotHourBlock(db, deviceId: dev, hourTs: hStart, hourEnd: hEnd)
                guard !hotBlock.isEmpty else { return (false, 0, 0) }

                let merged: ColdHourBlock
                if let existingRow = try Row.fetchOne(db, sql: """
                    SELECT codecVersion, payload, sha256 FROM coldHourBlock
                    WHERE deviceId = ? AND hourTs = ?
                    """, arguments: [dev, hStart]) {
                    let existingVersion: Int = existingRow["codecVersion"]
                    guard existingVersion == ColdBlockCodec.currentVersion else {
                        throw ColdBlockCodecError.unsupportedCodecVersion(existingVersion)
                    }
                    let existingBlock = try ColdBlockCodec.decode(
                        existingRow["payload"] as Data,
                        expectedSha256: existingRow["sha256"] as String
                    )
                    merged = try Self.mergeAndPreserveAlternateHr(db, deviceId: dev, existing: existingBlock, incoming: hotBlock)
                } else {
                    merged = hotBlock.canonicalized()
                }

                // Encode + MANDATORY in-memory round-trip & SHA-256 verification BEFORE any hot delete.
                let encoded = try ColdBlockCodec.encode(merged)
                let verified = try ColdBlockCodec.decode(encoded.payload, expectedSha256: encoded.sha256)
                guard verified == merged else {
                    throw ColdBlockCodecError.roundTripMismatch
                }

                try db.execute(sql: """
                    INSERT OR REPLACE INTO coldHourBlock
                        (deviceId, hourTs, codecVersion, sampleCount, rrCount, payload, sha256)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, arguments: [
                        dev, hStart, ColdBlockCodec.currentVersion,
                        merged.sampleCount, merged.rrCount, encoded.payload, encoded.sha256,
                    ])

                var deleted = 0
                for table in Self.coldTierHotTables {
                    try db.execute(
                        sql: "DELETE FROM \(table) WHERE deviceId = ? AND ts >= ? AND ts < ?",
                        arguments: [dev, hStart, hEnd]
                    )
                    deleted += db.changesCount
                }
                return (true, deleted, encoded.payload.count)
            }

            if outcome.compacted {
                Self.invalidateColdSummaryCache()
                hoursCompacted += 1
                hotRowsDeleted += outcome.deleted
                compressedBytes += outcome.bytes
            }
        }

        if hoursCompacted > 0 {
            _ = try incrementalVacuumImpl(pages: 2000)
        }

        return ColdCompactionReport(
            hoursCompacted: hoursCompacted,
            hotRowsDeleted: hotRowsDeleted,
            compressedBytes: compressedBytes
        )
    }

    private static func readHotHourBlock(
        _ db: Database, deviceId: String, hourTs: Int64, hourEnd: Int64
    ) throws -> ColdHourBlock {
        let hr = try Row.fetchAll(db, sql: """
            SELECT ts, bpm, synced, ts_source, recv_ms FROM hrSample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            ORDER BY ts ASC
            """, arguments: [deviceId, hourTs, hourEnd]).map { row in
                ColdHrRow(
                    ts: row["ts"], bpm: row["bpm"], synced: row["synced"],
                    tsSource: row["ts_source"], recvMs: row["recv_ms"]
                )
            }

        let gravity = try Row.fetchAll(db, sql: """
            SELECT ts, x, y, z, synced, dynAccel FROM gravitySample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            ORDER BY ts ASC
            """, arguments: [deviceId, hourTs, hourEnd]).map { row in
                ColdGravityRow(
                    ts: row["ts"], x: row["x"], y: row["y"], z: row["z"],
                    synced: row["synced"], dynAccel: row["dynAccel"]
                )
            }

        let skinTemp = try Row.fetchAll(db, sql: """
            SELECT ts, raw, synced, aux1Raw, aux2Raw FROM skinTempSample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            ORDER BY ts ASC
            """, arguments: [deviceId, hourTs, hourEnd]).map { row in
                ColdSkinTempRow(
                    ts: row["ts"], raw: row["raw"], synced: row["synced"],
                    aux1Raw: row["aux1Raw"], aux2Raw: row["aux2Raw"]
                )
            }

        let sleepState = try Row.fetchAll(db, sql: """
            SELECT ts, state, rawByte FROM sleepStateSample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            ORDER BY ts ASC
            """, arguments: [deviceId, hourTs, hourEnd]).map { row in
                ColdSleepStateRow(ts: row["ts"], state: row["state"], rawByte: row["rawByte"])
            }

        let steps = try Row.fetchAll(db, sql: """
            SELECT ts, counter, activityClass FROM stepSample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            ORDER BY ts ASC
            """, arguments: [deviceId, hourTs, hourEnd]).map { row in
                ColdStepRow(ts: row["ts"], counter: row["counter"], activityClass: row["activityClass"])
            }

        let rr = try Row.fetchAll(db, sql: """
            SELECT ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, transport, ts_source, recv_ms
            FROM rrInterval
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            ORDER BY ts ASC, rrMs ASC, seq ASC
            """, arguments: [deviceId, hourTs, hourEnd]).map { row in
                ColdRrRow(
                    ts: row["ts"], rrMs: row["rrMs"], seq: row["seq"], synced: row["synced"],
                    ord: row["ord"], srcChannel: row["srcChannel"], tsSuspect: row["tsSuspect"],
                    transport: row["transport"], tsSource: row["ts_source"], recvMs: row["recv_ms"]
                )
            }

        return ColdHourBlock(
            hourTs: hourTs,
            hr: hr,
            gravity: gravity,
            skinTemp: skinTemp,
            sleepState: sleepState,
            steps: steps,
            rr: rr
        )
    }

    /// Merge two `rrInterval` observations sharing the same PK `(ts, rrMs, seq)` while faithfully
    /// preserving `StreamStore.insert` conflict/promotion semantics (`StreamStore.swift:278-349`):
    /// - `tsSuspect = 1` is sticky (a quarantined fill/future beat is never cleared by a duplicate).
    /// - `transport` upgrades monotonically (`max(existing, incoming)`).
    /// - `srcChannel` and `ord` promote only upward:
    ///   - WHOOP 5 history (5) promotes over `nil`, 6, 7.
    ///   - WHOOP 5 standard (7) promotes over `nil`, 6.
    ///   - WHOOP 4 history (8) promotes over `nil`, 9, 10.
    /// - `synced`, `tsSource`, and `recvMs` preserve the canonical `existing` row.
    static func mergeRrRow(existing: ColdRrRow, incoming: ColdRrRow) -> ColdRrRow {
        let mergedTransport: Int64?
        switch (existing.transport, incoming.transport) {
        case let (e?, i?): mergedTransport = max(e, i)
        case let (e?, nil): mergedTransport = e
        case let (nil, i?): mergedTransport = i
        case (nil, nil): mergedTransport = nil
        }

        let promotesSource: Bool
        switch incoming.srcChannel {
        case 5:
            promotesSource = existing.srcChannel == nil || existing.srcChannel == 6 || existing.srcChannel == 7
        case 7:
            promotesSource = existing.srcChannel == nil || existing.srcChannel == 6
        case 8:
            promotesSource = existing.srcChannel == nil || existing.srcChannel == 9 || existing.srcChannel == 10
        default:
            promotesSource = false
        }

        let mergedSrcChannel = promotesSource ? incoming.srcChannel : existing.srcChannel
        let mergedOrd = promotesSource ? incoming.ord : existing.ord
        let mergedSuspect: Int64? = (existing.tsSuspect == 1 || incoming.tsSuspect == 1)
            ? 1
            : (existing.tsSuspect ?? incoming.tsSuspect)

        return ColdRrRow(
            ts: existing.ts,
            rrMs: existing.rrMs,
            seq: existing.seq,
            synced: existing.synced,
            ord: mergedOrd,
            srcChannel: mergedSrcChannel,
            tsSuspect: mergedSuspect,
            transport: mergedTransport,
            tsSource: existing.tsSource,
            recvMs: existing.recvMs
        )
    }

    /// Merge `incoming` rows into canonical `existing` block for the same `hourTs`:
    /// - For `hrSample`, `gravitySample`, `skinTempSample`, `sleepStateSample`, and `stepSample`,
    ///   `existing` wins per-row PK ties (mirroring SQLite `ON CONFLICT DO NOTHING`).
    ///   HR collisions from a different origin are emitted to `onAlternateHr` for preservation.
    /// - For `rrInterval`, merges PK ties using `mergeRrRow` (`StreamStore.insert` promotion rules).
    public nonisolated static func mergeColdBlocks(
        existing: ColdHourBlock, incoming: ColdHourBlock, onAlternateHr: (ColdHrRow, ColdHrRow) throws -> Void = { _, _ in }
    ) rethrows -> ColdHourBlock {
        var hrByTs = Dictionary(uniqueKeysWithValues: existing.hr.map { ($0.ts, $0) })
        for row in incoming.hr {
            if let primary = hrByTs[row.ts] {
                if isAlternateHr(source: row.tsSource, primarySource: primary.tsSource) {
                    try onAlternateHr(primary, row)
                }
            } else {
                hrByTs[row.ts] = row
            }
        }

        var gravByTs = Dictionary(uniqueKeysWithValues: existing.gravity.map { ($0.ts, $0) })
        for row in incoming.gravity where gravByTs[row.ts] == nil { gravByTs[row.ts] = row }

        var tempByTs = Dictionary(uniqueKeysWithValues: existing.skinTemp.map { ($0.ts, $0) })
        for row in incoming.skinTemp where tempByTs[row.ts] == nil { tempByTs[row.ts] = row }

        var sleepByTs = Dictionary(uniqueKeysWithValues: existing.sleepState.map { ($0.ts, $0) })
        for row in incoming.sleepState where sleepByTs[row.ts] == nil { sleepByTs[row.ts] = row }

        var stepByTs = Dictionary(uniqueKeysWithValues: existing.steps.map { ($0.ts, $0) })
        for row in incoming.steps where stepByTs[row.ts] == nil { stepByTs[row.ts] = row }

        var rrByPk = Dictionary(uniqueKeysWithValues: existing.rr.map {
            (RrPrimaryKey(ts: $0.ts, rrMs: $0.rrMs, seq: $0.seq), $0)
        })
        for row in incoming.rr {
            let pk = RrPrimaryKey(ts: row.ts, rrMs: row.rrMs, seq: row.seq)
            if let prev = rrByPk[pk] {
                rrByPk[pk] = mergeRrRow(existing: prev, incoming: row)
            } else {
                rrByPk[pk] = row
            }
        }

        return ColdHourBlock(
            hourTs: existing.hourTs,
            hr: Array(hrByTs.values),
            gravity: Array(gravByTs.values),
            skinTemp: Array(tempByTs.values),
            sleepState: Array(sleepByTs.values),
            steps: Array(stepByTs.values),
            rr: Array(rrByPk.values)
        ).canonicalized()
    }

    private static func isAlternateHr(source: String, primarySource: String) -> Bool {
        source != primarySource && primarySource != "unknown-legacy"
    }

    /// The primary payload stays v1; preserve each colliding origin in the existing alternate table
    /// in the same transaction, before any hot rows can be dropped.
    private static func mergeAndPreserveAlternateHr(
        _ db: Database, deviceId: String, existing: ColdHourBlock, incoming: ColdHourBlock
    ) throws -> ColdHourBlock {
        try mergeColdBlocks(existing: existing, incoming: incoming) { primary, row in
            try db.execute(sql: """
                INSERT INTO hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT(deviceId, ts, ts_source) DO NOTHING
                """, arguments: [deviceId, row.ts, row.tsSource, row.bpm, row.recvMs])
            // A provisional hot primary can have routed a replay of the cold primary to the alt table.
            try db.execute(sql: "DELETE FROM hrSampleAlt WHERE deviceId = ? AND ts = ? AND ts_source = ?",
                           arguments: [deviceId, primary.ts, primary.tsSource])
        }
    }

    /// Move (or losslessly merge on colliding `(to, hourTs)`) up to `limit` `coldHourBlock` rows from
    /// `from` onto canonical destination `to` inside the caller's write transaction.
    ///
    /// Non-colliding hours are moved in place via `UPDATE` with zero decompression. Colliding hours
    /// decode both blocks (verifying SHA-256), merge with canonical `to` winning per-row PK ties
    /// (plus `rrInterval` promotion rules), re-encode + round-trip verify, upsert into `to`, and
    /// delete `from`. Returns the number of source hour rows processed.
    static func moveColdHourBlocks(_ db: Database, from: String, to: String, limit: Int? = nil) throws -> Int {
        guard from != to else { return 0 }
        let hours: [Int64]
        if let limit {
            hours = try Int64.fetchAll(
                db,
                sql: "SELECT hourTs FROM coldHourBlock WHERE deviceId = ? ORDER BY hourTs ASC LIMIT ?",
                arguments: [from, limit]
            )
        } else {
            hours = try Int64.fetchAll(
                db,
                sql: "SELECT hourTs FROM coldHourBlock WHERE deviceId = ? ORDER BY hourTs ASC",
                arguments: [from]
            )
        }
        guard !hours.isEmpty else { return 0 }

        for hourTs in hours {
            if let destRow = try Row.fetchOne(db, sql: """
                SELECT codecVersion, payload, sha256 FROM coldHourBlock
                WHERE deviceId = ? AND hourTs = ?
                """, arguments: [to, hourTs]) {
                guard let srcRow = try Row.fetchOne(db, sql: """
                    SELECT codecVersion, payload, sha256 FROM coldHourBlock
                    WHERE deviceId = ? AND hourTs = ?
                    """, arguments: [from, hourTs]) else { continue }

                let destVersion: Int = destRow["codecVersion"]
                let srcVersion: Int = srcRow["codecVersion"]
                guard destVersion == ColdBlockCodec.currentVersion else {
                    throw ColdBlockCodecError.unsupportedCodecVersion(destVersion)
                }
                guard srcVersion == ColdBlockCodec.currentVersion else {
                    throw ColdBlockCodecError.unsupportedCodecVersion(srcVersion)
                }

                let destBlock = try ColdBlockCodec.decode(
                    destRow["payload"] as Data,
                    expectedSha256: destRow["sha256"] as String
                )
                let srcBlock = try ColdBlockCodec.decode(
                    srcRow["payload"] as Data,
                    expectedSha256: srcRow["sha256"] as String
                )
                let merged = try mergeAndPreserveAlternateHr(db, deviceId: to, existing: destBlock, incoming: srcBlock)
                let encoded = try ColdBlockCodec.encode(merged)
                let verified = try ColdBlockCodec.decode(encoded.payload, expectedSha256: encoded.sha256)
                guard verified == merged else {
                    throw ColdBlockCodecError.roundTripMismatch
                }

                try db.execute(sql: """
                    INSERT OR REPLACE INTO coldHourBlock
                        (deviceId, hourTs, codecVersion, sampleCount, rrCount, payload, sha256)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, arguments: [
                        to, hourTs, ColdBlockCodec.currentVersion,
                        merged.sampleCount, merged.rrCount, encoded.payload, encoded.sha256,
                    ])
                try db.execute(
                    sql: "DELETE FROM coldHourBlock WHERE deviceId = ? AND hourTs = ?",
                    arguments: [from, hourTs]
                )
            } else {
                try db.execute(
                    sql: "UPDATE coldHourBlock SET deviceId = ? WHERE deviceId = ? AND hourTs = ?",
                    arguments: [to, from, hourTs]
                )
            }
        }
        if !hours.isEmpty {
            Self.invalidateColdSummaryCache()
        }
        return hours.count
    }

    // MARK: - Transparent Reader Hydration Helpers (O(log N) PK range lookup)

    /// Fetch and decode all `coldHourBlock` rows overlapping `[from, to]` for `deviceId`.
    /// For recent 14-day queries this performs a single O(log N) `WITHOUT ROWID` PK range seek
    /// and returns `[]` immediately (<0.1 ms).
    static func fetchColdBlocks(_ db: Database, deviceId: String, from: Int, to: Int) throws -> [ColdHourBlock] {
        guard from <= to else { return [] }
        let startHour = floorHour(Int64(from))
        let endHour = floorHour(Int64(to))
        let rows = try Row.fetchAll(db, sql: """
            SELECT codecVersion, payload, sha256 FROM coldHourBlock
            WHERE deviceId = ? AND hourTs >= ? AND hourTs <= ?
            ORDER BY hourTs ASC
            """, arguments: [deviceId, startHour, endHour])
        guard !rows.isEmpty else { return [] }
        return try rows.map { row in
            let version: Int = row["codecVersion"]
            guard version == ColdBlockCodec.currentVersion else {
                throw ColdBlockCodecError.unsupportedCodecVersion(version)
            }
            return try ColdBlockCodec.decode(
                row["payload"] as Data,
                expectedSha256: row["sha256"] as String
            )
        }
    }

    static func hydrateHrSamples(
        _ db: Database, deviceId: String, from: Int, to: Int, limit: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [HRSample] {
        guard limit > 0 else { return [] }
        var measuredByTs: [Int: Int] = [:]
        for block in coldBlocks {
            for row in block.hr where row.ts >= Int64(from) && row.ts <= Int64(to) {
                measuredByTs[Int(row.ts)] = Int(row.bpm)
            }
        }
        let hotHr = try Row.fetchAll(db, sql: """
            SELECT ts, bpm FROM hrSample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            ORDER BY ts ASC
            """, arguments: [deviceId, from, to])
        for row in hotHr {
            let ts: Int = row["ts"]
            if measuredByTs[ts] == nil {
                measuredByTs[ts] = row["bpm"]
            }
        }
        let hotPpg = try Row.fetchAll(db, sql: """
            SELECT ts, CAST(ROUND(bpm) AS INTEGER) AS bpm FROM ppgHrSample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            ORDER BY ts ASC
            """, arguments: [deviceId, from, to])
        var merged = measuredByTs
        for row in hotPpg {
            let ts: Int = row["ts"]
            if merged[ts] == nil {
                merged[ts] = row["bpm"]
            }
        }
        return merged.keys.sorted().prefix(limit).map { ts in
            HRSample(ts: ts, bpm: merged[ts]!)
        }
    }

    static func hydrateHrBuckets(
        _ db: Database, deviceId: String, from: Int, to: Int, bucket: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [HRBucket] {
        // Track ALL measured timestamps (including `bpm == 0`) so SQL's `NOT EXISTS (SELECT 1 FROM hrSample)`
        // anti-join parity holds identically for `bpm == 0` rows while only `bpm > 0` rows enter bucket averages.
        var allMeasuredTs = Set<Int>()
        var measuredByTs: [Int: Double] = [:]
        for block in coldBlocks {
            for row in block.hr where row.ts >= Int64(from) && row.ts <= Int64(to) {
                let ts = Int(row.ts)
                allMeasuredTs.insert(ts)
                if row.bpm > 0 {
                    measuredByTs[ts] = Double(row.bpm)
                }
            }
        }
        let hotHr = try Row.fetchAll(db, sql: """
            SELECT ts, bpm FROM hrSample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            """, arguments: [deviceId, from, to])
        for row in hotHr {
            let ts: Int = row["ts"]
            let bpm: Int = row["bpm"]
            if allMeasuredTs.insert(ts).inserted, bpm > 0 {
                measuredByTs[ts] = Double(bpm)
            }
        }
        var points: [(ts: Int, bpm: Double, conf: Double)] = measuredByTs.map { ($0.key, $0.value, 1.0) }
        let hotPpg = try Row.fetchAll(db, sql: """
            SELECT ts, bpm, conf FROM ppgHrSample
            WHERE deviceId = ? AND ts >= ? AND ts <= ? AND bpm > 0
            """, arguments: [deviceId, from, to])
        for row in hotPpg {
            let ts: Int = row["ts"]
            if !allMeasuredTs.contains(ts) {
                points.append((ts, row["bpm"], row["conf"]))
            }
        }
        struct Acc {
            var sumBpm: Double = 0
            var count: Int = 0
            var minBpm: Double = .infinity
            var maxBpm: Double = -.infinity
            var minConf: Double = 1.0
            var distinctTs: Set<Int> = []
        }
        var byBucket: [Int: Acc] = [:]
        for p in points {
            let key = (p.ts / bucket) * bucket
            var acc = byBucket[key] ?? Acc()
            acc.sumBpm += p.bpm
            acc.count += 1
            if p.bpm < acc.minBpm { acc.minBpm = p.bpm }
            if p.bpm > acc.maxBpm { acc.maxBpm = p.bpm }
            if p.conf < acc.minConf { acc.minConf = p.conf }
            acc.distinctTs.insert(p.ts)
            byBucket[key] = acc
        }
        return byBucket.keys.sorted().map { key in
            let acc = byBucket[key]!
            return HRBucket(
                ts: key,
                bpm: acc.sumBpm / Double(acc.count),
                minBpm: acc.minBpm,
                maxBpm: acc.maxBpm,
                conf: acc.minConf,
                sampleSeconds: acc.distinctTs.count
            )
        }
    }

    static func hasColdHrInWindow(_ db: Database, deviceId: String, from: Int, to: Int) throws -> Bool {
        let blocks = try fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
        let f = Int64(from), t = Int64(to)
        return blocks.contains { block in
            block.hr.contains { $0.ts >= f && $0.ts <= t }
        }
    }

    static func hydrateGravitySamples(
        _ db: Database, deviceId: String, from: Int, to: Int, limit: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [GravitySample] {
        guard limit > 0 else { return [] }
        var byTs: [Int: GravitySample] = [:]
        let f = Int64(from), t = Int64(to)
        for block in coldBlocks {
            for row in block.gravity where row.ts >= f && row.ts <= t {
                let ts = Int(row.ts)
                byTs[ts] = GravitySample(ts: ts, x: row.x, y: row.y, z: row.z, dynAccel: row.dynAccel)
            }
        }
        let hot = try Row.fetchAll(db, sql: """
            SELECT ts, x, y, z, dynAccel FROM gravitySample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            ORDER BY ts ASC
            """, arguments: [deviceId, from, to])
        for row in hot {
            let ts: Int = row["ts"]
            if byTs[ts] == nil {
                byTs[ts] = GravitySample(ts: ts, x: row["x"], y: row["y"], z: row["z"], dynAccel: row["dynAccel"])
            }
        }
        return byTs.keys.sorted().prefix(limit).map { byTs[$0]! }
    }

    static func hydrateSkinTempSamples(
        _ db: Database, deviceId: String, from: Int, to: Int, limit: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [SkinTempSample] {
        guard limit > 0 else { return [] }
        var byTs: [Int: SkinTempSample] = [:]
        let f = Int64(from), t = Int64(to)
        for block in coldBlocks {
            for row in block.skinTemp where row.ts >= f && row.ts <= t {
                let ts = Int(row.ts)
                byTs[ts] = SkinTempSample(
                    ts: ts, raw: Int(row.raw),
                    aux1Raw: row.aux1Raw.map(Int.init),
                    aux2Raw: row.aux2Raw.map(Int.init)
                )
            }
        }
        let hot = try Row.fetchAll(db, sql: """
            SELECT ts, raw, aux1Raw, aux2Raw FROM skinTempSample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            ORDER BY ts ASC
            """, arguments: [deviceId, from, to])
        for row in hot {
            let ts: Int = row["ts"]
            if byTs[ts] == nil {
                byTs[ts] = SkinTempSample(ts: ts, raw: row["raw"], aux1Raw: row["aux1Raw"], aux2Raw: row["aux2Raw"])
            }
        }
        return byTs.keys.sorted().prefix(limit).map { byTs[$0]! }
    }

    static func hydrateSleepStateSamples(
        _ db: Database, deviceId: String, from: Int, to: Int, limit: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [SleepStateSample] {
        guard limit > 0 else { return [] }
        var byTs: [Int: SleepStateSample] = [:]
        let f = Int64(from), t = Int64(to)
        for block in coldBlocks {
            for row in block.sleepState where row.ts >= f && row.ts <= t {
                let ts = Int(row.ts)
                byTs[ts] = SleepStateSample(ts: ts, state: Int(row.state), rawByte: row.rawByte.map(Int.init))
            }
        }
        let hot = try Row.fetchAll(db, sql: """
            SELECT ts, state, rawByte FROM sleepStateSample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            ORDER BY ts ASC
            """, arguments: [deviceId, from, to])
        for row in hot {
            let ts: Int = row["ts"]
            if byTs[ts] == nil {
                byTs[ts] = SleepStateSample(ts: ts, state: row["state"], rawByte: row["rawByte"])
            }
        }
        return byTs.keys.sorted().prefix(limit).map { byTs[$0]! }
    }

    static func hydrateStepSamples(
        _ db: Database, deviceId: String, from: Int, to: Int, limit: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [StepSample] {
        guard limit > 0 else { return [] }
        var byTs: [Int: StepSample] = [:]
        let f = Int64(from), t = Int64(to)
        for block in coldBlocks {
            for row in block.steps where row.ts >= f && row.ts <= t {
                let ts = Int(row.ts)
                byTs[ts] = StepSample(ts: ts, counter: Int(row.counter), activityClass: row.activityClass.map(Int.init))
            }
        }
        let hot = try Row.fetchAll(db, sql: """
            SELECT ts, counter, activityClass FROM stepSample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            ORDER BY ts ASC
            """, arguments: [deviceId, from, to])
        for row in hot {
            let ts: Int = row["ts"]
            if byTs[ts] == nil {
                byTs[ts] = StepSample(ts: ts, counter: row["counter"], activityClass: row["activityClass"])
            }
        }
        return byTs.keys.sorted().prefix(limit).map { byTs[$0]! }
    }

    static func latestColdStepSampleBefore(_ db: Database, deviceId: String, before: Int) throws -> StepSample? {
        let maxHour = floorHour(Int64(before) - 1)
        let rows = try Row.fetchAll(db, sql: """
            SELECT codecVersion, payload, sha256 FROM coldHourBlock
            WHERE deviceId = ? AND hourTs <= ?
            ORDER BY hourTs DESC
            """, arguments: [deviceId, maxHour])
        let cutoff = Int64(before)
        for row in rows {
            let version: Int = row["codecVersion"]
            guard version == ColdBlockCodec.currentVersion else {
                throw ColdBlockCodecError.unsupportedCodecVersion(version)
            }
            let block = try ColdBlockCodec.decode(
                row["payload"] as Data,
                expectedSha256: row["sha256"] as String
            )
            if let match = block.steps.last(where: { $0.ts < cutoff }) {
                return StepSample(
                    ts: Int(match.ts),
                    counter: Int(match.counter),
                    activityClass: match.activityClass.map(Int.init)
                )
            }
        }
        return nil
    }

    /// SQLite-faithful `ORDER BY ts ASC, ord ASC, rrMs ASC, seq ASC` comparator (NULL `ord` sorts first).
    private static func rrSqliteOrder(_ lhs: ColdRrRow, _ rhs: ColdRrRow) -> Bool {
        if lhs.ts != rhs.ts { return lhs.ts < rhs.ts }
        switch (lhs.ord, rhs.ord) {
        case (nil, nil): break
        case (nil, .some): return true
        case (.some, nil): return false
        case let (l?, r?): if l != r { return l < r }
        }
        if lhs.rrMs != rhs.rrMs { return lhs.rrMs < rhs.rrMs }
        return lhs.seq < rhs.seq
    }

    private static func mergedRrRows(
        _ db: Database, deviceId: String, from: Int, to: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [ColdRrRow] {
        var byPk: [RrPrimaryKey: ColdRrRow] = [:]
        let f = Int64(from), t = Int64(to)
        for block in coldBlocks {
            for row in block.rr where row.ts >= f && row.ts <= t {
                byPk[RrPrimaryKey(ts: row.ts, rrMs: row.rrMs, seq: row.seq)] = row
            }
        }
        let hot = try Row.fetchAll(db, sql: """
            SELECT ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, transport, ts_source, recv_ms
            FROM rrInterval
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            """, arguments: [deviceId, from, to])
        for row in hot {
            let item = ColdRrRow(
                ts: row["ts"], rrMs: row["rrMs"], seq: row["seq"], synced: row["synced"],
                ord: row["ord"], srcChannel: row["srcChannel"], tsSuspect: row["tsSuspect"],
                transport: row["transport"], tsSource: row["ts_source"], recvMs: row["recv_ms"]
            )
            let pk = RrPrimaryKey(ts: item.ts, rrMs: item.rrMs, seq: item.seq)
            if let existing = byPk[pk] {
                byPk[pk] = mergeRrRow(existing: existing, incoming: item)
            } else {
                byPk[pk] = item
            }
        }
        return Array(byPk.values)
    }

    static func hydrateRrCandidateRows(
        _ db: Database,
        deviceId: String,
        fetchFrom: Int,
        fetchTo: Int,
        candidateLimit: Int,
        isOuraCandidate: Bool,
        coldBlocks: [ColdHourBlock]
    ) throws -> [RRInterval] {
        let excludedChannel = Int64(RRSourceChannel.spo2Ibi.rawValue)
        var filtered = try mergedRrRows(db, deviceId: deviceId, from: fetchFrom, to: fetchTo, coldBlocks: coldBlocks)
            .filter { row in
                (row.tsSuspect == nil || row.tsSuspect != 1)
                    && (row.srcChannel == nil || row.srcChannel != excludedChannel)
            }

        if isOuraCandidate {
            var greenCounts: [Int64: Int] = [:]
            var ampCounts: [Int64: Int] = [:]
            for row in filtered {
                guard let ch = row.srcChannel, ch == 1 || ch == 3 || ch == 4 else { continue }
                let h = row.ts / 3600
                if ch == 1 {
                    greenCounts[h, default: 0] += 1
                } else {
                    ampCounts[h, default: 0] += 1
                }
            }
            filtered = filtered.filter { row in
                guard let ch = row.srcChannel, ch == 1 || ch == 3 || ch == 4 else { return true }
                let h = row.ts / 3600
                let preferGreen = greenCounts[h, default: 0] > ampCounts[h, default: 0]
                return (ch == 1) == preferGreen
            }
        }

        filtered.sort(by: rrSqliteOrder)
        return filtered.prefix(candidateLimit).map { row in
            RRInterval(
                ts: Int(row.ts),
                rrMs: Int(row.rrMs),
                srcChannel: row.srcChannel.flatMap { RRSourceChannel(rawValue: Int($0)) },
                transport: row.transport.flatMap { RRTransport(rawValue: Int($0)) },
                ord: row.ord.map(Int.init),
                seq: Int(row.seq)
            )
        }
    }

    static func hydrateRawRrIntervals(
        _ db: Database, deviceId: String, from: Int, to: Int, limit: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [RRInterval] {
        guard limit > 0 else { return [] }
        let excludedChannel = Int64(RRSourceChannel.spo2Ibi.rawValue)
        var filtered = try mergedRrRows(db, deviceId: deviceId, from: from, to: to, coldBlocks: coldBlocks)
            .filter { row in
                (row.tsSuspect == nil || row.tsSuspect != 1)
                    && (row.srcChannel == nil || row.srcChannel != excludedChannel)
            }
        filtered.sort(by: rrSqliteOrder)
        return filtered.prefix(limit).map { row in
            RRInterval(
                ts: Int(row.ts),
                rrMs: Int(row.rrMs),
                srcChannel: row.srcChannel.flatMap { RRSourceChannel(rawValue: Int($0)) },
                transport: row.transport.flatMap { RRTransport(rawValue: Int($0)) },
                ord: row.ord.map(Int.init),
                seq: Int(row.seq)
            )
        }
    }

    // MARK: - Additional Swift >14d Hydration & Compaction-Stable Fingerprint Helpers (H2 / M2 / L3)

    /// Earliest HR timestamp across all devices in `coldHourBlock`, or `nil` when none exists.
    static func earliestColdHrTs(_ db: Database) throws -> Int? {
        let deviceIds = try String.fetchAll(db, sql: """
            WITH RECURSIVE ids(id) AS (
                SELECT MIN(deviceId) FROM coldHourBlock
                UNION ALL
                SELECT (SELECT MIN(deviceId) FROM coldHourBlock WHERE deviceId > ids.id) FROM ids
                WHERE ids.id IS NOT NULL
            )
            SELECT id FROM ids WHERE id IS NOT NULL
            """)
        var best: Int? = nil
        for dev in deviceIds {
            let rows = try Row.fetchAll(db, sql: """
                SELECT hourTs, codecVersion, payload, sha256 FROM coldHourBlock
                WHERE deviceId = ? AND sampleCount > 0
                ORDER BY hourTs ASC
                """, arguments: [dev])
            for row in rows {
                let hourTs: Int64 = row["hourTs"]
                if let best, Int64(best) <= hourTs { break }
                let version: Int = row["codecVersion"]
                guard version == ColdBlockCodec.currentVersion else {
                    throw ColdBlockCodecError.unsupportedCodecVersion(version)
                }
                let block = try ColdBlockCodec.decode(
                    row["payload"] as Data,
                    expectedSha256: row["sha256"] as String
                )
                if let first = block.hr.first {
                    let ts = Int(first.ts)
                    if best == nil || ts < best! { best = ts }
                    break
                }
            }
        }
        return best
    }

    /// Latest HR timestamp in `coldHourBlock` for `deviceId` (skipping decode when `hotMax` is already newer).
    static func latestColdHrTs(_ db: Database, deviceId: String, hotMax: Int?) throws -> Int? {
        let rows = try Row.fetchAll(db, sql: """
            SELECT hourTs, codecVersion, payload, sha256 FROM coldHourBlock
            WHERE deviceId = ? AND sampleCount > 0
            ORDER BY hourTs DESC
            """, arguments: [deviceId])
        for row in rows {
            let hourTs: Int64 = row["hourTs"]
            if let hotMax, Int64(hotMax) >= hourTs &+ 3599 { return nil }
            let version: Int = row["codecVersion"]
            guard version == ColdBlockCodec.currentVersion else {
                throw ColdBlockCodecError.unsupportedCodecVersion(version)
            }
            let block = try ColdBlockCodec.decode(
                row["payload"] as Data,
                expectedSha256: row["sha256"] as String
            )
            if let last = block.hr.last {
                return Int(last.ts)
            }
        }
        return nil
    }

    static func coldStepTimestampCoverage(
        _ db: Database, deviceId: String, from: Int, to: Int, hotFirst: Int?, hotLast: Int?
    ) throws -> (first: Int?, last: Int?) {
        guard from < to else { return (hotFirst, hotLast) }
        let blocks = try fetchColdBlocks(db, deviceId: deviceId, from: from, to: to - 1)
        guard !blocks.isEmpty else { return (hotFirst, hotLast) }
        let f = Int64(from), t = Int64(to)
        var firstTs = hotFirst
        var lastTs = hotLast
        for block in blocks {
            for step in block.steps where step.ts >= f && step.ts < t {
                let ts = Int(step.ts)
                if firstTs == nil || ts < firstTs! { firstTs = ts }
                if lastTs == nil || ts > lastTs! { lastTs = ts }
            }
        }
        return (firstTs, lastTs)
    }

    static func hasColdStepActivityClasses(_ db: Database, deviceId: String, from: Int, to: Int) throws -> Bool {
        guard from < to else { return false }
        let blocks = try fetchColdBlocks(db, deviceId: deviceId, from: from, to: to - 1)
        let f = Int64(from), t = Int64(to)
        return blocks.contains { block in
            block.steps.contains { $0.ts >= f && $0.ts < t && $0.activityClass != nil }
        }
    }

    static func hydrateHrWindowStats(
        _ db: Database,
        primaryId: String,
        secondaryId: String,
        from: Int,
        to: Int,
        primaryCold: [ColdHourBlock],
        secondaryCold: [ColdHourBlock]
    ) throws -> HRWindowStats {
        func loadMergedMap(deviceId: String, cold: [ColdHourBlock]) throws -> [Int: Int] {
            var measuredByTs: [Int: Int] = [:]
            let f = Int64(from), t = Int64(to)
            for block in cold {
                for row in block.hr where row.ts >= f && row.ts <= t {
                    measuredByTs[Int(row.ts)] = Int(row.bpm)
                }
            }
            let hotHr = try Row.fetchAll(db, sql: """
                SELECT ts, bpm FROM hrSample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                """, arguments: [deviceId, from, to])
            for row in hotHr {
                let ts: Int = row["ts"]
                if measuredByTs[ts] == nil {
                    measuredByTs[ts] = row["bpm"]
                }
            }
            let hotPpg = try Row.fetchAll(db, sql: """
                SELECT ts, CAST(ROUND(bpm) AS INTEGER) AS bpm FROM ppgHrSample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                """, arguments: [deviceId, from, to])
            var out = measuredByTs
            for row in hotPpg {
                let ts: Int = row["ts"]
                if out[ts] == nil {
                    out[ts] = row["bpm"]
                }
            }
            return out
        }

        let primary = try loadMergedMap(deviceId: primaryId, cold: primaryCold)
        var combined: [Int: Int]
        if secondaryId == primaryId {
            combined = primary
        } else {
            combined = try loadMergedMap(deviceId: secondaryId, cold: secondaryCold)
            for (ts, bpm) in primary {
                combined[ts] = bpm
            }
        }
        guard !combined.isEmpty else { return HRWindowStats(n: 0, avg: nil, max: nil) }
        var sum = 0
        var maxBpm = Int.min
        for bpm in combined.values {
            sum += bpm
            if bpm > maxBpm { maxBpm = bpm }
        }
        return HRWindowStats(n: combined.count, avg: Double(sum) / Double(combined.count), max: maxBpm)
    }

    static func hydrateStepMinutes(
        _ db: Database, deviceId: String, from: Int, to: Int, coldBlocks: [ColdHourBlock]
    ) throws -> [StepMinute] {
        guard from < to else { return [] }
        var byTs: [Int: (counter: Int, activityClass: Int?)] = [:]
        let f = Int64(from), t = Int64(to)
        for block in coldBlocks {
            for row in block.steps where row.ts >= f && row.ts < t {
                byTs[Int(row.ts)] = (Int(row.counter), row.activityClass.map(Int.init))
            }
        }
        let hot = try Row.fetchAll(db, sql: """
            SELECT ts, counter, activityClass FROM stepSample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            ORDER BY ts ASC
            """, arguments: [deviceId, from, to])
        for row in hot {
            let ts: Int = row["ts"]
            if byTs[ts] == nil {
                byTs[ts] = (row["counter"], row["activityClass"])
            }
        }
        guard !byTs.isEmpty else { return [] }
        var byMinute: [Int: [(ts: Int, counter: Int, activityClass: Int?)]] = [:]
        for (ts, val) in byTs {
            let minute = (ts / 60) * 60
            byMinute[minute, default: []].append((ts, val.counter, val.activityClass))
        }
        return byMinute.keys.sorted().map { minute in
            let entries = byMinute[minute]!.sorted { $0.ts < $1.ts }
            var minC = Int.max, maxC = Int.min
            var walk = 0, run = 0, classed = 0
            for e in entries {
                if e.counter < minC { minC = e.counter }
                if e.counter > maxC { maxC = e.counter }
                if let cls = e.activityClass {
                    classed += 1
                    if cls == 1 { walk += 1 }
                    else if cls == 2 { run += 1 }
                }
            }
            var steps = max(0, maxC - minC)
            if steps > Self.impossibleStepsPerMinute {
                let counters = entries.map(\.counter)
                steps = zip(counters, counters.dropFirst()).reduce(0) { $0 + max(0, $1.1 - $1.0) }
            }
            return StepMinute(ts: minute, steps: steps, walkSeconds: walk, runSeconds: run, classSeconds: classed)
        }
    }

    static func hydrateGravityFingerprint(
        _ db: Database, deviceId: String, from: Int, to: Int, coldBlocks: [ColdHourBlock]
    ) throws -> (count: Int, maxTs: Int) {
        var tsSet = Set<Int>()
        let f = Int64(from), t = Int64(to)
        for block in coldBlocks {
            for row in block.gravity where row.ts >= f && row.ts <= t {
                tsSet.insert(Int(row.ts))
            }
        }
        let hotTs = try Int.fetchAll(db, sql: """
            SELECT ts FROM gravitySample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            """, arguments: [deviceId, from, to])
        for ts in hotTs { tsSet.insert(ts) }
        return (count: tsSet.count, maxTs: tsSet.max() ?? 0)
    }

    static func hydrateHrFingerprint(
        _ db: Database, deviceId: String, from: Int, to: Int, coldBlocks: [ColdHourBlock]
    ) throws -> (count: Int, maxTs: Int) {
        var tsSet = Set<Int>()
        let f = Int64(from), t = Int64(to)
        for block in coldBlocks {
            for row in block.hr where row.ts >= f && row.ts <= t {
                tsSet.insert(Int(row.ts))
            }
        }
        let hotTs = try Int.fetchAll(db, sql: """
            SELECT ts FROM hrSample
            WHERE deviceId = ? AND ts >= ? AND ts <= ?
            """, arguments: [deviceId, from, to])
        for ts in hotTs { tsSet.insert(ts) }
        return (count: tsSet.count, maxTs: tsSet.max() ?? 0)
    }

    struct ColdAnalysisSummary: Equatable, Sendable {
        var hrCount: Int = 0
        var hrMaxTs: Int = 0
        var rrCount: Int = 0
        var gravityCount: Int = 0
        var sleepStateCount: Int = 0
        var skinTempCount: Int = 0
        var stepCount: Int = 0
        var w5: Int = 0
        var w7: Int = 0
        var w5Tagged: Int = 0
        var w4History: Int = 0
    }

    public struct ColdSummaryCacheStats: Equatable, Sendable {
        public let hits: Int
        public let misses: Int
        public let blocksDecoded: Int
    }

    private struct ColdSummaryCacheKey: Hashable, Sendable {
        let storeKey: String
        let blockCount: Int
        let minHourTs: Int64
        let maxHourTs: Int64
        let sumSampleCount: Int64
        let sumRrCount: Int64
        let sumPayloadBytes: Int64
    }

    private final class ColdSummaryCacheBox: @unchecked Sendable {
        let lock = NSLock()
        var entries: [ColdSummaryCacheKey: ColdAnalysisSummary] = [:]
        var hits: Int = 0
        var misses: Int = 0
        var blocksDecoded: Int = 0
    }

    private static let coldSummaryCache = ColdSummaryCacheBox()

    public nonisolated static func invalidateColdSummaryCache() {
        coldSummaryCache.lock.lock()
        coldSummaryCache.entries.removeAll(keepingCapacity: false)
        coldSummaryCache.lock.unlock()
    }

    public nonisolated static func coldSummaryCacheStats() -> ColdSummaryCacheStats {
        coldSummaryCache.lock.lock()
        defer { coldSummaryCache.lock.unlock() }
        return ColdSummaryCacheStats(
            hits: coldSummaryCache.hits,
            misses: coldSummaryCache.misses,
            blocksDecoded: coldSummaryCache.blocksDecoded
        )
    }

    public nonisolated static func resetColdSummaryCacheStatsForTesting() {
        coldSummaryCache.lock.lock()
        coldSummaryCache.entries.removeAll(keepingCapacity: false)
        coldSummaryCache.hits = 0
        coldSummaryCache.misses = 0
        coldSummaryCache.blocksDecoded = 0
        coldSummaryCache.lock.unlock()
    }

    private static func resolveColdCacheStoreKey(_ db: Database, storeKey: String?) -> String? {
        if let storeKey, !storeKey.isEmpty { return storeKey }
        guard let rows = try? Row.fetchAll(db, sql: "PRAGMA database_list") else { return nil }
        for row in rows {
            let name: String = row["name"] ?? ""
            if name == "main" {
                let file: String = row["file"] ?? ""
                return file.isEmpty ? nil : "file:\(file)"
            }
        }
        return nil
    }

    /// Compaction-stable aggregate counts across `coldHourBlock` so `analysisFingerprint()`,
    /// cross-device `hrFingerprint()`, and hydrated storage counts stay O(1) (< 1 ms) on
    /// multi-year compacted stores via an in-memory cache keyed by the exact cold-table aggregate.
    static func coldAnalysisFingerprintSummary(
        _ db: Database,
        storeKey: String? = nil
    ) throws -> ColdAnalysisSummary? {
        guard let agg = try Row.fetchOne(db, sql: """
            SELECT COUNT(*) AS cnt,
                   COALESCE(MIN(hourTs), 0) AS minH,
                   COALESCE(MAX(hourTs), 0) AS maxH,
                   COALESCE(SUM(sampleCount), 0) AS sumS,
                   COALESCE(SUM(rrCount), 0) AS sumR,
                   COALESCE(SUM(LENGTH(payload)), 0) AS sumB
            FROM coldHourBlock
            """) else {
            return nil
        }
        let cnt: Int = agg["cnt"]
        guard cnt > 0 else { return nil }

        let resolvedStoreKey = resolveColdCacheStoreKey(db, storeKey: storeKey)
        let cacheKey: ColdSummaryCacheKey? = resolvedStoreKey.map { sk in
            ColdSummaryCacheKey(
                storeKey: sk,
                blockCount: cnt,
                minHourTs: agg["minH"],
                maxHourTs: agg["maxH"],
                sumSampleCount: agg["sumS"],
                sumRrCount: agg["sumR"],
                sumPayloadBytes: agg["sumB"]
            )
        }
        if let cacheKey {
            coldSummaryCache.lock.lock()
            if let cached = coldSummaryCache.entries[cacheKey] {
                coldSummaryCache.hits += 1
                coldSummaryCache.lock.unlock()
                return cached
            }
            coldSummaryCache.lock.unlock()
        }

        var summary = ColdAnalysisSummary()
        let rows = try Row.fetchAll(db, sql: "SELECT codecVersion, payload, sha256 FROM coldHourBlock")
        for row in rows {
            let version: Int = row["codecVersion"]
            guard version == ColdBlockCodec.currentVersion else {
                throw ColdBlockCodecError.unsupportedCodecVersion(version)
            }
            let block = try ColdBlockCodec.decode(
                row["payload"] as Data,
                expectedSha256: row["sha256"] as String
            )
            summary.hrCount += block.hr.count
            if let lastHr = block.hr.last {
                let ts = Int(lastHr.ts)
                if ts > summary.hrMaxTs { summary.hrMaxTs = ts }
            }
            summary.rrCount += block.rr.count
            summary.gravityCount += block.gravity.count
            summary.sleepStateCount += block.sleepState.count
            summary.skinTempCount += block.skinTemp.count
            summary.stepCount += block.steps.count
            for rr in block.rr {
                guard let ch = rr.srcChannel else { continue }
                let clean = rr.tsSuspect == nil || rr.tsSuspect != 1
                if ch == 5 || ch == 6 || ch == 7 { summary.w5Tagged += 1 }
                if ch == 5 && clean { summary.w5 += 1 }
                if ch == 7 && clean { summary.w7 += 1 }
                if ch == 8 { summary.w4History += 1 }
            }
        }

        coldSummaryCache.lock.lock()
        coldSummaryCache.misses += 1
        coldSummaryCache.blocksDecoded += rows.count
        if let cacheKey {
            if coldSummaryCache.entries.count >= 16 {
                coldSummaryCache.entries.removeAll(keepingCapacity: true)
            }
            coldSummaryCache.entries[cacheKey] = summary
        }
        coldSummaryCache.lock.unlock()
        return summary
    }

    struct HydratedDayStreamStats {
        let rc: Int, rm: Int, w5: Int, w7: Int, w4h: Int
        let gc: Int, gm: Int, zc: Int, zm: Int, tc: Int, tm: Int, bc: Int, bm: Int
    }

    static func hydrateDayStreamStats(
        _ db: Database,
        deviceId: String,
        from: Int,
        to: Int,
        rrFrom: Int,
        rrTo: Int,
        coldBlocks: [ColdHourBlock]
    ) throws -> HydratedDayStreamStats {
        let f = Int64(from), t = Int64(to)
        var gravTs = Set<Int>(), stepTs = Set<Int>(), tempTs = Set<Int>(), sleepTs = Set<Int>()
        for block in coldBlocks {
            for r in block.gravity where r.ts >= f && r.ts <= t { gravTs.insert(Int(r.ts)) }
            for r in block.steps where r.ts >= f && r.ts <= t { stepTs.insert(Int(r.ts)) }
            for r in block.skinTemp where r.ts >= f && r.ts <= t { tempTs.insert(Int(r.ts)) }
            for r in block.sleepState where r.ts >= f && r.ts <= t { sleepTs.insert(Int(r.ts)) }
        }
        for ts in try Int.fetchAll(db, sql: "SELECT ts FROM gravitySample WHERE deviceId = ? AND ts >= ? AND ts <= ?",
                                   arguments: [deviceId, from, to]) { gravTs.insert(ts) }
        for ts in try Int.fetchAll(db, sql: "SELECT ts FROM stepSample WHERE deviceId = ? AND ts >= ? AND ts <= ?",
                                   arguments: [deviceId, from, to]) { stepTs.insert(ts) }
        for ts in try Int.fetchAll(db, sql: "SELECT ts FROM skinTempSample WHERE deviceId = ? AND ts >= ? AND ts <= ?",
                                   arguments: [deviceId, from, to]) { tempTs.insert(ts) }
        for ts in try Int.fetchAll(db, sql: "SELECT ts FROM sleepStateSample WHERE deviceId = ? AND ts >= ? AND ts <= ?",
                                   arguments: [deviceId, from, to]) { sleepTs.insert(ts) }

        let rrRows = try mergedRrRows(db, deviceId: deviceId, from: rrFrom, to: rrTo, coldBlocks: coldBlocks)
            .filter { $0.tsSuspect == nil || $0.tsSuspect != 1 }
        let rrx = Int64(RRSourceChannel.spo2Ibi.rawValue)
        let w4hCode = Int64(RRSourceChannel.whoop4Historical.rawValue)
        var rc = 0, rm = 0, w5 = 0, w7 = 0, w4h = 0
        for r in rrRows {
            if r.srcChannel == nil || r.srcChannel != rrx {
                rc += 1
                let ts = Int(r.ts)
                if ts > rm { rm = ts }
            }
            if r.srcChannel == 5 { w5 += 1 }
            if r.srcChannel == 7 { w7 += 1 }
            if r.srcChannel == w4hCode { w4h += 1 }
        }
        return HydratedDayStreamStats(
            rc: rc, rm: rm, w5: w5, w7: w7, w4h: w4h,
            gc: gravTs.count, gm: gravTs.max() ?? 0,
            zc: stepTs.count, zm: stepTs.max() ?? 0,
            tc: tempTs.count, tm: tempTs.max() ?? 0,
            bc: sleepTs.count, bm: sleepTs.max() ?? 0
        )
    }

    /// O(log N) PK-scoped check for any WHOOP 5 tagged RR row (`srcChannel IN (5, 6, 7)`) in `coldHourBlock`.
    static func hasColdWhoop5TaggedRr(_ db: Database, deviceId: String) throws -> Bool {
        let rows = try Row.fetchAll(db, sql: """
            SELECT codecVersion, payload, sha256 FROM coldHourBlock
            WHERE deviceId = ? AND rrCount > 0
            ORDER BY hourTs DESC
            """, arguments: [deviceId])
        for row in rows {
            let version: Int = row["codecVersion"]
            guard version == ColdBlockCodec.currentVersion else {
                throw ColdBlockCodecError.unsupportedCodecVersion(version)
            }
            let block = try ColdBlockCodec.decode(
                row["payload"] as Data,
                expectedSha256: row["sha256"] as String
            )
            if block.rr.contains(where: { ch in
                guard let c = ch.srcChannel else { return false }
                return c == 5 || c == 6 || c == 7
            }) {
                return true
            }
        }
        return false
    }

    /// Hydrated gap-signal probe for `CoreRead.hasBiometricSignalInGap`.
    /// Returns `nil` when no `coldHourBlock` rows overlap `[lo, hi)` so the caller takes its fast SQL path.
    package nonisolated static func hasBiometricSignalInGapHydrated(
        _ db: Database, deviceId: String, from lo: Int, to hi: Int
    ) throws -> Bool? {
        guard lo < hi else { return false }
        let coldBlocks = try fetchColdBlocks(db, deviceId: deviceId, from: lo, to: hi - 1)
        guard !coldBlocks.isEmpty else { return nil }

        let f = Int64(lo), t = Int64(hi)
        var measuredHrTs = Set<Int>()
        for block in coldBlocks {
            for row in block.hr where row.ts >= f && row.ts < t {
                measuredHrTs.insert(Int(row.ts))
                if row.bpm >= 25 && row.bpm <= 240 { return true }
            }
            for row in block.gravity where row.ts >= f && row.ts < t {
                if row.x.isFinite && row.y.isFinite && row.z.isFinite
                    && abs(row.x) < 1e308 && abs(row.y) < 1e308 && abs(row.z) < 1e308
                    && (row.x != 0 || row.y != 0 || row.z != 0) {
                    return true
                }
            }
        }
        let hotHr = try Row.fetchAll(db, sql: """
            SELECT ts, bpm FROM hrSample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            """, arguments: [deviceId, lo, hi])
        for row in hotHr {
            let ts: Int = row["ts"]
            let bpm: Int = row["bpm"]
            if measuredHrTs.insert(ts).inserted, bpm >= 25 && bpm <= 240 { return true }
        }
        let hotGrav = try Bool.fetchOne(db, sql: """
            SELECT EXISTS(
                SELECT 1 FROM gravitySample
                WHERE deviceId = ? AND ts >= ? AND ts < ?
                  AND x IS NOT NULL AND y IS NOT NULL AND z IS NOT NULL
                  AND abs(x) < 1e308 AND abs(y) < 1e308 AND abs(z) < 1e308
                  AND (x <> 0 OR y <> 0 OR z <> 0)
            )
            """, arguments: [deviceId, lo, hi]) ?? false
        if hotGrav { return true }

        let hotPpg = try Row.fetchAll(db, sql: """
            SELECT ts, CAST(ROUND(bpm) AS INTEGER) AS bpm FROM ppgHrSample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            """, arguments: [deviceId, lo, hi])
        for row in hotPpg {
            let ts: Int = row["ts"]
            let bpm: Int = row["bpm"]
            if !measuredHrTs.contains(ts) && bpm >= 25 && bpm <= 240 { return true }
        }
        return false
    }

    /// Hydrated row projection for `CoreRead.effortTrace` (keeping `Q14_sw_effort_trace_join` SQL untouched).
    package struct ColdEffortTraceRow: Sendable {
        package let ts: Int
        package let bpm: Int
        package let tsSource: String
        package let auxFields: Data?
        package let sleepRawByte: Int?
        package let hasAlt: Bool
    }

    /// Returns `nil` when no `coldHourBlock` overlaps `[from, to]` so `CoreRead.effortTrace` uses its SQL fast path.
    package nonisolated static func hydrateEffortTraceRows(
        _ db: Database, deviceId: String, from: Int, to: Int
    ) throws -> [ColdEffortTraceRow]? {
        guard from <= to else { return nil }
        let coldBlocks = try fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
        guard !coldBlocks.isEmpty else { return nil }

        let f = Int64(from), t = Int64(to)
        let (hrByTs, alternateHr) = try mergedTimedHr(db, deviceId: deviceId, from: from, through: to, coldBlocks: coldBlocks)
        guard !hrByTs.isEmpty else { return [] }
        var sleepRawByTs: [Int: Int] = [:]
        for block in coldBlocks {
            for row in block.sleepState where row.ts >= f && row.ts <= t {
                if let rb = row.rawByte { sleepRawByTs[Int(row.ts)] = Int(rb) }
            }
        }

        let hotSleep = try Row.fetchAll(db, sql: """
            SELECT ts, rawByte FROM sleepStateSample
            WHERE deviceId = ? AND ts BETWEEN ? AND ?
            """, arguments: [deviceId, from, to])
        for row in hotSleep {
            let ts: Int = row["ts"]
            if sleepRawByTs[ts] == nil, let rb: Int = row["rawByte"] {
                sleepRawByTs[ts] = rb
            }
        }

        var auxByTs: [Int: Data] = [:]
        let hotAux = try Row.fetchAll(db, sql: """
            SELECT ts, fields FROM v18AuxSample
            WHERE deviceId = ? AND ts BETWEEN ? AND ?
            """, arguments: [deviceId, from, to])
        for row in hotAux {
            let ts: Int = row["ts"]
            if let blob: Data = row["fields"] { auxByTs[ts] = blob }
        }

        let altTs = Set(alternateHr.values.map(\.ts))

        return hrByTs.keys.sorted().map { ts in
            let hr = hrByTs[ts]!
            return ColdEffortTraceRow(
                ts: ts,
                bpm: hr.bpm,
                tsSource: hr.tsSource,
                auxFields: auxByTs[ts],
                sleepRawByte: sleepRawByTs[ts],
                hasAlt: altTs.contains(ts)
            )
        }
    }

    // MARK: - L2 Secondary SwiftCore Hydration Helpers

    /// Hydrated HR trace for `CoreRead.recoveryTrace` (`ts_source = 'phone-receipt' AND recv_ms / 1000 = ts`).
    /// Returns `nil` when no `coldHourBlock` overlaps `[from, to]` so caller takes its SQL fast path.
    package nonisolated static func hydrateRecoveryTraceHr(
        _ db: Database, deviceId: String, from: Int, to: Int
    ) throws -> [HRSample]? {
        guard from <= to else { return nil }
        let coldBlocks = try fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
        guard !coldBlocks.isEmpty else { return nil }

        let f = Int64(from), t = Int64(to)
        var byTs: [Int: (bpm: Int, tsSource: String, recvMs: Int64?)] = [:]
        for block in coldBlocks {
            for row in block.hr where row.ts >= f && row.ts <= t {
                byTs[Int(row.ts)] = (Int(row.bpm), row.tsSource, row.recvMs)
            }
        }
        let hot = try Row.fetchAll(db, sql: """
            SELECT ts, bpm, ts_source, recv_ms FROM hrSample
            WHERE deviceId = ? AND ts BETWEEN ? AND ?
            """, arguments: [deviceId, from, to])
        for row in hot {
            let ts: Int = row["ts"]
            if byTs[ts] == nil {
                byTs[ts] = (row["bpm"], row["ts_source"], row["recv_ms"])
            }
        }
        var out: [HRSample] = []
        for ts in byTs.keys.sorted() {
            let entry = byTs[ts]!
            if entry.tsSource == "phone-receipt", let rx = entry.recvMs, rx / 1000 == Int64(ts) {
                out.append(HRSample(ts: ts, bpm: entry.bpm))
            }
        }
        return out
    }

    /// Hydrated `sleepStateSample` map `[ts: state]` over `[from, toExclusive)` for `CoreRead.sleepRegularity`.
    /// Returns `nil` when no `coldHourBlock` overlaps `[from, toExclusive - 1]` so caller takes its SQL fast path.
    package nonisolated static func hydrateSleepStateMap(
        _ db: Database, deviceId: String, from: Int, toExclusive: Int
    ) throws -> [Int: Int]? {
        guard from < toExclusive else { return nil }
        let coldBlocks = try fetchColdBlocks(db, deviceId: deviceId, from: from, to: toExclusive - 1)
        guard !coldBlocks.isEmpty else { return nil }

        let f = Int64(from), t = Int64(toExclusive)
        var stateByTs: [Int: Int] = [:]
        for block in coldBlocks {
            for row in block.sleepState where row.ts >= f && row.ts < t {
                stateByTs[Int(row.ts)] = Int(row.state)
            }
        }
        let hot = try Row.fetchAll(db, sql: """
            SELECT ts, state FROM sleepStateSample
            WHERE deviceId = ? AND ts >= ? AND ts < ?
            """, arguments: [deviceId, from, toExclusive])
        for row in hot {
            let ts: Int = row["ts"]
            if stateByTs[ts] == nil {
                stateByTs[ts] = row["state"]
            }
        }
        return stateByTs
    }

    /// Earliest non-suspect RR timestamp in `coldHourBlock` for `deviceId`, scanning ascending `hourTs`
    /// and short-circuiting on first match or once `hourTs > upperBound`.
    static func earliestColdRrTs(
        _ db: Database,
        deviceId: String,
        labelledWhoop5Only: Bool,
        upperBound: Int?
    ) throws -> Int? {
        let rows = try Row.fetchAll(db, sql: """
            SELECT hourTs, codecVersion, payload, sha256 FROM coldHourBlock
            WHERE deviceId = ? AND rrCount > 0
            ORDER BY hourTs ASC
            """, arguments: [deviceId])
        for row in rows {
            let hourTs: Int64 = row["hourTs"]
            if let upperBound, hourTs > Int64(upperBound) { return nil }
            let version: Int = row["codecVersion"]
            guard version == ColdBlockCodec.currentVersion else {
                throw ColdBlockCodecError.unsupportedCodecVersion(version)
            }
            let block = try ColdBlockCodec.decode(
                row["payload"] as Data,
                expectedSha256: row["sha256"] as String
            )
            for rr in block.rr {
                guard rr.tsSuspect == nil || rr.tsSuspect != 1 else { continue }
                if labelledWhoop5Only {
                    guard rr.srcChannel == 5 || rr.srcChannel == 7 else { continue }
                }
                return Int(rr.ts)
            }
        }
        return nil
    }

    static func hasColdWhoop4HistoricalRr(_ db: Database, deviceId: String) throws -> Bool {
        let rows = try Row.fetchAll(db, sql: """
            SELECT codecVersion, payload, sha256 FROM coldHourBlock
            WHERE deviceId = ? AND rrCount > 0
            ORDER BY hourTs DESC
            """, arguments: [deviceId])
        for row in rows {
            let version: Int = row["codecVersion"]
            guard version == ColdBlockCodec.currentVersion else {
                throw ColdBlockCodecError.unsupportedCodecVersion(version)
            }
            let block = try ColdBlockCodec.decode(
                row["payload"] as Data,
                expectedSha256: row["sha256"] as String
            )
            if block.rr.contains(where: { $0.srcChannel == 8 }) {
                return true
            }
        }
        return false
    }

    static func hydrateHrDifferingSeconds(
        _ db: Database, deviceId: String, from: Int, to: Int, coldBlocks: [ColdHourBlock]
    ) throws -> Int {
        let (primary, alternate) = try mergedTimedHr(db, deviceId: deviceId, from: from, through: to, coldBlocks: coldBlocks)
        return Set(alternate.values.lazy.filter { row in
            primary[row.ts].map { $0.bpm != row.bpm } == true
        }.map(\.ts)).count
    }

    static func hydrateRawSampleCountsByDevice(
        _ db: Database, from: Int, to: Int
    ) throws -> [(String, Int)]? {
        let startHour = floorHour(Int64(from))
        let endHour = floorHour(Int64(to))
        let coldDevices = try String.fetchAll(db, sql: """
            SELECT DISTINCT deviceId FROM coldHourBlock
            WHERE hourTs >= ? AND hourTs <= ?
            """, arguments: [startHour, endHour])
        guard !coldDevices.isEmpty else { return nil }

        let coldDeviceSet = Set(coldDevices)
        var totals: [String: Int] = [:]

        // PPG HR is never compacted; always hot.
        for row in try Row.fetchAll(db, sql: """
            SELECT deviceId, COUNT(*) AS n FROM ppgHrSample
            WHERE ts >= ? AND ts <= ? GROUP BY deviceId
            """, arguments: [from, to]) {
            let d: String = row["deviceId"]
            let n: Int = row["n"]
            if !d.isEmpty && n > 0 { totals[d, default: 0] += n }
        }
        // Hot HR and gravity for devices WITHOUT overlapping cold blocks.
        for row in try Row.fetchAll(db, sql: """
            SELECT deviceId, SUM(n) AS total FROM (
                SELECT deviceId, COUNT(*) AS n FROM hrSample WHERE ts >= ? AND ts <= ? GROUP BY deviceId
                UNION ALL
                SELECT deviceId, COUNT(*) AS n FROM gravitySample WHERE ts >= ? AND ts <= ? GROUP BY deviceId
            ) GROUP BY deviceId
            """, arguments: [from, to, from, to]) {
            let d: String = row["deviceId"]
            let n: Int = row["total"]
            if !d.isEmpty && !coldDeviceSet.contains(d) && n > 0 {
                totals[d, default: 0] += n
            }
        }
        // Hydrated (PK-deduplicated cold + hot) HR and gravity for devices WITH overlapping cold blocks.
        for dev in coldDevices where !dev.isEmpty {
            let blocks = try fetchColdBlocks(db, deviceId: dev, from: from, to: to)
            let hrCount = try hydrateHrFingerprint(db, deviceId: dev, from: from, to: to, coldBlocks: blocks).count
            let gravCount = try hydrateGravityFingerprint(db, deviceId: dev, from: from, to: to, coldBlocks: blocks).count
            let sum = hrCount + gravCount
            if sum > 0 { totals[dev, default: 0] += sum }
        }
        return totals.filter { !$0.key.isEmpty && $0.value > 0 }
            .sorted { $0.key < $1.key }
            .map { ($0.key, $0.value) }
    }

    // MARK: - Hydrated DAO Read Models & APIs (Phase A3 `store.*` RPCs)

    public struct DaoHrRow: Sendable, Equatable {
        public let ts: Int
        public let bpm: Int
        public let synced: Int
    }

    public struct DaoHrTimedRow: Sendable, Equatable {
        public let ts: Int
        public let bpm: Int
        public let tsSource: String
        public let recvMs: Int64?
        public let alt: Int
    }

    public struct DaoRrTimedRow: Sendable, Equatable {
        public let ts: Int
        public let rrMs: Int
        public let tsSource: String
        public let recvMs: Int64?
    }

    public struct DaoClaspRrRow: Sendable, Equatable {
        public let ts: Int
        public let rrMs: Int
        public let srcChannel: Int
        public let tsSource: String
    }

    public struct DaoRrRow: Sendable, Equatable {
        public let ts: Int
        public let rrMs: Int
        public let seq: Int
        public let synced: Int
        public let ord: Int?
        public let srcChannel: Int?
        public let tsSuspect: Int?
    }

    public struct DaoGravityRow: Sendable, Equatable {
        public let ts: Int
        public let x: Double
        public let y: Double
        public let z: Double
        public let synced: Int
        public let dynAccel: Double?
    }

    public struct DaoSkinTempRow: Sendable, Equatable {
        public let ts: Int
        public let raw: Int
        public let synced: Int
        public let aux1Raw: Int?
        public let aux2Raw: Int?
    }

    public struct DaoStorageCounts: Sendable, Equatable {
        public let hr: Int
        public let rr: Int
        public let skinTemp: Int
        public let steps: Int
        public let sleepState: Int
        public let gravity: Int
        public let coldHourBlock: Int
    }

    public nonisolated func daoHrSamples(
        deviceId: String, from: Int, to: Int, limit: Int, includePpg: Bool
    ) async throws -> [DaoHrRow] {
        guard limit > 0, from <= to else { return [] }
        return try await asyncRead { db in
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
            if coldBlocks.isEmpty {
                if includePpg {
                    return try Row.fetchAll(db, sql: """
                        SELECT ts, bpm, synced FROM (
                            SELECT ts, bpm, synced FROM hrSample
                            WHERE deviceId = ? AND ts >= ? AND ts <= ?
                            UNION ALL
                            SELECT p.ts, CAST(ROUND(p.bpm) AS INTEGER) AS bpm, 0 AS synced FROM ppgHrSample p
                            WHERE p.deviceId = ? AND p.ts >= ? AND p.ts <= ?
                              AND NOT EXISTS (
                                SELECT 1 FROM hrSample h
                                WHERE h.deviceId = p.deviceId AND h.ts = p.ts)
                        ) ORDER BY ts ASC LIMIT ?
                        """, arguments: [deviceId, from, to, deviceId, from, to, limit])
                        .map { DaoHrRow(ts: $0["ts"], bpm: $0["bpm"], synced: $0["synced"]) }
                } else {
                    return try Row.fetchAll(db, sql: """
                        SELECT ts, bpm, synced FROM hrSample
                        WHERE deviceId = ? AND ts >= ? AND ts <= ?
                        ORDER BY ts ASC LIMIT ?
                        """, arguments: [deviceId, from, to, limit])
                        .map { DaoHrRow(ts: $0["ts"], bpm: $0["bpm"], synced: $0["synced"]) }
                }
            }
            let f = Int64(from), t = Int64(to)
            var byTs: [Int: (bpm: Int, synced: Int)] = [:]
            for block in coldBlocks {
                for row in block.hr where row.ts >= f && row.ts <= t {
                    byTs[Int(row.ts)] = (Int(row.bpm), row.synced)
                }
            }
            for row in try Row.fetchAll(db, sql: """
                SELECT ts, bpm, synced FROM hrSample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                """, arguments: [deviceId, from, to]) {
                let ts: Int = row["ts"]
                if byTs[ts] == nil {
                    byTs[ts] = (row["bpm"], row["synced"])
                }
            }
            if includePpg {
                for row in try Row.fetchAll(db, sql: """
                    SELECT ts, CAST(ROUND(bpm) AS INTEGER) AS bpm FROM ppgHrSample
                    WHERE deviceId = ? AND ts >= ? AND ts <= ?
                    """, arguments: [deviceId, from, to]) {
                    let ts: Int = row["ts"]
                    if byTs[ts] == nil {
                        byTs[ts] = (row["bpm"], 0)
                    }
                }
            }
            return byTs.keys.sorted().prefix(limit).map { ts in
                let v = byTs[ts]!
                return DaoHrRow(ts: ts, bpm: v.bpm, synced: v.synced)
            }
        }
    }

    private struct HrOrigin: Hashable {
        let ts: Int
        let source: String
    }

    private static func mergedTimedHr(
        _ db: Database, deviceId: String, from: Int, through to: Int, coldBlocks: [ColdHourBlock]
    ) throws -> ([Int: DaoHrTimedRow], [HrOrigin: DaoHrTimedRow]) {
        var primary: [Int: DaoHrTimedRow] = [:]
        var alternate: [HrOrigin: DaoHrTimedRow] = [:]
        for block in coldBlocks {
            for row in block.hr where row.ts >= Int64(from) && row.ts <= Int64(to) {
                let ts = Int(row.ts)
                primary[ts] = DaoHrTimedRow(ts: ts, bpm: Int(row.bpm), tsSource: row.tsSource, recvMs: row.recvMs, alt: 0)
            }
        }
        for row in try Row.fetchAll(db, sql: """
            SELECT ts, bpm, ts_source, recv_ms FROM hrSample WHERE deviceId = ? AND ts BETWEEN ? AND ?
            """, arguments: [deviceId, from, to]) {
            let ts: Int = row["ts"], source: String = row["ts_source"]
            if let existing = primary[ts] {
                if isAlternateHr(source: source, primarySource: existing.tsSource) {
                    alternate[HrOrigin(ts: ts, source: source)] =
                        DaoHrTimedRow(ts: ts, bpm: row["bpm"], tsSource: source, recvMs: row["recv_ms"], alt: 1)
                }
            } else {
                primary[ts] = DaoHrTimedRow(ts: ts, bpm: row["bpm"], tsSource: source, recvMs: row["recv_ms"], alt: 0)
            }
        }
        // A stored alternate predates any provisional hot primary with the same origin.
        for row in try Row.fetchAll(db, sql: """
            SELECT ts, bpm, ts_source, recv_ms FROM hrSampleAlt WHERE deviceId = ? AND ts BETWEEN ? AND ?
            """, arguments: [deviceId, from, to]) {
            let ts: Int = row["ts"], source: String = row["ts_source"]
            if primary[ts]?.tsSource != source {
                alternate[HrOrigin(ts: ts, source: source)] =
                    DaoHrTimedRow(ts: ts, bpm: row["bpm"], tsSource: source, recvMs: row["recv_ms"], alt: 1)
            }
        }
        return (primary, alternate)
    }

    public nonisolated func daoHrTimed(
        deviceId: String, from: Int, to: Int, limit: Int
    ) async throws -> [DaoHrTimedRow] {
        guard limit > 0, from < to else { return [] }
        return try await asyncRead { db in
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: from, to: to - 1)
            if coldBlocks.isEmpty {
                return try Row.fetchAll(db, sql: """
                    SELECT ts, bpm, ts_source, recv_ms, 0 AS alt FROM hrSample
                    WHERE deviceId = ? AND ts >= ? AND ts < ?
                    UNION ALL
                    SELECT ts, bpm, ts_source, recv_ms, 1 AS alt FROM hrSampleAlt
                    WHERE deviceId = ? AND ts >= ? AND ts < ?
                    ORDER BY ts ASC, alt ASC, ts_source ASC LIMIT ?
                    """, arguments: [deviceId, from, to, deviceId, from, to, limit])
                    .map { DaoHrTimedRow(ts: $0["ts"], bpm: $0["bpm"], tsSource: $0["ts_source"], recvMs: $0["recv_ms"], alt: $0["alt"]) }
            }
            let (primary, alternate) = try Self.mergedTimedHr(db, deviceId: deviceId, from: from, through: to - 1, coldBlocks: coldBlocks)
            var combined = Array(primary.values)
            combined.append(contentsOf: alternate.values)
            combined.sort { a, b in
                if a.ts != b.ts { return a.ts < b.ts }
                if a.alt != b.alt { return a.alt < b.alt }
                return a.tsSource < b.tsSource
            }
            return Array(combined.prefix(limit))
        }
    }

    public nonisolated func daoRrTimed(
        deviceId: String, from: Int, to: Int, limit: Int
    ) async throws -> [DaoRrTimedRow] {
        guard limit > 0, from < to else { return [] }
        return try await asyncRead { db in
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: from, to: to - 1)
            if coldBlocks.isEmpty {
                return try Row.fetchAll(db, sql: """
                    SELECT ts, rrMs, ts_source, recv_ms FROM rrInterval
                    WHERE deviceId = ? AND ts >= ? AND ts < ?
                    AND (srcChannel IS NULL OR srcChannel <> 2)
                    AND (tsSuspect IS NULL OR tsSuspect <> 1)
                    ORDER BY ts ASC, ord ASC, rrMs ASC, seq ASC LIMIT ?
                    """, arguments: [deviceId, from, to, limit])
                    .map { DaoRrTimedRow(ts: $0["ts"], rrMs: $0["rrMs"], tsSource: $0["ts_source"], recvMs: $0["recv_ms"]) }
            }
            var rows = try Self.mergedRrRows(db, deviceId: deviceId, from: from, to: to - 1, coldBlocks: coldBlocks)
                .filter { ($0.srcChannel == nil || $0.srcChannel != 2) && ($0.tsSuspect == nil || $0.tsSuspect != 1) }
            rows.sort(by: Self.rrSqliteOrder)
            return rows.prefix(limit).map {
                DaoRrTimedRow(ts: Int($0.ts), rrMs: Int($0.rrMs), tsSource: $0.tsSource, recvMs: $0.recvMs)
            }
        }
    }

    public nonisolated func daoClaspRr(
        deviceId: String, from: Int, to: Int
    ) async throws -> [DaoClaspRrRow] {
        guard from <= to else { return [] }
        return try await asyncRead { db in
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
            if coldBlocks.isEmpty {
                return try Row.fetchAll(db, sql: """
                    SELECT ts, rrMs, srcChannel, ts_source FROM rrInterval
                    WHERE deviceId = ? AND ts BETWEEN ? AND ?
                    AND srcChannel IN (5, 7) AND (tsSuspect IS NULL OR tsSuspect <> 1)
                    ORDER BY ts ASC, ord ASC, rrMs ASC, seq ASC
                    """, arguments: [deviceId, from, to])
                    .map { DaoClaspRrRow(ts: $0["ts"], rrMs: $0["rrMs"], srcChannel: $0["srcChannel"], tsSource: $0["ts_source"]) }
            }
            var rows = try Self.mergedRrRows(db, deviceId: deviceId, from: from, to: to, coldBlocks: coldBlocks)
                .filter { ($0.srcChannel == 5 || $0.srcChannel == 7) && ($0.tsSuspect == nil || $0.tsSuspect != 1) }
            rows.sort(by: Self.rrSqliteOrder)
            return rows.map {
                DaoClaspRrRow(ts: Int($0.ts), rrMs: Int($0.rrMs), srcChannel: Int($0.srcChannel!), tsSource: $0.tsSource)
            }
        }
    }

    public nonisolated func daoRrIntervals(
        deviceId: String, from: Int, to: Int, limit: Int, mode: String
    ) async throws -> [DaoRrRow] {
        guard limit > 0, from <= to else { return [] }
        return try await asyncRead { db in
            let fetchFrom: Int
            let fetchTo: Int
            if mode == "whoop4" {
                fetchFrom = Int(Self.floorHour(Int64(from)))
                fetchTo = Int(Self.floorHour(Int64(to)) + 3599)
            } else {
                fetchFrom = from
                fetchTo = to
            }
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: fetchFrom, to: fetchTo)
            if coldBlocks.isEmpty {
                let sql: String
                let args: StatementArguments
                switch mode {
                case "raw":
                    sql = """
                        SELECT ts, rrMs, seq, synced, ord, srcChannel, tsSuspect FROM rrInterval
                        WHERE deviceId = :d AND ts >= :f AND ts <= :t
                        AND (srcChannel IS NULL OR srcChannel <> 2)
                        AND (tsSuspect IS NULL OR tsSuspect <> 1)
                        ORDER BY ts ASC, ord ASC, rrMs ASC, seq ASC LIMIT :lim
                        """
                    args = ["d": deviceId, "f": from, "t": to, "lim": limit]
                case "whoop5":
                    sql = """
                        SELECT ts, rrMs, seq, synced, ord, srcChannel, tsSuspect FROM rrInterval
                        WHERE deviceId = :d AND ts >= :f AND ts <= :t
                        AND (tsSuspect IS NULL OR tsSuspect <> 1)
                        AND srcChannel = (
                            SELECT MIN(srcChannel) FROM rrInterval
                            WHERE deviceId = :d AND ts >= :f AND ts <= :t
                            AND srcChannel IN (5, 7)
                            AND (tsSuspect IS NULL OR tsSuspect <> 1)
                        )
                        ORDER BY ts ASC, ord ASC, rrMs ASC, seq ASC LIMIT :lim
                        """
                    args = ["d": deviceId, "f": from, "t": to, "lim": limit]
                case "whoop4":
                    sql = """
                        WITH whoop4HourChoice AS (
                            SELECT ts / 3600 AS hour,
                                MIN(CASE WHEN srcChannel = 8 THEN 1 WHEN srcChannel = 9 THEN 2
                                         WHEN srcChannel = 10 THEN 3 WHEN srcChannel IS NULL THEN 4 END) AS sourceChoice
                            FROM rrInterval
                            WHERE deviceId = :d AND ts >= :ff AND ts <= :ft
                            AND (tsSuspect IS NULL OR tsSuspect <> 1)
                            AND (srcChannel IS NULL OR srcChannel IN (8, 9, 10))
                            GROUP BY ts / 3600
                        )
                        SELECT r.ts, r.rrMs, r.seq, r.synced, r.ord, r.srcChannel, r.tsSuspect
                        FROM rrInterval r
                        JOIN whoop4HourChoice h ON h.hour = r.ts / 3600
                        WHERE r.deviceId = :d AND r.ts >= :f AND r.ts <= :t
                        AND (r.srcChannel IS NULL OR r.srcChannel <> 2)
                        AND ((r.srcChannel = 8 AND h.sourceChoice = 1)
                          OR (r.srcChannel = 9 AND h.sourceChoice = 2)
                          OR (r.srcChannel = 10 AND h.sourceChoice = 3)
                          OR (r.srcChannel IS NULL AND h.sourceChoice = 4))
                        AND (r.tsSuspect IS NULL OR r.tsSuspect <> 1)
                        ORDER BY r.ts ASC, r.ord ASC, r.rrMs ASC, r.seq ASC LIMIT :lim
                        """
                    args = ["d": deviceId, "f": from, "t": to, "ff": fetchFrom, "ft": fetchTo, "lim": limit]
                default: // "scored" -> matches RR_INTERVALS_SQL
                    sql = """
                        WITH ouraHourChoice AS (
                            SELECT ts / 3600 AS hour,
                                SUM(srcChannel = 1) > SUM(srcChannel <> 1) AS keepGreen
                            FROM rrInterval
                            WHERE deviceId = :d AND ts >= :f AND ts <= :t
                            AND srcChannel IN \(Self.scorableOuraChannels)
                            AND (tsSuspect IS NULL OR tsSuspect <> 1)
                            GROUP BY ts / 3600
                        )
                        SELECT r.ts, r.rrMs, r.seq, r.synced, r.ord, r.srcChannel, r.tsSuspect
                        FROM rrInterval r
                        LEFT JOIN ouraHourChoice h ON h.hour = r.ts / 3600
                        WHERE r.deviceId = :d AND r.ts >= :f AND r.ts <= :t
                        AND (r.srcChannel IS NULL OR r.srcChannel <> 2)
                        AND (r.srcChannel IS NULL OR r.srcChannel NOT IN \(Self.scorableOuraChannels)
                             OR (r.srcChannel = 1) = h.keepGreen)
                        AND (r.tsSuspect IS NULL OR r.tsSuspect <> 1)
                        ORDER BY r.ts ASC, r.ord ASC, r.rrMs ASC, r.seq ASC LIMIT :lim
                        """
                    args = ["d": deviceId, "f": from, "t": to, "lim": limit]
                }
                return try Row.fetchAll(db, sql: sql, arguments: args).map { row in
                    DaoRrRow(
                        ts: row["ts"],
                        rrMs: row["rrMs"],
                        seq: row["seq"],
                        synced: row["synced"],
                        ord: row["ord"],
                        srcChannel: row["srcChannel"],
                        tsSuspect: row["tsSuspect"]
                    )
                }
            }
            var merged = try Self.mergedRrRows(db, deviceId: deviceId, from: fetchFrom, to: fetchTo, coldBlocks: coldBlocks)
            let f = Int64(from), t = Int64(to)

            switch mode {
            case "raw":
                merged = merged.filter {
                    ($0.srcChannel == nil || $0.srcChannel != 2) && ($0.tsSuspect == nil || $0.tsSuspect != 1)
                }
            case "whoop5":
                let clean = merged.filter { $0.tsSuspect == nil || $0.tsSuspect != 1 }
                guard let minCh = clean.compactMap({ r -> Int64? in
                    guard let c = r.srcChannel, c == 5 || c == 7 else { return nil }
                    return c
                }).min() else { return [] }
                merged = clean.filter { $0.srcChannel == minCh }
            case "whoop4":
                var hourChoice: [Int64: Int] = [:]
                for row in merged where row.tsSuspect == nil || row.tsSuspect != 1 {
                    let rank: Int
                    switch row.srcChannel {
                    case 8: rank = 1
                    case 9: rank = 2
                    case 10: rank = 3
                    case nil: rank = 4
                    default: continue
                    }
                    let h = row.ts / 3600
                    if let prev = hourChoice[h] {
                        if rank < prev { hourChoice[h] = rank }
                    } else {
                        hourChoice[h] = rank
                    }
                }
                merged = merged.filter { row in
                    guard row.ts >= f && row.ts <= t,
                          row.tsSuspect == nil || row.tsSuspect != 1,
                          row.srcChannel == nil || row.srcChannel != 2,
                          let choice = hourChoice[row.ts / 3600] else { return false }
                    switch row.srcChannel {
                    case 8: return choice == 1
                    case 9: return choice == 2
                    case 10: return choice == 3
                    case nil: return choice == 4
                    default: return false
                    }
                }
            default: // "scored" -> matches RR_INTERVALS_SQL (per-hour Oura channel choice)
                var clean = merged.filter {
                    ($0.srcChannel == nil || $0.srcChannel != 2) && ($0.tsSuspect == nil || $0.tsSuspect != 1)
                }
                var greenCounts: [Int64: Int] = [:]
                var ampCounts: [Int64: Int] = [:]
                for row in clean {
                    guard let ch = row.srcChannel, ch == 1 || ch == 3 || ch == 4 else { continue }
                    let h = row.ts / 3600
                    if ch == 1 { greenCounts[h, default: 0] += 1 }
                    else { ampCounts[h, default: 0] += 1 }
                }
                clean = clean.filter { row in
                    guard let ch = row.srcChannel, ch == 1 || ch == 3 || ch == 4 else { return true }
                    let h = row.ts / 3600
                    let keepGreen = greenCounts[h, default: 0] > ampCounts[h, default: 0]
                    return (ch == 1) == keepGreen
                }
                merged = clean
            }

            merged.sort(by: Self.rrSqliteOrder)
            return merged.prefix(limit).map { row in
                DaoRrRow(
                    ts: Int(row.ts),
                    rrMs: Int(row.rrMs),
                    seq: Int(row.seq),
                    synced: row.synced,
                    ord: row.ord.map(Int.init),
                    srcChannel: row.srcChannel.map(Int.init),
                    tsSuspect: row.tsSuspect.map(Int.init)
                )
            }
        }
    }

    public nonisolated func daoGravitySamples(
        deviceId: String, from: Int, to: Int, limit: Int
    ) async throws -> [DaoGravityRow] {
        guard limit > 0, from <= to else { return [] }
        return try await asyncRead { db in
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
            if coldBlocks.isEmpty {
                return try Row.fetchAll(db, sql: """
                    SELECT ts, x, y, z, synced, dynAccel FROM gravitySample
                    WHERE deviceId = ? AND ts >= ? AND ts <= ?
                    ORDER BY ts ASC LIMIT ?
                    """, arguments: [deviceId, from, to, limit])
                    .map { DaoGravityRow(ts: $0["ts"], x: $0["x"], y: $0["y"], z: $0["z"], synced: $0["synced"], dynAccel: $0["dynAccel"]) }
            }
            var byTs: [Int: DaoGravityRow] = [:]
            let f = Int64(from), t = Int64(to)
            for block in coldBlocks {
                for row in block.gravity where row.ts >= f && row.ts <= t {
                    let ts = Int(row.ts)
                    byTs[ts] = DaoGravityRow(ts: ts, x: row.x, y: row.y, z: row.z, synced: row.synced, dynAccel: row.dynAccel)
                }
            }
            for row in try Row.fetchAll(db, sql: """
                SELECT ts, x, y, z, synced, dynAccel FROM gravitySample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                """, arguments: [deviceId, from, to]) {
                let ts: Int = row["ts"]
                if byTs[ts] == nil {
                    byTs[ts] = DaoGravityRow(ts: ts, x: row["x"], y: row["y"], z: row["z"], synced: row["synced"], dynAccel: row["dynAccel"])
                }
            }
            return byTs.keys.sorted().prefix(limit).map { byTs[$0]! }
        }
    }

    public nonisolated func daoSkinTempSamples(
        deviceId: String, from: Int, to: Int, limit: Int
    ) async throws -> [DaoSkinTempRow] {
        guard limit > 0, from <= to else { return [] }
        return try await asyncRead { db in
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
            if coldBlocks.isEmpty {
                return try Row.fetchAll(db, sql: """
                    SELECT ts, raw, synced, aux1Raw, aux2Raw FROM skinTempSample
                    WHERE deviceId = ? AND ts >= ? AND ts <= ?
                    ORDER BY ts ASC LIMIT ?
                    """, arguments: [deviceId, from, to, limit])
                    .map { DaoSkinTempRow(ts: $0["ts"], raw: $0["raw"], synced: $0["synced"], aux1Raw: $0["aux1Raw"], aux2Raw: $0["aux2Raw"]) }
            }
            var byTs: [Int: DaoSkinTempRow] = [:]
            let f = Int64(from), t = Int64(to)
            for block in coldBlocks {
                for row in block.skinTemp where row.ts >= f && row.ts <= t {
                    let ts = Int(row.ts)
                    byTs[ts] = DaoSkinTempRow(ts: ts, raw: Int(row.raw), synced: row.synced, aux1Raw: row.aux1Raw.map(Int.init), aux2Raw: row.aux2Raw.map(Int.init))
                }
            }
            for row in try Row.fetchAll(db, sql: """
                SELECT ts, raw, synced, aux1Raw, aux2Raw FROM skinTempSample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                """, arguments: [deviceId, from, to]) {
                let ts: Int = row["ts"]
                if byTs[ts] == nil {
                    byTs[ts] = DaoSkinTempRow(ts: ts, raw: row["raw"], synced: row["synced"], aux1Raw: row["aux1Raw"], aux2Raw: row["aux2Raw"])
                }
            }
            return byTs.keys.sorted().prefix(limit).map { byTs[$0]! }
        }
    }

    public nonisolated func daoLatestHr(deviceId: String) async throws -> DaoHrRow? {
        try await asyncRead { db in
            let hot: DaoHrRow? = try Row.fetchOne(db, sql: """
                SELECT ts, bpm, synced FROM hrSample
                WHERE deviceId = ? ORDER BY ts DESC LIMIT 1
                """, arguments: [deviceId]).map {
                    DaoHrRow(ts: $0["ts"], bpm: $0["bpm"], synced: $0["synced"])
                }
            let rows = try Row.fetchAll(db, sql: """
                SELECT hourTs, codecVersion, payload, sha256 FROM coldHourBlock
                WHERE deviceId = ? AND sampleCount > 0
                ORDER BY hourTs DESC
                """, arguments: [deviceId])
            var cold: DaoHrRow? = nil
            for row in rows {
                let hourTs: Int64 = row["hourTs"]
                if let hot, Int64(hot.ts) >= hourTs &+ 3599 { break }
                let version: Int = row["codecVersion"]
                guard version == ColdBlockCodec.currentVersion else {
                    throw ColdBlockCodecError.unsupportedCodecVersion(version)
                }
                let block = try ColdBlockCodec.decode(
                    row["payload"] as Data,
                    expectedSha256: row["sha256"] as String
                )
                if let last = block.hr.last {
                    cold = DaoHrRow(ts: Int(last.ts), bpm: Int(last.bpm), synced: last.synced)
                    break
                }
            }
            switch (hot, cold) {
            case let (h?, c?): return c.ts >= h.ts ? c : h
            case let (h?, nil): return h
            case let (nil, c?): return c
            case (nil, nil): return nil
            }
        }
    }

    public nonisolated func daoHasWhoop5RrSource(deviceId: String) async throws -> Bool {
        try await asyncRead { db in
            let hot = try Bool.fetchOne(db, sql: """
                SELECT EXISTS(SELECT 1 FROM rrInterval WHERE deviceId = ? AND srcChannel IN (5, 6, 7))
                """, arguments: [deviceId]) ?? false
            if hot { return true }
            return try Self.hasColdWhoop5TaggedRr(db, deviceId: deviceId)
        }
    }

    public nonisolated func daoHasWhoop4HistoricalRrSource(deviceId: String) async throws -> Bool {
        try await asyncRead { db in
            let hot = try Bool.fetchOne(db, sql: """
                SELECT EXISTS(SELECT 1 FROM rrInterval WHERE deviceId = ? AND srcChannel = 8)
                """, arguments: [deviceId]) ?? false
            if hot { return true }
            return try Self.hasColdWhoop4HistoricalRr(db, deviceId: deviceId)
        }
    }

    public nonisolated func daoLegacyWhoop5RrWithheld(deviceId: String, from: Int, to: Int) async throws -> Bool {
        guard from <= to else { return false }
        return try await asyncRead { db in
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
            if coldBlocks.isEmpty {
                return try Bool.fetchOne(db, sql: """
                    SELECT EXISTS(SELECT 1 FROM rrInterval WHERE deviceId = ?
                        AND ts >= ? AND ts <= ? AND srcChannel IS NULL
                        AND (tsSuspect IS NULL OR tsSuspect <> 1))
                    AND NOT EXISTS(SELECT 1 FROM rrInterval WHERE deviceId = ?
                        AND ts >= ? AND ts <= ? AND srcChannel IN (5, 7)
                        AND (tsSuspect IS NULL OR tsSuspect <> 1))
                    """, arguments: [deviceId, from, to, deviceId, from, to]) ?? false
            }
            let rows = try Self.mergedRrRows(db, deviceId: deviceId, from: from, to: to, coldBlocks: coldBlocks)
                .filter { $0.tsSuspect == nil || $0.tsSuspect != 1 }
            let hasNull = rows.contains { $0.srcChannel == nil }
            let hasScorable = rows.contains { $0.srcChannel == 5 || $0.srcChannel == 7 }
            return hasNull && !hasScorable
        }
    }

    public func daoStorageCounts() async throws -> DaoStorageCounts {
        try syncRead { db in
            let hotHr = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM hrSample") ?? 0
            let hotRr = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM rrInterval") ?? 0
            let hotTemp = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM skinTempSample") ?? 0
            let hotSteps = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM stepSample") ?? 0
            let hotSleep = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM sleepStateSample") ?? 0
            let hotGrav = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM gravitySample") ?? 0
            let coldBlocks = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM coldHourBlock") ?? 0
            let cold = try Self.coldAnalysisFingerprintSummary(db, storeKey: revisionInstanceToken)
            return DaoStorageCounts(
                hr: hotHr + (cold?.hrCount ?? 0),
                rr: hotRr + (cold?.rrCount ?? 0),
                skinTemp: hotTemp + (cold?.skinTempCount ?? 0),
                steps: hotSteps + (cold?.stepCount ?? 0),
                sleepState: hotSleep + (cold?.sleepStateCount ?? 0),
                gravity: hotGrav + (cold?.gravityCount ?? 0),
                coldHourBlock: coldBlocks
            )
        }
    }
}
