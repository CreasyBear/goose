import GooseAppState

public func widget(_ request: WidgetRequest) async throws -> WidgetProjection {
    try await GooseAppState.widget(request)
}

public func applyWidget(_ command: WidgetCommand) async throws -> WidgetCommandReceipt {
    try await GooseAppState.applyWidget(command)
}
