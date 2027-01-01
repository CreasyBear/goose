import Foundation

/// Java `Double.toString` exactly as Android's libcore prints it (the pre-JDK-19 `FloatingDecimal` digit generator, R6 §1.6
/// H12). It is not the shortest round-trip form: integral values below 2^63 print the exact integer's leading digits
/// (`5.2362980303875492E18`, not `5.236298030387549E18`), and scientific-range values always develop a second digit. Swift's
/// own `description` is shortest-digits, so it cannot be used for the vault SHA. Pinned by the Kotlin/JVM fixture
/// `javaDoubleToString` vectors in `vault_golden_1000.json`.
enum JavaDoubleToString {
    static func format(_ d: Double) -> String {
        if d.isNaN { return "NaN" }
        if d.isInfinite { return d < 0 ? "-Infinity" : "Infinity" }
        let negative = d.sign == .minus
        if d == 0 { return negative ? "-0.0" : "0.0" }
        let (digits, decExponent) = developDigits(abs(d))
        return render(negative: negative, digits: digits, decExponent: decExponent)
    }

    // MARK: Digit generation

    private static let expShift = 52
    private static let fractHOB: UInt64 = 1 << 52
    private static let maxSmallBinExp = 62
    private static let minSmallBinExp = -(63 / 3)
    /// Bits needed to hold 5^i.
    private static let n5Bits: [Int] = [0, 3, 5, 7, 10, 12, 14, 17, 19, 21, 24, 26, 28, 31, 33, 35, 38, 40, 42, 45, 47, 49, 52, 54, 56, 59, 61]
    private static let insignificantDigitsNumber: [Int] = [
        0, 0, 0, 0, 1, 1, 1, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 5, 5, 5, 6, 6, 6, 6, 7, 7, 7, 8, 8, 8, 9, 9, 9, 9, 10, 10, 10,
        11, 11, 11, 12, 12, 12, 12, 13, 13, 13, 14, 14, 14, 15, 15, 15, 15, 16, 16, 16, 17, 17, 17, 18, 18, 18, 19,
    ]
    private static let long5Pow: [Int64] = (0..<27).map { n in (0..<n).reduce(Int64(1)) { acc, _ in acc * 5 } }

