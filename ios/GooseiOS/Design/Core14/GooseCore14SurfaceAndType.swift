import GooseAppState
import SwiftUI

public enum Tier: Sendable {
    case void, graphCanvas, instrument, slab, elevated, dock

    var radius: CGFloat {
        switch self {
        case .void: 0
        case .graphCanvas: GooseRadius.coreField
        case .instrument: GooseRadius.coreHero
        case .slab: GooseRadius.coreSlab
        case .elevated: GooseRadius.coreBento
        case .dock: GooseRadius.pill
        }
    }

    func color(_ theme: GooseSwiftUITheme) -> Color {
        switch self {
        case .void: theme.void
        case .graphCanvas: theme.recessCanvas
        case .instrument: theme.instrument
        case .slab: theme.slab
        case .elevated: theme.elevated
        case .dock: theme.dock
        }
    }
}

/// Non-colliding Core-21 Slava wash & specular rim accent tones (`goose-v03-core21.css`).
/// Kept separate from `GooseColorRole` so zero exhaustive switches outside Core-14 break.
public enum GooseWashTone: String, CaseIterable, Sendable {
    case mint, sleep, oxygenBpc, caffeine, sema, melatonin, yellow, danger

    public var core21: Core21Color {
        switch self {
        case .mint: .recoveryMint
        case .sleep: .sleepPeriwinkle
        case .oxygenBpc: .oxygenBpc
        case .caffeine: .caffeineAmber
        case .sema: .semaRose
        case .melatonin: .melatoninLavender
        case .yellow: .indexYellow
        case .danger: .dangerRose
        }
    }
}

public enum Wash: Sendable {
    case none, hero(GooseColorRole), active(GooseColorRole)

    /// Doop Core-21 Slava upper-right radial wash budget (`s-wash-hero` 20% / `s-wash-bento` 13% / `s-wash-none` 0%).
    public static let core21HeroWashAlpha: Double = 0.20
    public static let core21BentoWashAlpha: Double = 0.13
    public static let core21NoneWashAlpha: Double = 0.0

    func resolve(oled: Bool) -> (GooseColorRole, Double)? {
        guard !oled else { return nil }
        switch self {
        case .none: return nil
        case .hero(let role): return (role, Self.core21HeroWashAlpha)
        case .active(let role): return (role, Self.core21BentoWashAlpha)
        }
    }
}

/// Concentric continuous corners: a nested well's radius is its container's radius minus the padding between them
/// (`R_inner = R_outer - padding`), so every nested edge runs parallel. Never a magic number.
public enum GooseConcentricRadius {
    public static func inner(outer: CGFloat, padding: CGFloat) -> CGFloat {
        guard outer.isFinite, padding.isFinite else { return 0 }
        return max(0, outer - max(0, padding))
    }

    public static func outer(inner: CGFloat, padding: CGFloat) -> CGFloat {
        guard inner.isFinite, padding.isFinite else { return 0 }
        return max(0, inner) + max(0, padding)
    }
}

private struct GooseInsideSurfaceKey: EnvironmentKey {
    static let defaultValue = false
}

private struct GooseSurfaceRadiusKey: EnvironmentKey {
    static let defaultValue: CGFloat = 0
}

extension EnvironmentValues {
    var gooseInsideSurface: Bool {
        get { self[GooseInsideSurfaceKey.self] }
        set { self[GooseInsideSurfaceKey.self] = newValue }
    }

    /// Corner radius of the nearest enclosing `GooseSurface`, for concentric nested wells.
    var gooseSurfaceRadius: CGFloat {
        get { self[GooseSurfaceRadiusKey.self] }
        set { self[GooseSurfaceRadiusKey.self] = newValue }
    }

    var gooseCoreTheme: GooseSwiftUITheme {
        guard colorSchemeContrast == .increased, !gooseTheme.highContrast else { return gooseTheme }
        return GooseSwiftUITheme(pureOled: gooseTheme.pureOled, highContrast: true)
    }
}

