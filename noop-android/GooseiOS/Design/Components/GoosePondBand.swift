import GooseAppState
import SwiftUI

/// The Pond as a scene at the end of Today, edge to edge, over the row that opens it. The twin of `GoosePondBand.kt`: same
/// name, same parameters, same sizes.
///
/// - `alive`: what the page knows, such as whether its tab is showing. The band adds reduced motion, low power mode and being
///   off the screen.
/// - `timeOfDay` and `mood`: the words in the row, "Night" and "asleep".
/// - `focus`: the goose's place in the scene, from 0 to 1 both ways, from the world's `gooseX` and `gooseY` through the projection
///   the scene draws with. With it the band is a near view: the scene gets a room twice as wide and twice as high, and the band
///   shows the part around the goose, which stands in the middle, 60% down. The view goes with it and stops at the edges of the
///   scene. Without it the band shows the whole Pond, small.
/// - `scene`: the live `GoosePondSceneView`, not a copy. It is never scaled, so its pixels stay whole. It is given false when the
///   band must be still, and whoever steps the Pond stops then.
///
/// Give it the full width of the page: its row keeps the side margin itself. It takes no touches of its own. A tap anywhere
/// opens the Pond.
struct GoosePondBand<Pond: View>: View {
    private let alive: Bool
    private let timeOfDay: String
    private let mood: String
    private let focus: (() -> UnitPoint)?
    private let open: () -> Void
    private let scene: (Bool) -> Pond

    private static var height: CGFloat { 232 }
    private static var fadeHeight: CGFloat { 24 }

    @Environment(\.gooseTheme) private var theme
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.gooseLowPowerMode) private var lowPowerMode
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var onScreen = false

    init(alive: Bool = true, timeOfDay: String, mood: String, focus: (() -> UnitPoint)? = nil, open: @escaping () -> Void,
         @ViewBuilder scene: @escaping (Bool) -> Pond) {
        self.alive = alive
        self.timeOfDay = timeOfDay
        self.mood = mood
        self.focus = focus
        self.open = open
        self.scene = scene
    }

    var body: some View {
        let moves = alive && onScreen && !reduceMotion && !lowPowerMode
        VStack(spacing: GooseSpacing.s12) {
            scene(moves)
                // The scene's own clock stops with the phase, and it holds the frame it has.
                .environment(\.scenePhase, moves ? scenePhase : .inactive)
                .modifier(GoosePondNearView(focus: focus))
                .frame(maxWidth: .infinity)
                .frame(height: Self.height)
                .clipped()
                .allowsHitTesting(false)
                .overlay(alignment: .top) { fade(from: .top, to: .bottom) }
                .overlay(alignment: .bottom) { fade(from: .bottom, to: .top) }
                .overlay { Color.clear.contentShape(Rectangle()).onTapGesture(perform: open) }
                .onGeometryChange(for: Bool.self, of: {
                    GooseTwinFrameSchedule.isOnScreen(viewport: $0.bounds(of: .scrollView), size: $0.size)
                }) { onScreen = $0 }
                // The row under it says the same and is the button.
                .accessibilityHidden(true)
            GooseListRow(title: "Pond", kind: .link("\(timeOfDay), \(mood)"), open: open)
                .padding(.horizontal, GooseSpacing.pageMargin)
        }
    }

    private func fade(from start: UnitPoint, to end: UnitPoint) -> some View {
        LinearGradient(colors: [theme.color(.page), theme.color(.page, opacity: 0)], startPoint: start, endPoint: end)
            .frame(height: Self.fadeHeight)
            .allowsHitTesting(false)
    }
}

/// The scene in a room twice as wide and twice as high as the band, moved so that the goose stands in the middle and 60% down.
/// Only this follows the goose, so the band and its row are not drawn again for it.
struct GoosePondNearView: ViewModifier {
    private static let times: CGFloat = 2
    private static let across: CGFloat = 0.5
    private static let down: CGFloat = 0.6

    @Environment(\.displayScale) private var displayScale

    let focus: (() -> UnitPoint)?

    func body(content: Content) -> some View {
        if let focus {
            GeometryReader { proxy in
                let band = proxy.size, corner = Self.corner(focus: focus(), band: band, displayScale: displayScale)
                content
                    .frame(width: band.width * Self.times, height: band.height * Self.times)
                    .offset(x: corner.x, y: corner.y)
            }
        } else {
            content
        }
    }

    /// Where the scene's upper left corner stands in the band: on a whole pixel, and never so far that the band shows past an edge
    /// of the scene.
    static func corner(focus: UnitPoint, band: CGSize, displayScale: CGFloat) -> CGPoint {
        func place(_ share: CGFloat, _ length: CGFloat, at: CGFloat) -> CGFloat {
            let wanted = length * at - (share.isFinite ? share : at) * length * times
            return (min(0, max(length - length * times, wanted)) * displayScale).rounded() / displayScale
        }
        return CGPoint(x: place(focus.x, band.width, at: across), y: place(focus.y, band.height, at: down))
    }
}
