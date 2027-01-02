import GooseAppState
import GooseBiohack
import SwiftUI
import UIKit

/// User-selectable hero numeral face (`implementation-spec.md` §1):
/// - `.dotMatrix`: `5×7` LED/LCD instrument matrix (default)
/// - `.tabular`: Tabular Space Grotesk / Inter (`tnum`)
public enum GooseNumeralStyle: String, CaseIterable, Equatable, Sendable {
    case dotMatrix
    case tabular

    var title: String {
        switch self {
        case .dotMatrix: "Dot-matrix 5×7"
        case .tabular: "Tabular sans"
        }
    }
}

/// The SwiftUI face of `GooseAppState`'s generated tokens. Every colour, size, radius
/// and motion spec on the Goose design surfaces comes from here, so nothing under `Design/` carries a literal of its own.
struct GooseSwiftUITheme: Equatable, Sendable {
    let roles: GooseColorRoles
    let pureOled: Bool
    let highContrast: Bool

    /// `resolveGooseTokens(tokens, pureOled, highContrast)`: Pure OLED first, then High Contrast on top.
    init(pureOled: Bool = false, highContrast: Bool = false) {
        roles = GooseColorRoles.dark.resolved(pureOled: pureOled, highContrast: highContrast)
        self.pureOled = pureOled
        self.highContrast = highContrast
    }

    static let standard = GooseSwiftUITheme()

    func color(_ role: GooseColorRole) -> Color { Color(goose: roles[role]) }

    /// `Color.copy(alpha =)` for a role: one place where a role meets an opacity.
    func color(_ role: GooseColorRole, opacity: Double) -> Color { color(role).opacity(opacity) }

    /// A series colour: one exact `GooseCompoundColors` palette slot when given (so up to twelve compounds keep twelve
    /// distinct colours in this palette), else `role`.
    func color(_ role: GooseColorRole, compoundSlot: Int?, opacity: Double = 1) -> Color {
        let base = compoundRGBA(slot: compoundSlot).map { Color(goose: $0) } ?? color(role)
        return opacity == 1 ? base : base.opacity(opacity)
    }

    /// A `GooseSeriesTint`'s colour: the one place a legend dot, a meter and a curve resolve the same compound.
    func color(_ tint: GooseSeriesTint, opacity: Double = 1) -> Color {
        color(tint.role, compoundSlot: tint.compoundSlot, opacity: opacity)
    }

    /// The palette colour of one compound slot in this theme (High Contrast / Pure OLED resolved); nil without a slot.
    func compoundRGBA(slot: Int?) -> RGBA8? {
        let palette = roles.compoundPalette
        guard let slot, !palette.isEmpty else { return nil }
        return palette[((slot % palette.count) + palette.count) % palette.count]
    }

    // MARK: Stepped Cool-Obsidian Surfaces & Signals

    /// The ground every instrument paints first (`surfaceVoid`, Pure OLED black when that mode is on).
    var void: Color { color(.surfaceVoid) }
    var canvas: Color { color(.surfaceCanvas) }
    var instrument: Color { color(.surfaceInstrument) }
    var slab: Color { color(.surfaceSlab) }
    var slabWash: Color { color(.surfaceSlabWash) }
    var elevated: Color { color(.surfaceElevated) }
    var dock: Color { color(.surfaceDock) }
    var dockActive: Color { color(.surfaceDockActive) }
    var hairlineRim: Color { color(.surfaceHairlineRim) }
    var graticuleFaint: Color { color(.borderGraticuleFaint) }
    var actionPrimary: Color { color(.surfaceActionPrimary) }
    var onActionPrimary: Color { color(.contentOnActionPrimary) }

    var coreRim: LinearGradient {
        LinearGradient(colors: highContrast ? [color(.coreRimStrong), color(.coreRimStrong)]
                                            : [color(.coreRimTop), color(.coreRimBottom)],
                       startPoint: .top, endPoint: .bottom)
    }

    // MARK: Scrubbing & Macro Roles

