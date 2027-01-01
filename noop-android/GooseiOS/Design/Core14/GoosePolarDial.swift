import GooseAppState
import SwiftUI

/// Polar `(r, θ)` dial: a 24-hour horology ring with perimeter arcs, a clean open centre well and a crisp red scrub
/// needle. It owns no Cartesian axis or grid code and computes no PK: every arc arrives pre-computed in the spec.
/// Its pure geometry (`GoosePolarDialGeometry`, `PolarNeedleGeometry`, `PolarDialWell`) lives in `GooseCore14Models.swift`.

/// The time pill: `.inWell`, `0.38 R` above the centre over the host's content; or `.none`, where the host reads the time
/// out itself and its well is its own (the needle stops at the well's edge, and its layer goes under the centre content).
public enum PolarTimePill: Equatable, Sendable { case inWell, none }

public struct GoosePolarDial<Center: View>: View {
    @State private var scrubMs: Int64?
    @State private var lastSent: Int64??
    #if !GOOSE_CORE14_WIDGET
    @State private var detents = PlotDetentFeedback()
    #endif
    private let spec: GoosePolarDialSpec
    private let syncCursor: PlotSyncCursor?
    private let timePill: PolarTimePill
    private let center: () -> Center
    private let send: Send
    private let spokenValue: ((Int64) -> String?)?

    /// `timePill`: `.inWell` (default) or `.none` (`PolarTimePill`). `spokenValue`, given the instant under the needle,
    /// is what VoiceOver reads as the dial's value (during an adjust-scrub too); nil, or a nil answer, reads the spec's
    /// own `readout`. A screen whose arcs carry no value of their own (Today's compound arcs: a level is read at an
    /// instant) passes the line it prints under the dial, so VoiceOver hears the same levels.
    public init(spec: GoosePolarDialSpec, syncCursor: PlotSyncCursor? = nil, timePill: PolarTimePill = .inWell,
                spokenValue: ((Int64) -> String?)? = nil,
                @ViewBuilder center: @escaping () -> Center, send: @escaping Send) {
        self.spec = spec
        self.syncCursor = syncCursor
        self.timePill = timePill
        self.spokenValue = spokenValue
        self.center = center
        self.send = send
    }

    private var scrubEnabled: Bool { spec.action?.enabled ?? (syncCursor != nil) }

    public var body: some View {
        GeometryReader { proxy in
            let diameter = min(proxy.size.width, proxy.size.height)
            let well = 2 * PolarDialWell.radius(dialRadius: max(1, diameter / 2 - 2))
            ZStack {
                // The engraved face is its own equatable layer: drawn once per spec, never per scrub event.
                Self.faceLayer(spec: spec)
                    .accessibilityHidden(true)
                center()
                    .frame(width: well, height: well).zIndex(1)
                PolarNeedle(spec: spec, localScrub: scrubMs, syncCursor: syncCursor, enabled: scrubEnabled,
                            timePill: timePill, spokenValue: spokenValue, adjust: adjust,
                            onFocusLost: { if scrubMs == nil { endScrub() } })
                    .zIndex(timePill == .none ? 0 : 2)
            }
            .frame(width: proxy.size.width, height: proxy.size.height)
            .contentShape(Circle())
            .modifier(PlotScrubModifier(kind: .polar, enabled: scrubEnabled, size: proxy.size,
                                        onScrub: { scrub(at: $0, size: proxy.size) }, onEnd: endScrub))
        }
        .aspectRatio(1, contentMode: .fit)
    }

    /// The engraved face as the dial draws it: an equatable layer keyed by the spec alone, so a scrub never redraws it.
    static func faceLayer(spec: GoosePolarDialSpec) -> EquatableView<PolarFace> { PolarFace(spec: spec).equatable() }