    /// Digits (ASCII values 0...9) and the decimal exponent such that value = 0.d1d2... * 10^decExponent.
    private static func developDigits(_ d: Double) -> ([UInt8], Int) {
        let bits = d.bitPattern
        var fractBits = bits & ((1 << 52) - 1)
        var binExp = Int((bits >> 52) & 0x7FF)
        let nSignificantBits: Int
        if binExp == 0 {
            let leadingZeros = fractBits.leadingZeroBitCount
            let shift = leadingZeros - (63 - expShift)
            fractBits <<= UInt64(shift)
            binExp = 1 - shift
            nSignificantBits = 64 - leadingZeros
        } else {
            fractBits |= fractHOB
            nSignificantBits = expShift + 1
        }
        binExp -= 1023

        let tailZeros = fractBits.trailingZeroBitCount
        let nFractBits = expShift + 1 - tailZeros
        let nTinyBits = max(0, nFractBits - binExp - 1)
        if binExp <= maxSmallBinExp && binExp >= minSmallBinExp, nTinyBits < long5Pow.count, nFractBits + n5Bits[nTinyBits] < 64, nTinyBits == 0 {
            // An integer that fits a long: its own digits, less the ones below the double's precision.
            let insignificant = binExp > nSignificantBits ? insignificantDigitsForPow2(binExp - nSignificantBits - 1) : 0
            let value = binExp >= expShift ? fractBits << UInt64(binExp - expShift) : fractBits >> UInt64(expShift - binExp)
            return developLongDigits(Int64(bitPattern: value), insignificant)
        }

        var decExp = estimateDecExp(fractBits, binExp)
        let b5 = max(0, -decExp)
        var b2 = b5 + nTinyBits + binExp
        let s5 = max(0, decExp)
        var s2 = s5 + nTinyBits
        let m5 = b5
        var m2 = b2 - nSignificantBits
        fractBits >>= UInt64(tailZeros)
        b2 -= nFractBits - 1
        let common2 = min(b2, s2)
        b2 -= common2; s2 -= common2; m2 -= common2
        if nFractBits == 1 { m2 -= 1 }
        if m2 < 0 { b2 -= m2; s2 -= m2; m2 = 0 }

        let bBits = nFractBits + b2 + (b5 < n5Bits.count ? n5Bits[b5] : b5 * 3)
        let tenSBits = s2 + 1 + (s5 + 1 < n5Bits.count ? n5Bits[s5 + 1] : (s5 + 1) * 3)
        var digits: [UInt8] = []
        var low = false, high = false
        var lowDigitDifference: Int64 = 0

        if bBits < 64 && tenSBits < 64 {
            if bBits < 32 && tenSBits < 32 {
                // Java `int` arithmetic, wrapping like the JVM.
                var b = (Int32(truncatingIfNeeded: fractBits) &* Int32(long5Pow[b5])) << Int32(b2)
                let s = Int32(long5Pow[s5]) << Int32(s2)
                var m = Int32(long5Pow[m5]) << Int32(m2)
                let tens = s &* 10
                var q = b / s
                b = 10 &* (b % s)
                m = m &* 10
                low = b < m
                high = b &+ m > tens
                if q == 0 && !high { decExp -= 1 } else { digits.append(UInt8(q)) }
                if scientificAfterFirst(decExp) { low = false; high = false }
                while !low && !high {
                    q = b / s
                    b = 10 &* (b % s)
                    m = m &* 10
                    if m > 0 { low = b < m; high = b &+ m > tens } else { low = true; high = true }
                    digits.append(UInt8(q))
                }
                lowDigitDifference = Int64((b << 1) &- tens)
            } else {
                var b = (Int64(bitPattern: fractBits) &* long5Pow[b5]) << Int64(b2)
                let s = long5Pow[s5] << Int64(s2)
                var m = long5Pow[m5] << Int64(m2)
                let tens = s &* 10
                var q = b / s
                b = 10 &* (b % s)
                m = m &* 10
                low = b < m
                high = b &+ m > tens
                if q == 0 && !high { decExp -= 1 } else { digits.append(UInt8(q)) }
                if scientificAfterFirst(decExp) { low = false; high = false }
                while !low && !high {
                    q = b / s
                    b = 10 &* (b % s)
                    m = m &* 10
                    if m > 0 { low = b < m; high = b &+ m > tens } else { low = true; high = true }
                    digits.append(UInt8(q))
                }
                lowDigitDifference = (b << 1) &- tens
            }
        } else {
            // Arbitrary precision. Java also scales S, B and M by a common power of two to speed up division; the
            // comparisons below are scale-invariant, so that step is left out.
            let sVal = BigUInt.pow5(s5).shiftedLeft(s2)
            var bVal = BigUInt(fractBits).times(BigUInt.pow5(b5)).shiftedLeft(b2)
            var mVal = BigUInt.pow5(m5 + 1).shiftedLeft(m2 + 1)
            let tenSVal = BigUInt.pow5(s5 + 1).shiftedLeft(s2 + 1)
            var q = bVal.quoRemIteration(sVal)
            low = bVal < mVal
            high = !(tenSVal > bVal.plus(mVal))
            if q == 0 && !high { decExp -= 1 } else { digits.append(UInt8(q)) }
            if scientificAfterFirst(decExp) { low = false; high = false }
            while !low && !high {
                q = bVal.quoRemIteration(sVal)
                mVal = mVal.times(BigUInt(10))
                low = bVal < mVal
                high = !(tenSVal > bVal.plus(mVal))
                digits.append(UInt8(q))
            }
            if high && low {
                let doubled = bVal.shiftedLeft(1)
                lowDigitDifference = doubled < tenSVal ? -1 : (doubled == tenSVal ? 0 : 1)
            } else {
                lowDigitDifference = 0
            }
        }
        var decExponent = decExp + 1
        if high {
            if low {
                if lowDigitDifference == 0 {
                    if digits[digits.count - 1] & 1 != 0 { roundUp(&digits, &decExponent) }
                } else if lowDigitDifference > 0 {
                    roundUp(&digits, &decExponent)
                }
            } else {
                roundUp(&digits, &decExponent)
            }
        }
        return (digits, decExponent)
    }

