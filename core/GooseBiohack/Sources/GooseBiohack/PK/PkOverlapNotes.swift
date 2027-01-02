import Foundation

/// Observational overlap categories from logged active windows and catalog label notes. No advice, no severity grades.
package enum PkOverlapNoteKind: Int, Sendable, Hashable, CaseIterable {
    case glp1OralAbsorptionTiming, multipleStimulantsPreSleep, ethanolCnsActiveOverlap
}

/// Active window of one logged compound instance.
struct PkActiveCompoundWindow: Sendable, Hashable {
    var compoundId: String
    var compoundName: String
    var route: Route?
    var takenAtEpochSec: Int64
    var activeStartEpochSec: Int64
    var activeEndEpochSec: Int64
    var category: PkCompoundCategory
    var qualitativeNotes: String
    var provenanceCitation: String
    var isStimulant: Bool
    var isCnsActive: Bool

    init(compoundId: String, compoundName: String, route: Route?, takenAtEpochSec: Int64, activeStartEpochSec: Int64,
                activeEndEpochSec: Int64, category: PkCompoundCategory = .supplementNootropic, qualitativeNotes: String = "",
                provenanceCitation: String = "", isStimulant: Bool = false, isCnsActive: Bool = false) throws {
        try pkRequire(!compoundId.isKotlinBlank, "compoundId must not be blank")
        try pkRequire(activeEndEpochSec >= activeStartEpochSec,
                      "activeEndEpochSec (\(activeEndEpochSec)) must be >= activeStartEpochSec (\(activeStartEpochSec))")
        self.compoundId = compoundId
        self.compoundName = compoundName
        self.route = route
        self.takenAtEpochSec = takenAtEpochSec
        self.activeStartEpochSec = activeStartEpochSec
        self.activeEndEpochSec = activeEndEpochSec
        self.category = category
        self.qualitativeNotes = qualitativeNotes
        self.provenanceCitation = provenanceCitation
        self.isStimulant = isStimulant
        self.isCnsActive = isCnsActive
    }
}

package struct PkOverlapNote: Sendable, Hashable {
    package var kind: PkOverlapNoteKind
    package var compoundIds: [String]
    package var overlapStartEpochSec: Int64
    package var overlapEndEpochSec: Int64
    package var headline: String
    package var detail: String
    package var citation: String
}

