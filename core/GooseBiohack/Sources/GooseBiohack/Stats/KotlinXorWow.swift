// `kotlin.random.Random(seed)` bit for bit (R6 §1.6 H1): the stdlib `XorWowRandom` (Marsaglia xorwow) plus the default
// `Random` member algorithms (`nextInt(until)` power-of-two fast path and rejection loop, `nextLong`, `nextDouble`,
// `nextBoolean`). Every seeded draw in the stats engines goes through this, never a system RNG.

/// `kotlin.random.Random(seed)`. A value type: copying it forks the stream.
struct KotlinXorWow: Sendable, Hashable {
    private var x: Int32
    private var y: Int32
    private var z: Int32
    private var w: Int32
    private var v: Int32
    private var addend: Int32

    /// `Random(seed: Long)` = `XorWowRandom(seed.toInt(), (seed shr 32).toInt())`.
    init(seed: Int64) {
        self.init(seed1: Int32(truncatingIfNeeded: seed), seed2: Int32(truncatingIfNeeded: seed >> 32))
    }

    /// `Random(seed: Int)` = `XorWowRandom(seed, seed shr 31)` (what a Kotlin `Int` literal seed such as `Random(15)` calls).
    init(intSeed seed: Int32) {
        self.init(seed1: seed, seed2: seed >> 31)
    }

    private init(seed1: Int32, seed2: Int32) {
        x = seed1
        y = seed2
        z = 0
        w = 0
        v = ~seed1
        addend = (seed1 << 10) ^ Int32(bitPattern: UInt32(bitPattern: seed2) >> 4)
        // `v = ~seed1` and `x = seed1` are never both zero, so Kotlin's non-zero-state `require` cannot fail.
        for _ in 0..<64 { _ = nextInt() }
    }

    /// `XorWowRandom.nextInt()`.
    mutating func nextInt() -> Int32 {
        var t = x
        t ^= Int32(bitPattern: UInt32(bitPattern: t) >> 2)
        x = y
        y = z
        z = w
        let v0 = v
        w = v0
        t = (t ^ (t << 1)) ^ v0 ^ (v0 << 4)
        v = t
        addend &+= 362_437
        return t &+ addend
    }

    /// `XorWowRandom.nextBits(bitCount)` = `nextInt().takeUpperBits(bitCount)` for `bitCount` in `0...32` (0 gives 0).
    mutating func nextBits(_ bitCount: Int) -> Int32 {
        let r = UInt32(bitPattern: nextInt())
        // Kotlin `ushr (32 - bitCount)` (JVM shifts mod 32) `and (-bitCount shr 31)`.
        return bitCount == 0 ? 0 : Int32(bitPattern: r >> UInt32(32 - bitCount))
    }

    /// `Random.nextInt(until)` = `nextInt(0, until)`; `until <= 0` throws like Kotlin (and leaves the state untouched).
    mutating func nextInt(until: Int32) throws -> Int32 {
        try pkRequire(until > 0, "Random range is empty: [0, \(until)).")
        let n = until
        if n & -n == n {
            return nextBits(31 - n.leadingZeroBitCount)
        }
        while true {
            let bits = Int32(bitPattern: UInt32(bitPattern: nextInt()) >> 1)
            let value = bits % n
            if bits &- value &+ (n &- 1) >= 0 { return value }
        }
    }

    /// `Random.nextInt(until)` for a Swift `Int` bound (it must fit Kotlin's 32-bit `Int`).
    mutating func nextInt(until: Int) throws -> Int {
        try pkRequireKotlinInt(until)
        return Int(try nextInt(until: Int32(until)))
    }

    /// `Random.nextLong()` = `nextInt().toLong().shl(32) + nextInt()`.
    mutating func nextLong() -> Int64 {
        let hi = Int64(nextInt()) << 32
        return hi &+ Int64(nextInt())
    }

    /// `Random.nextBoolean()` = `nextBits(1) != 0`.
    mutating func nextBoolean() -> Bool { nextBits(1) != 0 }

    /// `Random.nextDouble()` = `doubleFromParts(nextBits(26), nextBits(27))`.
    mutating func nextDouble() -> Double {
        let hi26 = Int64(nextBits(26))
        let low27 = Int64(nextBits(27))
        return Double((hi26 << 27) + low27) / Double(Int64(1) << 53)
    }
}
