import GooseAppState
import GooseBiohack
import SwiftUI

/// One resolved interferometer frame (`InterferometerSnapshot`, CausalInterferometer.kt:92): normalised Silverman KDE
/// ridges, rug positions, and the adjusted interval mapped onto a zero-centred axis. Pure and `Sendable`: build it in a
/// screen model (off the main actor when it can be) and hand it to `CausalInterferometerView`, never in a view.
struct InterferometerSnapshot: Equatable, Sendable {
    /// `KDE_GRID_SIZE` (CausalInterferometer.kt:62).
    static let gridSize = 64

    let summary: WelchEffectSummary
    let ciLow: Float
    let ciHigh: Float
    let effectAbsMax: Float
    let isPowered: Bool
    let tone: EffectSignalTone
    let withNorm: [Float]
    let withoutNorm: [Float]
    let withRugs: [Float]
    let withoutRugs: [Float]
    /// What the ridges and the rugs run over, in the outcome's own unit. A rug is a share of it.
    let domain: ClosedRange<Float>
    /// `(ciLow, meanDiff, ciHigh)` as axis fractions.
    let fractions: [Float]

    var isSubdued: Bool { !isPowered || tone == .neutralSilver }

    /// `buildInterferometerSnapshot`, consuming `CausalInterferometerMath` (forest-adjusted when `adjusted` is given).
    init(with: [Float], without: [Float], polarity: MetricPolarity, adjusted: AdjustedInterferometerEffect?) {
        let summary = adjusted?.welch ?? CausalInterferometerMath.computeWelchEffect(withDose: with, withoutDose: without, polarity: polarity)
        let ciLow = adjusted?.adjustedCiLow ?? summary.ciLow
        let ciHigh = adjusted?.adjustedCiHigh ?? summary.ciHigh
        let minNights = CausalInterferometerMath.minNights
        let isPowered = adjusted?.isPowered ?? (summary.nWith >= minNights && summary.nWith >= 2 && summary.nWithout >= 2)
        let tone = adjusted?.tone ?? (isPowered ? summary.tone : .neutralSilver)

        let finiteWith = with.filter(\.isFinite)
        let finiteWithout = without.filter(\.isFinite)
        let combined = finiteWith + finiteWithout
        var domMin: Float = 0, domMax: Float = 1
        if let lo = combined.min(), let hi = combined.max() {
            let span = max(hi - lo, 0)
            let bw = max(finiteWith.count >= 2 ? CausalInterferometerMath.silvermanBandwidth(with) : 0,
                         finiteWithout.count >= 2 ? CausalInterferometerMath.silvermanBandwidth(without) : 0)
            let pad = max(bw * 2.2, max(span * 0.14, 0.5))
            domMin = lo - pad
            domMax = hi + pad
        }
        let domSpan = max(domMax - domMin, 1e-4)
        let grid = (0..<Self.gridSize).map { domMin + domSpan * (Float($0) / Float(Self.gridSize - 1)) }
        let rawWith = CausalInterferometerMath.evaluateSilvermanKde(with, grid: grid)
        let rawWithout = CausalInterferometerMath.evaluateSilvermanKde(without, grid: grid)
        let peak = max(max(rawWith.max() ?? 0, rawWithout.max() ?? 0), 1e-6)

        let effectAbsMax = max(max(abs(ciLow), max(abs(ciHigh), abs(summary.meanDiff))), 1) * 1.2
        func axis(_ v: Float) -> Float { min(max(0.5 + 0.5 * (v / effectAbsMax), 0), 1) }
        func unit(_ v: Float) -> Float { min(max(v, 0), 1) }

        self.summary = summary
        self.ciLow = ciLow
        self.ciHigh = ciHigh
        self.effectAbsMax = effectAbsMax
        self.isPowered = isPowered
        self.tone = tone
        domain = domMin...domMax
        withNorm = rawWith.map { unit($0 / peak) }
        withoutNorm = rawWithout.map { unit($0 / peak) }
        withRugs = finiteWith.map { unit(($0 - domMin) / domSpan) }
        withoutRugs = finiteWithout.map { unit(($0 - domMin) / domSpan) }
        fractions = [axis(ciLow), axis(summary.meanDiff), axis(ciHigh)]
    }