    private func scrub(at point: CGPoint, size: CGSize) {
        guard let raw = GoosePolarDialGeometry.fraction(at: point, center: CGPoint(x: size.width / 2, y: size.height / 2))
        else { return }
        // Detent snap: within a third of a tick, the needle settles on the engraved 15-minute mark.
        let ticks = Double(spec.face.ticks)
        let nearest = (raw * ticks).rounded()
        let fraction = abs(raw * ticks - nearest) < 0.34 ? nearest / ticks : raw
        guard let utc = spec.instant(forFraction: fraction.truncatingRemainder(dividingBy: 1)) else { return }
        scrubMs = utc
        syncCursor?.cursorEpochMs = utc
        #if !GOOSE_CORE14_WIDGET
        detents.detent(Int64(nearest))
        #endif
        let cursor: Int64? = spec.isGap(utc) ? nil : utc
        guard lastSent != .some(cursor) else { return }
        lastSent = .some(cursor)
        if let event = spec.action?.event(.scrub(cursor)) { send(event) }
    }

    private func endScrub() {
        if lastSent != nil, let event = spec.action?.event(.scrub(nil)) { send(event) }
        lastSent = nil
        scrubMs = nil
        syncCursor?.cursorEpochMs = nil
        #if !GOOSE_CORE14_WIDGET
        detents.reset()
        #endif
    }

    private func adjust(_ direction: Int64) {
        let current = syncCursor?.cursorEpochMs ?? spec.cursorMs ?? spec.domain.lowerBound
        let step = Double(direction) / Double(spec.face.ticks)
        let next = spec.fraction(current) + step
        guard let utc = spec.instant(forFraction: next - floor(next)) else { return }
        syncCursor?.cursorEpochMs = utc
        lastSent = .some(spec.isGap(utc) ? nil : utc) // so losing VoiceOver focus ends it like a lifted finger
        if let event = spec.action?.event(.scrub(spec.isGap(utc) ? nil : utc)) { send(event) }
    }
}

/// The engraved face: horology ring, hour numerals, lane arcs, gap hatching and tick marks. Equatable on its spec, so
/// the dial's scrub state never redraws it.
struct PolarFace: View, Equatable {
    let spec: GoosePolarDialSpec

    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    init(spec: GoosePolarDialSpec) { self.spec = spec }

    nonisolated static func == (a: Self, b: Self) -> Bool { a.spec == b.spec }

    var body: some View { Canvas { context, size in drawFace(context, size) } }

