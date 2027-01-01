import Foundation
import GooseBiohack
import StrandCore

/// Behaviours a logged dose already answers (caffeine, alcohol, magnesium, melatonin, nicotine, GLP-1), derived per
/// `04:00` biological day from the dose log itself. One engine for every source: a live or sample bundle feeds it its
/// logged doses, a golden fixture its own dose marks, so Door 2's "From your doses" section and the check-in's
/// skipped questions read the same answer everywhere. Nothing is stored beside the doses: undo a dose and its answer
/// goes with it.
public enum BehaviourDoseDerivation {
    /// One behaviour a dose answers.
    public struct Rule: Sendable, Identifiable {
        public let id: String
        public let title: String
        /// The starter check-in questions this rule answers, which Behaviours therefore no longer asks.
        public let replacesQuestions: [String]
        /// Canonical compound ids (`DoseDueSlots.canonicalCompoundId`) that count, matched exactly.
        public let ids: Set<String>
        /// Canonical id prefixes that count (`magnesium` matches `magnesium_glycinate`).
        public let prefixes: [String]

        public func matches(_ canonicalId: String) -> Bool {
            ids.contains(canonicalId) || prefixes.contains { canonicalId.hasPrefix($0) }
        }

        public var replacedQuestionKeys: Set<String> {
            Set(replacesQuestions.map(JournalRead.normalize))
        }
    }

    public static let rules: [Rule] = [
        Rule(id: "caffeine", title: "Caffeine", replacesQuestions: ["Did you have caffeine late in the day?"],
             ids: ["caffeine"], prefixes: ["caffeine_"]),
        Rule(id: "alcohol", title: "Alcohol", replacesQuestions: ["Did you drink any alcohol?"],
             ids: ["ethanol", "alcohol"], prefixes: ["ethanol_"]),
        Rule(id: "magnesium", title: "Magnesium", replacesQuestions: ["Did you take magnesium?"],
             ids: [], prefixes: ["magnesium"]),
        Rule(id: "melatonin", title: "Melatonin", replacesQuestions: [], ids: [], prefixes: ["melatonin"]),
        Rule(id: "nicotine", title: "Nicotine", replacesQuestions: [], ids: [], prefixes: ["nicotine"]),
        Rule(id: "glp1", title: "GLP-1", replacesQuestions: [], ids: [],
             prefixes: ["tirzepatide", "semaglutide", "retatrutide", "liraglutide"]),
    ]

    /// Every starter question some rule answers, as written.
    public static var replacedQuestions: [String] { rules.flatMap(\.replacesQuestions) }

    /// Normalized starter question keys answered only by the `derived` rows actually present on a given day (`DC-P3FBW-215`).
    package static func suppressedQuestionKeys(for derived: [Derived]) -> Set<String> {
        let activeRuleIds = Set(derived.map(\.id))
        var keys = Set<String>()
        for rule in rules where activeRuleIds.contains(rule.id) {
            keys.formUnion(rule.replacedQuestionKeys)
        }
        return keys
    }

    /// True only when `item` (by canonical or alias) is answered by a derived dose row present on the day (`DC-P3FBW-215`).
    static func isAnsweredByDoses(_ item: JournalCatalogItem, derived: [Derived]) -> Bool {
        let keys = suppressedQuestionKeys(for: derived)
        guard !keys.isEmpty else { return false }
        return keys.contains { item.matchesNormalized($0) }
    }

    /// One logged intake: a dose with its amount, or a golden dose mark (time only, `amount` nil).
    public struct Intake: Codable, Sendable, Hashable {
        public var id: String
        public var compoundId: String
        public var takenAtEpochSec: Int64
        public var amount: Double?
        public var unit: DoseUnit?
        /// `GooseDoseRecord.utcOffsetSeconds`: the intake is on the day of that clock.
        public var utcOffsetSeconds: Int?
        public var route: Route?

        public init(id: String, compoundId: String, takenAtEpochSec: Int64, amount: Double? = nil, unit: DoseUnit? = nil,
                    utcOffsetSeconds: Int? = nil, route: Route? = nil) {
            self.id = id
            self.compoundId = compoundId
            self.takenAtEpochSec = takenAtEpochSec
            self.amount = amount
            self.unit = unit
            self.utcOffsetSeconds = utcOffsetSeconds
            self.route = route
        }