    private init(summary: WelchEffectSummary, ciLow: Float, ciHigh: Float, effectAbsMax: Float, isPowered: Bool,
                 tone: EffectSignalTone, withNorm: [Float], withoutNorm: [Float], withRugs: [Float], withoutRugs: [Float],
                 domain: ClosedRange<Float>, fractions: [Float]) {
        self.summary = summary
        self.ciLow = ciLow
        self.ciHigh = ciHigh
        self.effectAbsMax = effectAbsMax
        self.isPowered = isPowered
        self.tone = tone
        self.withNorm = withNorm
        self.withoutNorm = withoutNorm
        self.withRugs = withRugs
        self.withoutRugs = withoutRugs
        self.domain = domain
        self.fractions = fractions
    }

    /// `blendInterferometerSnapshots(from, to, fraction)` (CausalInterferometer.kt:103): ridges and axis fractions
    /// interpolate; everything else, rugs included, is `to`'s.
    static func blend(_ from: InterferometerSnapshot, _ to: InterferometerSnapshot, t: Double) -> InterferometerSnapshot {
        let f = Float(min(max(t, 0), 1))
        func mix(_ a: [Float], _ b: [Float]) -> [Float] { zip(a, b).map { $0 + ($1 - $0) * f } }
        return InterferometerSnapshot(summary: to.summary, ciLow: to.ciLow, ciHigh: to.ciHigh, effectAbsMax: to.effectAbsMax,
                                      isPowered: to.isPowered, tone: to.tone, withNorm: mix(from.withNorm, to.withNorm),
                                      withoutNorm: mix(from.withoutNorm, to.withoutNorm), withRugs: to.withRugs,
                                      withoutRugs: to.withoutRugs, domain: to.domain, fractions: mix(from.fractions, to.fractions))
    }

    /// `signedEffectText`: one decimal, two for small effects, a true minus sign.
    static func signedText(_ value: Float) -> String {
        guard value.isFinite else { return "0" }
        let tenths = kotlinRound(value * 10)
        if tenths != 0 {
            let mag = abs(tenths)
            let digits = mag % 10 == 0 ? "\(mag / 10)" : "\(mag / 10).\(mag % 10)"
            return (tenths > 0 ? "+" : "\u{2212}") + digits
        }
        let hundredths = kotlinRound(value * 100)
        if hundredths != 0 {
            let mag = abs(hundredths)
            return (hundredths > 0 ? "+" : "\u{2212}") + "0." + (mag < 10 ? "0" : "") + "\(mag)"
        }
        return "0"
    }

    /// The honest floor (D55 A7/A8): one plain sentence naming the arm that is short of `minNights`, or nil when both
    /// arms have enough nights to compare. Nights without come first: with none, nothing can be estimated at all.
    static func shortfall(nWith: Int, nWithout: Int, compound: String) -> String? {
        let need = CausalInterferometerMath.minNights
        switch (nWith < need, nWithout < need) {
        case (true, true):
            return "Need \(need) nights after and \(need) without \(compound) to compare "
                + "(\(nWith) and \(nWithout) of \(need) so far)"
        case (false, true): return "Need \(need) nights without \(compound) to compare (\(nWithout) of \(need) so far)"
        case (true, false): return "Need \(need) nights after \(compound) to compare (\(nWith) of \(need) so far)"
        case (false, false): return nil
        }
    }

    /// Both arms have `minNights`, so the comparison is drawn and its statistics printed.
    static func isCompared(nWith: Int, nWithout: Int) -> Bool { min(nWith, nWithout) >= CausalInterferometerMath.minNights }

    /// The caption VoiceOver reads for the whole instrument, and the line under it.
    func caption(metricLabel: String, unit: String, compound: String) -> String {
        if let short = Self.shortfall(nWith: summary.nWith, nWithout: summary.nWithout, compound: compound) {
            return "\(metricLabel) · — · \(short)"
        }
        return "\(metricLabel) · \(summary.nWith) nights after vs \(summary.nWithout) without · 95% likely range "
            + "\(Self.signedText(ciLow)) to \(Self.signedText(ciHigh))\(Self.unitSuffix(unit))"
    }

    static func unitSuffix(_ unit: String) -> String {
        let trimmed = unit.trimmingCharacters(in: .whitespaces)
        return trimmed.isEmpty ? "" : (trimmed == "%" ? "%" : " \(trimmed)")
    }
}