    private func drawFace(_ context: GraphicsContext, _ size: CGSize) {
        guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0 else { return }
        let mid = CGPoint(x: size.width / 2, y: size.height / 2)
        let radius = max(1, min(size.width, size.height) / 2 - 2)
        let hair = 1 / displayScale
        func at(_ fraction: Double, _ r: CGFloat) -> CGPoint {
            GoosePolarDialGeometry.point(fraction: fraction, radius: radius * r, center: mid)
        }
        func arc(_ from: Double, _ to: Double, _ r: CGFloat) -> Path {
            Path { $0.addArc(center: mid, radius: radius * r, startAngle: .degrees(GoosePolarDialGeometry.degrees(fraction: from)),
                             endAngle: .degrees(GoosePolarDialGeometry.degrees(fraction: to)), clockwise: false) }
        }
        let face = Path(ellipseIn: CGRect(x: mid.x - radius, y: mid.y - radius, width: radius * 2, height: radius * 2))
        context.fill(face, with: .color(theme.instrument))
        if let glow = spec.ambient, !theme.pureOled, spec.ambientAlpha > 0 {
            context.fill(face, with: .radialGradient(Gradient(colors: [theme.color(glow, opacity: spec.ambientAlpha), .clear]),
                                                     center: mid, startRadius: radius * 0.35, endRadius: radius))
        }
        context.stroke(face, with: .color(theme.color(.coreRimOrb)), lineWidth: hair)
        // Graduated horology ring: minor (15 min), major (hour), engraved (every labelled hour).
        let face24 = spec.face
        let ticksPerLabel = max(1, face24.ticks * face24.labelEveryHours / 24)
        for index in 0..<face24.ticks {
            let fraction = face24.fraction(hour: face24.hourAtTop + Double(index) * 24 / Double(face24.ticks))
            let engraved = face24.ticks >= 24 && index.isMultiple(of: ticksPerLabel)
            let major = index.isMultiple(of: face24.majorEvery)
            let inner: CGFloat = engraved ? 0.86 : major ? 0.9 : 0.93
            let role: GooseColorRole = engraved ? .contentPrimary : major ? .contentSecondary : .coreMark
            context.stroke(coreLine(at(fraction, 0.97), at(fraction, inner)),
                           with: .color(theme.color(role, opacity: engraved ? 0.9 : major ? 0.72 : 0.5)),
                           style: StrokeStyle(lineWidth: engraved ? 1.4 : major ? 1 : hair, lineCap: .round))
        }
        let labelSize = PolarNeedleGeometry.labelSize(radius: radius)
        for hour in stride(from: 0, to: 24, by: face24.labelEveryHours) {
            let text = Text(String(format: "%02d", locale: Locale(identifier: "en_US_POSIX"), hour))
                .font(.system(size: labelSize, weight: .medium).monospacedDigit())
                .foregroundStyle(theme.color(.coreMeta))
            context.draw(text, at: at(face24.fraction(hour: Double(hour)), PolarNeedleGeometry.numeralRing), anchor: .center)
        }
        // Perimeter arcs: one ring per lane, quiet track underneath, engine arcs on top. No PK maths here.
        let rings = Set(spec.arcs.map(\.ring))
        for ring in rings.sorted() {
            context.stroke(arc(0, 1, ringRadius(ring)), with: .color(theme.color(.coreDivider)), lineWidth: 3)
        }
        for item in spec.arcs {
            let (from, to) = spec.sweep(item)
            guard to > from else { continue }
            context.stroke(arc(from, to, ringRadius(item.ring)), with: .color(theme.color(item.signal, compoundSlot: item.compoundSlot)),
                           style: StrokeStyle(lineWidth: 3.5, lineCap: .round))
        }
        for gap in spec.gaps {
            let (from, to) = spec.sweep(.init(startMs: gap.lowerBound, endMs: gap.upperBound, signal: .coreMark))
            let step = 5 / (radius * 2 * .pi)
            for f in stride(from: from, to: to, by: step) {
                // A hatch is a radial stroke too: beside a numeral it stops at the numeral band.
                let outer = PolarNeedleGeometry.radialSpans(fraction: f, inner: 0.56, outer: 0.72, face: face24,
                                                            radius: radius).first?.upperBound ?? 0.56
                context.stroke(coreLine(at(f, 0.56), at(min(to, f + step / 2), outer)),
                               with: .color(theme.color(.coreMark)), lineWidth: hair)
            }
        }
        for tick in spec.ticks where spec.domain.contains(tick.epochMs) {
            let fraction = spec.fraction(tick.epochMs)
            if tick.radial {
                for span in PolarNeedleGeometry.radialSpans(fraction: fraction, inner: 0.56, outer: 0.97, face: face24,
                                                            radius: radius) {
                    context.stroke(coreLine(at(fraction, span.lowerBound), at(fraction, span.upperBound)),
                                   with: .color(theme.color(tick.signal)),
                                   style: StrokeStyle(lineWidth: 1.2, dash: tick.dashed ? [3, 3] : []))
                }
            } else if !spec.isGap(tick.epochMs) {
                let dot = at(fraction, ringRadius(0))
                context.fill(Path(ellipseIn: CGRect(x: dot.x - 2.5, y: dot.y - 2.5, width: 5, height: 5)),
                             with: .color(theme.color(tick.signal, compoundSlot: tick.compoundSlot)))
            }
        }
    }

    private func ringRadius(_ ring: Int) -> CGFloat { max(0.58, 0.68 - CGFloat(ring) * 0.05) }
}

/// Needle, knob and callout in their own view so a 120 Hz scrub never redraws the engraved face.
private struct PolarNeedle: View {
    @Environment(\.gooseCoreTheme) private var theme
    let spec: GoosePolarDialSpec
    let localScrub: Int64?
    let syncCursor: PlotSyncCursor?
    let enabled: Bool
    let timePill: PolarTimePill
    let spokenValue: ((Int64) -> String?)?
    let adjust: (Int64) -> Void
    let onFocusLost: () -> Void
    @AccessibilityFocusState private var focused: Bool

    /// What VoiceOver reads as the dial's value: the screen's own line at the needle when it gives one, else the spec's.
    private var spoken: String {
        if let cursor, spec.domain.contains(cursor), let text = spokenValue?(cursor) { return text }
        return spec.readout(at: cursor, scrubbing: scrubbing)
    }

