import Foundation

// Kotlin/JVM semantics the PK port must reproduce exactly (R6 §1.6 H7, H9, H13). Every helper here is total: none
// traps on NaN or out-of-range input, because a trap inside `libNoopCore.so` kills the Android app.

/// Swift stand-in for Kotlin `IllegalArgumentException` thrown by `require(...)`.
public struct PkInvalidArgument: Error, Hashable, CustomStringConvertible, Sendable {
    public let message: String
    /// Whether `message` is for the user: whole sentences about what they typed or picked. Any other is for the log, and no page
    /// may print it.
    public let isForTheUser: Bool
    public init(_ message: String, forTheUser: Bool = false) {
        self.message = message
        isForTheUser = forTheUser
    }
    public var description: String { message }
}

/// D34 B1: a Kotlin `Int` field is 32-bit; Swift `Int` is 64-bit, so out-of-range values must be refused, not carried.
func pkRequireKotlinInt(_ values: Int...) throws {
    try pkRequire(values.allSatisfy { Int(Int32.min)...Int(Int32.max) ~= $0 }, "value is outside the Kotlin Int range")
}

/// Kotlin `require(condition) { message }`.
@inline(__always)
package func pkRequire(_ condition: Bool, _ message: @autoclosure () -> String, forTheUser: Bool = false) throws {
    if !condition { throw PkInvalidArgument(message(), forTheUser: forTheUser) }
}

// MARK: - Numbers (H13)

extension Double {
    /// Kotlin `coerceAtLeast`: `if (this < min) min else this`, so NaN stays NaN (Swift `max` would not).
    @inline(__always) func coerceAtLeast(_ minimum: Double) -> Double { self < minimum ? minimum : self }
    /// Kotlin `coerceAtMost`.
    @inline(__always) func coerceAtMost(_ maximum: Double) -> Double { self > maximum ? maximum : self }
    /// Kotlin `coerceIn(min, max)`.
    @inline(__always) func coerceIn(_ minimum: Double, _ maximum: Double) -> Double {
        self < minimum ? minimum : (self > maximum ? maximum : self)
    }

    /// Kotlin `Double.toLong()`: truncation toward zero, saturating at `Long` bounds, NaN to 0.
    var kotlinToLong: Int64 {
        if isNaN { return 0 }
        if self >= 9_223_372_036_854_775_807.0 { return .max }
        if self <= -9_223_372_036_854_775_808.0 { return .min }
        return Int64(self)
    }

    /// Kotlin `Double.toInt()`: truncation toward zero, saturating at `Int` (32-bit) bounds, NaN to 0.
    var kotlinToInt: Int {
        if isNaN { return 0 }
        if self >= 2_147_483_647.0 { return 2_147_483_647 }
        if self <= -2_147_483_648.0 { return -2_147_483_648 }
        return Int(self)
    }

    /// Kotlin `roundToLong()` / Java `Math.round`: ties round toward positive infinity (`floor(x + 0.5)` computed
    /// without the `0.49999999999999994` rounding error). Saturates; NaN gives 0 (Kotlin would throw).
    var kotlinRoundToLong: Int64 {
        if isNaN { return 0 }
        let f = rounded(.down)
        return (self - f >= 0.5 ? f + 1.0 : f).kotlinToLong
    }
}

extension Double {
    /// Kotlin `Double.roundToInt()`: `Math.round` clamped to `Int` (32-bit). NaN gives 0 (Kotlin would throw).
    var kotlinRoundToInt: Int {
        if self >= 2_147_483_647.0 { return 2_147_483_647 }
        if self <= -2_147_483_648.0 { return -2_147_483_648 }
        return Int(kotlinRoundToLong)
    }
}

// MARK: - Float (H6): Kotlin `kotlin.math` on `Float` runs the `Double` libm call and narrows, so these do too.

extension Float {
    @inline(__always) func coerceAtLeast(_ minimum: Float) -> Float { self < minimum ? minimum : self }
    @inline(__always) func coerceIn(_ minimum: Float, _ maximum: Float) -> Float {
        self < minimum ? minimum : (self > maximum ? maximum : self)
    }