/// Swift port of `biohack-core` `PkOverlapNotes.kt`: deterministic lookup over active windows using catalog notes.
package enum PkOverlapNotes {
    package static let observationalFooter =
        "Derived from logged active windows and label reference notes — observational only, not medical advice."
    package static let preSleepStimulantWindowSec: Int64 = 6 * 3_600

    private static let knownStimulantIds: Set<String> = [PkCompoundCatalog.caffeine.id, PkCompoundCatalog.nicotineBuccal.id]
    private static let knownCnsActiveIds: Set<String> = [
        PkCompoundCatalog.caffeine.id, PkCompoundCatalog.lTheanine.id, PkCompoundCatalog.melatoninIR.id,
        PkCompoundCatalog.melatoninER.id, PkCompoundCatalog.alphaGPC.id, PkCompoundCatalog.lTyrosine.id,
        PkCompoundCatalog.rhodiolaRosea.id, PkCompoundCatalog.ashwagandha.id, PkCompoundCatalog.nicotineBuccal.id,
    ]

    private static func specIndex(_ catalog: [PkCompoundSpec]) -> [String: PkCompoundSpec] {
        // Kotlin `associateBy` keeps the last spec for a duplicate key.
        var map: [String: PkCompoundSpec] = [:]
        for spec in catalog { map[spec.id.lowercasedUS] = spec }
        return map
    }

    /// 1. Active GLP-1 during an oral dose: gastric emptying timing. 2. Two or more stimulants active within 6 h of
    /// bedtime. 3. Ethanol overlapping any CNS-active compound.
    static func findOverlaps(_ windows: [PkActiveCompoundWindow], catalog: [PkCompoundSpec] = PkCompoundCatalog.all,
                                    bedtimeEpochSec: Int64? = nil) -> [PkOverlapNote] {
        if windows.count < 2 { return [] }
        let specsById = specIndex(catalog)
        let enriched = windows.map { enrichWindow($0, specsById) }
        var notes: [PkOverlapNote] = []
        let ethanolId = PkCompoundCatalog.ethanol.id

        // 1. GLP-1 active during an oral dose.
        let glp1Windows = enriched.filter { isGlp1GastricEmptyingWindow($0, specsById) }
        let oralWindows = enriched.filter { $0.route == .oral }
        if !glp1Windows.isEmpty && !oralWindows.isEmpty {
            var matchedGlp1 = OrderedSet(), matchedOral = OrderedSet()
            var matchedGlp1Names = OrderedSet(), matchedOralNames = OrderedSet(), citations = OrderedSet()
            var minOverlapStart = Int64.max
            var maxOverlapEnd = Int64.min
            for g in glp1Windows {
                for o in oralWindows {
                    if g.compoundId.equalsIgnoreCase(o.compoundId) { continue }
                    guard let overlap = overlapInterval(g, o) else { continue }
                    if (o.takenAtEpochSec >= g.activeStartEpochSec && o.takenAtEpochSec <= g.activeEndEpochSec) || overlap.1 > overlap.0 {
                        // Bound the overlap to the ~4 h oral absorption window, skipping already-absorbed earlier doses.
                        let oralAbsStart = max(overlap.0, o.takenAtEpochSec)
                        let oralAbsEnd = min(overlap.1, o.takenAtEpochSec + 4 * 3_600)
                        if oralAbsEnd <= oralAbsStart { continue }
                        matchedGlp1.add(g.compoundId)
                        matchedOral.add(o.compoundId)
                        matchedGlp1Names.add(shortDisplayName(g.compoundId, g.compoundName))
                        matchedOralNames.add(shortDisplayName(o.compoundId, o.compoundName))
                        if !g.provenanceCitation.isKotlinBlank { citations.add(g.provenanceCitation) }
                        minOverlapStart = min(minOverlapStart, oralAbsStart)
                        maxOverlapEnd = max(maxOverlapEnd, oralAbsEnd)
                    }
                }
            }
            if !matchedGlp1.items.isEmpty && !matchedOral.items.isEmpty {
                var union = matchedGlp1
                for id in matchedOral.items { union.add(id) }
                let firstCitation = citations.items.first ?? ""
                notes.append(PkOverlapNote(
                    kind: .glp1OralAbsorptionTiming,
                    compoundIds: union.items.sorted(by: String.kotlinLess),
                    overlapStartEpochSec: minOverlapStart, overlapEndEpochSec: maxOverlapEnd,
                    headline: "GLP-1 peak window delays gastric emptying (oral absorption timing)",
                    detail: "\(matchedGlp1Names.items.joined(separator: ", ")) active during oral \(matchedOralNames.items.joined(separator: ", ")) window — FDA label notes delayed gastric emptying can shift oral absorption timing.",
                    citation: firstCitation.isKotlinBlank ? "FDA DailyMed Prescribing Information §12.2, §12.3" : firstCitation))
            }
        }

        // 2. Two or more stimulants active within 6 h of bedtime.
        if let bedtime = bedtimeEpochSec {
            let preSleepStart = bedtime - preSleepStimulantWindowSec
            var groups: [(String, PkActiveCompoundWindow)] = []  // Kotlin `groupBy` keeps first-seen key order.
            for w in enriched where isStimulantWindow(w, specsById) && w.activeEndEpochSec >= preSleepStart && w.activeStartEpochSec <= bedtime {
                let key = w.compoundId.lowercasedUS
                if let i = groups.firstIndex(where: { $0.0 == key }) {
                    groups[i].1.activeStartEpochSec = min(groups[i].1.activeStartEpochSec, w.activeStartEpochSec)
                    groups[i].1.activeEndEpochSec = max(groups[i].1.activeEndEpochSec, w.activeEndEpochSec)
                } else {
                    groups.append((key, w))
                }
            }
            // Kotlin `sortedBy` is stable.
            let stimulantsNearBed = groups.map(\.1).enumerated()
                .sorted { String.kotlinLess($0.element.compoundId, $1.element.compoundId)
                    || ($0.element.compoundId == $1.element.compoundId && $0.offset < $1.offset) }
                .map(\.element)

            if stimulantsNearBed.count >= 2 {
                let overlapStart = stimulantsNearBed.map { max($0.activeStartEpochSec, preSleepStart) }.max() ?? 0
                let overlapEnd = stimulantsNearBed.map { min($0.activeEndEpochSec, bedtime) }.min() ?? 0
                let names = stimulantsNearBed.map { shortDisplayName($0.compoundId, $0.compoundName) }
                let citation = stimulantsNearBed.first { !$0.provenanceCitation.isKotlinBlank }?.provenanceCitation
                    ?? PkCompoundCatalog.caffeine.provenance.citation
                notes.append(PkOverlapNote(
                    kind: .multipleStimulantsPreSleep, compoundIds: stimulantsNearBed.map(\.compoundId),
                    overlapStartEpochSec: min(overlapStart, overlapEnd), overlapEndEpochSec: max(overlapStart, overlapEnd),
                    headline: "Multiple active stimulants near sleep window",
                    detail: "\(names.joined(separator: " & ")) both remain active within 6h of bedtime; clinical literature notes elevated sleep latency and reduced slow-wave sleep with late stimulant load.",
                    citation: citation))
            }
        }

        // 3. Ethanol overlapping a CNS-active compound.
        let ethanolWindows = enriched.filter { $0.compoundId.equalsIgnoreCase(ethanolId) }
        if !ethanolWindows.isEmpty {
            var cnsOverlaps: [(key: String, name: String, span: (Int64, Int64))] = []  // LinkedHashMap order
            for eth in ethanolWindows {
                for other in enriched {
                    if other.compoundId.equalsIgnoreCase(ethanolId) { continue }
                    if !isCnsActiveWindow(other, specsById) { continue }
                    guard let overlap = overlapInterval(eth, other) else { continue }
                    let key = other.compoundId.lowercasedUS
                    let name = shortDisplayName(other.compoundId, other.compoundName)
                    if let i = cnsOverlaps.firstIndex(where: { $0.key == key }) {
                        let existing = cnsOverlaps[i].span
                        cnsOverlaps[i] = (key, name, (min(existing.0, overlap.0), max(existing.1, overlap.1)))
                    } else {
                        cnsOverlaps.append((key, name, overlap))
                    }
                }
            }
            if !cnsOverlaps.isEmpty {
                let otherIds = cnsOverlaps.map(\.key).sorted(by: String.kotlinLess)
                let otherNames = otherIds.compactMap { id in cnsOverlaps.first { $0.key == id }?.name }
                var ids = OrderedSet()
                for id in [ethanolId] + otherIds { ids.add(id) }
                notes.append(PkOverlapNote(
                    kind: .ethanolCnsActiveOverlap, compoundIds: ids.items.sorted(by: String.kotlinLess),
                    overlapStartEpochSec: cnsOverlaps.map(\.span.0).min() ?? 0,
                    overlapEndEpochSec: cnsOverlaps.map(\.span.1).max() ?? 0,
                    headline: "Alcohol active alongside \(otherNames.joined(separator: " & "))",
                    detail: "Active windows overlap for Alcohol and \(otherNames.joined(separator: ", ")); clinical reference notes ethanol saturable ADH clearance alters nocturnal RHR, REM, and CNS arousal.",
                    citation: PkCompoundCatalog.ethanol.provenance.citation))
            }
        }

        // Stable sort by kind, start, joined ids.
        return notes.enumerated().sorted { a, b in
            let x = a.element, y = b.element
            if x.kind.rawValue != y.kind.rawValue { return x.kind.rawValue < y.kind.rawValue }
            if x.overlapStartEpochSec != y.overlapStartEpochSec { return x.overlapStartEpochSec < y.overlapStartEpochSec }
            let xj = x.compoundIds.joined(separator: ","), yj = y.compoundIds.joined(separator: ",")
            if xj != yj { return String.kotlinLess(xj, yj) }
            return a.offset < b.offset
        }.map(\.element)
    }

    /// Active windows from logged `doses` and solved curves. `curvesByCompoundId` is ordered (Kotlin iterates a
    /// `LinkedHashMap`), so pass pairs in the order Android builds them.
    package static func findOverlapsFromCurves(_ doses: [DoseEvent], curvesByCompoundId: [(String, PkCurveResult)],
                                              catalog: [PkCompoundSpec] = PkCompoundCatalog.all,
                                              bedtimeEpochSec: Int64? = nil) throws -> [PkOverlapNote] {
        let specsById = specIndex(catalog)
        var windows: [PkActiveCompoundWindow] = []

        var dosesByCanonicalId: [(String, [DoseEvent])] = []
        for ev in doses where !ev.doseUnknown {
            let key = PkCompoundCatalog.findByIdOrAlias(ev.compoundId)?.id
                ?? DoseWikiCatalogParser.findByIdOrAlias(catalog, ev.compoundId)?.id
                ?? ev.compoundId.kotlinTrimmed.lowercasedUS
            if let i = dosesByCanonicalId.firstIndex(where: { $0.0 == key }) { dosesByCanonicalId[i].1.append(ev) } else { dosesByCanonicalId.append((key, [ev])) }
        }
        func dosesFor(_ cid: String) -> [DoseEvent] { dosesByCanonicalId.first { $0.0 == cid }?.1 ?? [] }
        func latest(_ group: [DoseEvent]) -> DoseEvent? {
            group.reduce(nil) { (best: DoseEvent?, d) in best.map { d.takenAtEpochSec > $0.takenAtEpochSec ? d : $0 } ?? d }
        }

        for (cid, curve) in curvesByCompoundId {
            let spec = specsById[cid.lowercasedUS]
            let compoundDoses = dosesFor(cid)
            let latestDose = latest(compoundDoses)
            let route = latestDose?.recordedRoute
            let takenAt = latestDose?.takenAtEpochSec ?? 0
            let name = spec?.name ?? latestDose?.compoundName ?? cid
            let shortHalfLife = (spec?.halfLifeHours ?? 0.0) < 24.0

            var activeSpan: (Int64, Int64)? = nil
            switch curve {
            case .systemicMass(let c):
                let threshold = activeThresholdFor(spec, c.peakCanonical)
                let curveStart = c.points.first?.epochSec ?? 0
                let curveEnd = c.points.last?.epochSec ?? Int64.max
                let sameDayEarliest = compoundDoses.map(\.takenAtEpochSec).filter { $0 >= curveStart && $0 <= curveEnd }.min()
                let minEpoch = sameDayEarliest != nil && shortHalfLife ? sameDayEarliest! : Int64.min
                let activePts = c.points.filter {
                    $0.epochSec >= minEpoch && kotlinMax($0.centralCanonical, $0.centralHighCanonical ?? 0.0) >= threshold
                }
                if let first = activePts.first, let last = activePts.last {
                    let startSec = if let e = sameDayEarliest, shortHalfLife { min(e, first.epochSec) } else { first.epochSec }
                    activeSpan = (startSec, last.epochSec)
                }
            case .ethanolBac(let c):
                let activePts = c.points.filter {
                    kotlinMax($0.michaelisMentenGdL, $0.mmHighGdL ?? 0.0) >= PkEthanolModel.defaultClearThresholdGdL
                }
                if let first = activePts.first, let last = activePts.last { activeSpan = (first.epochSec, last.epochSec) }
            case .phaseEnvelope(let c):
                let activePts = c.points.filter { kotlinMax($0.centralCanonical, $0.centralHighCanonical ?? 0.0) >= 0.05 }
                if let first = activePts.first, let last = activePts.last { activeSpan = (first.epochSec, last.epochSec) }
            case .nonKinetic(let c):
                if let gi = c.absorptionWindowHours, takenAt > 0 { activeSpan = (takenAt, takenAt + (gi.upperBound * 3_600.0).kotlinToLong) }
            case .saturationTimeline:
                activeSpan = nil
            }

            if let span = activeSpan, span.1 >= span.0 {
                windows.append(try PkActiveCompoundWindow(
                   compoundId: cid, compoundName: name, route: route, takenAtEpochSec: takenAt > 0 ? takenAt : span.0,
                   activeStartEpochSec: span.0, activeEndEpochSec: span.1, category: spec?.category ?? .supplementNootropic,
                   qualitativeNotes: spec?.qualitativeNotes ?? "", provenanceCitation: spec?.provenance.citation ?? "",
                   isStimulant: isStimulantSpec(cid, spec), isCnsActive: isCnsActiveSpec(cid, spec)))
            }
        }

        // Oral doses without a curve (e.g. Mg / Vit D) still count against an active GLP-1.
        let coveredIds = Set(windows.map { $0.compoundId.lowercasedUS })
        for (cid, group) in dosesByCanonicalId {
            if coveredIds.contains(cid.lowercasedUS) { continue }
            let spec = specsById[cid.lowercasedUS]
            guard let latestDose = latest(group), latestDose.recordedRoute == .oral else { continue }
            windows.append(try PkActiveCompoundWindow(
                compoundId: cid, compoundName: spec?.name ?? latestDose.compoundName, route: .oral,
                takenAtEpochSec: latestDose.takenAtEpochSec, activeStartEpochSec: latestDose.takenAtEpochSec,
                activeEndEpochSec: latestDose.takenAtEpochSec + 2 * 3_600, category: spec?.category ?? .supplementNootropic,
                qualitativeNotes: spec?.qualitativeNotes ?? "", provenanceCitation: spec?.provenance.citation ?? "",
                isStimulant: isStimulantSpec(cid, spec), isCnsActive: isCnsActiveSpec(cid, spec)))
        }

        return findOverlaps(windows, catalog: catalog, bedtimeEpochSec: bedtimeEpochSec)
    }

    private static func enrichWindow(_ window: PkActiveCompoundWindow, _ specsById: [String: PkCompoundSpec]) -> PkActiveCompoundWindow {
        guard let spec = specsById[window.compoundId.lowercasedUS] else { return window }
        var w = window
        w.category = spec.category
        if w.qualitativeNotes.isKotlinBlank { w.qualitativeNotes = spec.qualitativeNotes }
        if w.provenanceCitation.isKotlinBlank { w.provenanceCitation = spec.provenance.citation }
        w.isStimulant = window.isStimulant || isStimulantSpec(spec.id, spec)
        w.isCnsActive = window.isCnsActive || isCnsActiveSpec(spec.id, spec)
        return w
    }

    private static func isGlp1GastricEmptyingWindow(_ window: PkActiveCompoundWindow, _ specsById: [String: PkCompoundSpec]) -> Bool {
        window.category == .glp1Incretin || specsById[window.compoundId.lowercasedUS]?.category == .glp1Incretin
            || window.qualitativeNotes.containsIgnoreCase("gastric emptying")
    }

    private static func isStimulantWindow(_ window: PkActiveCompoundWindow, _ specsById: [String: PkCompoundSpec]) -> Bool {
        if window.isStimulant { return true }
        return isStimulantSpec(window.compoundId, specsById[window.compoundId.lowercasedUS])
            || window.qualitativeNotes.containsIgnoreCase("stimulant")
            || window.qualitativeNotes.containsIgnoreCase("sympathetic stimulator")
    }

    private static func isStimulantSpec(_ compoundId: String, _ spec: PkCompoundSpec?) -> Bool {
        if knownStimulantIds.contains(compoundId.lowercasedUS) { return true }
        guard let spec else { return false }
        return spec.qualitativeNotes.containsIgnoreCase("stimulant") || spec.qualitativeNotes.containsIgnoreCase("sympathetic stimulator")
            || spec.qualitativeNotes.containsIgnoreCase("eugeroic")
    }

    private static func isCnsActiveWindow(_ window: PkActiveCompoundWindow, _ specsById: [String: PkCompoundSpec]) -> Bool {
        if window.isCnsActive || window.isStimulant { return true }
        return isCnsActiveSpec(window.compoundId, specsById[window.compoundId.lowercasedUS])
    }

    private static func isCnsActiveSpec(_ compoundId: String, _ spec: PkCompoundSpec?) -> Bool {
        let idLower = compoundId.lowercasedUS
        if idLower == PkCompoundCatalog.ethanol.id { return false }
        if knownCnsActiveIds.contains(idLower) { return true }
        guard let spec else { return false }
        if spec.provenance.sourceTier == .dosewikiCC0 { return true }
        return isStimulantSpec(idLower, spec) || spec.qualitativeNotes.containsIgnoreCase("sleep")
            || spec.qualitativeNotes.containsIgnoreCase("sedat") || spec.qualitativeNotes.containsIgnoreCase("blood-brain barrier")
    }

    private static func activeThresholdFor(_ spec: PkCompoundSpec?, _ peakCanonical: Double) -> Double {
        if peakCanonical <= 0.0 || !peakCanonical.isFinite { return Double.greatestFiniteMagnitude }
        if let explicit = spec?.clearanceThresholdCanonical ?? spec?.bedtimeCautionCanonicalMg, explicit > 0.0 {
            return kotlinMin(explicit * 0.5, peakCanonical * 0.10).coerceAtLeast(1e-6)
        }
        return (peakCanonical * 0.08).coerceAtLeast(1e-6)
    }

    private static func overlapInterval(_ a: PkActiveCompoundWindow, _ b: PkActiveCompoundWindow) -> (Int64, Int64)? {
        let start = max(a.activeStartEpochSec, b.activeStartEpochSec)
        let end = min(a.activeEndEpochSec, b.activeEndEpochSec)
        return end >= start ? (start, end) : nil
    }

    private static func shortDisplayName(_ compoundId: String, _ rawName: String) -> String {
        switch compoundId.lowercasedUS {
        case PkCompoundCatalog.ethanol.id: return "Alcohol"
        case PkCompoundCatalog.semaglutideSC.id: return "Sema SC"
        case PkCompoundCatalog.semaglutideOral.id: return "Sema Oral"
        default:
            let short = rawName.substringBefore(" (").kotlinTrimmed
            return short.isEmpty ? rawName : short
        }
    }
}

/// Kotlin `linkedSetOf<String>()`: insertion-ordered, unique.
private struct OrderedSet {
    private(set) var items: [String] = []
    private var seen: Set<String> = []
    mutating func add(_ s: String) { if seen.insert(s).inserted { items.append(s) } }
}
