import Foundation
import GooseBiohack

/// Mirror of a `WhoopStore.LabMarkerRow` so `GooseAppState` stays decoupled from `WhoopStore` SQLite handles.
public struct LabMarkerBridgeInput: Codable, Sendable, Hashable {
    public var id: String
    public var markerKey: String
    public var category: String
    public var dayIso: String
    public var takenAtEpochSec: Int64
    public var value: Double
    public var valueText: String?
    public var unit: String
    public var source: String
    public var note: String

    public init(id: String, markerKey: String, category: String = "", dayIso: String,
                takenAtEpochSec: Int64 = 0, value: Double, unit: String, source: String = "lab-book",
                note: String = "", valueText: String? = nil) {
        self.id = id
        self.markerKey = markerKey
        self.category = category
        self.dayIso = dayIso
        self.takenAtEpochSec = takenAtEpochSec
        self.value = value
        self.valueText = valueText
        self.unit = unit
        self.source = source
        self.note = note
    }
}

/// Longitudinal biomarker delta paired with empirical prior-interval compound exposure.
/// Strictly observational unless linked to a completed N-of-1 trial verdict.
public struct BiomarkerIntervalSummary: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var markerKey: String
    public var displayName: String
    public var unit: String
    public var latestDate: String
    public var latestValue: Double
    public var latestBand: String
    public var previousDate: String?
    public var previousValue: Double?
    public var absoluteDelta: Double?
    public var percentDelta: Double?
    public var linkedCompoundId: String?
    /// What was taken of the linked compound between the two dates, by day, in `meanDailyDoseUnit`. Nil when no dose of it can be
    /// added up, and then `dosesLeftOut` says why.
    public var meanDailyDoseCanonical: Double?
    /// The unit the linked compound is measured in: mg, or IU.
    public var meanDailyDoseUnit: DoseUnit?
    /// The doses between the two dates that are in neither the mean nor the exposure.
    public var dosesLeftOut: DosesLeftOut?
    public var cumulativeExposureAuc: Double?
    public var intervalAdherencePct: Double?
    public var activeProgramIds: [String]
    public var provenanceNote: String

    public init(markerKey: String, displayName: String, unit: String, latestDate: String,
                latestValue: Double, latestBand: String, previousDate: String? = nil,
                previousValue: Double? = nil, absoluteDelta: Double? = nil, percentDelta: Double? = nil,
                linkedCompoundId: String? = nil, meanDailyDoseCanonical: Double? = nil,
                meanDailyDoseUnit: DoseUnit? = nil, dosesLeftOut: DosesLeftOut? = nil,
                cumulativeExposureAuc: Double? = nil, intervalAdherencePct: Double? = nil,
                activeProgramIds: [String] = [], provenanceNote: String = "Changed over interval — observational") {
        self.markerKey = markerKey
        self.displayName = displayName
        self.unit = unit
        self.latestDate = latestDate
        self.latestValue = latestValue
        self.latestBand = latestBand
        self.previousDate = previousDate
        self.previousValue = previousValue
        self.absoluteDelta = absoluteDelta
        self.percentDelta = percentDelta
        self.linkedCompoundId = linkedCompoundId
        self.meanDailyDoseCanonical = meanDailyDoseCanonical
        self.meanDailyDoseUnit = meanDailyDoseUnit
        self.dosesLeftOut = dosesLeftOut
        self.cumulativeExposureAuc = cumulativeExposureAuc
        self.intervalAdherencePct = intervalAdherencePct
        self.activeProgramIds = activeProgramIds
        self.provenanceNote = provenanceNote
    }
}

public enum BiomarkerBridge {
    /// Lab Book mirrors append "qualifier:<" to the lab name. Free-form notes are not qualifiers.
    public static func labQualifier(_ note: String?) -> String {
        guard let note else { return "" }
        let token = note.components(separatedBy: " · ").last?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let op = token.hasPrefix("qualifier:") ? String(token.dropFirst("qualifier:".count)) : token
        return ["<", "<=", ">", ">=", "≤", "≥"].contains(op) ? op : ""
    }

    /// Unit-safe merge combining persisted `BiohackStore` panels and `WhoopStore.labMarker` rows into canonical panels.
    public static func mergeUnitSafe(panels: [BiomarkerPanel], labMarkers: [LabMarkerBridgeInput]) -> [BiomarkerPanel] {
        var labPanelsByKey: [String: [BiomarkerReading]] = [:]
        for row in labMarkers where row.value.isFinite && !row.markerKey.trimmingCharacters(in: .whitespaces).isEmpty {
            let spec = BiomarkerVault.specFor(row.markerKey)
            let resolvedKey = spec?.key ?? BiomarkerVault.canonicalMarkerKey(row.markerKey)
            let display = spec?.displayName ?? row.markerKey
            let panelKey = "\(row.dayIso)|\(row.source)"
            labPanelsByKey[panelKey, default: []].append(BiomarkerReading(
                markerKey: resolvedKey,
                displayName: display,
                value: row.value,
                unit: row.unit,
                date: row.dayIso,
                labName: row.source,
                qualifier: labQualifier(row.note),
                valueText: row.valueText
            ))
        }
        let labPanels = labPanelsByKey.keys.sorted().map { key -> BiomarkerPanel in
            let parts = key.split(separator: "|", maxSplits: 1).map(String.init)
            let day = parts.first ?? ""
            let lab = parts.count > 1 ? parts[1] : "lab-book"
            return BiomarkerPanel(panelId: "whoop-lab:\(key)", date: day, labName: lab,
                                  readings: labPanelsByKey[key] ?? [])
        }
        return BiomarkerVault.mergePanelsUnitSafe(primaryPanels: panels, secondaryPanels: labPanels)
    }