    /// Kotlin `Float.roundToInt()` / Java `Math.round(float)`: ties toward positive infinity, saturating; NaN gives 0.
    var kotlinRoundToInt: Int {
        if isNaN { return 0 }
        if self >= 2_147_483_647.0 { return 2_147_483_647 }
        if self <= -2_147_483_648.0 { return -2_147_483_648 }
        let f = rounded(.down)
        return Int(self - f >= 0.5 ? f + 1 : f)
    }

    /// Kotlin `Float.toInt()`: truncation toward zero, saturating, NaN to 0.
    var kotlinToInt: Int { Double(self).kotlinToInt }
}

/// Kotlin `min(a, b)` on floats (`Math.min`): NaN wins, `-0 < +0`.
@inline(__always)
func kotlinMin(_ a: Float, _ b: Float) -> Float {
    if a.isNaN || b.isNaN { return .nan }
    if a == b { return a.sign == .minus ? a : b }
    return a < b ? a : b
}

@inline(__always) func kotlinHypot(_ x: Float, _ y: Float) -> Float { Float(Foundation.hypot(Double(x), Double(y))) }
@inline(__always) func kotlinAtan2(_ y: Float, _ x: Float) -> Float { Float(Foundation.atan2(Double(y), Double(x))) }
@inline(__always) func kotlinSin(_ x: Float) -> Float { Float(Foundation.sin(Double(x))) }
@inline(__always) func kotlinCos(_ x: Float) -> Float { Float(Foundation.cos(Double(x))) }

extension String {
    /// Kotlin `uppercase(Locale.US)`.
    var uppercasedUS: String { uppercased(with: Locale(identifier: "en_US_POSIX")) }
}

extension Int64 {
    @inline(__always) func coerceAtLeast(_ minimum: Int64) -> Int64 { self < minimum ? minimum : self }
}

extension Int {
    @inline(__always) func coerceAtLeast(_ minimum: Int) -> Int { self < minimum ? minimum : self }
}

/// Kotlin `Double.compareTo` total order (`-0.0 < 0.0`, NaN greatest), for sorts that must match `sorted()`.
@inline(__always)
package func kotlinDoubleLess(_ a: Double, _ b: Double) -> Bool {
    if a.isNaN { return false }
    if b.isNaN { return true }
    if a == b { return a.sign == .minus && b.sign == .plus }
    return a < b
}

/// Kotlin `maxOf(a, b)` on doubles (`Math.max`): NaN wins, `+0.0 > -0.0`.
@inline(__always)
func kotlinMax(_ a: Double, _ b: Double) -> Double {
    if a.isNaN || b.isNaN { return .nan }
    if a == b { return a.sign == .minus ? b : a }
    return a > b ? a : b
}

/// Kotlin `minOf(a, b)` on doubles (`Math.min`): NaN wins, `-0.0 < +0.0`.
@inline(__always)
func kotlinMin(_ a: Double, _ b: Double) -> Double {
    if a.isNaN || b.isNaN { return .nan }
    if a == b { return a.sign == .minus ? a : b }
    return a < b ? a : b
}

// MARK: - Java `String.format(Locale.US, "%.Nf", x)`