/// `CausalInterferometer`: dual KDE probability waves (nights after vs without a compound), rug hairticks, and a
/// zero-centred family-wise interval coloured by tone. The `with` ridge glows additively (`BlendMode.Plus` x3).
struct CausalInterferometerView: View {
    /// `INTERFEROMETER_MORPH_MS` (CausalInterferometer.kt:61).
    static let morphMillis = 420

    let metricLabel: String
    let unit: String
    let compoundName: String
    let compoundColor: RGBA8
    let target: InterferometerSnapshot
    /// Called with the morph after each retarget (tests watch it; the screen passes nothing).
    var onRetarget: ((InterferometerMorph) -> Void)?

    @State private var morph: InterferometerMorph
    @State private var progress = 1.0
    /// What the KDE layer last drew (reference box, never observed): a retarget blends from exactly that frame. Nil
    /// until first appearance, so a parent re-init (which builds a fresh `State` default every time) allocates nothing.
    @State private var drawn: InterferometerDrawnProgress?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.gooseTheme) private var theme

    /// Takes a prebuilt snapshot, so a parent `body` re-evaluation never re-runs Welch or the KDE.
    init(metricLabel: String, unit: String, compoundName: String, snapshot: InterferometerSnapshot, compoundColor: RGBA8) {
        self.metricLabel = metricLabel
        self.unit = unit
        self.compoundName = compoundName
        self.compoundColor = compoundColor
        target = snapshot
        _morph = State(initialValue: InterferometerMorph(snapshot))
    }

    var body: some View {
        let caption = target.caption(metricLabel: metricLabel, unit: unit, compound: compoundName)
        let need = CausalInterferometerMath.minNights
        let nWith = target.summary.nWith
        let nWithout = target.summary.nWithout
        let calibration = CoreCalibrationProgress(
            current: min(nWith, nWithout),
            required: need,
            isMet: InterferometerSnapshot.isCompared(nWith: nWith, nWithout: nWithout),
            arms: CoreCalibrationArms(withCount: nWith, withoutCount: nWithout),
            labelKind: .interferometerNights
        )
        Group {
            if nWith == 0 && nWithout == 0 {
                GooseState(model: StateSpec(kind: .empty, message: "No paired nights",
                                            compact: true, emptyHint: "No paired nights")) { _ in }
                    .accessibilityIdentifier("doseDetail.floor")
            } else {
                VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                    instrument(caption, showCaption: calibration.isMet)
                    if !calibration.isMet {
                        GooseState(model: StateSpec(kind: .statusBanner(.calibration),
                                                    message: "Calibrating",
                                                    compact: true,
                                                    calibration: calibration)) { _ in }
                            .accessibilityIdentifier("doseDetail.floor")
                    }
                }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(calibration.isMet ? caption : "\(metricLabel) · \(nWith) with, \(nWithout) without")
        // On the outer group, not the instrument: a tab change while the floor shows must still retarget the morph, or a
        // compared tab would draw the previous (short) tab's ridges under its own caption (review-R6-04d F1).
        .onChange(of: target) { _, next in
            // A retarget mid-morph starts from the frame on screen, as Kotlin blends `previous` at `morph.value`.
            morph.retarget(to: next, drawnProgress: drawn?.value ?? 1, reduceMotion: reduceMotion, now: Date())
            onRetarget?(morph)
            guard !reduceMotion else {
                progress = 1
                drawn?.value = 1
                return
            }
            progress = 0
            drawn?.value = 0
            withAnimation(GooseMotion.standardTween(durationMillis: Self.morphMillis, reduceMotion: reduceMotion)) {
                progress = 1
            }
        }
        .onChange(of: reduceMotion) { _, isOn in
            // Kotlin's `LaunchedEffect(..., reducedMotion)` snaps an in-flight morph to 1 when Reduce Motion turns on.
            guard isOn else { return }
            morph.snapForReduceMotion()
            progress = 1
            drawn?.value = 1
        }
        // Outside the view update, so creating the box never modifies state during one.
        .onAppear { if drawn == nil { drawn = InterferometerDrawnProgress() } }
    }

    private func instrument(_ caption: String, showCaption: Bool = true) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            // Two series, two colours: the compound's own for nights after, tertiary grey for nights without.
            GooseFlowLayout {
                legend(Color(goose: compoundColor), "Nights after")
                legend(theme.color(.contentTertiary), "Nights without")
            }
            .padding(.horizontal, GooseSpacing.s8)
            .padding(.vertical, GooseSpacing.s4)
            Group {
                InterferometerKdeLayer(from: morph.from, to: morph.to, progress: progress, compoundColor: compoundColor,
                                       subdued: target.isSubdued, drawn: drawn)
                    .frame(height: 96)
                Spacer().frame(height: GooseSpacing.s8)
                InterferometerAxisLayer(from: morph.from, to: morph.to, progress: progress)
                    .frame(height: 20)
            }
            // A Reduce Motion snap gives the layers a new identity, which drops any in-flight interpolation.
            .id(morph.generation)
            HStack {
                Text(InterferometerSnapshot.signedText(-target.effectAbsMax))
                Spacer(minLength: 0)
                Text("0")
                Spacer(minLength: 0)
                Text(InterferometerSnapshot.signedText(target.effectAbsMax) + InterferometerSnapshot.unitSuffix(unit))
            }
            .gooseType(.coordinate, color: theme.highContrast ? .contentSecondary : .contentTertiary)
            .lineLimit(1)
            .padding(.horizontal, GooseSpacing.s8)
            if showCaption {
                Spacer().frame(height: GooseSpacing.s8)
                Text("\(target.summary.nWith) after · \(target.summary.nWithout) without")
                    .gooseType(.coordinate, color: .contentTertiary)
                    .padding(.horizontal, GooseSpacing.s8)
            }
        }
    }

    private func legend(_ color: Color, _ label: String) -> some View {
        HStack(spacing: GooseSpacing.s4) {
            Circle().fill(color).frame(width: 6, height: 6)
            Text(label).gooseType(.coordinate, color: .contentSecondary)
        }
    }
}

