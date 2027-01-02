import enum GooseAppState.DiagnosticsQuery
import typealias GooseAppState.DiagnosticsRead
import func GooseAppState.diagnostics

public func diagnostics(_ request: DiagnosticsQuery) async throws -> DiagnosticsRead {
    try await GooseAppState.diagnostics(request)
}