        /// Uses the dose's recorded capture offset when known, falling back to `zone` (`DC-P3FBW-215`).
        func effectiveZone(fallback zone: PkZone) -> PkZone {
            utcOffsetSeconds.map(PkZone.fixed(offsetSec:)) ?? zone
        }
    }

    /// One derived behaviour on one day, with the intakes that answered it (oldest first) and single provenance label.
    public struct Derived: Sendable, Hashable, Identifiable {
        public static let provenanceLabel = "Auto from Doses"

        public let id: String
        public let title: String
        public let dayIso: String
        public let intakes: [Intake]

        public init(id: String, title: String, dayIso: String, intakes: [Intake]) {
            self.id = id
            self.title = title
            self.dayIso = dayIso
            self.intakes = intakes
        }

        public var provenance: String { Self.provenanceLabel }

        public var doseIds: [String] { intakes.map(\.id) }

        /// Formats `"200 mg 09:00 · 100 mg 13:30"` using each intake's capture offset when known (`DC-P3FBW-215`).
        public func formattedDetail(fallbackZone: PkZone) -> String {
            intakes.map { intake in
                let zone = intake.effectiveZone(fallback: fallbackZone)
                let localSec = zone.localSeconds(atEpoch: intake.takenAtEpochSec)
                let secOfDay = Int(((localSec % 86_400) + 86_400) % 86_400)
                let h = secOfDay / 3_600
                let m = (secOfDay % 3_600) / 60
                let clock = "\(h < 10 ? "0" : "")\(h):\(m < 10 ? "0" : "")\(m)"
                guard let amount = intake.amount, let unit = intake.unit else { return clock }
                return "\(GooseFormatter.amount(amount, unit: unit).text) \(clock)"
            }.joined(separator: " · ")
        }
    }

    /// Every logged dose once (a dose present in several input lists is the same dose), with its amount and capture offset.
    public static func intakes(doses: [GooseDoseRecord]) -> [Intake] {
        var seen = Set<String>()
        return doses.filter { seen.insert($0.id.isEmpty ? "\($0.compoundId)@\($0.takenAtEpochSec)" : $0.id).inserted }
            .map { Intake(id: $0.id, compoundId: $0.compoundId, takenAtEpochSec: $0.takenAtEpochSec,
                          amount: $0.amount, unit: $0.unit, utcOffsetSeconds: $0.utcOffsetSeconds, route: $0.route) }
    }

    /// A golden fixture's dose marks: the instant and compound the file pins, no amount (the contract carries none).
    public static func intakes(marks: [TodaySnapshot.DoseMark]) -> [Intake] {
        var seen = Set<String>()
        return marks.compactMap { mark in
            let id = "\(mark.compoundId)@\(mark.takenAtEpochSec)"
            guard seen.insert(id).inserted else { return nil }
            return Intake(id: id, compoundId: mark.compoundId, takenAtEpochSec: mark.takenAtEpochSec)
        }
    }

    /// The derived behaviours of `dayIso` (a `04:00` biological day where each dose was taken, using its capture offset when known and `zone` otherwise):
    /// one row per rule with at least one intake that day, never two rows for one behaviour. A `02:15` dose belongs to the day that opened at `04:00`.
    public static func derive(_ intakes: [Intake], dayIso: String, zone: PkZone) -> [Derived] {
        var uniqueIds = Set<String>()
        let deduplicated = intakes.filter { intake in
            let key = intake.id.isEmpty ? "\(intake.compoundId)@\(intake.takenAtEpochSec)" : intake.id
            return uniqueIds.insert(key).inserted
        }
        let day = deduplicated.filter {
            DoseDueSlots.logicalDay(nowSec: $0.takenAtEpochSec, zone: $0.effectiveZone(fallback: zone)).description == dayIso
        }
            .sorted { $0.takenAtEpochSec == $1.takenAtEpochSec ? $0.id < $1.id : $0.takenAtEpochSec < $1.takenAtEpochSec }
        return rules.compactMap { rule in
            let hits = day.filter { rule.matches(DoseDueSlots.canonicalCompoundId($0.compoundId)) }
            guard !hits.isEmpty else { return nil }
            return Derived(id: rule.id, title: rule.title, dayIso: dayIso, intakes: hits)
        }
    }
}