    private static let markerCompoundLinks: [String: [String]] = [
        "vitamin_d": ["vitamin_d3"],
        "omega_3": ["omega_3"],
        "hba1c": ["semaglutide_sc", "semaglutide_oral", "tirzepatide_sc", "liraglutide_sc"],
        "apob": ["omega_3", "semaglutide_sc", "tirzepatide_sc"],
        "hs_crp": ["omega_3", "semaglutide_sc", "tirzepatide_sc", "ashwagandha"],
        "cortisol": ["ashwagandha", "rhodiola_rosea", "l_theanine", "caffeine"],
    ]

    /// Computes longitudinal biomarker deltas paired with actual prior-interval `[prevDate .. latestDate]` exposure.
    public static func computeIntervalDeltas(
        panels: [BiomarkerPanel],
        labMarkers: [LabMarkerBridgeInput] = [],
        doses: [DoseEvent] = [],
        specs: [PkCompoundSpec] = [],
        schedules: [DoseSchedule] = [],
        zone: PkZone = .utc
    ) throws -> [BiomarkerIntervalSummary] {
        let merged = mergeUnitSafe(panels: panels, labMarkers: labMarkers)
        let deltas = BiomarkerVault.measuredDeltas(merged)
        guard !deltas.isEmpty else { return [] }

        let allSpecs = specs.isEmpty ? PkCompoundCatalog.all : specs
        var summaries: [BiomarkerIntervalSummary] = []
        for delta in deltas {
            var linkedCid: String? = nil
            var meanDailyDose: Double? = nil
            var meanDailyDoseUnit: DoseUnit? = nil
            var dosesLeftOut: DosesLeftOut? = nil
            var cumulativeAuc: Double? = nil
            var adherencePct: Double? = nil
            var activePrograms: [String] = []

            if let prevIso = delta.previousDate,
               let startDate = PkLocalDate(iso: prevIso),
               let endDate = PkLocalDate(iso: delta.latestDate),
               endDate.epochDay >= startDate.epochDay {
                let candidates = markerCompoundLinks[delta.markerKey] ?? []
                let lookbackDays = max(1, Int(endDate.epochDay - startDate.epochDay + 1))
                let winStart = zone.epochSec(ofLocalSeconds: startDate.epochDay * 86_400)
                let winEnd = zone.epochSec(ofLocalSeconds: (endDate.epochDay + 1) * 86_400) - 1

                let taken = try candidates.compactMap { cid -> (spec: PkCompoundSpec, all: [PkDoseInput], usable: [PkDoseInput], leftOut: DosesLeftOut?)? in
                    guard let spec = PkCompoundCatalog.spec(cid, customCompounds: allSpecs) else { return nil }
                    let all = try doses.filter { DoseDueSlots.canonicalCompoundId($0.compoundId).lowercased() == cid }.map { try $0.toPkDoseInput() }
                    let between = all.filter { $0.takenAtEpochSec >= winStart && $0.takenAtEpochSec <= winEnd }
                    let (usable, leftOut) = spec.usable(between)
                    return between.isEmpty ? nil : (spec, all, usable, leftOut)
                }
                // The first compound of this marker with a dose that can be added up, or else the first that was taken at all.
                if let link = taken.first(where: { !$0.usable.isEmpty }) ?? taken.first {
                    let spec = link.spec, cid = spec.id
                    linkedCid = cid
                    dosesLeftOut = link.leftOut
                    if !link.usable.isEmpty {
                        meanDailyDose = link.usable.reduce(0.0) { $0 + $1.quantity.toCanonical() } / Double(lookbackDays)
                        meanDailyDoseUnit = spec.unitFamily.canonicalUnit
                    }
                    let matchingScheds = schedules.filter {
                        $0.active && DoseDueSlots.canonicalCompoundId($0.compoundId).lowercased() == cid
                    }
                    for s in matchingScheds {
                        if let pid = s.programId, !activePrograms.contains(pid) { activePrograms.append(pid) }
                    }
                    if !matchingScheds.isEmpty {
                        let adh = try AdherenceCalendarEvaluator.evaluate(
                            schedules: matchingScheds, doses: doses,
                            fromDayIso: prevIso, toDayIso: delta.latestDate, todayIso: delta.latestDate, zone: zone)
                        adherencePct = adh.programAdherencePct
                    }
                    let days = (startDate.epochDay...endDate.epochDay).map { PkLocalDate(epochDay: $0) }
                    let evals = try PkDailyExposureSummary.evaluate(compound: spec, doses: link.all, days: days, zone: zone)
                    let aucSum = evals.reduce(0.0) { $0 + $1.auc24CanonicalHours }
                    if aucSum > 0 { cumulativeAuc = aucSum }
                }
            }

            summaries.append(BiomarkerIntervalSummary(
                markerKey: delta.markerKey,
                displayName: delta.displayName,
                unit: delta.unit,
                latestDate: delta.latestDate,
                latestValue: delta.latestValue,
                latestBand: delta.latestBand.rawValue,
                previousDate: delta.previousDate,
                previousValue: delta.previousValue,
                absoluteDelta: delta.absoluteDelta,
                percentDelta: delta.percentDelta,
                linkedCompoundId: linkedCid,
                meanDailyDoseCanonical: meanDailyDose,
                meanDailyDoseUnit: meanDailyDoseUnit,
                dosesLeftOut: dosesLeftOut,
                cumulativeExposureAuc: cumulativeAuc,
                intervalAdherencePct: adherencePct,
                activeProgramIds: activePrograms,
                provenanceNote: delta.previousDate != nil
                    ? "Changed over interval — observational unless tied to an N-of-1 trial"
                    : "Single baseline panel — follow-up needed for interval delta"
            ))
        }
        return summaries
    }
}