/// A stepped obsidian tier (void → instrument → slab → elevated) finished like a horology case: a deep obsidian body
/// that darkens toward its foot, a crisp one-pixel specular rim that is brightest on the top edge, and, when the
/// surface carries a semantic wash, light pooled along its bottom edge and lower corners in that role's hue. The wash
/// is spent by ~35 % of the height, so the label band and focal numerals above it keep full contrast (>10:1).
/// `cornerMark` is kept for source compatibility only: decorative corner glyphs are banned, so it renders nothing.
public struct GooseSurface<C: View>: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.gooseInsideSurface) private var inside
    @Environment(\.gooseSurfaceRadius) private var surfaceRadius
    @Environment(\.displayScale) private var displayScale
    private let tier: Tier
    private let wash: Wash
    private let cornerMark: Bool
    private let content: () -> C
    private let cornerRadius: CGFloat?
    private let washTone: GooseWashTone?
    private let rimAccent: GooseWashTone?

    public init(tier: Tier, wash: Wash, cornerMark: Bool, cornerRadius: CGFloat? = nil,
                washTone: GooseWashTone? = nil, rimAccent: GooseWashTone? = nil,
                @ViewBuilder content: @escaping () -> C) {
        self.tier = tier
        self.wash = wash
        self.cornerMark = cornerMark
        self.cornerRadius = cornerRadius
        self.washTone = washTone
        self.rimAccent = rimAccent
        self.content = content
    }

    /// Doop Core-21 Slava upper-right radial wash budget (`s-wash-hero` 20% / `s-wash-bento` 13% / `s-wash-none` 0%).
    public static var core21HeroWashAlpha: Double { Wash.core21HeroWashAlpha }
    public static var core21BentoWashAlpha: Double { Wash.core21BentoWashAlpha }
    public static var core21NoneWashAlpha: Double { Wash.core21NoneWashAlpha }

    /// How far up the surface the bottom-edge glow reaches, as a share of its height.
    static var washReach: CGFloat { 0.36 }

    /// The most the bottom-edge glow ever climbs, in points.
    static var washReachMax: CGFloat { 96 }

    /// How far the obsidian body sinks toward the void at its foot (none on the void tier or Pure OLED).
    static var depthSink: Double { 0.45 }

    /// The wash's strength is `min(1, alpha × washGain)` of its role's hue.
    static var washGain: Double { 3.2 }

    /// The lower-leading bloom's opacity, as a share of the wash's strength.
    static var leadingBloomOpacity: Double { 0.42 }

    /// The lower-trailing bloom's opacity, as a share of the wash's strength.
    static var trailingBloomOpacity: Double { 0.30 }

    /// The leading bloom's radius, as a multiple of the reach.
    static var bloomRadius: CGFloat { 1.5 }

    /// The trailing bloom's radius, as a share of the leading bloom's.
    static var trailingBloomRadius: CGFloat { 0.82 }

    public var body: some View {
        let radius = cornerRadius ?? tier.radius
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        let isGraphCanvas = tier == .graphCanvas
        let perimeter = !inside && tier != .void && !isGraphCanvas
        let glow: (Color, Double)? = {
            guard !isGraphCanvas, !theme.pureOled else { return nil }
            if let resolved = wash.resolve(oled: false) {
                let hue = washTone.map { theme.core21Color($0.core21) } ?? theme.color(resolved.0)
                return (hue, resolved.1)
            }
            if let tone = washTone {
                return (theme.core21Color(tone.core21), Self.core21BentoWashAlpha)
            }
            return nil
        }()
        content()
            .environment(\.gooseInsideSurface, true)
            .environment(\.gooseSurfaceRadius, inside ? surfaceRadius : radius)
            .background {
                if !inside {
                    if isGraphCanvas {
                        shape.fill(tier.color(theme))
                            .overlay {
                                if radius == 0 {
                                    VStack(spacing: 0) {
                                        Rectangle().fill(theme.core21HairlineSoft).frame(height: 1 / displayScale)
                                        Spacer(minLength: 0)
                                        Rectangle().fill(theme.core21HairlineSoft).frame(height: 1 / displayScale)
                                    }
                                    .allowsHitTesting(false)
                                } else {
                                    shape.strokeBorder(theme.core21HairlineSoft, lineWidth: 1 / displayScale)
                                        .allowsHitTesting(false)
                                }
                            }
                    } else {
                        shape.fill(tier.color(theme))
                            .overlay { shape.fill(depth) }
                            .overlay {
                                if let (hue, alpha) = glow { pool(hue, alpha: alpha).clipShape(shape) }
                            }
                            .overlay {
                                if perimeter { shape.strokeBorder(rim(accent: rimAccent), lineWidth: 1 / displayScale) }
                            }
                    }
                }
            }
            .accessibilityElement(children: .contain)
    }

    /// The obsidian body's depth: the tier colour sinks toward the void at the foot (none on the void or Pure OLED).
    private var depth: LinearGradient {
        let sink = tier == .void || theme.pureOled ? 0 : Self.depthSink
        return LinearGradient(colors: [theme.void.opacity(0), theme.void.opacity(sink)], startPoint: .top, endPoint: .bottom)
    }

    /// Core-21 Slava upper-right studio key-light wash (ellipse 77% × 108% at top-trailing corner),
    /// strictly bounded at `0.20` Hero / `0.13` Bento / `0.0` None.
    private func pool(_ hue: Color, alpha: Double) -> some View {
        let clampedAlpha = min(max(Self.core21NoneWashAlpha, alpha), Self.core21HeroWashAlpha)
        return GeometryReader { proxy in
            let maxDim = max(1, max(proxy.size.width, proxy.size.height))
            let endRadius = maxDim * 0.88
            RadialGradient(
                stops: [
                    .init(color: hue.opacity(clampedAlpha), location: 0),
                    .init(color: hue.opacity(clampedAlpha * 0.36), location: 0.45),
                    .init(color: .clear, location: 1)
                ],
                center: UnitPoint(x: 1.02, y: 0.0),
                startRadius: 0,
                endRadius: endRadius
            )
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    /// Doop `155deg` top-leading-to-bottom-trailing specular mask rim (`#FFFFFF2A → #FFFFFF14 → #FFFFFF0D`),
    /// with optional `danger` (`#F27FA3`) and `mint` (`#68D7A1`) rim accents.
    private func rim(accent: GooseWashTone?) -> LinearGradient {
        if theme.highContrast { return theme.coreRim }
        let start = UnitPoint(x: 0.29, y: 0.0)
        let end = UnitPoint(x: 0.71, y: 1.0)
        if let accent {
            switch accent {
            case .danger:
                return LinearGradient(stops: [.init(color: theme.core21Color(.dangerRose, opacity: 0.65), location: 0),
                                              .init(color: theme.core21Color(.dangerRose, opacity: 0.22), location: 1)],
                                      startPoint: start, endPoint: end)
            case .mint:
                return LinearGradient(stops: [.init(color: theme.core21Color(.recoveryMint, opacity: 0.62), location: 0),
                                              .init(color: theme.core21Color(.recoveryMint, opacity: 0.16), location: 1)],
                                      startPoint: start, endPoint: end)
            default:
                return LinearGradient(stops: [.init(color: theme.core21Color(accent.core21, opacity: 0.62), location: 0),
                                              .init(color: theme.core21Color(accent.core21, opacity: 0.18), location: 1)],
                                      startPoint: start, endPoint: end)
            }
        }
        return LinearGradient(stops: [.init(color: theme.color(.coreRimTop), location: 0),
                                      .init(color: theme.color(.coreRimBottom), location: 0.48),
                                      .init(color: theme.color(.coreRimBottom, opacity: 0.65), location: 1)],
                              startPoint: start, endPoint: end)
    }
}

public enum GooseType: Sendable {
    case focal(CGFloat)
    case title(primary: String, secondary: String)
    case displayTitle(primary: String, secondary: String)
    case cardTitle(primary: String, secondary: String)
    case dense(CGFloat)
    case mono(CGFloat)
    /// The Card value role (`GooseNumberRole.cardValue`): the `captureReadout` face at its own size, with the
    /// numeral's usual unit beside it. The role decides the size; the call site does not.
    case cardValue
    /// The Row value role (`GooseNumberRole.rowValue`): `metricNumber`, or `vitalNumber` when compact, with the
    /// numeral's usual unit beside it.
    case rowValue(compact: Bool)
}

/// How the app draws each kind of number. A role decides the style: no call site sets its own font, weight or size
/// for a number, and every role draws with an engine that already exists.
///
/// | Role | What it is for | Drawn with |
/// |---|---|---|
/// | `hero` | The one primary value of a hero card or a tile: Recovery on the dial, a vitals tile, Time asleep on Night
///   Breakdown, Now on the Timeline, a Timeline or Trends tile value, the Journal headline | `GooseNumeral(type: .focal)`,
///   the 5×7 dot matrix; `GooseHeroNumeral` when the value carries unit letters: whole in dots when the matrix draws
///   every character (`7h 47m`, `84%`), else digits in dots with the letters beside them (`2.4 mg`) |
/// | `cardValue` | The main number of a small card or a sheet field that is not a hero (the dose detail readout, the
///   schedule editor amount, the second number of a card that already has a hero) | `captureReadout` (Space Grotesk
///   400): `.gooseCardValue()` on text, `GooseNumeral(type: .cardValue)` with a unit |
/// | `rowValue` | A number inside a row, a list or a table | `metricNumber` (Inter 600, tabular), `vitalNumber` when
///   compact: `.gooseRowValue()` on text, `GooseNumeral(type: .rowValue)` with a unit |
/// | `stamp` | A date, a time stamp or an id printed under a title | `GooseNumeral(type: .mono)` |
///
/// Unit letters beside a number of any role take one style: `unitMedium`, secondary (`GooseNumberRole.unitType`).
///
/// Rules: a hero with unit letters keeps its digits in the dot matrix (`GooseHeroNumeral`), and its letters too when the
/// matrix draws them (`h`, `m`, `%`, `/`); the dot matrix's large Dynamic Type and Tabular-numerals fallback stays as it
/// is; one hero per card, so a second large number on it is a card value.
enum GooseNumberRole: Sendable {
    case hero, cardValue, rowValue, stamp

    /// Hero: the 5×7 focal numeral.
    static func heroType(_ size: CGFloat) -> GooseType { .focal(size) }
    /// Stamp: the monospaced numeral.
    static func stampType(_ size: CGFloat) -> GooseType { .mono(size) }
    /// Card value: Space Grotesk 400, tabular.
    static let cardValueType: GooseTypeRole = .captureReadout
    /// Row value: Inter 600, tabular.
    static let rowValueType: GooseTypeRole = .metricNumber
    /// Row value in a compact row: Inter 600, tabular, one step smaller.
    static let compactRowValueType: GooseTypeRole = .vitalNumber
    /// The one style for unit letters beside a number of any role: Inter 500 16, secondary.
    static let unitType: GooseTypeRole = .unitMedium
    static let unitColor: GooseColorRole = .contentSecondary
}

extension View {
    /// Styles a text number as a Card value (`GooseNumberRole.cardValue`): `captureReadout`, tabular digits.
    func gooseCardValue(color: GooseColorRole? = nil) -> some View {
        gooseType(GooseNumberRole.cardValueType, color: color).monospacedDigit()
    }

    /// Styles a text number as a Row value (`GooseNumberRole.rowValue`): `metricNumber`, or `vitalNumber` when the
    /// row is compact; tabular digits.
    func gooseRowValue(color: GooseColorRole? = nil, compact: Bool = false) -> some View {
        gooseType(compact ? GooseNumberRole.compactRowValueType : GooseNumberRole.rowValueType, color: color)
            .monospacedDigit()
    }
}

/// The Hero role for a value that carries unit letters (`7h 47m`, `2.4 mg`, `142 bpm`, `84%`), drawn as Android draws it
/// (`canRenderDotMatrix`). A value whose every character the 5×7 matrix draws (`7h 47m`, `84%`, `5/7`, `7.5 h`) is one
/// `GooseNumeral(type: .focal)`, unit letters in dots. Any other value is split: each run the matrix can draw is a
/// `GooseNumeral(type: .focal)` and each run of unit letters sits beside it in the unit style the Today Sleep tile uses
/// (`unitMedium`, secondary, on the matrix's foot), so a letter the matrix lacks (`2.4 mg`, `142 bpm`) never pushes the
/// whole value into the sans fallback. A value with no unit run, or no digit run (`—`, `Pending`), is one `GooseNumeral`
/// exactly as before. A value too wide for its space first shrinks, whole or run by run at one pitch, down to 0.65 of its
/// size, as on Android. The existing fallbacks stay as they are: with Tabular numerals chosen, Dynamic Type past
/// xxLarge, or a value still too wide at 0.65, the whole value draws through `GooseNumeral`'s own sans path.
///
/// Kept as it is for screens not rebuilt yet, like `GooseNumeral` below. New code calls `GooseFigure`.
struct GooseHeroNumeral: View {
    enum Run: Equatable, Sendable {
        case digits(String)
        case unit(String)
    }

    /// How a hero value is drawn.
    enum Form: Equatable, Sendable {
        /// The matrix draws every character, unit letters included (`7h 47m`, `84%`, `86`): one numeral, whole in dots.
        case matrix
        /// Digit runs in the matrix, unit runs beside them in the unit style (`2.4 mg`, `142 bpm`, `3 h 20 min`).
        case composed([Run])
        /// One numeral with nothing to split (`—`, `Pending`, `kcal / day`): `GooseNumeral`'s sans face.
        case single
    }

    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.gooseNumeralStyle) private var numeralStyle
    @Environment(\.dynamicTypeSize) private var dynamicType
    @Environment(\.displayScale) private var displayScale
    @ScaledMetric(relativeTo: .body) private var scale = 1.0

    private let value: String
    private let size: CGFloat
    private let spoken: String
    private let colorRole: GooseColorRole

    init(_ value: String, size: CGFloat, spoken: String, colorRole: GooseColorRole = .contentPrimary) {
        self.value = value
        self.size = size
        self.spoken = spoken
        self.colorRole = colorRole
    }

    /// The size of a hero type role (`heroTile`, `heroNight`, …), the way `GooseDotMatrixNumeralView` sizes it.
    init(_ value: String, role: GooseTypeRole, spoken: String, colorRole: GooseColorRole = .contentPrimary) {
        self.init(value, size: CGFloat(role.spec.size), spoken: spoken, colorRole: colorRole)
    }

    var body: some View {
        let form = Self.form(value)
        let ink = theme.color(colorRole)
        Group {
            if case .composed(let runs) = form, GooseNumeral.drawsMatrix(style: numeralStyle, typeSize: dynamicType) {
                // Every digit run shrinks by the same pixel step, so the runs keep one pitch, down to the 0.65 floor.
                let steps = CoreMatrix.fitPitches(GooseNumeral.focalPitch(size, scale: scale),
                                                  displayScale: displayScale).count
                ViewThatFits(in: .horizontal) {
                    ForEach(0..<steps, id: \.self) { step in
                        composed(runs, ink: ink, step: step)
                    }
                    whole(ink)
                }
            } else {
                whole(ink)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spoken)
    }

    private func whole(_ ink: Color) -> some View {
        GooseNumeral(value: value, unit: nil, type: GooseNumberRole.heroType(size), spoken: spoken, numericColor: ink)
    }

    private func composed(_ runs: [Run], ink: Color, step: Int) -> some View {
        HStack(alignment: .bottom, spacing: 2) {
            ForEach(Array(runs.enumerated()), id: \.offset) { index, run in
                switch run {
                case .digits(let text):
                    GooseNumeral(value: text, unit: nil, type: GooseNumberRole.heroType(size), spoken: text,
                                 numericColor: ink)
                        .shrunk(by: step)
                        .padding(.leading, index > 0 ? 2 : 0)
                case .unit(let text):
                    Text(text)
                        .gooseType(GooseNumberRole.unitType, color: GooseNumberRole.unitColor)
                        .lineLimit(1)
                        .fixedSize()
                        .padding(.bottom, 3)
                }
            }
        }
    }

    /// Android's rule first: a value the matrix draws whole is one numeral in dots. Only a value with a character the
    /// matrix lacks is split into runs, and it is drawn run by run when it mixes digits and unit letters.
    nonisolated static func form(_ value: String) -> Form {
        if CoreMatrix.drawsWhole(value) { return .matrix }
        let parts = Self.runs(value)
        return Self.composes(parts) ? .composed(parts) : .single
    }

    /// True when the value mixes digit runs and unit runs, so it is drawn run by run.
    nonisolated static func composes(_ runs: [Run]) -> Bool {
        var digits = false
        var units = false
        for run in runs {
            switch run {
            case .digits: digits = true
            case .unit: units = true
            }
        }
        return digits && units
    }

    /// Splits a value into the runs the 5×7 matrix draws (`7`, `47`, `2.4`, `1,837`, `-3`, `14:28`) and the unit runs
    /// beside them (`h`, `m`, `mg`, `%`, `/`). Spaces only separate runs; a unit run keeps its inner spaces
    /// (`kcal / day`). Punctuation the matrix draws joins a digit run only inside or before a number, so the hyphen in
    /// `mg-eq` stays a unit letter.
    nonisolated static func runs(_ text: String) -> [Run] {
        let characters = Array(text)
        var runs: [Run] = []
        var current = ""
        var inDigits = false
        func close() {
            let trimmed = current.trimmingCharacters(in: .whitespaces)
            if !trimmed.isEmpty { runs.append(inDigits ? .digits(trimmed) : .unit(trimmed)) }
            current = ""
        }
        for (index, character) in characters.enumerated() {
            if character.isWhitespace {
                if inDigits {
                    close()
                } else if !current.isEmpty {
                    current.append(character)
                }
                continue
            }
            let next = index + 1 < characters.count ? characters[index + 1] : nil
            let digit = joinsDigits(character, continuing: inDigits && !current.isEmpty, next: next)
            if digit != inDigits {
                close()
                inDigits = digit
            }
            current.append(character)
        }
        close()
        return runs
    }

    /// A character joins a digit run only when the matrix draws it and it belongs to a number: a digit, or the
    /// punctuation inside or before one (`:`, `.`, `,`, `+`, the minus). The unit marks the matrix also draws (`h`,
    /// `m`, `%`, `/`, `·`, `–`) stay unit letters here, so a value the matrix cannot draw whole splits as it always
    /// has (`20min` is `20` and `min`, never `20m` and `in`).
    private nonisolated static func joinsDigits(_ character: Character, continuing: Bool, next: Character?) -> Bool {
        guard CoreMatrix.draws(character), character.isNumber || ":.,+−-".contains(character) else { return false }
        if character.isNumber { return true }
        guard !continuing else { return true }
        guard let next else { return false }
        return next.isNumber && CoreMatrix.draws(next)
    }
}

public struct GooseNumeral: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.gooseNumeralStyle) private var numeralStyle
    @Environment(\.dynamicTypeSize) private var dynamicType
    @Environment(\.displayScale) private var displayScale
    @ScaledMetric(relativeTo: .body) private var scale = 1.0

    private let value: String
    private let unit: String?
    private let type: GooseType
    private let spoken: String
    private let numericColor: Color?
    private let maxWidth: CGFloat?
    private let glow: Bool
    /// How many device pixels of pitch below its own this numeral starts at (`shrunk(by:)`): a composed hero shrinks
    /// all its digit runs by the same step, so they keep one pitch.
    private var fitStep = 0
    private var pageHeadingScale: Double?

    public init(value: String, unit: String?, type: GooseType, spoken: String,
                numericColor: Color? = nil, maxWidth: CGFloat? = nil, glow: Bool = false) {
        self.value = value
        self.unit = unit
        self.type = type
        self.spoken = spoken
        self.numericColor = numericColor
        self.maxWidth = maxWidth
        self.glow = glow
    }

    public var body: some View {
        Group {
            switch type {
            case .title(let primary, let secondary):
                title(primary, secondary, font: .title2, tracking: -0.4)
            case .displayTitle(let primary, let secondary):
                title(primary, secondary, font: .system(size: 29 * (pageHeadingScale ?? scale)),
                      tracking: -0.9, lineLimit: pageHeadingScale == nil ? 2 : nil)
            case .cardTitle(let primary, let secondary):
                title(primary, secondary, font: .system(size: 20 * scale), tracking: -0.3)
            case .focal(let size):
                focal(size)
            case .dense(let size):
                tabular(size, design: .default)
            case .mono(let size):
                tabular(size, design: .monospaced)
            case .cardValue:
                roleReadout(GooseNumberRole.cardValueType)
            case .rowValue(let compact):
                roleReadout(compact ? GooseNumberRole.compactRowValueType : GooseNumberRole.rowValueType)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spoken)
    }

    func pageHeading(scale: Double?) -> GooseNumeral {
        var copy = self
        copy.pageHeadingScale = scale
        return copy
    }

    /// The same numeral, its matrix starting `step` device pixels of pitch below its own (never past `CoreMatrix`'s
    /// 0.65 floor). `GooseHeroNumeral` shrinks every digit run of a composed value by one step together.
    func shrunk(by step: Int) -> GooseNumeral {
        var copy = self
        copy.fitStep = max(0, step)
        return copy
    }

    /// The pitch a focal numeral of `size` points asks for before it is snapped to device pixels: a tenth of the size
    /// (at least 12), scaled with Dynamic Type.
    nonisolated static func focalPitch(_ size: CGFloat, scale: CGFloat) -> CGFloat {
        max(12, size) * 0.1 * scale
    }

    /// A focal numeral as Android draws it: the matrix at its own pitch when it fits; else the largest pitch, in whole
    /// device pixels, down to 0.65 of its own, at which it fits (the value and its unit); only below that, the tabular
    /// sans. The same Dynamic Type and Tabular-numerals gate as before decides whether the matrix is tried at all.
    @ViewBuilder
    private func focal(_ size: CGFloat) -> some View {
        let fits = Self.drawsMatrix(style: numeralStyle, typeSize: dynamicType)
            ? CoreMatrix.fits(value, pitch: Self.focalPitch(size, scale: scale), displayScale: displayScale,
                              maxWidth: maxWidth, skipping: fitStep)
            : []
        if fits.isEmpty {
            tabular(size, design: .default)
        } else {
            ViewThatFits(in: .horizontal) {
                ForEach(fits, id: \.pitch) { geometry in
                    readout { matrix(geometry).fixedSize() }
                }
                tabular(size, design: .default)
            }
        }
    }

    /// The fallback gate for a focal numeral: the 5×7 matrix is drawn only with the Dot-matrix numeral style and up
    /// to Dynamic Type xxLarge; Tabular numerals, xxxLarge and every accessibility size draw the tabular sans.
    /// `GooseHeroNumeral` composes its runs behind the same gate.
    nonisolated static func drawsMatrix(style: GooseNumeralStyle, typeSize: DynamicTypeSize) -> Bool {
        style == .dotMatrix && typeSize <= .xxLarge
    }

    private func title(_ primary: String, _ secondary: String, font: Font, tracking: CGFloat,
                       lineLimit: Int? = 2) -> some View {
        let tail = secondary.isEmpty || primary.isEmpty ? secondary : " " + secondary
        return (Text(primary).fontWeight(.bold).foregroundColor(theme.color(.contentPrimary))
                + Text(tail).fontWeight(.regular).foregroundColor(theme.color(.coreTitleTail)))
            .font(font.monospacedDigit())
            .tracking(tracking)
            .lineLimit(lineLimit)
            .multilineTextAlignment(.leading)
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityAddTraits(.isHeader)
    }

    private func tabular(_ size: CGFloat, design: Font.Design) -> some View {
        readout {
            Text(value)
                .font(.system(size: max(12, size) * scale, weight: .semibold, design: design).monospacedDigit())
                .foregroundStyle(numericColor ?? theme.color(.contentPrimary))
                .lineLimit(1)
                .minimumScaleFactor(min(1, 12 / max(12, size * scale)))
        }
    }

    /// A number drawn in a type role (card value, row value) with the numeral's unit beside it. It keeps the role's
    /// face, tracking and the same Dynamic Type cap `.gooseType` applies (`GooseFonts.maxDynamicTypeSize`), so the
    /// `GooseNumeral` entry point and the `.gooseCardValue()` / `.gooseRowValue()` modifiers grow alike.
    private func roleReadout(_ role: GooseTypeRole) -> some View {
        readout {
            Text(value)
                .font(GooseFonts.font(role))
                .tracking(role.spec.letterSpacing)
                .foregroundStyle(numericColor ?? theme.color(.contentPrimary))
                .lineLimit(1)
                .minimumScaleFactor(min(1, 12 / max(12, CGFloat(role.spec.size))))
        }
        .dynamicTypeSize(...GooseFonts.maxDynamicTypeSize)
    }

    private func readout<V: View>(@ViewBuilder _ numeral: () -> V) -> some View {
        HStack(alignment: .lastTextBaseline, spacing: 5) {
            numeral()
            if let unit {
                // The one unit style beside a number: `unitMedium`, secondary (the Today tiles' and
                // `GooseHeroNumeral`'s units).
                Text(unit)
                    .gooseType(GooseNumberRole.unitType, color: GooseNumberRole.unitColor)
                    .fixedSize()
            }
        }
    }

    /// The lit dots, flat in the numeral's ink (`contentPrimary` unless the caller passes a signal hue).
    /// Glow is opt-in (`glow == false` by default) so primary hero numerals stay razor-crisp on obsidian.
    private func matrix(_ geometry: CoreMatrix) -> some View {
        let ink = numericColor ?? theme.color(.contentPrimary)
        return Canvas { context, _ in
            let path = geometry.path(radius: geometry.pitch * CoreMatrix.dotRadiusRatio)
            if glow && !theme.pureOled {
                context.drawLayer { layer in
                    layer.addFilter(.blur(radius: max(1.2, geometry.pitch * 0.45)))
                    layer.fill(path, with: .color(ink.opacity(0.45)))
                }
            }
            context.fill(path, with: .color(ink))
        }
        .frame(width: geometry.size.width, height: geometry.size.height)
        .alignmentGuide(.lastTextBaseline) { _ in geometry.pitch * 6.8 }
    }
}