    var instrumentNeedle: Color { color(.instrumentNeedle) }
    var instrumentIndex: Color { color(.instrumentIndex) }
    var instrumentGap: Color { color(.instrumentGap) }
    var signalOxygen: Color { color(.signalOxygen) }
    var macroProtein: Color { color(.signalMacroProtein) }
    var macroCarbs: Color { color(.signalMacroCarbs) }
    var macroFat: Color { color(.signalMacroFat) }
    var macroFiber: Color { color(.signalMacroFiber) }

    // MARK: Core-21 Palette & Canvas Surfaces (decimal RGB single source; mirrors goose-v03-core21.css)

    var recessCanvas: Color { Color(goose: Core21Color.recessCanvas.rgba) }
    var obsidianGraph: Color { Color(goose: pureOled ? Core21Color.oled.rgba : Core21Color.obsidianGraph.rgba) }
    var inkPrimary: Color { Color(goose: Core21Color.inkPrimary.rgba) }
    var inkSecondary: Color { Color(goose: highContrast ? roles.contentSecondary : Core21Color.inkSecondary.rgba) }
    var inkTitleTail: Color { Color(goose: highContrast ? roles.coreTitleTail : Core21Color.inkTitleTail.rgba) }
    var inkTertiary: Color { Color(goose: highContrast ? roles.contentTertiaryHighContrast : Core21Color.inkTertiary.rgba) }
    var core21GridRule: Color { Color(goose: Core21Color.neutralSilver.rgba).opacity(0.15) }
    var core21GridSoft: Color { Color(goose: Core21Color.neutralSilver.rgba).opacity(0.07) }
    var core21HairlineSoft: Color { Color.white.opacity(0.055) }

    func core21Color(_ token: Core21Color, opacity: Double = 1) -> Color {
        let base = Color(goose: token.rgba)
        return opacity == 1 ? base : base.opacity(opacity)
    }
}

/// Core-21 non-colliding 10-hue palette, WCAG AA+ ink floor, and obsidian graph grounds.
/// Backed directly by generated `GooseDesignTokens.swift` (`GooseColorRoles.dark` / `GoosePrimitive`)
/// as the single source of truth — zero duplicated RGB literals.
public enum Core21Color: String, CaseIterable, Sendable {
    // Grounds
    case oled
    case recessCanvas
    case obsidianGraph
    // WCAG AA+ Ink Floor (>= 4.5:1 on #090C11, #10141C, #161C27)
    case inkPrimary
    case inkSecondary
    case inkTitleTail
    case inkTertiary
    // Non-Colliding 10-Hue Signal & Compound Palette
    case recoveryMint
    case sleepPeriwinkle
    case oxygenBpc
    case caffeineAmber
    case semaRose
    case melatoninLavender
    case indexYellow
    case needleCrimson
    case dangerRose
    case neutralSilver
    // The four colours of the compound places. Place 5 has the colour of place 1 again, and so on.
    case place1
    case place2
    case place3
    case place4

    /// In the order of the places, for a plot that can only be given a `Core21Color`.
    public static let places: [Core21Color] = [.place1, .place2, .place3, .place4]

    public var rgba: RGBA8 {
        let dark = GooseColorRoles.dark
        switch self {
        case .oled:              return GoosePrimitive.pureOledBlack.color
        case .recessCanvas:      return dark.coreRecess
        case .obsidianGraph:     return dark.surfaceGraphCanvas
        case .inkPrimary:        return dark.contentPrimary
        case .inkSecondary:      return dark.coreMeta
        case .inkTitleTail:      return dark.coreTitleTail
        case .inkTertiary:       return dark.coreInkTertiary
        case .recoveryMint:      return dark.sigMint
        case .sleepPeriwinkle:   return dark.sigSleep
        case .oxygenBpc:         return dark.sigOxygen
        case .caffeineAmber:     return dark.sigCaffeine
        case .semaRose:          return dark.sigSema
        case .melatoninLavender: return dark.sigMelatonin
        case .indexYellow:       return dark.sigYellow
        case .needleCrimson:     return dark.sigCrimson
        case .dangerRose:        return dark.sigDanger
        case .neutralSilver:     return dark.sigSilver
        case .place1:            return dark.compoundPalette[0]
        case .place2:            return dark.compoundPalette[1]
        case .place3:            return dark.compoundPalette[2]
        case .place4:            return dark.compoundPalette[3]
        }
    }

