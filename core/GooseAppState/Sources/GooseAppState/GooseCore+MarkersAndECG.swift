import Foundation
import GooseBiohack
import StrandCore
import WhoopStore

public enum MarkerQuery: Sendable {
    case snapshot([BiomarkerDrawPointV4])
    case panels(primary: [BiomarkerPanel], secondary: [BiomarkerPanel])
}

public struct MarkerRead: Sendable {
    public let draws: [BiomarkerDrawPointV4]
}

/// Frozen snapshots already contain interval answers. Live reads use the vault's
/// canonical draw per date, retaining alternate source units in the history.
public func bloodMarkers(_ query: MarkerQuery) async throws -> MarkerRead {
    try Task.checkCancellation()
    let draws: [BiomarkerDrawPointV4]
    switch query {
    case .snapshot(let frozen):
        // Older snapshots can carry a numeric bound alongside the reported text. Normalize
        // before indexing dates so that neither side of a comparison can use that bound.
        draws = frozen.map { raw in
            guard let limit = BiomarkerReading.limitText(raw.valueText) else { return raw }
            var draw = raw
            draw.value = nil
            draw.valueText = limit
            draw.band = .qualitative
            draw.previousDate = nil
            return draw
        }
    case .panels(let primary, let secondary):
        let panels = BiomarkerVault.mergePanelsUnitSafe(primaryPanels: primary, secondaryPanels: secondary)
        let deltas = Dictionary(uniqueKeysWithValues: BiomarkerVault.measuredDeltas(panels).map { ($0.markerKey, $0) })
        draws = panels.flatMap(\.readings).map { r in
            let limit = r.reportedLimit
            let measured = limit == nil && r.value.isFinite
            let delta = deltas[r.markerKey].flatMap { d in
                measured && d.latestDate == r.date && d.unit == r.unit && d.latestValue == r.value ? d : nil
            }
            return BiomarkerDrawPointV4(
                markerKey: r.markerKey, displayName: r.displayName, date: r.date,
                value: measured ? r.value : nil, valueText: limit ?? r.valueText, unit: r.unit,
                band: measured ? BiomarkerBandV4(BiomarkerVault.classify(r.markerKey, r.value)) : .qualitative,
                referenceText: r.referenceText, previousDate: delta?.previousDate,
                absoluteDelta: delta?.absoluteDelta, percentDelta: delta?.percentDelta)
        }
    }
    let valid = draws.filter {
        !$0.markerKey.isEmpty && !$0.date.isEmpty && ($0.value?.isFinite == true || $0.valueText?.isEmpty == false)
    }
    let byMarker = Dictionary(grouping: valid, by: \.markerKey)
    var result: [BiomarkerDrawPointV4] = []
    for key in byMarker.keys.sorted() {
        try Task.checkCancellation()
        let history = (byMarker[key] ?? []).sorted { $0.date < $1.date }
        let byDay = Dictionary(grouping: history, by: \.date)
        for var draw in history {
            if draw.value?.isFinite != true { draw.value = nil }
            let prior = draw.previousDate.flatMap { byDay[$0] }
            if draw.value == nil || draw.absoluteDelta?.isFinite != true ||
                (draw.previousDate ?? draw.date) >= draw.date ||
                prior?.contains(where: { $0.value?.isFinite == true && BiomarkerVault.areUnitsCompatible($0.unit, draw.unit) }) != true {
                draw.absoluteDelta = nil
                draw.percentDelta = nil
            }
            result.append(draw)
        }
    }
    return MarkerRead(draws: result)
}

public enum ECGQuery: Sendable {
    case unavailable
    case archive(store: WhoopStore, selectedID: String?)
}

public typealias ECGRead = ECGProjection

public struct ECGProjection: Sendable {
    public let archive: [CoreEcg.Row]
    public let detail: CoreEcg.Detail?
}

/// Opening the archive never reads packets. Only a selected, still-visible ID
/// authorizes a waveform read. Neither operation starts a hardware session.
public func ecg(_ query: ECGQuery) async throws -> ECGRead {
    try Task.checkCancellation()
    guard case .archive(let store, let id) = query else { return ECGRead(archive: [], detail: nil) }
    let rows = try await store.ecgReadings()
    try Task.checkCancellation()
    let archive = rows.map(CoreEcg.row)
    guard let id, let row = rows.first(where: { $0.id == id }) else {
        return ECGRead(archive: archive, detail: nil)
    }
    let packets = try await store.ecgReadingPackets(id: id)
    try Task.checkCancellation()
    return ECGRead(archive: archive, detail: CoreEcg.detail(row, packets: packets))
}