/// The morph endpoints. A retarget blends the outgoing pair at the progress actually drawn, then morphs to the new
/// target; a Reduce Motion snap lands on the target at once and bumps `generation` so in-flight frames are dropped.
struct InterferometerMorph: Equatable, Sendable {
    private(set) var from: InterferometerSnapshot
    private(set) var to: InterferometerSnapshot
    private(set) var startedAt: Date?
    private(set) var generation = 0

    init(_ snapshot: InterferometerSnapshot) {
        from = snapshot
        to = snapshot
    }

    /// `previousSnapshot = blend(previous, activeTarget, morph.value)`. Under Reduce Motion the morph is a snap.
    mutating func retarget(to next: InterferometerSnapshot, drawnProgress: Double, reduceMotion: Bool, now: Date) {
        if reduceMotion {
            from = next
            to = next
            startedAt = nil
            return
        }
        from = InterferometerSnapshot.blend(from, to, t: startedAt == nil ? 1 : drawnProgress)
        to = next
        startedAt = now
    }

    /// Reduce Motion turned on mid-morph: show the target now.
    mutating func snapForReduceMotion() {
        guard startedAt != nil || from != to else { return }
        from = to
        startedAt = nil
        generation &+= 1
    }
}

/// The last progress `InterferometerKdeLayer` rendered. SwiftUI evaluates an `Animatable` view's body once per
/// presented frame with the interpolated `animatableData`, so this is the on-screen value, not a clock estimate.
@MainActor
final class InterferometerDrawnProgress {
    var value = 1.0
}

private func lerp(_ a: Float, _ b: Float, _ f: Double) -> Double { Double(a) + Double(b - a) * f }

/// KDE ridges + rugs. `Animatable` over the morph progress, so SwiftUI interpolates frames without touching state.
private struct InterferometerKdeLayer: View, Animatable {
    let from: InterferometerSnapshot
    let to: InterferometerSnapshot
    var progress: Double
    let compoundColor: RGBA8
    let subdued: Bool
    let drawn: InterferometerDrawnProgress?

