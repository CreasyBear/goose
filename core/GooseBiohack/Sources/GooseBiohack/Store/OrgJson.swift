import Foundation

// Android `org.json` (`JSONObject` / `JSONArray` / `JSONTokener` / `JSONStringer`) as the Kotlin `BiohackStore` uses it, so a
// payload written on one platform is read, and re-written, byte-for-byte the same on the other (R6 §1.6 H12):
// - objects keep insertion order (Android backs `JSONObject` with a `LinkedHashMap`), and re-putting a key keeps its slot;
// - integral doubles print as longs (`5.0` -> `5`), `-0.0` prints `-0`, other doubles use Java `Double.toString`;
// - `/` is escaped as `\/`, control characters as lowercase `\u00xx`;
// - literals parse as `Integer`, then `Long`, then `Double`, then a bare string, and the getters coerce exactly as `JSON.java`.

/// Kotlin `JSONException`.
package struct OrgJsonError: Error, Hashable, Sendable, CustomStringConvertible {
    package let message: String
    package init(_ message: String) { self.message = message }
    package var description: String { message }
}

/// One `org.json` value. `int` / `long` / `double` keep the boxed Java type, which `equals` compares.
package enum OrgJson: Sendable, Hashable {
    case object(OrgJsonObject)
    case array([OrgJson])
    case string(String)
    case int(Int32)
    case long(Int64)
    case double(Double)
    case bool(Bool)
    /// `JSONObject.NULL`. shortcut: an elided array slot (`[1,,2]`, Java `null`) reads as this too; nothing writes one.
    case null

    // MARK: JSON.java coercions

    var asBool: Bool? {
        switch self {
        case .bool(let b): return b
        case .string(let s): return s.lowercased() == "true" ? true : (s.lowercased() == "false" ? false : nil)
        default: return nil
        }
    }

    package var asDouble: Double? {
        switch self {
        case .double(let d): return d
        case .int(let i): return Double(i)
        case .long(let l): return Double(l)
        case .string(let s): return OrgJson.javaParseDouble(s)
        default: return nil
        }
    }

    /// `JSON.toInteger`: `Number.intValue()` (Long wraps, Double saturates), a string through `(int) parseDouble`.
    var asInt: Int? {
        switch self {
        case .int(let i): return Int(i)
        case .long(let l): return Int(Int32(truncatingIfNeeded: l))
        case .double(let d): return d.kotlinToInt
        case .string(let s): return OrgJson.javaParseDouble(s)?.kotlinToInt
        default: return nil
        }
    }

    var asLong: Int64? {
        switch self {
        case .int(let i): return Int64(i)
        case .long(let l): return l
        case .double(let d): return d.kotlinToLong
        case .string(let s): return OrgJson.javaParseDouble(s)?.kotlinToLong
        default: return nil
        }
    }

    /// `JSON.toString`: `String.valueOf(value)` (so `5.0` stays `"5.0"`, `NULL` is `"null"`, a nested object serializes).
    var asString: String {
        switch self {
        case .string(let s): return s
        case .int(let i): return String(i)
        case .long(let l): return String(l)
        case .double(let d): return OrgJson.javaDoubleToString(d)
        case .bool(let b): return b ? "true" : "false"
        case .null: return "null"
        case .object(let o): return (try? o.toString()) ?? ""
        case .array(let a): return (try? OrgJson.serialize(.array(a))) ?? ""
        }
    }

    /// Java `a.equals(b)` as Kotlin `==` on `JSONObject.opt` results: nested objects and arrays compare by identity, so
    /// two separately parsed ones are never equal; `NULL` equals a missing value.
    static func javaEquals(_ a: OrgJson?, _ b: OrgJson?) -> Bool {
        switch (a, b) {
        case (nil, nil), (.null?, nil), (nil, .null?), (.null?, .null?): return true
        case (.string(let x)?, .string(let y)?): return x == y
        case (.int(let x)?, .int(let y)?): return x == y
        case (.long(let x)?, .long(let y)?): return x == y
        case (.double(let x)?, .double(let y)?): return x.bitPattern == y.bitPattern || (x.isNaN && y.isNaN)
        case (.bool(let x)?, .bool(let y)?): return x == y
        default: return false
        }
    }

    // MARK: Parsing (`JSONTokener`)

    /// `JSONObject(String)`: the first value must be an object; trailing text is ignored, as on Android.
    package static func parseObject(_ text: String) throws -> OrgJsonObject {
        var t = Tokener(Array(text.utf16))
        guard case .object(let o) = try t.nextValue() else { throw OrgJsonError("Value is not a JSONObject") }
        return o
    }

    static func parseArray(_ text: String) throws -> [OrgJson] {
        var t = Tokener(Array(text.utf16))
        guard case .array(let a) = try t.nextValue() else { throw OrgJsonError("Value is not a JSONArray") }
        return a
    }

    private struct Tokener {
        let input: [UInt16]
        var pos = 0
        init(_ input: [UInt16]) { self.input = input }

        mutating func nextClean() throws -> UInt16? {
            while pos < input.count {
                let c = input[pos]; pos += 1
                switch c {
                case 0x09, 0x20, 0x0A, 0x0D: continue
                case 0x2F:  // '/'
                    guard pos < input.count else { return c }
                    if input[pos] == 0x2A {  // /* ... */
                        pos += 1
                        var end = pos
                        while end + 1 < input.count && !(input[end] == 0x2A && input[end + 1] == 0x2F) { end += 1 }
                        guard end + 1 < input.count else { throw OrgJsonError("Unterminated comment") }
                        pos = end + 2
                        continue
                    } else if input[pos] == 0x2F {  // // ...
                        pos += 1; skipToEndOfLine(); continue
                    }
                    return c
                case 0x23: skipToEndOfLine(); continue  // '#'
                default: return c
                }
            }
            return nil
        }

        mutating func skipToEndOfLine() {
            while pos < input.count && input[pos] != 0x0A && input[pos] != 0x0D { pos += 1 }
            if pos < input.count { pos += 1 }
        }

        mutating func nextValue() throws -> OrgJson {
            guard let c = try nextClean() else { throw OrgJsonError("End of input") }
            switch c {
            case 0x7B: return .object(try readObject())
            case 0x5B: return .array(try readArray())
            case 0x22, 0x27: return .string(try nextString(quote: c))
            default: pos -= 1; return try readLiteral()
            }
        }

        mutating func nextString(quote: UInt16) throws -> String {
            var out: [UInt16] = []
            while pos < input.count {
                let c = input[pos]; pos += 1
                // A Swift `String` cannot hold a lone surrogate: an escaped `\ud800` decodes to U+FFFD, where Android keeps it.
                if c == quote { return String(decoding: out, as: UTF16.self) }
                if c == 0x5C {
                    guard pos < input.count else { throw OrgJsonError("Unterminated escape sequence") }
                    let e = input[pos]; pos += 1
                    switch e {
                    case 0x75:  // u
                        guard pos + 4 <= input.count,
                              let v = UInt16(String(decoding: input[pos..<pos + 4], as: UTF16.self), radix: 16) else {
                            throw OrgJsonError("Invalid escape sequence")
                        }
                        out.append(v); pos += 4
                    case 0x74: out.append(0x09)
                    case 0x62: out.append(0x08)
                    case 0x6E: out.append(0x0A)
                    case 0x72: out.append(0x0D)
                    case 0x66: out.append(0x0C)
                    default: out.append(e)
                    }
                } else {
                    out.append(c)
                }
            }
            throw OrgJsonError("Unterminated string")
        }

        mutating func readLiteral() throws -> OrgJson {
            let stops: Set<UInt16> = Set("{}[]/\\:,=;# \t\u{0C}\r\n".utf16)
            let start = pos
            while pos < input.count && !stops.contains(input[pos]) { pos += 1 }
            let literal = String(decoding: input[start..<pos], as: UTF16.self)
            if literal.isEmpty { throw OrgJsonError("Expected literal value") }
            switch literal.lowercased() {
            case "null": return .null
            case "true": return .bool(true)
            case "false": return .bool(false)
            default: break
            }
            if !literal.contains(".") {
                var number = Substring(literal), radix = 10
                if number.hasPrefix("0x") || number.hasPrefix("0X") { number = number.dropFirst(2); radix = 16 }
                else if number.hasPrefix("0") && number.count > 1 { number = number.dropFirst(); radix = 8 }
                if let v = javaParseLong(number, radix: radix) {
                    return (Int64(Int32.min)...Int64(Int32.max)).contains(v) ? .int(Int32(v)) : .long(v)
                }
            }
            if let d = javaParseDouble(literal) { return .double(d) }
            return .string(literal)
        }

        mutating func readObject() throws -> OrgJsonObject {
            var result = OrgJsonObject()
            if let first = try nextClean() {
                if first == 0x7D { return result }
                pos -= 1
            }
            while true {
                let name = try nextValue()
                guard case .string(let key) = name else {
                    throw OrgJsonError(name == .null ? "Names cannot be null" : "Names must be strings, but \(name) is of type \(name)")
                }
                let separator = try nextClean()
                if separator != 0x3A && separator != 0x3D { throw OrgJsonError("Expected ':' after \(key)") }
                if pos < input.count && input[pos] == 0x3E { pos += 1 }  // Android skips '>' after ':' or '=' ("=>")
                let value = try nextValue()
                // Android `JSONObject.put(name, value)` runs `checkDouble`: a parsed `NaN` / `Infinity` literal is refused.
                if case .double(let d) = value, !d.isFinite { throw OrgJsonError("Forbidden numeric value: \(d)") }
                result.putRaw(key, value)
                switch try nextClean() {
                case 0x7D: return result
                case 0x3B, 0x2C: continue
                default: throw OrgJsonError("Unterminated object")
                }
            }
        }

        mutating func readArray() throws -> [OrgJson] {
            var result: [OrgJson] = []
            var hasTrailingSeparator = false
            while true {
                switch try nextClean() {
                case nil: throw OrgJsonError("Unterminated array")
                case 0x5D:
                    if hasTrailingSeparator { result.append(.null) }
                    return result
                case 0x2C, 0x3B:
                    result.append(.null); hasTrailingSeparator = true; continue
                default: pos -= 1
                }
                result.append(try nextValue())
                switch try nextClean() {
                case 0x5D: return result
                case 0x2C, 0x3B: hasTrailingSeparator = true; continue
                default: throw OrgJsonError("Unterminated array")
                }
            }
        }
    }

    /// Java `Long.parseLong(s, radix)`: optional sign, at least one digit, no overflow.
    static func javaParseLong<S: StringProtocol>(_ s: S, radix: Int) -> Int64? {
        guard !s.isEmpty, s != "+", s != "-" else { return nil }
        return Int64(s, radix: radix)
    }

    /// Java `Double.parseDouble` for decimal text: trims `<= ' '`, optional sign, `NaN` / `Infinity`, digits with an
    /// optional fraction and exponent, an optional `f/F/d/D` suffix. shortcut: hex floats (`0x1p3`) are refused; no
    /// `org.json` writer emits one.
    static func javaParseDouble(_ raw: String) -> Double? {
        var s = Substring(raw)
        while let f = s.unicodeScalars.first, f.value <= 0x20 { s = s.dropFirst() }
        while let l = s.unicodeScalars.last, l.value <= 0x20 { s = s.dropLast() }
        var sign = 1.0
        var body = s
        if body.hasPrefix("+") || body.hasPrefix("-") { sign = body.hasPrefix("-") ? -1.0 : 1.0; body = body.dropFirst() }
        if body == "NaN" { return .nan }
        if body == "Infinity" { return sign * .infinity }
        if let l = body.last, "fFdD".contains(l) { body = body.dropLast() }
        let bytes = Array(body.utf8)
        var i = 0, intDigits = 0, fracDigits = 0
        while i < bytes.count, (0x30...0x39).contains(bytes[i]) { i += 1; intDigits += 1 }
        if i < bytes.count, bytes[i] == 0x2E {
            i += 1
            while i < bytes.count, (0x30...0x39).contains(bytes[i]) { i += 1; fracDigits += 1 }
        }
        guard intDigits + fracDigits > 0 else { return nil }
        if i < bytes.count, bytes[i] == 0x65 || bytes[i] == 0x45 {
            i += 1
            if i < bytes.count, bytes[i] == 0x2B || bytes[i] == 0x2D { i += 1 }
            var expDigits = 0
            while i < bytes.count, (0x30...0x39).contains(bytes[i]) { i += 1; expDigits += 1 }
            guard expDigits > 0 else { return nil }
        }
        guard i == bytes.count, let v = Double(String(decoding: bytes, as: UTF8.self)) else { return nil }
        return sign * v
    }

    // MARK: Writing (`JSONStringer`)

    static func serialize(_ value: OrgJson) throws -> String {
        var out = ""
        try write(value, into: &out)
        return out
    }

    static func write(_ value: OrgJson, into out: inout String) throws {
        switch value {
        case .object(let o):
            out += "{"
            for (i, key) in o.keys.enumerated() {
                guard let v = o.values[key] else { continue }  // `keys` and `values` change together
                if i > 0 { out += "," }
                quote(key, into: &out)
                out += ":"
                try write(v, into: &out)
            }
            out += "}"
        case .array(let a):
            out += "["
            for (i, v) in a.enumerated() {
                if i > 0 { out += "," }
                try write(v, into: &out)
            }
            out += "]"
        case .string(let s): quote(s, into: &out)
        case .int(let i): out += String(i)
        case .long(let l): out += String(l)
        case .double(let d): out += try numberToString(d)
        case .bool(let b): out += b ? "true" : "false"
        case .null: out += "null"
        }
    }

    static func quote(_ s: String, into out: inout String) {
        out += "\""
        for scalar in s.unicodeScalars {
            switch scalar {
            case "\"", "\\", "/": out += "\\"; out.unicodeScalars.append(scalar)
            case "\t": out += "\\t"
            case "\u{08}": out += "\\b"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\u{0C}": out += "\\f"
            default:
                if scalar.value <= 0x1F {
                    let hex = String(scalar.value, radix: 16)
                    out += "\\u" + String(repeating: "0", count: 4 - hex.count) + hex
                } else {
                    out.unicodeScalars.append(scalar)
                }
            }
        }
        out += "\""
    }

    /// `JSONObject.numberToString` for a `Double`: refuses NaN/infinity, `-0.0` -> `-0`, integral -> `Long.toString`.
    static func numberToString(_ d: Double) throws -> String {
        guard d.isFinite else { throw OrgJsonError("Forbidden numeric value: \(d)") }
        if d == 0 && d.sign == .minus { return "-0" }
        let l = d.kotlinToLong
        if d == Double(l) { return String(l) }
        return javaDoubleToString(d)
    }

    /// Java `Double.toString` as Android prints it (`JavaDoubleToString`, R6 §1.6 H12).
    static func javaDoubleToString(_ d: Double) -> String { JavaDoubleToString.format(d) }
}

