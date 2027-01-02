/// Value types for the goose design tokens. The values themselves live in `GooseDesignTokens.swift`, generated from
/// the Kotlin sources by `tools/gen_design_tokens.py`; nothing here carries a token value.

/// An 8-bit sRGB colour, packed `0xRRGGBBAA`.
public struct RGBA8: Sendable, Hashable {
    public let rgba: UInt32

    /// Internal to `GooseAppState` so UI views must use typed `GooseDesignTokens` / `GooseColorRoles`
    /// rather than constructing raw hex colors directly.
    init(_ rgba: UInt32) { self.rgba = rgba }

    /// Explicit conversion from a packed ARGB raster pixel (`0xAARRGGBB`) back into `RGBA8`.
    public init(argb: UInt32) { self.rgba = (argb << 8) | (argb >> 24) }

    /// Explicit conversion from a sampled big-endian RGBA raster pixel (`0xRRGGBBAA`).
    public init(rasterPixel: UInt32) { self.rgba = rasterPixel }

    public var red: UInt8 { UInt8(truncatingIfNeeded: rgba >> 24) }
    public var green: UInt8 { UInt8(truncatingIfNeeded: rgba >> 16) }
    public var blue: UInt8 { UInt8(truncatingIfNeeded: rgba >> 8) }
    public var alpha: UInt8 { UInt8(truncatingIfNeeded: rgba) }

    /// The `design-tokens.json` spelling: `#RRGGBB` when opaque, else `#RRGGBBAA`.
    public var hex: String {
        let digits = Array("0123456789ABCDEF")
        let count = alpha == 0xFF ? 6 : 8
        let shift = alpha == 0xFF ? 8 : 0
        return "#" + String((0..<count).map { digits[Int((rgba >> UInt32(shift + 4 * (count - 1 - $0))) & 0xF)] })
    }

    func withAlpha8(_ alpha: UInt8) -> RGBA8 { RGBA8((rgba & 0xFFFF_FF00) | UInt32(alpha)) }
}

/// Which platform a label is shown on, where the two differ (Health Connect vs Apple Health).
public enum GoosePlatform: Sendable, CaseIterable {
    case android
    case ios
}

/// One `GooseType` text role. Sizes are sp (pt scaled by Dynamic Type); `features` are OpenType settings.
public struct GooseTypeSpec: Sendable, Equatable {
    public let family: GooseFontFamily
    public let weight: Int
    public let size: Double
    public let lineHeight: Double
    public let letterSpacing: Double
    public let features: [String]
    public let colorRole: GooseColorRole
}

/// A Compose `spring(dampingRatio, stiffness)`.
public struct GooseSpring: Sendable, Equatable {
    public let dampingRatio: Double
    public let stiffness: Double
}

/// A cubic Bézier easing through (0,0), (x1,y1), (x2,y2), (1,1).
public struct GooseCubicBezier: Sendable, Equatable {
    public let x1: Double, y1: Double, x2: Double, y2: Double

    public init(_ x1: Double, _ y1: Double, _ x2: Double, _ y2: Double) {
        (self.x1, self.y1, self.x2, self.y2) = (x1, y1, x2, y2)
    }
}

/// A Compose `tween(durationMillis, delayMillis, easing)`.
public struct GooseTween: Sendable, Equatable {
    public let durationMillis: Int
    public let delayMillis: Int
    public let easing: GooseCubicBezier
}
