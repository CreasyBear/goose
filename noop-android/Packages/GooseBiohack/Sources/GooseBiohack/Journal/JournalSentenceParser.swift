import Foundation

// `JournalSentenceParser.kt`: the offline, deterministic conversational check-in parser (clauses, clause-scoped
// negation, clock / dose cues, Starter-10 + custom catalog mapping), backed by `Pharmacokinetics`. Regexes run through
// `JavaRegex` (Java's ASCII `\d \s \w`); string keys compare as UTF-16 units, as Kotlin `String.equals` does.

/// Leaf descriptor of a journal catalog item.
package struct JournalCatalogDescriptor: Sendable, Hashable {
    package var canonical: String
    package var displayName: String
    package var aliases: [String]
    package var isNumeric: Bool
    package var unit: String?

    package init(canonical: String, displayName: String? = nil, aliases: [String] = [], isNumeric: Bool = false, unit: String? = nil) {
        self.canonical = canonical
        self.displayName = displayName ?? canonical
        self.aliases = aliases
        self.isNumeric = isNumeric
        self.unit = unit
    }
}

package enum JournalProposalOrigin: String, Sendable, Hashable, CaseIterable {
    case local = "LOCAL", coach = "COACH"
}

package struct JournalProposal: Sendable, Hashable {
    package var canonical: String
    package var displayName: String
    package var answeredYes: Bool
    package var numericValue: Double?
    package var noteSnippet: String?
    package var sourceClause: String
    package var origin: JournalProposalOrigin

    package init(canonical: String, displayName: String, answeredYes: Bool, numericValue: Double? = nil, noteSnippet: String? = nil,
                sourceClause: String, origin: JournalProposalOrigin = .local) {
        self.canonical = canonical
        self.displayName = displayName
        self.answeredYes = answeredYes
        self.numericValue = numericValue
        self.noteSnippet = noteSnippet
        self.sourceClause = sourceClause
        self.origin = origin
    }
}

package struct CaffeineDoseProposal: Sendable, Hashable {
    package var count: Int
    package var doseMgEach: Double
    package var inferredEpochSec: Int64
    package var label: String

    package var totalMg: Double { Double(count) * doseMgEach }
}

package struct MealTimingProposal: Sendable, Hashable {
    package var inferredEpochSec: Int64
    package var classification: MealTimingClass
    package var countsAsConfounder: Bool
}

package struct ParsedCheckInDraft: Sendable, Hashable {
    package var rawSentence: String
    package var journalProposals: [JournalProposal]
    package var caffeineDoses: [CaffeineDoseProposal]
    package var mealTiming: MealTimingProposal?
    package var unmatchedClauses: [String]
}