/// `JSONObject`: insertion-ordered keys; re-putting a key keeps its position.
package struct OrgJsonObject: Sendable, Hashable {
    package private(set) var keys: [String] = []
    fileprivate(set) var values: [String: OrgJson] = [:]

    package init() {}

    mutating func putRaw(_ key: String, _ value: OrgJson) {
        if values.updateValue(value, forKey: key) == nil { keys.append(key) }
    }

    /// `put(name, value)`; `nil` removes the key as Android's `put(name, null)` does.
    mutating func put(_ key: String, _ value: OrgJson?) {
        guard let value else { remove(key); return }
        putRaw(key, value)
    }

    mutating func put(_ key: String, _ value: String) { putRaw(key, .string(value)) }
    mutating func put(_ key: String, _ value: Bool) { putRaw(key, .bool(value)) }
    mutating func put(_ key: String, _ value: Int) { putRaw(key, .long(Int64(value))) }
    mutating func put(_ key: String, _ value: Int64) { putRaw(key, .long(value)) }
    /// `put(name, double)` refuses NaN and infinity.
    mutating func put(_ key: String, _ value: Double) throws {
        guard value.isFinite else { throw OrgJsonError("Forbidden numeric value: \(value)") }
        putRaw(key, .double(value))
    }
    mutating func put(_ key: String, _ value: OrgJsonObject) { putRaw(key, .object(value)) }
    mutating func put(_ key: String, _ value: [OrgJson]) { putRaw(key, .array(value)) }

    mutating func remove(_ key: String) {
        if values.removeValue(forKey: key) != nil { keys.removeAll { $0 == key } }
    }

    func toString() throws -> String { try OrgJson.serialize(.object(self)) }

    // MARK: Accessors with `JSONObject` semantics

    func has(_ key: String) -> Bool { values[key] != nil }
    package func opt(_ key: String) -> OrgJson? { values[key] }
    func isNull(_ key: String) -> Bool { values[key] == nil || values[key] == .null }

    private func get(_ key: String) throws -> OrgJson {
        guard let v = values[key] else { throw OrgJsonError("No value for \(key)") }
        return v
    }

    private static func mismatch(_ key: String, _ type: String) -> OrgJsonError { OrgJsonError("Value at \(key) is not a \(type)") }

    func getString(_ key: String) throws -> String { try get(key).asString }
    func getDouble(_ key: String) throws -> Double {
        guard let v = try get(key).asDouble else { throw Self.mismatch(key, "double") }
        return v
    }
    func getInt(_ key: String) throws -> Int {
        guard let v = try get(key).asInt else { throw Self.mismatch(key, "int") }
        return v
    }
    func getLong(_ key: String) throws -> Int64 {
        guard let v = try get(key).asLong else { throw Self.mismatch(key, "long") }
        return v
    }
    func getBoolean(_ key: String) throws -> Bool {
        guard let v = try get(key).asBool else { throw Self.mismatch(key, "boolean") }
        return v
    }
    func getJSONObject(_ key: String) throws -> OrgJsonObject {
        guard case .object(let o) = try get(key) else { throw Self.mismatch(key, "JSONObject") }
        return o
    }
    func getJSONArray(_ key: String) throws -> [OrgJson] {
        guard case .array(let a) = try get(key) else { throw Self.mismatch(key, "JSONArray") }
        return a
    }

    func optString(_ key: String, _ fallback: String = "") -> String { values[key]?.asString ?? fallback }
    func optBoolean(_ key: String, _ fallback: Bool = false) -> Bool { values[key]?.asBool ?? fallback }
    func optInt(_ key: String, _ fallback: Int = 0) -> Int { values[key]?.asInt ?? fallback }
    func optLong(_ key: String, _ fallback: Int64 = 0) -> Int64 { values[key]?.asLong ?? fallback }
    func optDouble(_ key: String, _ fallback: Double = .nan) -> Double { values[key]?.asDouble ?? fallback }
    func optJSONObject(_ key: String) -> OrgJsonObject? {
        if case .object(let o)? = values[key] { return o }
        return nil
    }
    func optJSONArray(_ key: String) -> [OrgJson]? {
        if case .array(let a)? = values[key] { return a }
        return nil
    }
}