    public var color: Color { Color(goose: rgba) }
}

extension RGBA8 {
    /// Straight-alpha unit floats, as Compose `Color.red/green/blue/alpha` hand them to a shader uniform.
    var unitRGBA: SIMD4<Float> {
        SIMD4(Float(red) / 255, Float(green) / 255, Float(blue) / 255, Float(alpha) / 255)
    }
}

// MARK: - Environment

private struct GooseThemeKey: EnvironmentKey {
    static let defaultValue = GooseSwiftUITheme.standard
}

private struct GooseNumeralStyleKey: EnvironmentKey {
    static let defaultValue = GooseNumeralStyle.dotMatrix
}

/// The size `figureUnit` text takes in a figure. The role itself is 20 on a line of 24. Beside a figure 72 high its unit is
/// 28 on 32, on a capture sheet 24 on 28, and the figure's own letters and plain digits have other sizes again.
struct GooseFigureTextSize: Equatable, Sendable {
    let size: Double
    let line: Double
    /// False for what stands in the figure's place. The figure has its own limit for larger text and has applied it already.
    var grows = true
}

private struct GooseFigureTextSizeKey: EnvironmentKey {
    static let defaultValue: GooseFigureTextSize? = nil
}

extension EnvironmentValues {
    /// The resolved Goose palette for this subtree. The app root sets it from the Pure OLED / High Contrast settings.
    var gooseTheme: GooseSwiftUITheme {
        get { self[GooseThemeKey.self] }
        set { self[GooseThemeKey.self] = newValue }
    }

    /// The user-selected hero numeral face (`.dotMatrix` default, `.tabular` opt-in).
    public var gooseNumeralStyle: GooseNumeralStyle {
        get { self[GooseNumeralStyleKey.self] }
        set { self[GooseNumeralStyleKey.self] = newValue }
    }

    /// Set by `GooseFigure` around the `figureUnit` text in it. Nothing else reads or sets it.
    var gooseFigureTextSize: GooseFigureTextSize? {
        get { self[GooseFigureTextSizeKey.self] }
        set { self[GooseFigureTextSizeKey.self] = newValue }
    }
}

// MARK: - Type

/// `GooseType` roles as SwiftUI fonts. Sizes are sp == pt and scale with Dynamic Type up to AX3; `monument` stops
/// growing at `GooseTypeLimits.monumentMaxFontScale` (Tokens.kt:39), as Android caps it.
enum GooseFonts {
    /// The largest Dynamic Type size any Goose instrument lays out for: Dynamic Type up to AX3.
    static let maxDynamicTypeSize = DynamicTypeSize.accessibility3

    /// The registered face for a family and weight. Space Grotesk and Plus Jakarta Sans ship one static file per
    /// weight, so they are named by PostScript name; Inter and Roboto Mono are variable fonts, named by family.
    static func faceName(_ family: GooseFontFamily, weight: Int) -> String {
        switch family {
        case .spaceGrotesk: return weight <= 300 ? "SpaceGrotesk-Light" : "SpaceGrotesk-Regular"
        case .plusJakartaSans: return weight >= 500 ? "PlusJakartaSans-Medium" : "PlusJakartaSans-Regular"
        case .inter: return "Inter"
        case .robotoMono: return "Roboto Mono"
        }
    }

    static func weight(_ cssWeight: Int) -> Font.Weight {
        switch cssWeight {
        case ..<250: return .thin
        case ..<350: return .light
        case ..<450: return .regular
        case ..<550: return .medium
        case ..<650: return .semibold
        default: return .bold
        }
    }

