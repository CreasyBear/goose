// Selective imports keep the GooseAppState module distinct from its namesake enum.
import struct GooseAppState.TrendsQuery
import struct GooseAppState.TrendsRead
import struct GooseAppState.ExposureQuery
import struct GooseAppState.ExposureRead
import struct GooseAppState.DoseWeekQuery
import struct GooseAppState.DoseWeekRead
import struct GooseAppState.NightComparisonQuery
import struct GooseAppState.NightComparisonRead
import func GooseAppState.trends
import func GooseAppState.levelsAgainstMeasurements
import func GooseAppState.nightsAfterDoses
import func GooseAppState.nightComparisons

public func trends(_ request: TrendsQuery) async throws -> TrendsRead {
    try await GooseAppState.trends(request)
}

public func levelsAgainstMeasurements(_ request: ExposureQuery) async throws -> ExposureRead {
    try await GooseAppState.levelsAgainstMeasurements(request)
}

public func nightsAfterDoses(_ request: DoseWeekQuery) async throws -> DoseWeekRead {
    try await GooseAppState.nightsAfterDoses(request)
}

public func nightComparisons(_ request: NightComparisonQuery) async throws -> NightComparisonRead {
    try await GooseAppState.nightComparisons(request)
}
