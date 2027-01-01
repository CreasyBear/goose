import GooseScreenInterfaces

/// Value-only design-system presentation state built solely from `GooseScreenInterfaces`.
public struct ScreenSurfaceChrome: Equatable, Hashable, Sendable {
    public let loadState: LoadState
    public let showsPlaceholderSkeleton: Bool
    public let showsRetryAffordance: Bool

    private init(loadState: LoadState, showsPlaceholderSkeleton: Bool, showsRetryAffordance: Bool) {
        self.loadState = loadState
        self.showsPlaceholderSkeleton = showsPlaceholderSkeleton
        self.showsRetryAffordance = showsRetryAffordance
    }

    public static func resolve(for loadState: LoadState) -> ScreenSurfaceChrome {
        switch loadState {
        case .loading:
            return ScreenSurfaceChrome(loadState: loadState, showsPlaceholderSkeleton: true, showsRetryAffordance: false)
        case .missing, .ready:
            return ScreenSurfaceChrome(loadState: loadState, showsPlaceholderSkeleton: false, showsRetryAffordance: false)
        case .failed:
            return ScreenSurfaceChrome(loadState: loadState, showsPlaceholderSkeleton: false, showsRetryAffordance: true)
        }
    }
}