    /// Java's compatible format keeps developing digits after the first one whenever the value prints in E-notation.
    private static func scientificAfterFirst(_ decExp: Int) -> Bool { decExp < -3 || decExp >= 8 }

    private static func insignificantDigitsForPow2(_ p2: Int) -> Int {
        p2 > 1 && p2 < insignificantDigitsNumber.count ? insignificantDigitsNumber[p2] : 0
    }

    private static func developLongDigits(_ start: Int64, _ insignificant: Int) -> ([UInt8], Int) {
        var lvalue = start
        var decExponent = 0
        if insignificant != 0 {
            let pow10 = long5Pow[insignificant] << Int64(insignificant)
            let residue = lvalue % pow10
            lvalue /= pow10
            decExponent += insignificant
            if residue >= pow10 >> 1 { lvalue += 1 }
        }
        var reversed: [UInt8] = []
        var c = UInt8(lvalue % 10)
        lvalue /= 10
        while c == 0 {
            decExponent += 1
            c = UInt8(lvalue % 10)
            lvalue /= 10
        }
        while lvalue != 0 {
            reversed.append(c)
            decExponent += 1
            c = UInt8(lvalue % 10)
            lvalue /= 10
        }
        reversed.append(c)
        return (reversed.reversed(), decExponent + 1)
    }

    /// Java's estimate of floor(log10(value)), computed in double arithmetic exactly as the JVM does.
    private static func estimateDecExp(_ fractBits: UInt64, _ binExp: Int) -> Int {
        let d2 = Double(bitPattern: 0x3FF0_0000_0000_0000 | (fractBits & ((1 << 52) - 1)))
        let d = (d2 - 1.5) * 0.289529654 + 0.176091259 + Double(binExp) * 0.301029995663981
        let dBits = d.bitPattern
        let exponent = Int((dBits >> 52) & 0x7FF) - 1023
        let isNegative = dBits >> 63 != 0
        if exponent >= 0 && exponent < 52 {
            let mask: UInt64 = ((1 << 52) - 1) >> UInt64(exponent)
            let r = Int(Int32(truncatingIfNeeded: ((dBits & ((1 << 52) - 1)) | fractHOB) >> UInt64(52 - exponent)))
            return isNegative ? ((mask & dBits) == 0 ? -r : -r - 1) : r
        } else if exponent < 0 {
            return (dBits & ~(UInt64(1) << 63)) == 0 ? 0 : (isNegative ? -1 : 0)
        } else {
            return Int(d)
        }
    }

    private static func roundUp(_ digits: inout [UInt8], _ decExponent: inout Int) {
        var i = digits.count - 1
        var q = digits[i]
        if q == 9 {
            while q == 9 && i > 0 {
                digits[i] = 0
                i -= 1
                q = digits[i]
            }
            if q == 9 {
                decExponent += 1
                digits[0] = 1
                return
            }
        }
        digits[i] = q + 1
    }

    // MARK: Layout (`BinaryToASCIIBuffer.getChars`)

    private static func render(negative: Bool, digits: [UInt8], decExponent: Int) -> String {
        var out = negative ? "-" : ""
        let chars = digits.map { Character(Unicode.Scalar($0 + 0x30)) }
        if decExponent > 0 && decExponent < 8 {
            let intLen = min(chars.count, decExponent)
            out += String(chars[0..<intLen])
            if intLen < decExponent {
                out += String(repeating: "0", count: decExponent - intLen) + ".0"
            } else {
                out += "."
                out += intLen < chars.count ? String(chars[intLen...]) : "0"
            }
        } else if decExponent <= 0 && decExponent > -3 {
            out += "0." + String(repeating: "0", count: -decExponent) + String(chars)
        } else {
            out += String(chars[0]) + "."
            out += chars.count > 1 ? String(chars[1...]) : "0"
            out += "E" + String(decExponent - 1)
        }
        return out
    }
}

/// Minimal unsigned big integer (little-endian 32-bit limbs) for `JavaDoubleToString`'s slow path.
struct BigUInt: Comparable {
    private(set) var limbs: [UInt32]

