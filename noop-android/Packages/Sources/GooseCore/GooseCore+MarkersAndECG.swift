import enum GooseAppState.MarkerQuery
import struct GooseAppState.MarkerRead
import enum GooseAppState.ECGQuery
import typealias GooseAppState.ECGRead
import func GooseAppState.bloodMarkers
import func GooseAppState.ecg

public func bloodMarkers(_ query: MarkerQuery) async throws -> MarkerRead {
    try await GooseAppState.bloodMarkers(query)
}

public func ecg(_ query: ECGQuery) async throws -> ECGRead {
    try await GooseAppState.ecg(query)
}
