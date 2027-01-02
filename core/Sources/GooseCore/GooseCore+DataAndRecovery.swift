import GooseAppState

public func dataSettings(_ request: DataSettingsQuery) async throws -> DataSettingsRead {
    try await DataSettingsRead.load(request)
}

public func recoveryState(_ snapshot: RecoverySnapshot) -> RecoveryRead {
    RecoveryRead.project(snapshot)
}
