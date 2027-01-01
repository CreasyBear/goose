import GooseAppState

public func setup(_ request: SetupQuery) -> SetupRead {
    GooseAppState.setup(request)
}