    @Environment(\.gooseTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    nonisolated var animatableData: Double {
        get { progress }
        set { progress = newValue }
    }

    var body: some View {
        let hc = theme.highContrast
        let compound = Color(goose: compoundColor)
        let tertiary = theme.color(.contentTertiary)
        // An inconclusive ridge stays in the compound's hue, dimmed, so it still matches the "Nights after" key.
        let silver = compound.opacity(0.75)
        let baseline = theme.color(hc ? .borderGraticule : .borderGraticuleFaint)
        let p = min(max(progress, 0), 1)
        if let drawn { drawn.value = p }
        return Canvas { context, size in
            let pad = GooseSpacing.s8
            let bottomPad = GooseSpacing.s16
            let plotW = max(size.width - pad * 2, 1)
            let baselineY = max(pad, size.height - bottomPad)
            let plotH = max(baselineY - pad, 1)
            let hairline = 1 / displayScale

            var base = Path()
            base.move(to: CGPoint(x: pad, y: baselineY))
            base.addLine(to: CGPoint(x: pad + plotW, y: baselineY))
            context.stroke(base, with: .color(baseline), lineWidth: hairline)

            func wave(_ a: [Float], _ b: [Float]) -> (stroke: Path, fill: Path) {
                var stroke = Path(), fill = Path()
                let n = min(a.count, b.count)
                guard n > 0 else { return (stroke, fill) }
                var prev = CGPoint(x: pad, y: baselineY - lerp(a[0], b[0], p) * plotH)
                stroke.move(to: prev)
                fill.move(to: CGPoint(x: pad, y: baselineY))
                fill.addLine(to: prev)
                for i in 1..<n {
                    let pt = CGPoint(x: pad + Double(i) / Double(n - 1) * plotW, y: baselineY - lerp(a[i], b[i], p) * plotH)
                    let mid = CGPoint(x: (prev.x + pt.x) / 2, y: (prev.y + pt.y) / 2)
                    stroke.addQuadCurve(to: mid, control: prev)
                    fill.addQuadCurve(to: mid, control: prev)
                    prev = pt
                }
                stroke.addLine(to: prev)
                fill.addLine(to: prev)
                fill.addLine(to: CGPoint(x: pad + plotW, y: baselineY))
                fill.closeSubpath()
                return (stroke, fill)
            }
            let vertical = (start: CGPoint(x: 0, y: pad), end: CGPoint(x: 0, y: baselineY))

            let showKde = min(to.summary.nWith, to.summary.nWithout) >= 5
            if showKde {
                let without = wave(from.withoutNorm, to.withoutNorm)
                context.fill(without.fill, with: .linearGradient(Gradient(colors: [tertiary.opacity(0.12), tertiary.opacity(0)]),
                                                                 startPoint: vertical.start, endPoint: vertical.end))
                context.stroke(without.stroke, with: .color(tertiary.opacity(hc ? 0.95 : 0.80)), lineWidth: hc ? 1.5 : 1.1)

                let with = wave(from.withNorm, to.withNorm)
                if subdued {
                    context.stroke(with.stroke, with: .color(silver.opacity(hc ? 0.90 : 0.72)), lineWidth: hc ? 1.5 : 1.1)
                } else {
                    var glow = context
                    glow.blendMode = .plusLighter
                    glow.fill(with.fill, with: .linearGradient(Gradient(colors: [compound.opacity(0.20), compound.opacity(0)]),
                                                               startPoint: vertical.start, endPoint: vertical.end))
                    glow.stroke(with.stroke, with: .color(compound.opacity(0.16)), lineWidth: 8)
                    glow.stroke(with.stroke, with: .color(compound.opacity(0.34)), lineWidth: 3.5)
                    context.stroke(with.stroke, with: .color(compound), lineWidth: hc ? 1.8 : 1.4)
                }
            }

            // Hairtick rugs + raw dots + median ticks (`P0-3`: raw dots & medians always render from n >= 1).
            let rugLen = GooseSpacing.s4
            let withRug = subdued ? silver : compound
            let withRugAlpha = subdued ? 0.55 : 0.85
            func rugs(_ fractions: [Float], _ dy: Double, _ color: Color) {
                var path = Path()
                var dots = Path()
                for f in fractions {
                    let x = pad + Double(f) * plotW
                    path.move(to: CGPoint(x: x, y: baselineY))
                    path.addLine(to: CGPoint(x: x, y: baselineY + dy))
                    if !showKde {
                        let dotY = baselineY + dy * 2.2
                        dots.addEllipse(in: CGRect(x: x - 2.25, y: dotY - 2.25, width: 4.5, height: 4.5))
                    }
                }
                context.stroke(path, with: .color(color), lineWidth: 0.75)
                if !dots.isEmpty { context.fill(dots, with: .color(color)) }
                if !showKde, !fractions.isEmpty {
                    let sorted = fractions.sorted()
                    let median = Double(sorted[sorted.count / 2])
                    let mx = pad + median * plotW
                    var tick = Path()
                    tick.move(to: CGPoint(x: mx, y: baselineY))
                    tick.addLine(to: CGPoint(x: mx, y: baselineY + dy * 3.5))
                    context.stroke(tick, with: .color(color), lineWidth: 2.0)
                }
            }
            if p < 0.99 {
                rugs(from.withoutRugs, rugLen, tertiary.opacity(0.65 * (1 - p)))
                rugs(from.withRugs, -rugLen, withRug.opacity(withRugAlpha * (1 - p)))
            }
            if p > 0.01 {
                rugs(to.withoutRugs, rugLen, tertiary.opacity(0.65 * p))
                rugs(to.withRugs, -rugLen, withRug.opacity(withRugAlpha * p))
            }
        }
        .allowsHitTesting(false)
    }
}

/// The zero-centred effect axis: crosshair at 0, interval whisker and mean dot in the tone colour.
private struct InterferometerAxisLayer: View, Animatable {
    let from: InterferometerSnapshot
    let to: InterferometerSnapshot
    var progress: Double