    /// The text style a role scales with, so each role follows the Dynamic Type curve of its nearest system style.
    static func textStyle(_ role: GooseTypeRole) -> Font.TextStyle {
        // The eleven text roles of the Goose UI system: at the default setting each style is already the role's size.
        switch role {
        case .pageTitle: return .title
        case .value: return .title2
        case .sectionTitle, .figureUnit: return .title3
        case .rowTitle, .button: return .body
        case .choice, .body: return .subheadline
        case .detail, .raw: return .footnote
        case .axis: return .caption
        default: break
        }
        let size = role.spec.size
        switch size {
        case 34...: return .largeTitle
        case 26..<34: return .title
        case 20..<26: return .title2
        case 17..<20: return .headline
        case 15..<17: return .subheadline
        case 13..<15: return .footnote
        default: return .caption
        }
    }

    /// A Dynamic-Type-scaled font for a role. Monument is clamped by `GooseTypeStyle`, which owns the scaled metric.
    static func font(_ role: GooseTypeRole) -> Font {
        let spec = role.spec
        return font(spec, size: spec.size, relativeTo: textStyle(role))
    }

    static func font(_ spec: GooseTypeSpec, fixedSize: Double) -> Font {
        let face = Font.custom(faceName(spec.family, weight: spec.weight), fixedSize: fixedSize)
        return decorate(face, spec)
    }

    fileprivate static func font(_ spec: GooseTypeSpec, size: Double, relativeTo style: Font.TextStyle) -> Font {
        decorate(Font.custom(faceName(spec.family, weight: spec.weight), size: size, relativeTo: style), spec)
    }

    private static func decorate(_ font: Font, _ spec: GooseTypeSpec) -> Font {
        var out = font.weight(weight(spec.weight))
        if spec.features.contains("tnum") { out = out.monospacedDigit() }
        return out
    }

    /// `min(fontScale, monumentMaxFontScale)`: the point size Monument and the hero numerals draw at.
    static func clampedMonumentSize(scaledSize: Double, baseSize: Double) -> Double {
        guard baseSize > 0 else { return scaledSize }
        let scale = GooseTypeLimits.clampedMonumentFontScale(scaledSize / baseSize)
        return baseSize * scale
    }

    /// How much taller a role's line is than its face draws it, at the token size. Only the eleven text roles of the
    /// Goose UI system are here: SwiftUI ignores a token's line height, and old roles keep the layout they have.
    static let extraLineHeights: [GooseTypeRole: Double] = {
        let roles: [GooseTypeRole] = [.figureUnit, .pageTitle, .sectionTitle, .value, .rowTitle, .button, .choice, .body,
                                      .detail, .axis, .raw]
        return Dictionary(uniqueKeysWithValues: roles.map { role in
            let spec = role.spec
            return (role, extraLineHeight(spec, size: spec.size, line: spec.lineHeight))
        })
    }()

    fileprivate static func extraLineHeight(_ spec: GooseTypeSpec, size: Double, line: Double) -> Double {
        max(0, line - Double(uiFont(spec, size: size).lineHeight))
    }

    /// The face as UIKit measures it. Inter and Roboto Mono are named by family, the static faces by PostScript name.
    private static func uiFont(_ spec: GooseTypeSpec, size: Double) -> UIFont {
        let key: UIFontDescriptor.AttributeName
        switch spec.family {
        case .inter, .robotoMono: key = .family
        case .spaceGrotesk, .plusJakartaSans: key = .name
        }
        let descriptor = UIFontDescriptor(fontAttributes: [key: faceName(spec.family, weight: spec.weight)])
        return UIFont(descriptor: descriptor, size: CGFloat(size))
    }

    /// Hero display roles whose Dynamic Type scaling stops at `GooseTypeLimits.monumentMaxFontScale` (`1.15×`).
    static func isClampedHeroRole(_ role: GooseTypeRole) -> Bool {
        switch role {
        case .monument, .heroDialClock, .heroTime, .heroFlux, .heroTile, .heroRr, .heroBedtime, .heroDose, .heroNight:
            return true
        default:
            return false
        }
    }

