import GooseAppState
import SwiftUI

/// Pure, widget-safe canvas and disclosure helpers shared by the Core-21 native instruments.
/// Zero database imports, zero exposure calculations, zero raw hex literals.
public enum GooseCore21CanvasHelpers {
    /// Splits optional coordinates into contiguous non-nil segments so missing spans never bridge.
    public static func brokenSegments(_ points: [CGPoint?]) -> [[CGPoint]] {
        var segments: [[CGPoint]] = []
        var current: [CGPoint] = []
        for point in points {
            if let point, point.x.isFinite, point.y.isFinite {
                current.append(point)
            } else if !current.isEmpty {
                segments.append(current)
                current = []
            }
        }
        if !current.isEmpty { segments.append(current) }
        return segments
    }

    /// Builds a polyline `Path` that breaks cleanly on `nil` or non-finite entries.
    public static func brokenPath(_ points: [CGPoint?]) -> Path {
        var path = Path()
        for segment in brokenSegments(points) {
            guard let first = segment.first else { continue }
            path.move(to: first)
            for point in segment.dropFirst() {
                path.addLine(to: point)
            }
        }
        return path
    }

    /// Builds a closed area `Path` under a single contiguous segment down to `baselineY`.
    public static func areaPath(_ segment: [CGPoint], baselineY: CGFloat) -> Path {
        guard let first = segment.first, let last = segment.last else { return Path() }
        var path = Path()
        path.move(to: first)
        for point in segment.dropFirst() {
            path.addLine(to: point)
        }
        path.addLine(to: CGPoint(x: last.x, y: baselineY))
        path.addLine(to: CGPoint(x: first.x, y: baselineY))
        path.closeSubpath()
        return path
    }

    /// Dual-pass luminous phosphor stroke: wide halo + tight glow + crisp core filament.
    public static func strokePhosphor(
        _ path: Path,
        in context: inout GraphicsContext,
        color: Color,
        coreWidth: CGFloat = 1.8,
        haloWidth: CGFloat = 3.2,
        haloBlur: CGFloat = 4.5,
        tightBlur: CGFloat = 1.5,
        haloOpacity: Double = 0.42,
        tightOpacity: Double = 0.65,
        dash: [CGFloat] = [],
        pureOled: Bool = false
    ) {
        let coreStyle = StrokeStyle(lineWidth: coreWidth, lineCap: .round, lineJoin: .round, dash: dash)
        if !pureOled {
            let haloStyle = StrokeStyle(lineWidth: haloWidth, lineCap: .round, lineJoin: .round, dash: dash)
            context.drawLayer { layer in
                layer.addFilter(.blur(radius: haloBlur))
                layer.stroke(path, with: .color(color.opacity(haloOpacity)), style: haloStyle)
            }
            context.drawLayer { layer in
                layer.addFilter(.blur(radius: tightBlur))
                layer.stroke(path, with: .color(color.opacity(tightOpacity)), style: coreStyle)
            }
        }
        context.stroke(path, with: .color(color), style: coreStyle)
    }

    /// Diagonal hatch fill for unmeasured sensor gaps and strap-off windows.
    public static func fillHatchRect(
        _ rect: CGRect,
        in context: inout GraphicsContext,
        stroke: Color,
        background: Color,
        step: CGFloat = 6,
        lineWidth: CGFloat = 0.9
    ) {
        guard rect.width > 0, rect.height > 0, step > 1 else { return }
        context.fill(Path(rect), with: .color(background))
        context.drawLayer { layer in
            layer.clip(to: Path(rect))
            var hatch = Path()
            let total = rect.width + rect.height
            var offset: CGFloat = -rect.height
            while offset <= total {
                hatch.move(to: CGPoint(x: rect.minX + offset, y: rect.maxY))
                hatch.addLine(to: CGPoint(x: rect.minX + offset + rect.height, y: rect.minY))
                offset += step
            }
            layer.stroke(hatch, with: .color(stroke), lineWidth: lineWidth)
        }
    }

    /// Draws a compact 5×7 dot-matrix clock/metric string directly into a Canvas (widget-safe).
    public static func drawMatrixText(
        _ text: String,
        in context: inout GraphicsContext,
        center: CGPoint,
        height: CGFloat,
        color: Color
    ) {
        guard height > 0, !text.isEmpty else { return }
        let pitch = height / 7.0
        guard let geometry = CoreMatrix.layout(text, pitch: pitch) else { return }
        let origin = CGPoint(x: center.x - geometry.size.width / 2, y: center.y - geometry.size.height / 2)
        let path = geometry.path(radius: pitch * 0.38, origin: origin)
        context.fill(path, with: .color(color))
    }