/// Java's `Formatter` rounds the shortest round-trip decimal string HALF_UP (so `%.1f` of `0.15` is `0.2` and of
/// `-0.5` with `%.0f` is `-1`), unlike C `printf`, which rounds the exact binary value half-even.
func javaFormatFixed(_ value: Double, _ decimals: Int) -> String {
    if value.isNaN { return "NaN" }
    if value.isInfinite { return value < 0 ? "-Infinity" : "Infinity" }
    let negative = value.sign == .minus
    // Swift's description is the shortest round-trip repr, the same digits as Java's `Double.toString` (JDK 19+).
    var digits: [UInt8] = []
    var exponent = 0  // value = 0.d1d2d3... * 10^exponent
    let text = "\(Swift.abs(value))"
    let parts = text.split(separator: "e", maxSplits: 1)
    let mantissa = parts[0]
    let exp10 = parts.count > 1 ? Int(parts[1]) ?? 0 : 0
    var sawDot = false
    var intDigits = 0
    for ch in mantissa.utf8 {
        if ch == UInt8(ascii: ".") { sawDot = true; continue }
        digits.append(ch - UInt8(ascii: "0"))
        if !sawDot { intDigits += 1 }
    }
    exponent = intDigits + exp10
    while let first = digits.first, first == 0, digits.count > 1 { digits.removeFirst(); exponent -= 1 }
    if digits.allSatisfy({ $0 == 0 }) { digits = [0]; exponent = 1 }

    // Keep `exponent + decimals` significant digits, rounding HALF_UP on the next digit.
    let keep = exponent + decimals
    var kept: [UInt8]
    if keep < 0 {
        kept = []
    } else {
        kept = Array(digits.prefix(keep))
        while kept.count < keep { kept.append(0) }
        if keep < digits.count, digits[keep] >= 5 {
            var i = kept.count - 1
            var carry = true
            while carry && i >= 0 {
                if kept[i] == 9 { kept[i] = 0; i -= 1 } else { kept[i] += 1; carry = false }
            }
            if carry { kept.insert(1, at: 0); exponent += 1 }
        }
    }
    // Render `kept` (the digits of value * 10^decimals) as an integer part and `decimals` fraction digits.
    let all = kept.isEmpty ? [UInt8](repeating: 0, count: decimals + 1) : kept
    let padded = all.count <= decimals ? [UInt8](repeating: 0, count: decimals + 1 - all.count) + all : all
    let intPart = padded.prefix(padded.count - decimals)
    let fracPart = padded.suffix(decimals)
    var out = negative ? "-" : ""
    var intString = String(intPart.map { Character(UnicodeScalar($0 + UInt8(ascii: "0"))) })
    while intString.count > 1 && intString.hasPrefix("0") { intString.removeFirst() }
    out += intString
    if decimals > 0 {
        out += "." + String(fracPart.map { Character(UnicodeScalar($0 + UInt8(ascii: "0"))) })
    }
    return out
}

extension String {
    /// Kotlin `trimEnd(c)`.
    func kotlinTrimEnd(_ c: Character) -> String {
        var s = Substring(self)
        while s.last == c { s.removeLast() }
        return String(s)
    }

    /// Kotlin `contains(other, ignoreCase = true)`.
    func containsIgnoreCase(_ other: String) -> Bool {
        other.isEmpty || range(of: other, options: [.caseInsensitive]) != nil
    }

    /// Kotlin `substringBefore(delimiter)`.
    func substringBefore(_ delimiter: String) -> String {
        guard let r = range(of: delimiter) else { return self }
        return String(self[..<r.lowerBound])
    }

    /// Kotlin `String.compareTo` / `sorted()`: UTF-16 code-unit order (R6 §1.6 H5).
    static func kotlinLess(_ a: String, _ b: String) -> Bool { a.utf16.lexicographicallyPrecedes(b.utf16) }
}

/// Kotlin `formatTrimmed`-style rendering: Java `%.Nf`, then strip trailing zeros and a trailing dot.
func javaFormatTrimmed(_ value: Double, _ decimals: Int) -> String {
    let rounded = javaFormatFixed(value, decimals)
    return rounded.contains(".") ? rounded.kotlinTrimEnd("0").kotlinTrimEnd(".") : rounded
}

// MARK: - Time zones and local dates (H9)

/// An explicit time zone: never the ambient zone (R6 §1.6 H9, ios_source_guard rule 4). The PK engine resolves
/// local days only through a `PkZone` the caller passes in.
public struct PkZone: Sendable, Hashable {
    public struct Transition: Sendable, Hashable {
        public var epochSec: Int64
        public var offsetSec: Int
        public init(epochSec: Int64, offsetSec: Int) {
            self.epochSec = epochSec
            self.offsetSec = offsetSec
        }
    }