    init(_ v: UInt64) {
        limbs = [UInt32(truncatingIfNeeded: v), UInt32(truncatingIfNeeded: v >> 32)]
        normalize()
    }

    private init(limbs: [UInt32]) {
        self.limbs = limbs
        normalize()
    }

    private mutating func normalize() { while limbs.count > 1 && limbs.last == 0 { limbs.removeLast() } }

    static func pow5(_ n: Int) -> BigUInt {
        var r = BigUInt(1)
        var left = n
        while left > 0 {
            let step = min(left, 13)  // 5^13 < 2^32
            r = r.timesSmall((0..<step).reduce(UInt32(1)) { acc, _ in acc * 5 })
            left -= step
        }
        return r
    }

    func timesSmall(_ m: UInt32) -> BigUInt {
        var out = [UInt32](repeating: 0, count: limbs.count + 1)
        var carry: UInt64 = 0
        for i in 0..<limbs.count {
            let p = UInt64(limbs[i]) * UInt64(m) + carry
            out[i] = UInt32(truncatingIfNeeded: p)
            carry = p >> 32
        }
        out[limbs.count] = UInt32(truncatingIfNeeded: carry)
        return BigUInt(limbs: out)
    }

    func times(_ other: BigUInt) -> BigUInt {
        var out = [UInt32](repeating: 0, count: limbs.count + other.limbs.count)
        for i in 0..<limbs.count {
            var carry: UInt64 = 0
            for j in 0..<other.limbs.count {
                let p = UInt64(limbs[i]) * UInt64(other.limbs[j]) + UInt64(out[i + j]) + carry
                out[i + j] = UInt32(truncatingIfNeeded: p)
                carry = p >> 32
            }
            out[i + other.limbs.count] = UInt32(truncatingIfNeeded: carry)
        }
        return BigUInt(limbs: out)
    }

    func shiftedLeft(_ n: Int) -> BigUInt {
        if n == 0 { return self }
        let words = n / 32, bits = n % 32
        var out = [UInt32](repeating: 0, count: limbs.count + words + 1)
        for i in 0..<limbs.count {
            let v = UInt64(limbs[i]) << UInt64(bits)
            out[i + words] |= UInt32(truncatingIfNeeded: v)
            out[i + words + 1] |= UInt32(truncatingIfNeeded: v >> 32)
        }
        return BigUInt(limbs: out)
    }

    func plus(_ other: BigUInt) -> BigUInt {
        let n = max(limbs.count, other.limbs.count)
        var out = [UInt32](repeating: 0, count: n + 1)
        var carry: UInt64 = 0
        for i in 0..<n {
            let s = UInt64(i < limbs.count ? limbs[i] : 0) + UInt64(i < other.limbs.count ? other.limbs[i] : 0) + carry
            out[i] = UInt32(truncatingIfNeeded: s)
            carry = s >> 32
        }
        out[n] = UInt32(carry)
        return BigUInt(limbs: out)
    }

    /// `self - other`, with `self >= other`.
    func minus(_ other: BigUInt) -> BigUInt {
        var out = limbs
        var borrow: Int64 = 0
        for i in 0..<out.count {
            var s = Int64(out[i]) - Int64(i < other.limbs.count ? other.limbs[i] : 0) - borrow
            borrow = 0
            if s < 0 { s += 1 << 32; borrow = 1 }
            out[i] = UInt32(s)
        }
        return BigUInt(limbs: out)
    }

    /// Java `FDBigInteger.quoRemIteration`: returns `q = self / s` (a single digit) and sets `self = 10 * (self % s)`.
    mutating func quoRemIteration(_ s: BigUInt) -> Int {
        var q = 0
        while !(self < s) {
            self = minus(s)
            q += 1
        }
        self = timesSmall(10)
        return q
    }

    static func < (a: BigUInt, b: BigUInt) -> Bool {
        if a.limbs.count != b.limbs.count { return a.limbs.count < b.limbs.count }
        for i in stride(from: a.limbs.count - 1, through: 0, by: -1) where a.limbs[i] != b.limbs[i] {
            return a.limbs[i] < b.limbs[i]
        }
        return false
    }
}