package enum JournalSentenceParser {
    package static let canonicalAlcohol = "Did you drink any alcohol?"
    package static let canonicalLateCaffeine = "Did you have caffeine late in the day?"
    package static let canonicalScreenInBed = "Did you view a screen in bed?"
    package static let canonicalLateMeal = "Did you eat close to bedtime?"
    package static let canonicalStressed = "Did you feel stressed?"
    package static let canonicalSauna = "Did you use a sauna?"
    package static let canonicalShareBed = "Did you share your bed?"
    package static let canonicalSick = "Did you feel sick or ill?"
    package static let canonicalMagnesium = "Did you take magnesium?"
    package static let canonicalReadBeforeBed = "Did you read before bed?"

    package static let starterCanonicals = [
        canonicalAlcohol, canonicalLateCaffeine, canonicalScreenInBed, canonicalLateMeal, canonicalStressed, canonicalSauna,
        canonicalShareBed, canonicalSick, canonicalMagnesium, canonicalReadBeforeBed,
    ]

    private static let starterDefaultDisplay: [String: String] = [
        canonicalAlcohol: "Alcohol", canonicalLateCaffeine: "Late caffeine", canonicalScreenInBed: "Screen in bed",
        canonicalLateMeal: "Late meal", canonicalStressed: "Stressed", canonicalSauna: "Sauna", canonicalShareBed: "Shared bed",
        canonicalSick: "Sick or ill", canonicalMagnesium: "Magnesium", canonicalReadBeforeBed: "Read before bed",
    ]

    private static let starterNormSet = Set(starterCanonicals.map { Array(normalizeKey($0).utf16) })

    private static func rx(_ p: String, _ ignoreCase: Bool = true) -> JavaRegex { JavaRegex(p, ignoreCase: ignoreCase) }

    // Pass 1: dotted meridiems ("9 p.m.") collapse before clause splitting.
    private static let dottedMeridiem = rx(#"(?<=\d|\s)([ap])\.m\.(?!\w)"#)
    // Pass 1: commas, semicolons, newlines, periods not between two digits, or conjunctions.
    private static let clauseSplit = rx(#"(?:\r?\n|[,;]|(?<!\d)\.(?!\d)|(?<=\d)\.(?!\d)|(?<!\d)\.(?=\d)|\b(?:and|but|then|plus)\b)"#)
    // Pass 2: clause-scoped negation (not the 0 in 9:00 or 0.5; handles "0mg").
    private static let negation = rx(#"(?:\b(?:no|not|didn['’]?t|don['’]?t|haven['’]?t|without|zero|skipped|avoided|none|never|cut\s+out)\b|(?<![:.\d])\b0(?:\.0+)?(?:mg|g|mcg|ug|ml|oz|iu)?\b(?![:.\d]))"#)
    // Pass 3: clock times and relative cues.
    private static let clock12h = rx(#"\b(\d{1,2})(?:[:.](\d{2}))?\s*(a\.?m\.?|p\.?m\.?)\b"#)
    private static let clockColon = rx(#"(?:\bat\s+)?\b(\d{1,2}):(\d{2})\b"#)
    private static let clockAtDot = rx(#"\bat\s+(\d{1,2})\.(\d{2})\b"#)
    private static let clockAtHour = rx(#"\bat\s+(\d{1,2})\b(?!\s*(?:mg|g|mcg|ug|ml|oz|iu|%|h|hr|hrs|hour|hours|min|mins|minute|minutes|x|times|cups?|shots?|glasses?|drinks?|beers?|coffees?|espressos?|teas?)\b)"#)
    private static let dose = rx(#"\b(\d+(?:\.\d+)?)\s*(mg|g|mcg|ug|ml|oz|iu)\b"#)
    private static let leadingQuestionPrefix = rx(#"^did\s+you\s+(?:drink\s+any|have|view\s+a|eat|feel|use\s+a|share\s+your|take|read|do|get|go|practice|try|experience)\s+"#)

    private static let wordCounts: [String: Int] = [
        "a": 1, "an": 1, "one": 1, "single": 1, "two": 2, "double": 2, "couple": 2, "three": 3, "triple": 3, "four": 4, "five": 5,
        "six": 6,
    ]

    // Starter lexicon.
    private static let decaf = rx(#"\bdecaf(?:feinated)?\b"#)
    private static let energyDrink = rx(#"\b(?:energy\s+drinks?|red\s+bulls?|monsters?|celsius)\b"#)
    private static let espresso = rx(#"\b(?:espressos?|espresso\s+shots?|coffee\s+shots?)\b"#)
    private static let shot = rx(#"\bshots?\b"#)
    private static let coffee = rx(#"\b(?:coffees?|lattes?|americanos?|cappuccinos?|flat\s+whites?|cold\s+brews?|macchiatos?)\b"#)
    private static let tea = rx(#"\b(?:matcha|green\s+tea|black\s+tea|iced\s+tea|chai|teas?)\b"#)
    private static let caffeineWord = rx(#"\bcaffein(?:e|ated)\b"#)
    private static let alcoholDirect = rx(#"\b(?:alcohol|beers?|wines?|cocktails?|whiskeys?|whiskys?|gin|vodka|tequila|rum|bourbon|champagne|cider|sake|booze)\b"#)
    private static let alcoholDrink = rx(#"(?<!\b(?:energy|sports|electrolyte|protein|water|soft|fizzy|recovery)\s)\bdrinks?\b"#)
    private static let alcoholSober = rx(#"\b(?:sober|alcohol[\s-]free|dry\s+day|teetotal)\b"#)
    private static let meal = rx(#"\b(?:dinner|supper|late\s+meal|early\s+meal|meal|ate|eat|eating|snack(?:ed|ing)?|dessert|food)\b"#)
    private static let fasted = rx(#"\b(?:fasted|fasting|early\s+dinner|early\s+meal)\b"#)
    private static let lateMealHint = rx(#"\b(?:late\s+(?:dinner|meal|supper|snack|eating|food)|ate\s+late|close\s+to\s+bed(?:time)?|before\s+bed|pre-?bed)\b"#)
    private static let stressedPos = rx(#"\b(?:stressed|stress|anxious|anxiety|overwhelmed|high\s+pressure|tense|burn(?:ed|t)\s+out)\b"#)
    private static let stressedNeg = rx(#"\b(?:calm|relaxed|low\s+stress|stress[\s-]free|unstressed)\b"#)
    private static let magnesium = rx(#"\b(?:magnesium|mag|glycinate|threonate)\b"#)
    private static let screenInBed = rx(#"\b(?:screens?\s+in\s+bed|phone\s+in\s+bed|scroll(?:ed|ing)\s+in\s+bed|tv\s+in\s+bed|laptop\s+in\s+bed|ipad\s+in\s+bed|doomscroll(?:ed|ing)?)\b"#)
    private static let sauna = rx(#"\b(?:sauna|steam\s+room|infrared\s+sauna)\b"#)
    private static let shareBedPos = rx(#"\b(?:shared?\s+(?:my\s+)?bed|partner\s+in\s+bed|slept\s+with\s+(?:my\s+)?partner)\b"#)
    private static let shareBedNeg = rx(#"\b(?:slept\s+alone|solo\s+sleep|bed\s+alone)\b"#)
    private static let sick = rx(#"\b(?:sick|ill|illness|fever|flu|sore\s+throat|unwell|headache|migraine|congested|runny\s+nose|nauseous)\b|\bcold\b(?!\s+(?:plunge|shower|bath|water|brew|exposure|tub|immersion|therapy|weather|room|air)\b)"#)
    private static let readBeforeBed = rx(#"\b(?:read(?:ing)?\s+before\s+bed|read(?:ing)?\s+in\s+bed|book\s+in\s+bed|read(?:ing)?\s+a\s+book)\b"#)
    private static let eveningContext = rx(#"\b(?:dinner|supper|late|evening|night|tonight|snack|dessert|bed|bedtime|wine|beer|alcohol|cocktail|whiskey)\b"#)
    private static let lateCaffeineHint = rx(#"\b(?:late|afternoon|evening|night|before\s+bed|pre-?bed)\b"#)
    private static let earlyCaffeineHint = rx(#"\b(?:before\s+noon|pre-?noon|morning(?:\s+only)?|breakfast|early)\b"#)

    private static let durationMinutes = rx(#"\b(\d+(?:\.\d+)?)\s*(?:min|mins|minutes?)\b"#)
    private static let standaloneNumber = rx(#"\b(\d+(?:\.\d+)?)\b"#, false)
    private static let countModifierSuffix = rx(#"(?:\b(?:cups?|mugs?|glasses?|cans?|bottles?|shots?|large|small|iced|hot|late|early|morning|afternoon|of)\s*)+$"#)
    private static let whitespace = rx(#"\s+"#, false)
    private static let relBeforeBed = rx(#"\b(?:before\s+bed|pre-?bed|close\s+to\s+bed(?:time)?)\b"#, false)
    private static let relBeforeNoon = rx(#"\b(?:before\s+noon|pre-?noon)\b"#, false)
    private static let relEarlyAfternoon = rx(#"\bearly\s+afternoon\b"#, false)
    private static let relAfternoon = rx(#"\bafternoon\b"#, false)
    private static let relMorning = rx(#"\bmorning\b|\bbreakfast\b"#, false)
    private static let relEvening = rx(#"\bevening\b|\blate\b|\btonight\b|\bnight\b"#, false)
    private static let morningHint = rx(#"\b(?:morning|breakfast|before\s+noon|pre-?noon)\b"#, false)

    // Mood extraction (used by the Concierge check-in, outside `parse`).
    private static let moodOutOfFive = rx(#"\b(?:mood|feeling|felt)\s*(?:is|was|:|=|at|of)?\s*(\d+(?:\.\d+)?)\s*(?:/|out\s+of)\s*5\b"#)
    private static let moodOutOfTen = rx(#"\b(?:mood|feeling|felt)\s*(?:is|was|:|=|at|of)?\s*(\d+(?:\.\d+)?)\s*(?:/|out\s+of)\s*10\b"#)
    private static let moodBareNumber = rx(#"\bmood\s*(?:is|was|:|=|of)?\s*([1-5](?:\.\d+)?)\b(?!\s*(?:/|out\s+of))"#)
    private static let moodVeryHigh = rx(#"\b(?:felt|feeling)\s+(?:great|amazing|awesome|fantastic|energized)\b|\b(?:great|amazing|awesome|fantastic)\s+mood\b"#)
    private static let moodHigh = rx(#"\b(?:felt|feeling)\s+(?:good|upbeat|happy|positive|solid)\b|\b(?:good|positive|happy)\s+mood\b"#)
    private static let moodNeutral = rx(#"\b(?:felt|feeling)\s+(?:okay|ok|alright|fine|so-so|meh)\b|\b(?:okay|ok|average|neutral)\s+mood\b"#)
    private static let moodLow = rx(#"\b(?:felt|feeling)\s+(?:low|down|wiped\s+out|drained|sluggish|groggy|bad|rough)\b|\b(?:low|bad|rough)\s+mood\b"#)
    private static let moodVeryLow = rx(#"\b(?:felt|feeling)\s+(?:exhausted|awful|terrible|miserable)\b|\b(?:terrible|awful|miserable)\s+mood\b|\bexhausted\b"#)

    private static let defaultCaffeineMinute = 10 * 60
    private static let lateCaffeineCutoffMinute = 14 * 60

    private struct TimeHint {
        var epochSec: Int64
        var isExplicitEarly = false
        var isExplicitLate = false
    }

    private struct DoseCue {
        var value: Double
        var unit: String
        var rawText: String
    }

    private struct PendingProposal {
        var descriptor: JournalCatalogDescriptor
        var answeredYes: Bool
        var numericValue: Double?
        var notes: [String]
        var clauses: [String]
    }

    private struct CaffeineMatch {
        var count: Int
        var doseMgEach: Double
        var label: String
        var isDecaf = false
    }

    /// Parses one check-in sentence into journal proposals, caffeine doses, last-meal timing and the clauses it could
    /// not place. Throws only where Kotlin would (a `Pharmacokinetics` requirement).
    package static func parse(_ sentence: String, date: PkLocalDate, zone: PkZone, plannedBedtimeEpochSec: Int64,
                             catalog: [JournalCatalogDescriptor] = []) throws -> ParsedCheckInDraft {
        if sentence.isKotlinBlankUTF16 {
            return ParsedCheckInDraft(rawSentence: sentence, journalProposals: [], caffeineDoses: [], mealTiming: nil, unmatchedClauses: [])
        }

        var catalogByNorm: [[UInt16]: JournalCatalogDescriptor] = [:]
        for item in catalog {
            let norm = Array(normalizeKey(item.canonical).utf16)
            if !norm.isEmpty && catalogByNorm[norm] == nil { catalogByNorm[norm] = item }
        }
        let customCatalog = catalog.filter { !starterNormSet.contains(Array(normalizeKey($0.canonical).utf16)) }

        func descriptorForStarter(_ canonical: String) -> JournalCatalogDescriptor {
            catalogByNorm[Array(normalizeKey(canonical).utf16)]
                ?? JournalCatalogDescriptor(canonical: canonical, displayName: starterDefaultDisplay[canonical] ?? canonical)
        }

        let clauses = segmentClauses(sentence)

        var proposalOrder: [[UInt16]] = []
        var proposalsByKey: [[UInt16]: PendingProposal] = [:]
        var caffeineDoses: [CaffeineDoseProposal] = []
        var caffeineClauses: [String] = []
        var hasExplicitLateCaffeineCue = false
        var hasExplicitEarlyCaffeineCue = false
        var hasNegatedCaffeineClause = false
        var negatedCaffeineClause: String?
        var bestMealTiming: MealTimingProposal?
        var unmatched: [String] = []

        func upsert(_ descriptor: JournalCatalogDescriptor, _ answeredYes: Bool, _ numericValue: Double?, _ noteSnippet: String?,
                    _ sourceClause: String, accumulateNumeric: Bool = false) {
            let key = Array(normalizeKey(descriptor.canonical).utf16)
            let hasNote = noteSnippet.map { !$0.isKotlinBlankUTF16 } ?? false
            guard var existing = proposalsByKey[key] else {
                proposalOrder.append(key)
                proposalsByKey[key] = PendingProposal(descriptor: descriptor, answeredYes: answeredYes,
                                                      numericValue: descriptor.isNumeric ? numericValue : nil,
                                                      notes: hasNote ? [noteSnippet!] : [], clauses: [sourceClause])
                return
            }
            existing.answeredYes = existing.answeredYes || answeredYes
            if descriptor.isNumeric, let numericValue {
                existing.numericValue = accumulateNumeric && existing.numericValue != nil ? existing.numericValue! + numericValue : numericValue
            }
            if hasNote && !existing.notes.contains(where: { utf16Equal($0, noteSnippet!) }) { existing.notes.append(noteSnippet!) }
            if !existing.clauses.contains(where: { utf16Equal($0, sourceClause) }) { existing.clauses.append(sourceClause) }
            proposalsByKey[key] = existing
        }

        for clause in clauses {
            var matched = false
            let negated = hasClauseNegation(clause)
            let doseCue = extractDoseCue(clause)
            let alcoholPresent = isAlcoholClause(clause)
            let caffeineMatch = extractCaffeineMatch(clause, doseCue, alcoholPresent)
            let mealPresent = meal.containsMatch(in: clause) || fasted.containsMatch(in: clause)
            let timeHint = extractTimeHint(clause, date, zone, plannedBedtimeEpochSec, isCaffeineContext: caffeineMatch != nil,
                                           isMealContext: mealPresent)

            // Starter 1: caffeine and late caffeine
            if let caffeineMatch {
                matched = true
                if negated || caffeineMatch.isDecaf {
                    hasNegatedCaffeineClause = true
                    if negatedCaffeineClause == nil { negatedCaffeineClause = clause }
                } else {
                    caffeineDoses.append(CaffeineDoseProposal(
                        count: caffeineMatch.count, doseMgEach: caffeineMatch.doseMgEach,
                        inferredEpochSec: timeHint?.epochSec ?? epochFor(date, defaultCaffeineMinute, zone), label: caffeineMatch.label))
                    caffeineClauses.append(clause)
                    if lateCaffeineHint.containsMatch(in: clause) || timeHint?.isExplicitLate == true { hasExplicitLateCaffeineCue = true }
                    if earlyCaffeineHint.containsMatch(in: clause) || timeHint?.isExplicitEarly == true { hasExplicitEarlyCaffeineCue = true }
                }
            }

            // Starter 2: alcohol
            if alcoholPresent {
                matched = true
                let yes = alcoholSober.containsMatch(in: clause) ? negated : !negated
                let units = yes ? Double(extractCount(clause, alcoholDirect, alcoholDrink)) : 0.0
                let note = yes && units > 1.0 ? "\(units.kotlinToInt) drinks · \(clause)" : clause
                upsert(descriptorForStarter(canonicalAlcohol), yes, yes ? units : 0.0, note, clause, accumulateNumeric: true)
            }

            // Starter 3: meal timing and late meal
            if mealPresent {
                let desc = descriptorForStarter(canonicalLateMeal)
                let isFastedOrEarly = fasted.containsMatch(in: clause)
                let isExplicitLateMeal = lateMealHint.containsMatch(in: clause)
                let mealEpoch: Int64? =
                    if let timeHint { timeHint.epochSec }
                    else if isExplicitLateMeal && !negated { epochFor(date, 21 * 60, zone) }
                    else if isFastedOrEarly && !negated && clause.lowercasedUS.kotlinContains("early") { epochFor(date, 18 * 60 + 30, zone) }
                    else { nil }

                if let mealEpoch, !negated {
                    matched = true
                    let assessment = Pharmacokinetics.classifyMealTiming(lastMealEpochSec: mealEpoch, bedtimeEpochSec: plannedBedtimeEpochSec)
                    let proposal = MealTimingProposal(inferredEpochSec: mealEpoch, classification: assessment.classification,
                                                      countsAsConfounder: assessment.countsAsConfounder)
                    if bestMealTiming.map({ proposal.inferredEpochSec >= $0.inferredEpochSec }) ?? true { bestMealTiming = proposal }
                    let note = "meal at \(formatLocalTime(mealEpoch, zone))"
                    if assessment.countsAsConfounder || isExplicitLateMeal {
                        upsert(desc, true, nil, note, clause)
                    } else if assessment.classification == .optimalFasted || isFastedOrEarly {
                        upsert(desc, false, nil, note, clause)
                    }
                } else if negated || isFastedOrEarly {
                    matched = true
                    upsert(desc, false, nil, clause, clause)
                }
            }

            // Starter 4: stressed
            if stressedPos.containsMatch(in: clause) || stressedNeg.containsMatch(in: clause) {
                matched = true
                let yes = stressedNeg.containsMatch(in: clause) ? negated : !negated
                upsert(descriptorForStarter(canonicalStressed), yes, nil, extractContextSnippet(clause, stressedPos) ?? clause, clause)
            }

            // Starter 5: magnesium
            if magnesium.containsMatch(in: clause) {
                matched = true
                let desc = descriptorForStarter(canonicalMagnesium)
                let yes = !negated
                let num = yes ? doseCue.map { convertDoseForUnit($0, desc.unit) } : nil
                let note = !yes ? clause : doseCue?.rawText
                upsert(desc, yes, num, note, clause)
            }

            // Starter 6: screen in bed
            if screenInBed.containsMatch(in: clause) {
                matched = true
                upsert(descriptorForStarter(canonicalScreenInBed), !negated, nil, clause, clause)
            }

            // Starter 7: sauna
            if sauna.containsMatch(in: clause) {
                matched = true
                let minutes = !negated ? extractDurationMinutes(clause) : nil
                upsert(descriptorForStarter(canonicalSauna), !negated, minutes, minutes.map { "\($0.kotlinToInt)m" } ?? clause, clause)
            }

            // Starter 8: shared bed
            if shareBedPos.containsMatch(in: clause) || shareBedNeg.containsMatch(in: clause) {
                matched = true
                let yes = shareBedNeg.containsMatch(in: clause) ? negated : !negated
                upsert(descriptorForStarter(canonicalShareBed), yes, nil, clause, clause)
            }

            // Starter 9: sick or ill
            if sick.containsMatch(in: clause) {
                matched = true
                upsert(descriptorForStarter(canonicalSick), !negated, nil, clause, clause)
            }

            // Starter 10: read before bed
            if readBeforeBed.containsMatch(in: clause) {
                matched = true
                upsert(descriptorForStarter(canonicalReadBeforeBed), !negated, nil, clause, clause)
            }

            // Custom catalog (display name, stripped canonical, aliases)
            for custom in matchCustomCatalog(clause, customCatalog) {
                matched = true
                let yes = !negated
                let num: Double? = yes && custom.isNumeric
                    ? (doseCue.map { convertDoseForUnit($0, custom.unit) } ?? extractDurationMinutes(clause) ?? extractStandaloneNumber(clause))
                    : nil
                let note = !yes ? clause : (doseCue?.rawText ?? clause)
                upsert(custom, yes, num, note, clause)
            }

            if !matched { unmatched.append(clause) }
        }

        // Pass 4: "late caffeine" from every parsed dose
        let lateCafDesc = descriptorForStarter(canonicalLateCaffeine)
        if !caffeineDoses.isEmpty {
            let doseEvents = try caffeineDoses.enumerated().map { idx, d in
                try DoseEvent("parsed_caf_\(idx)", Pharmacokinetics.caffeine.id, d.label, d.totalMg, d.inferredEpochSec,
                              Pharmacokinetics.caffeineHalfLifeHours)
            }
            let assessment = try Pharmacokinetics.assessCaffeineAtBedtime(doseEvents, bedtimeEpochSec: plannedBedtimeEpochSec)
            let cautionMg = Pharmacokinetics.caffeine.bedtimeCautionMg ?? 50.0
            let anyAtOrAfterCutoff = caffeineDoses.contains { localMinute($0.inferredEpochSec, zone) >= lateCaffeineCutoffMinute }
            let isLate = assessment.residualMgAtBedtime >= cautionMg || anyAtOrAfterCutoff || hasExplicitLateCaffeineCue
            let combined = caffeineClauses.joined(separator: "; ")
            if isLate {
                upsert(lateCafDesc, true, assessment.totalDailyMg, combined, caffeineClauses[0])
            } else if hasExplicitEarlyCaffeineCue || hasNegatedCaffeineClause
                        || caffeineDoses.allSatisfy({ localMinute($0.inferredEpochSec, zone) < lateCaffeineCutoffMinute }) {
                upsert(lateCafDesc, false, assessment.totalDailyMg, combined, caffeineClauses[0])
            }
        } else if hasNegatedCaffeineClause, let negatedCaffeineClause {
            upsert(lateCafDesc, false, 0.0, negatedCaffeineClause, negatedCaffeineClause)
        }

        let proposals = proposalOrder.map { key -> JournalProposal in
            let p = proposalsByKey[key]!
            return JournalProposal(
                canonical: p.descriptor.canonical,
                displayName: p.descriptor.displayName.isKotlinBlankUTF16 ? p.descriptor.canonical : p.descriptor.displayName,
                answeredYes: p.answeredYes, numericValue: p.numericValue,
                noteSnippet: p.notes.isEmpty ? nil : p.notes.joined(separator: "; "),
                sourceClause: p.clauses.joined(separator: "; "), origin: .local)
        }
        return ParsedCheckInDraft(rawSentence: sentence, journalProposals: proposals, caffeineDoses: caffeineDoses,
                                  mealTiming: bestMealTiming, unmatchedClauses: unmatched)
    }

    /// Pass 1: clause splitter that keeps `9:30`, `9.30 pm`, `9 p.m.` and decimals whole.
    static func segmentClauses(_ sentence: String) -> [String] {
        let normalized = dottedMeridiem.replace(sentence) { "\($0.group(1))m" }
        return clauseSplit.split(normalized).map { kotlinTrimEnd($0.kotlinTrim(), [0x2E, 0x2C, 0x3B]) }.filter { !$0.isEmpty }
    }

    /// Pass 2: clause-scoped negation.
    static func hasClauseNegation(_ clause: String) -> Bool { negation.containsMatch(in: clause) }

    /// Collapses whitespace runs to one space, trims, lowercases (`Locale.US`).
    static func normalizeKey(_ raw: String) -> String {
        var out: [UInt16] = []
        var prevSpace = true
        for c in raw.utf16 {
            if kotlinIsWhitespace(c) {
                if !prevSpace { out.append(0x20) }
                prevSpace = true
            } else {
                out.append(c)
                prevSpace = false
            }
        }
        return String(decoding: out, as: UTF16.self).kotlinTrim().lowercasedUS
    }

    private static func extractDoseCue(_ clause: String) -> DoseCue? {
        guard let m = dose.find(clause), let value = kotlinToDoubleOrNull(m.group(1)) else { return nil }
        let unit = m.group(2).lowercasedUS
        return DoseCue(value: value, unit: unit, rawText: m.group(1) + unit)
    }

    private static func convertDoseForUnit(_ cue: DoseCue, _ targetUnit: String?) -> Double {
        guard let target = targetUnit?.kotlinTrim().lowercasedUS else { return cue.value }
        if target == cue.unit { return cue.value }
        if target == "mg" && cue.unit == "g" { return cue.value * 1000.0 }
        if target == "g" && cue.unit == "mg" { return cue.value / 1000.0 }
        return cue.value
    }

    private static func extractDurationMinutes(_ clause: String) -> Double? {
        durationMinutes.find(clause).flatMap { kotlinToDoubleOrNull($0.group(1)) }
    }

    private static func extractStandaloneNumber(_ clause: String) -> Double? {
        // Skip clock times like 9:30 or 9.30 pm
        let cleaned = clock12h.replace(clockColon.replace(clause, with: " "), with: " ")
        return standaloneNumber.find(cleaned).flatMap { kotlinToDoubleOrNull($0.group(1)) }
    }

    private static func extractCaffeineMatch(_ clause: String, _ doseCue: DoseCue?, _ alcoholPresent: Bool) -> CaffeineMatch? {
        let lower = clause.lowercasedUS
        let isDecaf = decaf.containsMatch(in: clause)
        let hasEnergy = energyDrink.containsMatch(in: clause)
        let hasEspresso = espresso.containsMatch(in: clause)
            || (!alcoholPresent && !lower.kotlinContains("flu") && shot.containsMatch(in: clause))
        let hasCoffee = coffee.containsMatch(in: clause)
        let hasTea = tea.containsMatch(in: clause)
        let hasCaffeineWord = caffeineWord.containsMatch(in: clause)

        if !hasEnergy && !hasEspresso && !hasCoffee && !hasTea && !hasCaffeineWord && !isDecaf { return nil }
        if isDecaf { return CaffeineMatch(count: 0, doseMgEach: 0.0, label: "Decaf", isDecaf: true) }

        // An explicit mg caffeine ("200mg caffeine") overrides beverage defaults; 0 mg reads as negated.
        if hasCaffeineWord, let doseCue, doseCue.unit == "mg" || doseCue.unit == "g" {
            let mg = doseCue.unit == "g" ? doseCue.value * 1000.0 : doseCue.value
            if mg <= 0.0 { return CaffeineMatch(count: 0, doseMgEach: 0.0, label: "Caffeine", isDecaf: true) }
            return CaffeineMatch(count: 1, doseMgEach: mg, label: "Caffeine")
        }

        if hasEnergy { return CaffeineMatch(count: extractCount(clause, energyDrink), doseMgEach: 160.0, label: "Energy drink") }
        if hasEspresso { return CaffeineMatch(count: extractCount(clause, espresso, shot), doseMgEach: 75.0, label: "Espresso") }
        if hasCoffee {
            let label = lower.kotlinContains("latte") ? "Latte" : (lower.kotlinContains("americano") ? "Americano" : "Coffee")
            return CaffeineMatch(count: extractCount(clause, coffee), doseMgEach: Pharmacokinetics.caffeine.defaultDoseMg, label: label)
        }
        if hasTea {
            return CaffeineMatch(count: extractCount(clause, tea), doseMgEach: 50.0, label: lower.kotlinContains("matcha") ? "Matcha" : "Tea")
        }
        return CaffeineMatch(count: 1, doseMgEach: Pharmacokinetics.caffeine.defaultDoseMg, label: "Caffeine")
    }

    private static func isAlcoholClause(_ clause: String) -> Bool {
        alcoholDirect.containsMatch(in: clause) || alcoholDrink.containsMatch(in: clause) || alcoholSober.containsMatch(in: clause)
    }

    private static func extractCount(_ clause: String, _ targets: JavaRegex...) -> Int {
        let ns = clause as NSString
        for rx in targets {
            guard let m = rx.find(clause) else { continue }
            let prefix = ns.substring(to: m.start).kotlinTrim()
            if prefix.isEmpty { continue }
            // The tokens right before the item, skipping "cups of", "large iced" and the like
            let cleaned = countModifierSuffix.replace(prefix, with: "").kotlinTrim()
            guard let lastToken = whitespace.split(cleaned).last?.lowercasedUS else { continue }
            if let n = kotlinToIntOrNull(ArraySlice(lastToken.utf16)), (1...20).contains(n) { return Int(n) }
            if let n = wordCounts[lastToken] { return n }
        }
        return 1
    }

    private static func extractTimeHint(_ clause: String, _ date: PkLocalDate, _ zone: PkZone, _ plannedBedtimeEpochSec: Int64,
                                        isCaffeineContext: Bool, isMealContext: Bool) -> TimeHint? {
        // 1. 12 h clock with am/pm ("9:30pm", "9.30 pm", "2pm")
        if let m = clock12h.find(clause) {
            let rawHour = kotlinToIntOrNull(ArraySlice(m.group(1).utf16)).map(Int.init)
            let minute = kotlinToIntOrNull(ArraySlice(m.group(2).utf16)).map(Int.init) ?? 0
            let isPm = m.group(3).lowercasedUS.hasPrefix("p")
            if let rawHour, (1...12).contains(rawHour), (0...59).contains(minute) {
                let hour24 = isPm && rawHour < 12 ? rawHour + 12 : (!isPm && rawHour == 12 ? 0 : rawHour)
                return TimeHint(epochSec: epochFor(date, hour24 * 60 + minute, zone), isExplicitEarly: hour24 < 12, isExplicitLate: hour24 >= 14)
            }
        }

        // 2. Colon clock, "at 9.30" or "at 9"
        if let m = clockColon.find(clause) ?? clockAtDot.find(clause) ?? clockAtHour.find(clause) {
            let rawHour = kotlinToIntOrNull(ArraySlice(m.group(1).utf16)).map(Int.init)
            let minute = m.groupCount > 2 ? kotlinToIntOrNull(ArraySlice(m.group(2).utf16)).map(Int.init) ?? 0 : 0
            if let rawHour, (0...23).contains(rawHour), (0...59).contains(minute) {
                let hour = disambiguateBareHour(rawHour, clause, isCaffeineContext: isCaffeineContext, isMealContext: isMealContext)
                return TimeHint(epochSec: epochFor(date, hour * 60 + minute, zone), isExplicitEarly: hour < 12, isExplicitLate: hour >= 14)
            }
        }

        // 3. Named relative cues
        let lower = clause.lowercasedUS
        if relBeforeBed.containsMatch(in: lower) { return TimeHint(epochSec: plannedBedtimeEpochSec &- 45 * 60, isExplicitLate: true) }
        if relBeforeNoon.containsMatch(in: lower) { return TimeHint(epochSec: epochFor(date, 11 * 60, zone), isExplicitEarly: true) }
        if relEarlyAfternoon.containsMatch(in: lower) { return TimeHint(epochSec: epochFor(date, 13 * 60 + 30, zone)) }
        if relAfternoon.containsMatch(in: lower) { return TimeHint(epochSec: epochFor(date, 15 * 60 + 30, zone), isExplicitLate: true) }
        if relMorning.containsMatch(in: lower) { return TimeHint(epochSec: epochFor(date, 8 * 60 + 30, zone), isExplicitEarly: true) }
        if relEvening.containsMatch(in: lower) { return TimeHint(epochSec: epochFor(date, 21 * 60, zone), isExplicitLate: true) }
        return nil
    }

    private static func disambiguateBareHour(_ rawHour: Int, _ clause: String, isCaffeineContext: Bool, isMealContext: Bool) -> Int {
        if rawHour >= 13 || rawHour == 0 { return rawHour }
        let lower = clause.lowercasedUS
        if morningHint.containsMatch(in: lower) { return rawHour }
        if lower.kotlinContains("afternoon") && (1...6).contains(rawHour) { return rawHour + 12 }
        if (eveningContext.containsMatch(in: lower) || isMealContext) && (5...11).contains(rawHour) { return rawHour + 12 }
        if isCaffeineContext && (1...6).contains(rawHour) { return rawHour + 12 }
        return rawHour
    }

    private static func extractContextSnippet(_ clause: String, _ keyword: JavaRegex) -> String? {
        guard let m = keyword.find(clause) else { return nil }
        let tail = (clause as NSString).substring(from: m.end).kotlinTrim()
        return tail.isEmpty ? nil : tail
    }

    private static func matchCustomCatalog(_ clause: String, _ customCatalog: [JournalCatalogDescriptor]) -> [JournalCatalogDescriptor] {
        if customCatalog.isEmpty { return [] }
        let normClause = normalizeKey(clause)
        if normClause.isEmpty { return [] }

        var hits: [(len: Int, item: JournalCatalogDescriptor)] = []
        for item in customCatalog {
            var candidates: [String] = []
            func add(_ phrase: String) {
                if phrase.utf16.count >= 2 && !candidates.contains(where: { utf16Equal($0, phrase) }) { candidates.append(phrase) }
            }
            add(kotlinTrimEnd(normalizeKey(item.displayName), [0x3F]))
            add(leadingQuestionPrefix.replace(kotlinTrimEnd(normalizeKey(item.canonical), [0x3F]), with: "").kotlinTrim())
            for alias in item.aliases { add(kotlinTrimEnd(normalizeKey(alias), [0x3F])) }

            var bestLen = 0
            for phrase in candidates {
                let len = phrase.utf16.count
                let re = JavaRegex("(?<![a-z0-9])\(NSRegularExpression.escapedPattern(for: phrase))(?![a-z0-9])")
                if re.containsMatch(in: normClause) && len > bestLen { bestLen = len }
            }
            if bestLen > 0 { hits.append((bestLen, item)) }
        }
        // Kotlin `sortedByDescending` is stable; the index keeps equal lengths in catalog order.
        let ordered = hits.enumerated().sorted { $0.element.len != $1.element.len ? $0.element.len > $1.element.len : $0.offset < $1.offset }
        var seen = Set<[UInt16]>()
        return ordered.map(\.element.item).filter { seen.insert(Array(normalizeKey($0.canonical).utf16)).inserted }
    }

    /// A mood score in `1.0...5.0`, or `nil`. Numeric ratings ("mood 4/5", "mood 8/10") beat keywords ("felt great");
    /// clause-scoped negation keeps "not great" from scoring 5.0.
    static func extractMoodScore(_ sentence: String) -> Double? {
        if sentence.isKotlinBlankUTF16 { return nil }
        let clauses = segmentClauses(sentence)
        for clause in clauses {
            if let v = moodOutOfFive.find(clause).flatMap({ kotlinToDoubleOrNull($0.group(1)) }), v.isFinite, (1.0...5.0).contains(v) {
                return v
            }
            if let v = moodOutOfTen.find(clause).flatMap({ kotlinToDoubleOrNull($0.group(1)) }), v.isFinite, (1.0...10.0).contains(v) {
                // Kotlin `round` is half-even.
                return (((v / 2.0) * 10.0).rounded(.toNearestOrEven) / 10.0).coerceIn(1.0, 5.0)
            }
            if let v = moodBareNumber.find(clause).flatMap({ kotlinToDoubleOrNull($0.group(1)) }), v.isFinite, (1.0...5.0).contains(v) {
                return v
            }
        }
        for clause in clauses {
            let negated = hasClauseNegation(clause)
            if moodVeryLow.containsMatch(in: clause) { return negated ? 3.5 : 1.0 }
            if moodLow.containsMatch(in: clause) { return negated ? 3.5 : 2.0 }
            if moodVeryHigh.containsMatch(in: clause) { return negated ? 2.5 : 5.0 }
            if moodHigh.containsMatch(in: clause) { return negated ? 2.5 : 4.0 }
            if moodNeutral.containsMatch(in: clause) { return 3.0 }
        }
        return nil
    }

    /// True when `clause` carries a mood rating or keyword that `extractMoodScore` handles.
    static func isMoodClause(_ clause: String) -> Bool {
        if clause.isKotlinBlankUTF16 { return false }
        return [moodOutOfFive, moodOutOfTen, moodBareNumber, moodVeryHigh, moodHigh, moodNeutral, moodLow, moodVeryLow]
            .contains { $0.containsMatch(in: clause) }
    }

    /// `date.atTime(minuteOfDay).atZone(zone).toEpochSecond()`.
    private static func epochFor(_ date: PkLocalDate, _ minuteOfDay: Int, _ zone: PkZone) -> Int64 {
        zone.epochSec(ofLocalSeconds: date.epochDay * 86_400 + Int64(minuteOfDay) * 60)
    }

    private static func localMinute(_ epochSec: Int64, _ zone: PkZone) -> Int {
        let (h, m) = zone.hourMinute(atEpoch: epochSec)
        return h * 60 + m
    }

    private static func formatLocalTime(_ epochSec: Int64, _ zone: PkZone) -> String {
        let (h, m) = zone.hourMinute(atEpoch: epochSec)
        return "\(h < 10 ? "0" : "")\(h):\(m < 10 ? "0" : "")\(m)"
    }
}

/// Kotlin `String.equals`: UTF-16 units, no canonical equivalence.
func utf16Equal(_ a: String, _ b: String) -> Bool { a.utf16.elementsEqual(b.utf16) }

/// Kotlin `trimEnd(vararg chars)` on UTF-16 units.
func kotlinTrimEnd(_ s: String, _ chars: Set<UInt16>) -> String {
    var units = Array(s.utf16)
    while let last = units.last, chars.contains(last) { units.removeLast() }
    return String(decoding: units, as: UTF16.self)
}
