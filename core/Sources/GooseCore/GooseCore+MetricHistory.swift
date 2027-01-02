import GooseAppState

public func metricHistory(_ query: MetricHistoryQuery) async throws -> MetricHistoryRead {
    try await MetricHistoryRead.load(query)
}