struct CoreMatrix {
    /// Dot radius as a share of the pitch (Android's `DOT_MATRIX_RADIUS_RATIO`): a 72 % dot leaves a clear dark gap
    /// between neighbours, so a `0` reads as a ring of discrete lamps rather than an outlined box.
    static let dotRadiusRatio: CGFloat = 0.36

    let dots: [CGPoint]
    /// The decimal points: each one dot, twice as wide as the others, so `0.25` is never read as `025`.
    let points: [CGPoint]
    let size: CGSize
    let pitch: CGFloat

    // Each entry stores successive raster rows, including the optional descender. The table is Android's
    // `GLYPH_MAP` (`GooseDotMatrixText.kt`) cell for cell, so both phones draw the same numerals: an open `0`, a round
    // `3`, a short minus, and the unit letters `h` and `m` in dots. The ASCII hyphen reads the minus's entry; the en dash
    // has its own entry, the same bitmap.
    private static let glyphs: [Character: String] = [
        "0": "01110 10001 10001 10001 10001 10001 01110",
        "1": "00100 01100 00100 00100 00100 00100 01110",
        "2": "01110 10001 00001 00110 01000 10000 11111",
        "3": "01110 10001 00001 00110 00001 10001 01110",
        "4": "00010 00110 01010 10010 11111 00010 00010",
        "5": "11111 10000 11110 00001 00001 10001 01110",
        "6": "00110 01000 10000 11110 10001 10001 01110",
        "7": "11111 00001 00010 00100 01000 01000 01000",
        "8": "01110 10001 10001 01110 10001 10001 01110",
        "9": "01110 10001 10001 01111 00001 00010 01100",
        ":": "0 0 1 0 1 0 0",
        ".": "00 00 00 00 00 00 00",  // two columns for the one wide dot in `points`
        "·": "0 0 0 1 0 0 0",
        ",": "00 00 00 00 00 01 01 10",
        "+": "00000 00100 00100 11111 00100 00100 00000",
        "−": "00000 00000 00000 01110 00000 00000 00000",
        "-": "00000 00000 00000 01110 00000 00000 00000",
        "–": "00000 00000 00000 01110 00000 00000 00000",
        "%": "11001 11001 00010 00100 01000 10011 10011",
        "/": "00001 00010 00010 00100 01000 01000 10000",
        "h": "10000 10000 11110 10001 10001 10001 10001",
        "m": "00000 00000 11010 10101 10101 10001 10001",
        " ": "00"
    ]