    private enum Rules: Sendable, Hashable {
        case fixed(Int)
        /// `initialOffsetSec` applies before the first transition; each transition applies from its instant on.
        case table(initialOffsetSec: Int, transitions: [Transition])
        case foundation(TimeZone)
    }

    private let rules: Rules

    public static let utc = PkZone(rules: .fixed(0))

    /// Kotlin `ZoneOffset.ofTotalSeconds`.
    public static func fixed(offsetSec: Int) -> PkZone { PkZone(rules: .fixed(offsetSec)) }

    /// A fixed transition table (for example the Kotlin `HostTimeZone` table), independent of host tzdata.
    public static func transitions(initialOffsetSec: Int, _ transitions: [Transition]) -> PkZone {
        PkZone(rules: .table(initialOffsetSec: initialOffsetSec,
                             transitions: transitions.sorted { $0.epochSec < $1.epochSec }))
    }

    /// An explicit Foundation zone the host resolved (for example from a stored IANA id).
    public static func timeZone(_ zone: TimeZone) -> PkZone { PkZone(rules: .foundation(zone)) }

    /// IANA id resolved through the platform tzdata, or `nil` if unknown.
    public static func identifier(_ id: String) -> PkZone? { TimeZone(identifier: id).map { PkZone(rules: .foundation($0)) } }

    /// Seconds east of UTC in force at `epochSec`.
    public func offsetSec(atEpoch epochSec: Int64) -> Int {
        switch rules {
        case .fixed(let o):
            return o
        case .table(let initial, let transitions):
            var lo = 0, hi = transitions.count - 1, found = -1
            while lo <= hi {
                let mid = (lo + hi) >> 1
                if transitions[mid].epochSec <= epochSec { found = mid; lo = mid + 1 } else { hi = mid - 1 }
            }
            return found < 0 ? initial : transitions[found].offsetSec
        case .foundation(let tz):
            return tz.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(epochSec)))
        }
    }

    private static func saturatingAdd(_ a: Int64, _ b: Int64) -> Int64 {
        let (sum, overflow) = a.addingReportingOverflow(b)
        guard overflow else { return sum }
        return b >= 0 ? .max : .min
    }

    private static func saturatingSub(_ a: Int64, _ b: Int64) -> Int64 {
        let (diff, overflow) = a.subtractingReportingOverflow(b)
        guard overflow else { return diff }
        return b >= 0 ? .min : .max
    }

    /// Java `LocalDateTime.atZone(zone).toEpochSecond()` for a local wall time given as seconds since the local
    /// epoch: in a gap the wall time moves later by the gap length; in an overlap the earlier offset wins.
    /// shortcut: assumes at most one transition within ±1 day of the wall time, true for every IANA zone.
    public func epochSec(ofLocalSeconds local: Int64) -> Int64 {
        let before = offsetSec(atEpoch: Self.saturatingSub(local, 86_400))
        let after = offsetSec(atEpoch: Self.saturatingAdd(local, 86_400))
        let candBefore = Self.saturatingSub(local, Int64(before))
        if offsetSec(atEpoch: candBefore) == before { return candBefore }
        let candAfter = Self.saturatingSub(local, Int64(after))
        if offsetSec(atEpoch: candAfter) == after { return candAfter }
        return candBefore
    }

    /// Local wall-clock seconds since the local epoch at `epochSec`.
    public func localSeconds(atEpoch epochSec: Int64) -> Int64 {
        Self.saturatingAdd(epochSec, Int64(offsetSec(atEpoch: epochSec)))
    }
}

/// Kotlin `java.time.LocalDate`, as an epoch day. `description` is the ISO `yyyy-MM-dd` form `LocalDate.toString()` uses.
public struct PkLocalDate: Codable, Sendable, Hashable, Comparable, CustomStringConvertible {
    /// Strict 4-digit Gregorian `0000-01-01...9999-12-31` bounds (`-719_528...2_932_896`).
    public static let minEpochDay: Int64 = -719_528
    public static let maxEpochDay: Int64 = 2_932_896
    public static let validEpochDayRange: ClosedRange<Int64> = minEpochDay...maxEpochDay

