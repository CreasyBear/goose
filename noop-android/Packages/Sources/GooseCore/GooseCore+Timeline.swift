import GooseAppState

public func timeline(_ request: TimelineQuery) async throws -> TimelineRead {
    try await GooseAppState.timeline(request)
}

public func latestCaffeine(_ request: TimelineQuery) async throws -> CaffeineFacts {
    try await GooseAppState.latestCaffeine(request)
}

public func rrHour(_ request: RRHourQuery) async throws -> RRHourRead {
    try await GooseAppState.rrHour(request)
}

public func rrTransport(_ request: RRCompareQuery) async throws -> RRTransportRead {
    try await GooseAppState.rrTransport(request)
}
