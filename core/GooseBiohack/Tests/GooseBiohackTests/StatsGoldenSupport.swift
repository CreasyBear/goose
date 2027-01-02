import Foundation
@testable import GooseBiohack
import Testing

// Readers and tolerances for the Kotlin-generated `testdata/parity_cases/biohack_stats` fixtures (R6 §1.6 H7): discrete
// outputs exact; continuous doubles `|Δ| < 5e-7` or relative `<= 1e-12`; `Float`s within 1 ULP. Never Swift expectations.

let statsFixtures = noopAndroidRoot.appendingPathComponent("testdata/parity_cases/biohack_stats")

struct FixtureError: Error, CustomStringConvertible {
    let description: String
    init(_ description: String) { self.description = description }
}

/// Each fixture parsed once and shared by the tests that read it.
private let parsedFixtures: [String: Result<OrgJsonObject, FixtureError>] = {
    var out: [String: Result<OrgJsonObject, FixtureError>] = [:]
    for name in ["xorwow_golden.json", "splitmix64_golden.json", "interferometer_golden.json", "stats_golden.json"] {
        out[name] = Result { () throws(FixtureError) -> OrgJsonObject in
            do {
                return try OrgJson.parseObject(String(contentsOf: statsFixtures.appendingPathComponent(name), encoding: .utf8))
            } catch {
                throw FixtureError("\(name): \(error)")
            }
        }
    }
    return out
}()

func statsFixture(_ name: String) throws -> OrgJsonObject {
    guard let r = parsedFixtures[name] else { throw FixtureError("unknown fixture \(name)") }
    return try r.get()
}

extension OrgJsonObject {
    func v(_ key: String) throws -> OrgJson {
        guard let value = opt(key) else { throw FixtureError("missing key \(key)") }
        return value
    }

    func arr(_ key: String) throws -> [OrgJson] { try v(key).array() }
    func obj(_ key: String) throws -> OrgJsonObject { try v(key).object() }
    func dbl(_ key: String) throws -> Double { try v(key).double() }
    func optDbl(_ key: String) throws -> Double? { try v(key).optionalDouble() }
    func long(_ key: String) throws -> Int64 { try v(key).long() }
    func int(_ key: String) throws -> Int { try v(key).int() }
    func bool(_ key: String) throws -> Bool { try v(key).bool() }
    func str(_ key: String) throws -> String { try v(key).string() }
    func optStr(_ key: String) throws -> String? { try v(key).optionalString() }
    func flt(_ key: String) throws -> Float { try v(key).floatBits() }
    func floats(_ key: String) throws -> [Float] { try arr(key).map { try $0.floatBits() } }
    func doubles(_ key: String) throws -> [Double] { try arr(key).map { try $0.double() } }
    func strings(_ key: String) throws -> [String] { try arr(key).map { try $0.string() } }
}

extension OrgJson {
    var isJsonNull: Bool { if case .null = self { true } else { false } }

    func array() throws -> [OrgJson] {
        guard case .array(let a) = self else { throw FixtureError("not an array: \(self)") }
        return a
    }

    func object() throws -> OrgJsonObject {
        guard case .object(let o) = self else { throw FixtureError("not an object: \(self)") }
        return o
    }

    func double() throws -> Double {
        guard let d = asDouble else { throw FixtureError("not a double: \(self)") }
        return d
    }

    func optionalDouble() throws -> Double? { isJsonNull ? nil : try double() }

    func long() throws -> Int64 {
        switch self {
        case .int(let i): return Int64(i)
        case .long(let l): return l
        default: throw FixtureError("not an integer: \(self)")
        }
    }

    func int() throws -> Int { Int(try long()) }

    func bool() throws -> Bool {
        guard case .bool(let b) = self else { throw FixtureError("not a boolean: \(self)") }
        return b
    }

    func optionalBool() throws -> Bool? { isJsonNull ? nil : try bool() }

    func string() throws -> String {
        guard case .string(let s) = self else { throw FixtureError("not a string: \(self)") }
        return s
    }

    func optionalString() throws -> String? { isJsonNull ? nil : try string() }

    /// A Kotlin `Float.toRawBits()` value.
    func floatBits() throws -> Float { Float(bitPattern: UInt32(bitPattern: Int32(truncatingIfNeeded: try long()))) }
}

func isoDate(_ s: String) throws -> PkLocalDate {
    guard let d = PkLocalDate(iso: s) else { throw FixtureError("bad date \(s)") }
    return d
}

/// `[[date, value], ...]` as a date-keyed series.
func dateSeries(_ json: OrgJson) throws -> [PkLocalDate: Double] {
    var out: [PkLocalDate: Double] = [:]
    for pair in try json.array() {
        let p = try pair.array()
        out[try isoDate(try p[0].string())] = try p[1].double()
    }
    return out
}

// MARK: - Tolerances

/// R6 §1.6 H7 continuous parity: equal (NaN with NaN), or `|Δ| < 5e-7`, or relative `<= 1e-12`.
func parityClose(_ a: Double, _ b: Double) -> Bool {
    if a.isNaN || b.isNaN { return a.isNaN && b.isNaN }
    if a == b { return true }
    let d = Swift.abs(a - b)
    return d < 5e-7 || d <= 1e-12 * Swift.max(Swift.abs(a), Swift.abs(b))
}

func parityClose(_ a: Double?, _ b: Double?) -> Bool {
    switch (a, b) {
    case (nil, nil): true
    case let (x?, y?): parityClose(x, y)
    default: false
    }
}

/// Distance in representable floats (`-0` and `+0` are 0 apart; NaN only matches NaN).
func ulpDistance(_ a: Float, _ b: Float) -> Int64 {
    if a.isNaN || b.isNaN { return a.isNaN && b.isNaN ? 0 : .max }
    func ordered(_ f: Float) -> Int64 {
        let i = Int64(Int32(bitPattern: f.bitPattern))
        return i < 0 ? Int64(Int32.min) - i : i
    }
    return Swift.abs(ordered(a) - ordered(b))
}

func withinOneUlp(_ a: Float, _ b: Float) -> Bool { ulpDistance(a, b) <= 1 }

/// Bit equality, with every NaN equal to every NaN.
func sameBits(_ a: Double, _ b: Double) -> Bool { a.bitPattern == b.bitPattern || (a.isNaN && b.isNaN) }