/// `JSONArray` element accessors.
extension Array where Element == OrgJson {
    private func at(_ i: Int) throws -> OrgJson {
        guard indices.contains(i) else { throw OrgJsonError("Index \(i) out of range [0..\(count))") }
        return self[i]
    }
    func getString(_ i: Int) throws -> String { try at(i).asString }
    func optString(_ i: Int, _ fallback: String = "") -> String { indices.contains(i) ? self[i].asString : fallback }
    func getDouble(_ i: Int) throws -> Double {
        guard let v = try at(i).asDouble else { throw OrgJsonError("Value at \(i) is not a double") }
        return v
    }
    func getJSONObject(_ i: Int) throws -> OrgJsonObject {
        guard case .object(let o) = try at(i) else { throw OrgJsonError("Value at \(i) is not a JSONObject") }
        return o
    }
}

extension OrgJson {
    /// `JSONArray(collection)` of strings.
    static func strings(_ values: [String]) -> [OrgJson] { values.map(OrgJson.string) }
    /// `JSONArray(collection)` of doubles; non-finite values throw when serialized, as on Android, so refuse them here.
    static func doubles(_ values: [Double]) throws -> [OrgJson] {
        try values.map {
            guard $0.isFinite else { throw OrgJsonError("Forbidden numeric value: \($0)") }
            return .double($0)
        }
    }
}
