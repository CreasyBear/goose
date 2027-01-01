import GooseAppState

public func healthMonitor(_ query: DayQuery) async throws -> HealthMonitorRead {
    try await HealthMonitorRead.load(query)
}

public func stress(_ query: StressQuery) async throws -> StressRead {
    try await StressRead.load(query)
}

public func healthspan(_ query: HealthspanQuery) async throws -> HealthspanRead {
    try await HealthspanRead.load(query)
}