    private var scrubbing: Bool { localScrub != nil || syncCursor?.cursorEpochMs != nil }
    private var cursor: Int64? { localScrub ?? syncCursor?.cursorEpochMs ?? spec.cursorMs }

    var body: some View {
        let cursor = self.cursor
        let scrubbing = self.scrubbing
        let readout = spec.readout(at: cursor, scrubbing: scrubbing)
        Canvas { context, size in
            guard size.width > 0, size.height > 0, let cursor, spec.domain.contains(cursor) else { return }
            let mid = CGPoint(x: size.width / 2, y: size.height / 2)
            let radius = max(1, min(size.width, size.height) / 2 - 2)
            let fraction = spec.fraction(cursor)
            let inner: CGFloat = timePill == .none ? PolarDialWell.fraction : 0.54
            func at(_ r: CGFloat) -> CGPoint { GoosePolarDialGeometry.point(fraction: fraction, radius: radius * r, center: mid) }
            // The needle never overprints an hour numeral: beside one it stops at the numeral ring and resumes at the
            // inner tick-ring boundary, so only the engraved index on the bezel marks the hour.
            let needle = StrokeStyle(lineWidth: CoreInstrumentMetrics.needleWidth, lineCap: .butt)
            let red = GraphicsContext.Shading.color(theme.color(.coreNeedle))
            for span in PolarNeedleGeometry.radialSpans(fraction: fraction, inner: inner, outer: 0.99, face: spec.face,
                                                        radius: radius) {
                context.stroke(coreLine(at(span.lowerBound), at(span.upperBound)), with: red, style: needle)
            }
            if spec.arcs.contains(where: { $0.startMs <= cursor && cursor <= $0.endMs }) {
                let knob = at(0.68)
                let ring = Path(ellipseIn: CGRect(x: knob.x - 3.5, y: knob.y - 3.5, width: 7, height: 7))
                context.fill(ring, with: .color(theme.instrument))
                context.stroke(ring, with: .color(theme.color(.coreNeedle)), lineWidth: 1.25)
            }
            // The time pill (`.inWell` only): caption words on a quiet borderless capsule, in the well above its content.
            let parts = readout.components(separatedBy: ", ")
            guard timePill == .inWell, radius >= 40, let time = parts.first, !time.isEmpty else { return }
            let caption = GooseTypeRole.coordinate.spec
            let font = GooseFonts.font(caption, fixedSize: caption.size).monospacedDigit()
            let ink = theme.color(.contentPrimary)
            func resolve(_ string: String) -> GraphicsContext.ResolvedText {
                context.resolve(Text(string).font(font).foregroundStyle(ink))
            }
            let centerY = -radius * 0.38
            let room = PolarDialWell.pillWidthLimit(wellRadius: PolarDialWell.radius(dialRadius: radius), centerY: centerY)
            // One line: time plus the arc under the needle, or the time alone when that is wider than the well allows.
            var text = resolve(parts.prefix(2).joined(separator: " · "))
            var measured = text.measure(in: CGSize(width: radius * 4, height: radius))
            if measured.width + 2 * PolarDialWell.pillInset > room {
                text = resolve(time)
                measured = text.measure(in: CGSize(width: radius * 4, height: radius))
            }
            let height = PolarDialWell.pillHeight
            let placed = CGRect(x: mid.x - measured.width / 2 - PolarDialWell.pillInset, y: mid.y + centerY - height / 2,
                                width: measured.width + 2 * PolarDialWell.pillInset, height: height)
            context.fill(Path(roundedRect: placed, cornerRadius: height / 2, style: .continuous), with: .color(theme.elevated))
            context.draw(text, at: CGPoint(x: placed.midX, y: placed.midY), anchor: .center)
        }
        .allowsHitTesting(false)
        .overlay {
            Color.clear
                .allowsHitTesting(false)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(spec.spoken)
                .accessibilityValue(spoken)
                .modifier(PlotAdjustable(enabled: enabled, adjust: adjust))
                // A VoiceOver adjust is a scrub: it ends, and the needle returns to now, when the dial loses VoiceOver focus.
                .accessibilityFocused($focused)
                .onChange(of: focused) { _, now in if !now { onFocusLost() } }
        }
    }
}