    /// True when the matrix has a glyph for `character`: the digits, `:`, `.`, `·`, `,`, `+`, the minus (`−`, `-`,
    /// `–`), `%`, `/`, the unit letters `h` and `m`, and the space.
    static func draws(_ character: Character) -> Bool {
        glyphs[character == "-" ? "−" : character] != nil
    }

    /// True when the matrix draws every character of `text` and at least one of them is not a space: Android's
    /// `canRenderDotMatrix`. Such a value is drawn whole in dots, unit letters included (`7h 47m`, `84%`, `5/7`).
    static func drawsWhole(_ text: String) -> Bool {
        text.contains { !$0.isWhitespace } && text.allSatisfy(draws)
    }

    /// Snaps the dot pitch to whole device pixels so every dot of the 5×7 lattice lands on the same sub-pixel phase
    /// at 1x, 2x and 3x: uniformly spaced, never blurred by a fractional stride.
    static func pixelPitch(_ pitch: CGFloat, displayScale: CGFloat) -> CGFloat {
        let scale = displayScale.isFinite && displayScale > 0 ? displayScale : 1
        guard pitch.isFinite, pitch > 0 else { return 1 / scale }
        return max(1, (pitch * scale).rounded()) / scale
    }

    /// The least share of its own pitch a focal numeral shrinks to before it falls back to the sans face (Android's
    /// `matrixScale >= .65f`).
    static let minimumFit: CGFloat = 0.65

