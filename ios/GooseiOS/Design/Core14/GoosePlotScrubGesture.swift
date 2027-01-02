#if !GOOSE_CORE14_WIDGET
import SwiftUI
import UIKit

/// Scroll-safe scrub arbitration shared by both plot engines.
///
/// A touch starts undecided. A deliberate hold (200 ms) or a drag the engine's gate calls a scrub engages it and
/// cancels the parent scroll view's pan; a drag the gate calls vertical hands the touch back to the page scroll.
/// The geometry of that decision lives in each engine (`CorePlotGestureGate.linearIntent` / `circularIntent`).
struct PlotScrubGestures: ViewModifier {
    let kind: PlotScrubKind
    let enabled: Bool
    let size: CGSize
    let onScrub: (CGPoint) -> Void
    let onEnd: () -> Void

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content.gesture(PlotScrubRecognizer(kind: kind, enabled: enabled, fallbackSize: size,
                                                onScrub: onScrub, onEnd: onEnd))
        } else {
            content.modifier(PlotScrubFallback(kind: kind, enabled: enabled, size: size, onScrub: onScrub, onEnd: onEnd))
        }
    }
}

/// Selection haptic on every detent (a 15-minute dial tick, a new sample under the Cartesian needle).
@MainActor
final class PlotDetentFeedback {
    private let generator = UISelectionFeedbackGenerator()
    private var last: Int64?

    func detent(_ key: Int64?) {
        guard let key, key != last else { return }
        if last != nil, GooseVibration.isOn { generator.selectionChanged() }
        last = key
    }

    func reset() { last = nil }
}

private struct PlotScrubFallback: ViewModifier {
    let kind: PlotScrubKind
    let enabled: Bool
    let size: CGSize
    let onScrub: (CGPoint) -> Void
    let onEnd: () -> Void

    @GestureState private var touching = false
    @State private var engaged = false
    @State private var rejected = false

    func body(content: Content) -> some View {
        content
            .simultaneousGesture(
                DragGesture(minimumDistance: CorePlotGestureGate.minimumDistance(kind))
                    .updating($touching) { _, state, _ in state = true }
                    .onChanged { gesture in
                        guard enabled, !rejected else { return }
                        if !engaged {
                            switch CorePlotGestureGate.intent(kind, start: gesture.startLocation,
                                                              translation: gesture.translation, size: size) {
                            case .undecided: return
                            case .passToScroll: rejected = true; return
                            case .scrub: engaged = true
                            }
                        }
                        onScrub(gesture.location)
                    }
                    .onEnded { _ in finish() },
                including: enabled ? .all : .none
            )
            .onChange(of: touching) { _, isTouching in
                if !isTouching { finish() }
            }
    }

    private func finish() {
        if engaged { onEnd() }
        engaged = false
        rejected = false
    }
}

@available(iOS 18.0, *)
private struct PlotScrubRecognizer: UIGestureRecognizerRepresentable {
    let kind: PlotScrubKind
    let enabled: Bool
    let fallbackSize: CGSize
    let onScrub: (CGPoint) -> Void
    let onEnd: () -> Void

    func makeCoordinator(converter: CoordinateSpaceConverter) -> Coordinator { Coordinator() }

    func makeUIGestureRecognizer(context: Context) -> UILongPressGestureRecognizer {
        let press = UILongPressGestureRecognizer()
        press.minimumPressDuration = 0
        press.allowableMovement = .greatestFiniteMagnitude
        press.delegate = context.coordinator
        press.isEnabled = enabled
        context.coordinator.press = press
        sync(context.coordinator)
        return press
    }

    func updateUIGestureRecognizer(_ press: UILongPressGestureRecognizer, context: Context) {
        sync(context.coordinator)
        if press.isEnabled != enabled { press.isEnabled = enabled }
    }

    private func sync(_ coordinator: Coordinator) {
        coordinator.kind = kind
        coordinator.fallbackSize = fallbackSize
        coordinator.onScrub = onScrub
        coordinator.onEnd = onEnd
    }

