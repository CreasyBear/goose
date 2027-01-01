// `twin/ActivityUnlockLedger.kt` `SplitMix64` (R6 §1.6 H2): Kotlin's signed `Long` arithmetic and `ushr` as `UInt64` with
// wrapping `&*` / `&+`, so every bit matches.

package enum SplitMix64 {
    /// `SplitMix64.mix(seed, index)`.
    package static func mix(seed: Int64, index: Int64) -> Int64 {
        var z = UInt64(bitPattern: seed) &+ (UInt64(bitPattern: index) &* 0x9E37_79B9_7F4A_7C15)
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return Int64(bitPattern: z ^ (z >> 31))
    }

    /// `mix(seed, index).toInt()`: the low 32 bits.
    static func mixInt(seed: Int64, index: Int64) -> Int32 { Int32(truncatingIfNeeded: mix(seed: seed, index: index)) }

    /// `SplitMix64.unitDouble(seed, index)` = `(mix ushr 11).toDouble() * 2^-53`, in `[0, 1)`.
    package static func unitDouble(seed: Int64, index: Int64) -> Double {
        Double(UInt64(bitPattern: mix(seed: seed, index: index)) >> 11) * 0x1p-53
    }
}