    /// Approximate Dynamic Type font scale factor relative to `.large` (`1.0`).
    static func approxFontScale(for size: DynamicTypeSize) -> Double {
        switch size {
        case .xSmall: return 0.82
        case .small: return 0.88
        case .medium: return 0.94
        case .large: return 1.00
        case .xLarge: return 1.06
        case .xxLarge: return 1.12
        case .xxxLarge: return 1.20
        case .accessibility1: return 1.38
        case .accessibility2: return 1.56
        case .accessibility3: return 1.75
        case .accessibility4: return 1.95
        case .accessibility5: return 2.15
        @unknown default: return 1.00
        }
    }
}

/// Applies a `GooseType` role: face, size, tracking, the role's default colour, and a new role's line height.
private struct GooseTypeStyle: ViewModifier {
    let role: GooseTypeRole
    let colorRole: GooseColorRole?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.gooseFigureTextSize) private var figureTextSize
    @ScaledMetric private var scaledSize: Double

    init(role: GooseTypeRole, colorRole: GooseColorRole?) {
        self.role = role
        self.colorRole = colorRole
        _scaledSize = ScaledMetric(wrappedValue: role.spec.size, relativeTo: GooseFonts.textStyle(role))
    }

    func body(content: Content) -> some View {
        let spec = role.spec
        content
            .font(font(spec))
            .tracking(spec.letterSpacing)
            .foregroundStyle(theme.color(colorRole ?? spec.colorRole))
            .modifier(GooseLineHeight(extra: extraLineHeight(spec)))
            .dynamicTypeSize(...GooseFonts.maxDynamicTypeSize)
    }

    private var inFigure: GooseFigureTextSize? { role == .figureUnit ? figureTextSize : nil }

    private func font(_ spec: GooseTypeSpec) -> Font {
        if let inFigure {
            return inFigure.grows ? GooseFonts.font(spec, size: inFigure.size, relativeTo: GooseFonts.textStyle(role))
                                  : GooseFonts.font(spec, fixedSize: inFigure.size)
        }
        return GooseFonts.isClampedHeroRole(role)
            ? GooseFonts.font(spec, fixedSize: GooseFonts.clampedMonumentSize(scaledSize: scaledSize, baseSize: spec.size))
            : GooseFonts.font(role)
    }

    private func extraLineHeight(_ spec: GooseTypeSpec) -> Double? {
        let scale = scaledSize / spec.size
        if let inFigure {
            return GooseFonts.extraLineHeight(spec, size: inFigure.size, line: inFigure.line) * (inFigure.grows ? scale : 1)
        }
        return GooseFonts.extraLineHeights[role].map { $0 * scale }
    }
}

/// Makes each line `extra` taller: between lines, and half above and half below. Nothing at all for an old role, so a
/// `lineSpacing` its screen sets still counts.
private struct GooseLineHeight: ViewModifier {
    let extra: Double?

    func body(content: Content) -> some View {
        if let extra {
            content.lineSpacing(extra).padding(.vertical, extra / 2)
        } else {
            content
        }
    }
}

extension View {
    /// Styles text as a `GooseType` role; `color` overrides the role's default content colour. `GooseText` draws through
    /// this. Call it directly only for text joined from several pieces.
    func gooseType(_ role: GooseTypeRole, color: GooseColorRole? = nil) -> some View {
        modifier(GooseTypeStyle(role: role, colorRole: color))
    }
}

// MARK: - Motion

/// `GooseMotion` (Motion.kt) as SwiftUI animations. Under Reduce Motion every spec snaps (`specOrSnap`): callers
/// pass the environment flag and get `nil`, which `withAnimation`/`.animation(_:value:)` treat as no animation.
public enum GooseMotion {
    /// Compose `spring(dampingRatio, stiffness)` with unit mass: damping = 2 * ratio * sqrt(stiffness).
    static func animation(_ spring: GooseSpring) -> Animation {
        .interpolatingSpring(mass: 1, stiffness: spring.stiffness,
                             damping: 2 * spring.dampingRatio * spring.stiffness.squareRoot(), initialVelocity: 0)
    }

