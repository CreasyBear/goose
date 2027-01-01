import Foundation

/// Android `BiohackJsonCodec.canonicalizeJsonValue` / `jsonQuote` (`BiohackStore.kt` vault SHA, R6 §1.3, H5, H12): keys
/// sorted by UTF-16 code units, integers bare, integral doubles collapsed to a long unless Java's `Double.toString` uses
/// E-notation, every other double in Java format. `jsonQuote` escapes only `"`, `\`, the five short controls and the other
/// C0 controls (`/` stays bare, unlike `org.json`'s writer). `JSONSerialization` / `JSONEncoder` cannot produce these bytes.
enum JavaCanonicalJSON {
    static func canonicalize(_ value: OrgJson) -> String {
        var out = ""
        write(value, into: &out)
        return out
    }

    static func canonicalize(_ object: OrgJsonObject) -> String { canonicalize(.object(object)) }

    /// Lowercase hex SHA-256 of the canonical UTF-8 bytes.
    static func sha256Hex(_ object: OrgJsonObject) -> String { Sha256.hex(canonicalize(object)) }

    private static func write(_ value: OrgJson, into out: inout String) {
        switch value {
        case .null: out += "null"
        case .object(let o):
            out += "{"
            for (i, key) in o.keys.sorted(by: String.kotlinLess).enumerated() {
                if i > 0 { out += "," }
                quote(key, into: &out)
                out += ":"
                write(o.opt(key) ?? .null, into: &out)
            }
            out += "}"
        case .array(let a):
            out += "["
            for (i, v) in a.enumerated() {
                if i > 0 { out += "," }
                write(v, into: &out)
            }
            out += "]"
        case .string(let s): quote(s, into: &out)
        case .bool(let b): out += b ? "true" : "false"
        case .int(let i): out += String(i)
        case .long(let l): out += String(l)
        case .double(let d): out += number(d)
        }
    }

    /// The `is Number` branch for a boxed `Double`.
    static func number(_ d: Double) -> String {
        let text = JavaDoubleToString.format(d)
        if d.isFinite && d == Double(d.kotlinToLong) && !text.contains("E") { return String(d.kotlinToLong) }
        return text
    }

    static func quote(_ s: String) -> String {
        var out = ""
        quote(s, into: &out)
        return out
    }

    static func quote(_ s: String, into out: inout String) {
        out += "\""
        for scalar in s.unicodeScalars {
            switch scalar {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\u{08}": out += "\\b"
            case "\u{0C}": out += "\\f"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            default:
                if scalar.value < 0x20 {
                    let hex = String(scalar.value, radix: 16)
                    out += "\\u" + String(repeating: "0", count: 4 - hex.count) + hex
                } else {
                    out.unicodeScalars.append(scalar)
                }
            }
        }
        out += "\""
    }
}