    /// The pitches a focal numeral may draw at, largest first: `pitch` snapped to whole device pixels, then one device
    /// pixel smaller at a time down to `minimumFit` of the snapped pitch, never below one pixel.
    static func fitPitches(_ pitch: CGFloat, displayScale: CGFloat) -> [CGFloat] {
        let scale = displayScale.isFinite && displayScale > 0 ? displayScale : 1
        let largest = max(1, Int((pixelPitch(pitch, displayScale: scale) * scale).rounded()))
        let smallest = max(1, Int((Double(largest) * Double(minimumFit) - 1e-9).rounded(.up)))
        return stride(from: largest, through: smallest, by: -1).map { CGFloat($0) / scale }
    }

    /// The layouts of `text` at each of `fitPitches`, largest first, after dropping the first `skipping` and any wider
    /// than `maxWidth`. Empty when the matrix lacks a glyph of `text`.
    static func fits(_ text: String, pitch: CGFloat, displayScale: CGFloat, maxWidth: CGFloat? = nil,
                     skipping: Int = 0) -> [Self] {
        fitPitches(pitch, displayScale: displayScale)
            .dropFirst(max(0, skipping))
            .compactMap { layout(text, pitch: $0) }
            .filter { $0.size.width <= (maxWidth ?? .infinity) }
    }