    private enum LegacyCodingKeys: String, CodingKey {
        case epochDay
    }

    public var epochDay: Int64

    public init(epochDay: Int64) { self.epochDay = epochDay }

    public init?(validatingEpochDay epochDay: Int64) {
        guard Self.validEpochDayRange.contains(epochDay) else { return nil }
        self.epochDay = epochDay
    }

    /// `LocalDate.of(y, m, d)` within strict 4-digit Gregorian `0000...9999`; `nil` for an invalid or out-of-range date.
    public init?(year: Int, month: Int, day: Int) {
        guard (0...9_999).contains(year),
              (1...12).contains(month),
              day >= 1,
              day <= PkLocalDate.daysInMonth(year: year, month: month) else { return nil }
        let y = Int64(month <= 2 ? year - 1 : year)
        let era = (y >= 0 ? y : y - 399) / 400
        let yoe = y - era * 400
        let mp = Int64(month > 2 ? month - 3 : month + 9)
        let doy = (153 * mp + 2) / 5 + Int64(day) - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        epochDay = era * 146_097 + doe - 719_468
    }

    /// `LocalDate.parse` for the strict ISO `yyyy-MM-dd` form; `nil` where Java would throw.
    public init?(iso: String) {
        let u = Array(iso.utf8)
        guard u.count == 10, u[4] == UInt8(ascii: "-"), u[7] == UInt8(ascii: "-") else { return nil }
        func num(_ r: Range<Int>) -> Int? {
            var v = 0
            for i in r {
                guard u[i] >= UInt8(ascii: "0"), u[i] <= UInt8(ascii: "9") else { return nil }
                v = v * 10 + Int(u[i] - UInt8(ascii: "0"))
            }
            return v
        }
        guard let y = num(0..<4), let m = num(5..<7), let d = num(8..<10) else { return nil }
        self.init(year: y, month: m, day: d)
    }

    /// `Instant.ofEpochSecond(epochSec).atZone(zone).toLocalDate()`.
    public init(epochSec: Int64, zone: PkZone) {
        epochDay = PkLocalDate.floorDiv(zone.localSeconds(atEpoch: epochSec), 86_400)
    }

    public init(from decoder: Decoder) throws {
        if let single = try? decoder.singleValueContainer(),
           let iso = try? single.decode(String.self) {
            guard let parsed = Self(iso: iso) else {
                throw DecodingError.dataCorruptedError(
                    in: single,
                    debugDescription: "Invalid Gregorian yyyy-MM-dd PkLocalDate: \(iso)"
                )
            }
            self = parsed
            return
        }
        let keyed = try decoder.container(keyedBy: LegacyCodingKeys.self)
        let rawEpochDay = try keyed.decode(Int64.self, forKey: .epochDay)
        guard let validated = Self(validatingEpochDay: rawEpochDay) else {
            throw DecodingError.dataCorruptedError(
                forKey: .epochDay,
                in: keyed,
                debugDescription: "PkLocalDate legacy epochDay \(rawEpochDay) is outside \(Self.validEpochDayRange)"
            )
        }
        self = validated
    }

    public func encode(to encoder: Encoder) throws {
        guard Self.validEpochDayRange.contains(epochDay) else {
            throw EncodingError.invalidValue(
                self,
                EncodingError.Context(
                    codingPath: encoder.codingPath,
                    debugDescription: "PkLocalDate epochDay \(epochDay) is outside \(Self.validEpochDayRange)"
                )
            )
        }
        var container = encoder.singleValueContainer()
        try container.encode(description)
    }

    public var components: (year: Int, month: Int, day: Int) {
        let clamped = Swift.min(Swift.max(epochDay, -365_243_219_162), 365_241_780_471)
        let z = clamped + 719_468
        let era = (z >= 0 ? z : z - 146_096) / 146_097
        let doe = z - era * 146_097
        let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        let mp = (5 * doy + 2) / 153
        let d = doy - (153 * mp + 2) / 5 + 1
        let m = mp < 10 ? mp + 3 : mp - 9
        return (Int(yoe + era * 400 + (m <= 2 ? 1 : 0)), Int(m), Int(d))
    }

