import SwiftUI
import UIKit

extension View {
    /// A scrub that tracks from touch-down, like `DragGesture(minimumDistance: 0)`, inside `GooseScreen`'s vertical
    /// `ScrollView` (D49-2): a stroke that starts vertical goes to the scroll view and ends the scrub, a horizontal one
    /// stays with the scrub and the page does not move. `location` is in this view's local space; `onEnded` says
    /// whether the touch was taken away (`cancelled`) rather than lifted.
    /// On iOS 18+ a SwiftUI drag here (`.gesture` or `.simultaneousGesture`) wins the touch outright, so the page could
    /// not be scrolled from a scrubber; a UIKit recognizer that runs beside the scroll view's pan decides it instead.
    ///
    /// The gesture is always attached, so flipping `isEnabled` keeps the view's identity, and a flip during a touch
    /// cancels it through `onEnded(true)` instead of dropping the end.
    func gooseScrub(isEnabled: Bool = true, onChanged: @escaping (CGPoint) -> Void,
                    onEnded: @escaping (_ cancelled: Bool) -> Void) -> some View {
        modifier(GooseScrubModifier(isEnabled: isEnabled, onChanged: onChanged, onEnded: onEnded))
    }
}

/// One modifier for both OS paths. The OS never changes while the app runs, so the availability branch is fixed for
/// the process and never switches identity.
private struct GooseScrubModifier: ViewModifier {
    let isEnabled: Bool
    let onChanged: (CGPoint) -> Void
    let onEnded: (Bool) -> Void

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content.gesture(GooseScrubRecognizer(isEnabled: isEnabled, onChanged: onChanged, onEnded: onEnded))
        } else {
            content.modifier(GooseScrubDrag(isEnabled: isEnabled, onChanged: onChanged, onEnded: onEnded))
        }
    }
}

/// iOS 17: a drag beside the scroll view's own gesture; a drag the scroll took ends with `cancelled`. Disabled, the
/// drag is masked off (`including: .subviews`) rather than removed, which ends a running touch the same way.
private struct GooseScrubDrag: ViewModifier {
    let isEnabled: Bool
    let onChanged: (CGPoint) -> Void
    let onEnded: (Bool) -> Void

    @GestureState private var touching = false
    @State private var live = false

    func body(content: Content) -> some View {
        content
            .simultaneousGesture(DragGesture(minimumDistance: 0)
                .updating($touching) { _, state, _ in state = true }
                .onChanged { live = true; onChanged($0.location) }
                .onEnded { _ in live = false; onEnded(false) },
                including: isEnabled ? .all : .subviews)
            .onChange(of: touching) { _, isTouching in
                if !isTouching && live { live = false; onEnded(true) }
            }
    }
}

@available(iOS 18.0, *)
private struct GooseScrubRecognizer: UIGestureRecognizerRepresentable {
    let isEnabled: Bool
    let onChanged: (CGPoint) -> Void
    let onEnded: (Bool) -> Void

    func makeCoordinator(converter: CoordinateSpaceConverter) -> Coordinator { Coordinator() }

    func makeUIGestureRecognizer(context: Context) -> UILongPressGestureRecognizer {
        let press = UILongPressGestureRecognizer()
        press.minimumPressDuration = 0
        press.allowableMovement = .greatestFiniteMagnitude
        press.delegate = context.coordinator
        press.isEnabled = isEnabled
        context.coordinator.scrub = press
        return press
    }

    /// Disabling a running press cancels it, so the scrub still gets its `onEnded(true)`.
    func updateUIGestureRecognizer(_ press: UILongPressGestureRecognizer, context: Context) {
        if press.isEnabled != isEnabled { press.isEnabled = isEnabled }
    }

    func handleUIGestureRecognizerAction(_ press: UILongPressGestureRecognizer, context: Context) {
        switch press.state {
        case .began:
            context.coordinator.start = press.location(in: press.view)
            onChanged(context.converter.localLocation)
        case .changed:
            onChanged(context.converter.localLocation)
        case .ended:
            onEnded(false)
        default:
            onEnded(true)
        }
    }

    /// Lets the scroll view's pan run beside the scrub, then settles the stroke the moment that pan starts: vertical
    /// cancels the scrub (`onEnded`) and the page scrolls, horizontal cancels the pan and the page stays put.
    @MainActor
    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        weak var scrub: UIGestureRecognizer?
        var start: CGPoint?
        private weak var scrollPan: UIGestureRecognizer?

        // The pan does not retain its targets, and the scroll view can outlive this scrubber. UIKit and SwiftUI
        // release the coordinator on the main thread.
        deinit { MainActor.assumeIsolated { scrollPan?.removeTarget(self, action: nil) } }

        func gestureRecognizer(_ scrub: UIGestureRecognizer,
                               shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool {
            guard other is UIPanGestureRecognizer, other.view is UIScrollView else { return false }
            if scrollPan !== other {
                scrollPan?.removeTarget(self, action: nil)
                other.addTarget(self, action: #selector(scrollPanChanged(_:)))
                scrollPan = other
            }
            return true
        }

        @objc private func scrollPanChanged(_ pan: UIGestureRecognizer) {
            guard pan.state == .began, let scrub, scrub.state == .began || scrub.state == .changed, let start else { return }
            let at = scrub.location(in: scrub.view)
            // Toggling `isEnabled` cancels a running recognizer and re-arms it for the next touch.
            if abs(at.y - start.y) > abs(at.x - start.x) {
                scrub.isEnabled = false
                scrub.isEnabled = true
            } else {
                pan.isEnabled = false
                pan.isEnabled = true
            }
        }
    }
}