    /// The largest layout of `text` no wider than `width`, down to `minimumFit` of its pitch; nil when even that is too
    /// wide (the value then draws in the sans face) or the matrix lacks a glyph.
    static func fitting(_ text: String, pitch: CGFloat, displayScale: CGFloat, width: CGFloat) -> Self? {
        fits(text, pitch: pitch, displayScale: displayScale, maxWidth: width).first
    }

    static func layout(_ text: String, pitch: CGFloat) -> Self? {
        guard pitch.isFinite, pitch > 0, !text.isEmpty else { return nil }
        var dots: [CGPoint] = []
        var points: [CGPoint] = []
        var columns = 0
        var rows = 7
        for character in text {
            guard let bitmap = glyphs[character == "-" ? "−" : character] else { return nil }
            let raster = bitmap.split(separator: " ")
            for (row, cells) in raster.enumerated() {
                for (column, cell) in cells.enumerated() where cell == "1" {
                    dots.append(CGPoint(x: (CGFloat(columns + column) + 0.5) * pitch,
                                        y: (CGFloat(row) + 0.5) * pitch))
                }
            }
            // It stands on the line the seventh row's dots stand on.
            if character == "." { points.append(CGPoint(x: CGFloat(columns + 1) * pitch, y: (6.5 - dotRadiusRatio) * pitch)) }
            rows = max(rows, raster.count)
            columns += (raster.first?.count ?? 0) + 1
        }
        guard !dots.isEmpty || !points.isEmpty else { return nil }
        return Self(dots: dots, points: points,
                    size: CGSize(width: CGFloat(columns - 1) * pitch, height: CGFloat(rows) * pitch), pitch: pitch)
    }

    /// Every lit dot as a circle of `radius`, and each decimal point as one of twice that.
    func path(radius: CGFloat, origin: CGPoint = .zero) -> Path {
        var path = Path()
        for (centres, radius) in [(dots, radius), (points, radius * 2)] {
            for centre in centres {
                path.addEllipse(in: CGRect(x: origin.x + centre.x - radius, y: origin.y + centre.y - radius,
                                           width: radius * 2, height: radius * 2))
            }
        }
        return path
    }
}
