import GooseDesignSystem
import GooseScreenInterfaces

/// Value-only screen composition descriptor depending exclusively on `GooseDesignSystem` and `GooseScreenInterfaces`.
public struct GooseScreenDescriptor: Equatable, Hashable, Sendable {
    public let context: ReadContext
    public let chrome: ScreenSurfaceChrome

    private init(context: ReadContext, chrome: ScreenSurfaceChrome) {
        self.context = context
        self.chrome = chrome
    }

    public static func bind(context: ReadContext) -> GooseScreenDescriptor {
        GooseScreenDescriptor(
            context: context,
            chrome: ScreenSurfaceChrome.resolve(for: context.day.loadState)
        )
    }
}