    /// Draws a glowing circular marker node with an obsidian inner cutout.
    public static func drawNode(
        at center: CGPoint,
        in context: inout GraphicsContext,
        ringColor: Color,
        coreColor: Color,
        radius: CGFloat = 3.5,
        strokeWidth: CGFloat = 1.6,
        glow: Bool = false,
        pureOled: Bool = false
    ) {
        let ellipse = Path(ellipseIn: CGRect(x: center.x - radius, y: center.y - radius,
                                             width: radius * 2, height: radius * 2))
        if glow && !pureOled {
            context.drawLayer { layer in
                layer.addFilter(.blur(radius: 3.0))
                layer.stroke(ellipse, with: .color(ringColor.opacity(0.75)), lineWidth: strokeWidth + 1.2)
            }
        }
        context.fill(ellipse, with: .color(coreColor))
        context.stroke(ellipse, with: .color(ringColor), lineWidth: strokeWidth)
    }

    /// Draws a subtle obsidian pill chip with monospaced text anchored around `center`.
    public static func drawPillTag(
        _ text: String,
        at center: CGPoint,
        in context: inout GraphicsContext,
        textColor: Color,
        background: Color,
        border: Color,
        fontSize: CGFloat = 8.6,
        horizontalPad: CGFloat = 6,
        height: CGFloat = 14,
        cornerRadius: CGFloat = 4
    ) {
        let resolved = context.resolve(
            Text(text)
                .font(.system(size: fontSize, weight: .semibold, design: .monospaced))
                .foregroundStyle(textColor)
        )
        let size = resolved.measure(in: CGSize(width: 240, height: height))
        let rect = CGRect(x: center.x - size.width / 2 - horizontalPad,
                          y: center.y - height / 2,
                          width: size.width + horizontalPad * 2,
                          height: height)
        let shape = Path(roundedRect: rect, cornerRadius: cornerRadius, style: .continuous)
        context.fill(shape, with: .color(background))
        context.stroke(shape, with: .color(border), lineWidth: 0.85)
        context.draw(resolved, at: CGPoint(x: rect.midX, y: rect.midY), anchor: .center)
    }

    /// Draws a vertical luminous crimson or tinted shaft with a downward triangle cap.
    public static func drawPlayheadShaft(
        x: CGFloat,
        topY: CGFloat,
        bottomY: CGFloat,
        in context: inout GraphicsContext,
        color: Color,
        lineWidth: CGFloat = 1.4,
        showsCap: Bool = true,
        pureOled: Bool = false
    ) {
        var shaft = Path()
        shaft.move(to: CGPoint(x: x, y: topY))
        shaft.addLine(to: CGPoint(x: x, y: bottomY))
        if !pureOled {
            context.drawLayer { layer in
                layer.addFilter(.blur(radius: 3.0))
                layer.stroke(shaft, with: .color(color.opacity(0.40)), lineWidth: lineWidth + 1.8)
            }
        }
        context.stroke(shaft, with: .color(color), lineWidth: lineWidth)
        if showsCap {
            var cap = Path()
            cap.move(to: CGPoint(x: x - 4.5, y: topY - 2))
            cap.addLine(to: CGPoint(x: x + 4.5, y: topY - 2))
            cap.addLine(to: CGPoint(x: x, y: topY + 5))
            cap.closeSubpath()
            context.fill(cap, with: .color(color))
        }
    }
}

/// Collapsible statistical diagnostics disclosure container for technical terms kept off primary chrome.
public struct GooseDisclosureSlot<Content: View>: View {
    @Environment(\.gooseCoreTheme) private var theme
    @State private var isExpanded: Bool
    private let title: String
    private let summary: String?
    private let content: () -> Content

    public init(
        _ title: String = "Statistical diagnostics",
        summary: String? = nil,
        initiallyExpanded: Bool = false,
        @ViewBuilder content: @escaping () -> Content
    ) {
        self.title = title
        self.summary = summary
        self._isExpanded = State(initialValue: initiallyExpanded)
        self.content = content
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Button {
                withAnimation(.easeOut(duration: 0.16)) { isExpanded.toggle() }
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: isExpanded ? "chevron.down" : "chevron.right")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(theme.inkTertiary)
                    Text(title)
                        .font(.system(size: 11, weight: .medium))
                        .foregroundStyle(theme.inkSecondary)
                    Spacer(minLength: 6)
                    if let summary {
                        Text(summary)
                            .font(.system(size: 10, weight: .medium, design: .monospaced))
                            .foregroundStyle(theme.inkTertiary)
                            .lineLimit(1)
                    }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("\(title), \(isExpanded ? "expanded" : "collapsed")")

            if isExpanded {
                content()
                    .transition(.opacity)
            }
        }
        .padding(.top, 4)
    }
}