    @Environment(\.gooseTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    nonisolated var animatableData: Double {
        get { progress }
        set { progress = newValue }
    }

    private func toneRGBA(_ tone: EffectSignalTone) -> RGBA8 {
        switch tone {
        case .neutralSilver: return theme.roles.signalNeutralSilver
        case .favorableEmerald: return theme.roles.signalRecoveryHigh
        case .unfavorableAmber: return theme.roles.signalAmber
        }
    }

    var body: some View {
        let p = min(max(progress, 0), 1)
        let a = toneRGBA(from.tone).unitRGBA, b = toneRGBA(to.tone).unitRGBA
        let mixed = a + (b - a) * Float(p)
        let effect = Color(.sRGB, red: Double(mixed.x), green: Double(mixed.y), blue: Double(mixed.z), opacity: Double(mixed.w))
        let axisColor = theme.color(theme.highContrast ? .borderGraticule : .borderGraticuleFaint)
        let crosshair = theme.color(.borderGraticule)
        Canvas { context, size in
            let pad = GooseSpacing.s8
            let trackW = max(size.width - pad * 2, 1)
            let midY = size.height / 2
            let midX = pad + trackW / 2
            func x(_ i: Int) -> Double { pad + lerp(from.fractions[i], to.fractions[i], p) * trackW }
            func line(_ x0: Double, _ y0: Double, _ x1: Double, _ y1: Double) -> Path {
                var path = Path()
                path.move(to: CGPoint(x: x0, y: y0))
                path.addLine(to: CGPoint(x: x1, y: y1))
                return path
            }
            context.stroke(line(pad, midY, pad + trackW, midY), with: .color(axisColor), lineWidth: 1 / displayScale)
            context.stroke(line(midX, midY - 7, midX, midY + 7), with: .color(crosshair), lineWidth: 1)
            context.stroke(line(x(0), midY, x(2), midY), with: .color(effect), style: StrokeStyle(lineWidth: 1.5, lineCap: .butt))
            let r = 2.0
            context.fill(Path(ellipseIn: CGRect(x: x(1) - r, y: midY - r, width: r * 2, height: r * 2)), with: .color(effect))
        }
        .allowsHitTesting(false)
    }
}

/// Kotlin `Float.roundToInt()` / JVM `Math.round(float)`: `floor(x + 0.5)` with the addition done exactly (in Double),
/// so `0.49999997f` rounds to 0 as on the JVM, saturating at the `Int` range. NaN is 0 (callers guard it first).
func kotlinRound(_ x: Float) -> Int {
    guard !x.isNaN else { return 0 }
    let r = (Double(x) + 0.5).rounded(.down)
    return Int(min(max(r, Double(Int32.min)), Double(Int32.max)))
}