    func handleUIGestureRecognizerAction(_ press: UILongPressGestureRecognizer, context: Context) {
        let coordinator = context.coordinator
        let local = context.converter.localLocation
        switch press.state {
        case .began:
            coordinator.start = press.location(in: press.view)
            coordinator.lastLocalLocation = local
            coordinator.engaged = false
            coordinator.scheduleHold()
        case .changed:
            coordinator.lastLocalLocation = local
            if coordinator.engaged {
                onScrub(local)
                return
            }
            guard let start = coordinator.start else { return }
            let current = press.location(in: press.view)
            let translation = CGSize(width: current.x - start.x, height: current.y - start.y)
            switch CorePlotGestureGate.intent(kind, start: start, translation: translation,
                                              size: press.view?.bounds.size ?? fallbackSize) {
            case .undecided: break
            case .scrub: coordinator.engage(at: local)
            case .passToScroll: coordinator.cancelToScroll()
            }
        case .ended, .cancelled, .failed:
            coordinator.finish()
        default:
            break
        }
    }

    @MainActor
    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        weak var press: UILongPressGestureRecognizer?
        var kind: PlotScrubKind = .cartesian
        var fallbackSize: CGSize = .zero
        var onScrub: ((CGPoint) -> Void)?
        var onEnd: (() -> Void)?
        var start: CGPoint?
        var lastLocalLocation: CGPoint = .zero
        var engaged = false
        private weak var scrollPan: UIPanGestureRecognizer?
        private var holdTask: Task<Void, Never>?

        deinit {
            MainActor.assumeIsolated {
                holdTask?.cancel()
                scrollPan?.removeTarget(self, action: nil)
            }
        }

        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            let size = gestureRecognizer.view?.bounds.size ?? fallbackSize
            return CorePlotGestureGate.shouldBegin(kind, at: gestureRecognizer.location(in: gestureRecognizer.view),
                                                   size: size)
        }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool {
            guard let pan = other as? UIPanGestureRecognizer, pan.view is UIScrollView else { return false }
            if scrollPan !== pan {
                scrollPan?.removeTarget(self, action: nil)
                pan.addTarget(self, action: #selector(scrollPanChanged(_:)))
                scrollPan = pan
            }
            return true
        }

        func scheduleHold() {
            holdTask?.cancel()
            holdTask = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: CorePlotGestureGate.deliberateHoldNanoseconds)
                guard !Task.isCancelled, let self, !self.engaged,
                      let press = self.press, press.state == .began || press.state == .changed else { return }
                if let pan = self.scrollPan, pan.state == .began || pan.state == .changed { return }
                self.engage(at: self.lastLocalLocation)
            }
        }

        func engage(at location: CGPoint) {
            holdTask?.cancel()
            holdTask = nil
            engaged = true
            if let pan = scrollPan {
                pan.isEnabled = false
                pan.isEnabled = true
            }
            onScrub?(location)
        }

        func cancelToScroll() {
            holdTask?.cancel()
            holdTask = nil
            start = nil
            if let press {
                press.isEnabled = false
                press.isEnabled = true
            }
        }

        func finish() {
            holdTask?.cancel()
            holdTask = nil
            start = nil
            if engaged {
                engaged = false
                onEnd?()
            }
        }

        /// The page scroll began first: a vertical drag yields to it, a horizontal-dominant (or on-ring) one wins.
        @objc private func scrollPanChanged(_ pan: UIPanGestureRecognizer) {
            guard pan.state == .began, !engaged,
                  let press, press.state == .began || press.state == .changed,
                  let start else { return }
            let at = press.location(in: press.view)
            let translation = CGSize(width: at.x - start.x, height: at.y - start.y)
            let size = press.view?.bounds.size ?? fallbackSize
            switch CorePlotGestureGate.intent(kind, start: start, translation: translation, size: size, minimumDistance: 0) {
            case .scrub: engage(at: at)
            case .passToScroll: cancelToScroll()
            case .undecided:
                if abs(translation.height) >= abs(translation.width) { cancelToScroll() } else { engage(at: at) }
            }
        }
    }
}
#endif
