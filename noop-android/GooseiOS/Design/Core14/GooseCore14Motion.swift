import GooseAppState
import SwiftUI

public enum Level: Sendable { case L0, L1, L2, L2_5, L3 }

public struct MotionPlan {
    public let durationMs: Int?
    public let stiffness: Double?
    public let damping: Double?
    public let translation: Double
    public let scale: Double
    public let alpha: Double
    public let scrim: Double
    public let peek: Double
    public let progress: Float
    public let animation: Animation?
}

extension GooseMotion {
    public static func resolve(level: Level, reduced: Bool, progress: Float?) -> MotionPlan {
        let fraction = reduced ? 1 : min(1, max(0, progress?.isFinite == true ? progress ?? 1 : 1))
        let p = Double(fraction)
        let tween: GooseTween?
        switch level {
        case .L0: tween = GooseMotionTokens.coreFade
        case .L1: tween = GooseMotionTokens.corePush
        case .L2: tween = nil
        case .L2_5: tween = GooseMotionTokens.coreDeck
        case .L3: tween = GooseMotionTokens.coreFeedback
        }
        let spring = GooseMotionTokens.coreRise
        let animated: Animation?
        if reduced {
            animated = nil
        } else if level == .L2_5, let tween {
            animated = .spring(duration: Double(tween.durationMillis) / 1000, bounce: 0)
        } else {
            animated = tween.map { animation($0) } ?? animation(spring)
        }
        let peek = level == .L2_5 ? GooseSpacing.corePeek * p : 0
        let scale: Double
        switch level {
        case .L2_5: scale = 1 - (1 - GooseMotionTokens.coreDeckScale) * p
        case .L3: scale = reduced ? 1 : 1 - (1 - GooseMotionTokens.pressScale) * p
        default: scale = 1
        }
        return MotionPlan(durationMs: reduced ? 0 : tween?.durationMillis,
                          stiffness: !reduced && level == .L2 ? spring.stiffness : nil,
                          damping: !reduced && level == .L2 ? 2 * spring.dampingRatio * spring.stiffness.squareRoot() : nil,
                          translation: level == .L1 ? GooseSpacing.coreShift * (1 - p) : -peek,
                          scale: scale, alpha: level == .L0 ? p : 1,
                          scrim: level == .L2 ? GooseMotionTokens.coreScrimAlpha * p : 0,
                          peek: peek, progress: fraction, animation: animated)
    }

    public static func detent(previous: Int64, next: Int64, elapsedMs: Int64, enabled: Bool) -> Bool {
        enabled && previous != next && elapsedMs >= 55
    }
}