    public func plusDays(_ days: Int64) -> PkLocalDate {
        let (sum, overflow) = epochDay.addingReportingOverflow(days)
        return PkLocalDate(epochDay: overflow ? (days >= 0 ? .max : .min) : sum)
    }

    /// `LocalDate.atStartOfDay(zone).toEpochSecond()`: the first valid instant of the day. When midnight falls in a gap,
    /// Java returns the gap's transition instant (`trans.getDateTimeAfter()`), not `midnight - offsetBefore`; the two
    /// differ when the gap starts before midnight (D34 B5).
    public func atStartOfDay(_ zone: PkZone) -> Int64 {
        let (prod, overflow) = epochDay.multipliedReportingOverflow(by: 86_400)
        let local = overflow ? (epochDay >= 0 ? .max : .min) : prod
        let (prevLocal, prevOverflow) = local.subtractingReportingOverflow(86_400)
        let (nextLocal, nextOverflow) = local.addingReportingOverflow(86_400)
        let before = Int64(zone.offsetSec(atEpoch: prevOverflow ? .min : prevLocal))
        let after = Int64(zone.offsetSec(atEpoch: nextOverflow ? .max : nextLocal))
        let (localMinusBefore, bOv) = local.subtractingReportingOverflow(before)
        let (localMinusAfter, aOv) = local.subtractingReportingOverflow(after)
        let candBefore = bOv ? (before >= 0 ? .min : .max) : localMinusBefore
        let candAfter = aOv ? (after >= 0 ? .min : .max) : localMinusAfter
        let inGap = zone.offsetSec(atEpoch: candBefore) != Int(before) && zone.offsetSec(atEpoch: candAfter) != Int(after)
        guard inGap else { return zone.epochSec(ofLocalSeconds: local) }
        // The transition lies in (local - after, local - before]: find the first instant no longer at the old offset.
        var lo = candAfter, hi = candBefore
        while hi > lo && hi - lo > 1 {
            let mid = lo + (hi - lo) / 2
            if zone.offsetSec(atEpoch: mid) == Int(before) { lo = mid } else { hi = mid }
        }
        return hi
    }

    public var description: String {
        let (y, m, d) = components
        func pad(_ v: Int, _ w: Int) -> String {
            let s = String(v)
            return s.count >= w ? s : String(repeating: "0", count: w - s.count) + s
        }
        if y < 0 {
            return "-\(pad(Int(y.magnitude), 4))-\(pad(m, 2))-\(pad(d, 2))"
        }
        if y > 9_999 {
            return "+\(y)-\(pad(m, 2))-\(pad(d, 2))"
        }
        return "\(pad(y, 4))-\(pad(m, 2))-\(pad(d, 2))"
    }

    public static func < (a: PkLocalDate, b: PkLocalDate) -> Bool { a.epochDay < b.epochDay }

    static func floorDiv(_ a: Int64, _ b: Int64) -> Int64 {
        guard b != 0 else { return 0 }
        if a == .min && b == -1 { return .max }
        let q = a / b
        return (a % b != 0 && (a < 0) != (b < 0)) ? q - 1 : q
    }

    static func daysInMonth(year: Int, month: Int) -> Int {
        switch month {
        case 2: return (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) ? 29 : 28
        case 4, 6, 9, 11: return 30
        default: return 31
        }
    }
}

extension PkZone {
    /// Local `(hour, minute)` at `epochSec`, as `ZonedDateTime.hour` / `.minute`.
    func hourMinute(atEpoch epochSec: Int64) -> (hour: Int, minute: Int) {
        let secOfDay = Int(PkLocalDate.floorMod(localSeconds(atEpoch: epochSec), 86_400))
        return (secOfDay / 3_600, (secOfDay % 3_600) / 60)
    }
}

extension PkLocalDate {
    static func floorMod(_ a: Int64, _ b: Int64) -> Int64 { a - floorDiv(a, b) * b }
}