    /// Compose `tween(durationMillis, delayMillis, CubicBezierEasing)`.
    static func animation(_ tween: GooseTween) -> Animation {
        let e = tween.easing
        return Animation.timingCurve(e.x1, e.y1, e.x2, e.y2, duration: Double(tween.durationMillis) / 1000)
            .delay(Double(tween.delayMillis) / 1000)
    }

    static func animation(_ spring: GooseSpring, reduceMotion: Bool) -> Animation? {
        reduceMotion ? nil : animation(spring)
    }

    static func animation(_ tween: GooseTween, reduceMotion: Bool) -> Animation? {
        reduceMotion ? nil : animation(tween)
    }

    /// A Kotlin tween whose duration is an instrument constant rather than a motion token, on the standard easing.
    static func standardTween(durationMillis: Int, reduceMotion: Bool) -> Animation? {
        let e = GooseMotionTokens.press.easing
        return reduceMotion ? nil : .timingCurve(e.x1, e.y1, e.x2, e.y2, duration: Double(durationMillis) / 1000)
    }
}

/// Crisp, non-bouncy tactile press feedback (`scale` in `0.96...0.985`, `bounce: 0`), honoring Reduce Motion.
struct GoosePressButtonStyle: ButtonStyle {
    var scale: Double = GooseMotionTokens.pressScale
    var dimWhenDisabled: Bool = false

    @Environment(\.accessibilityReduceMotion) private var reduced
    @Environment(\.isEnabled) private var enabled

    func makeBody(configuration: Configuration) -> some View {
        let targetScale = reduced ? 1.0 : scale
        let animation: Animation? = reduced ? nil : .spring(duration: 0.14, bounce: 0)
        // With Reduce Motion a press shows in the colour alone.
        let faded = (dimWhenDisabled && !enabled) || (reduced && configuration.isPressed)
        configuration.label
            .scaleEffect(configuration.isPressed ? targetScale : 1)
            .opacity(faded ? 0.5 : 1)
            .animation(animation, value: configuration.isPressed)
    }
}

// MARK: - Accessibility formatting

/// VoiceOver and readout strings, formatted the way the Kotlin instruments format them (Locale.US, grouping).
enum GooseAccessibilityFormat {
    /// The number of `GooseFormatter.energy`, without its unit. Energy is always in kcal and these callers print that
    /// themselves, so here a number may stand apart from its unit. Never below 0.
    static func kcal(_ value: Float) -> String {
        GooseFormatter.energy(kcal: value.isFinite ? Double(max(value, 0)) : .nan).parts[0].number
    }

    /// `%,d` in Locale.US: comma every three digits.
    static func groupedInt(_ value: Int) -> String {
        let digits = String(value.magnitude)
        var out = ""
        for (i, ch) in digits.enumerated() {
            if i > 0 && (digits.count - i) % 3 == 0 { out.append(",") }
            out.append(ch)
        }
        return value < 0 ? "-" + out : out
    }

    /// `GooseFormatter.time`: `23:00`, 24 hour whatever the phone is set to. A second outside the day is its first or its
    /// last. `locale` is kept for existing callers and does not change the words.
    static func clock(secondsOfDay: Int, locale: Locale = .autoupdatingCurrent) -> String {
        GooseFormatter.time(minutesAfterMidnight: min(max(secondsOfDay, 0), 86_399) / 60)
    }

    /// The same for a moment on `timeZone`'s clock.
    static func clock(_ date: Date, timeZone: TimeZone = .autoupdatingCurrent) -> String {
        GooseFormatter.time(Int64(date.timeIntervalSince1970.rounded(.down)), zone: .timeZone(timeZone))
    }

    /// The same for a whole hour on an axis: `06:00`, `18:00`. It wraps round at 24.
    static func hour(_ hour: Int, locale: Locale = .autoupdatingCurrent) -> String {
        GooseFormatter.time(minutesAfterMidnight: hour % 24 * 60)
    }
}
