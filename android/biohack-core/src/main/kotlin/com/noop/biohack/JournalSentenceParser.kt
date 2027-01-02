package com.noop.biohack

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

/**
 * Lightweight leaf-module descriptor of a journal catalog item so [JournalSentenceParser] stays
 * 100% pure JVM with zero `:app` or Android dependencies.
 */
data class JournalCatalogDescriptor(
    val canonical: String,
    val displayName: String = canonical,
    val aliases: List<String> = emptyList(),
    val isNumeric: Boolean = false,
    val unit: String? = null,
)

enum class JournalProposalOrigin {
    LOCAL,
    COACH,
}

data class JournalProposal(
    val canonical: String,
    val displayName: String,
    val answeredYes: Boolean,
    val numericValue: Double? = null,
    val noteSnippet: String? = null,
    val sourceClause: String,
    val origin: JournalProposalOrigin = JournalProposalOrigin.LOCAL,
)

data class CaffeineDoseProposal(
    val count: Int,
    val doseMgEach: Double,
    val inferredEpochSec: Long,
    val label: String,
    /** The sentence named no time, so [inferredEpochSec] is the usual hour. */
    val timeIsGuess: Boolean = false,
) {
    val totalMg: Double get() = count * doseMgEach

    /** When it was taken, as far as is known: a guessed hour that has not come yet is now. A time that was said stands. */
    fun takenAt(nowEpochSec: Long): Long = if (timeIsGuess) minOf(inferredEpochSec, nowEpochSec) else inferredEpochSec
}

data class MealTimingProposal(
    val inferredEpochSec: Long,
    /** Null when nobody logged or planned a bedtime and the sentence does not say: whether the meal was late is then not known. */
    val classification: MealTimingClass?,
    val countsAsConfounder: Boolean,
)

data class ParsedCheckInDraft(
    val rawSentence: String,
    val journalProposals: List<JournalProposal>,
    val caffeineDoses: List<CaffeineDoseProposal>,
    val mealTiming: MealTimingProposal?,
    val unmatchedClauses: List<String>,
)

/**
 * 100% offline, deterministic, pure-Kotlin conversational journal check-in parser (`<2 ms`, zero
 * network, zero Android imports).
 *
 * Pipeline (4 pure passes):
 * 1. Clause segmentation on `,`, `;`, sentence-ending `.`, newline, and coordinating conjunctions
 *    (`and`, `but`, `then`, `plus`), keeping clock/decimal tokens (`9:30`, `9.30 pm`, `1.5g`) intact.
 * 2. Strictly clause-scoped negation (`no`, `not`, `didn't`, `without`, `zero`, `0`, `skipped`, ...).
 * 3. Explicit clock/relative time cues and quantity/dose extraction (`coffee`, `espresso`, `tea`,
 *    `energy drink`, `200mg caffeine`, `400mg magnesium`, `5g creatine`, alcohol units).
 * 4. Exact Starter-10 canonical mapping + custom catalog matching (`displayName`, `canonical`,
 *    `aliases`) backed by injected [CaffeineBedtimeAssessment] and
 *    [Pharmacokinetics.classifyMealTiming].
 */
object JournalSentenceParser {

    const val CANONICAL_ALCOHOL = "Did you drink any alcohol?"
    const val CANONICAL_LATE_CAFFEINE = "Did you have caffeine late in the day?"
    const val CANONICAL_SCREEN_IN_BED = "Did you view a screen in bed?"
    const val CANONICAL_LATE_MEAL = "Did you eat close to bedtime?"
    const val CANONICAL_STRESSED = "Did you feel stressed?"
    const val CANONICAL_SAUNA = "Did you use a sauna?"
    const val CANONICAL_SHARE_BED = "Did you share your bed?"
    const val CANONICAL_SICK = "Did you feel sick or ill?"
    const val CANONICAL_MAGNESIUM = "Did you take magnesium?"
    const val CANONICAL_READ_BEFORE_BED = "Did you read before bed?"

    val STARTER_CANONICALS: List<String> = listOf(
        CANONICAL_ALCOHOL,
        CANONICAL_LATE_CAFFEINE,
        CANONICAL_SCREEN_IN_BED,
        CANONICAL_LATE_MEAL,
        CANONICAL_STRESSED,
        CANONICAL_SAUNA,
        CANONICAL_SHARE_BED,
        CANONICAL_SICK,
        CANONICAL_MAGNESIUM,
        CANONICAL_READ_BEFORE_BED,
    )

    private val STARTER_DEFAULT_DISPLAY: Map<String, String> = mapOf(
        CANONICAL_ALCOHOL to "Alcohol",
        CANONICAL_LATE_CAFFEINE to "Late caffeine",
        CANONICAL_SCREEN_IN_BED to "Screen in bed",
        CANONICAL_LATE_MEAL to "Late meal",
        CANONICAL_STRESSED to "Stressed",
        CANONICAL_SAUNA to "Sauna",
        CANONICAL_SHARE_BED to "Shared bed",
        CANONICAL_SICK to "Sick or ill",
        CANONICAL_MAGNESIUM to "Magnesium",
        CANONICAL_READ_BEFORE_BED to "Read before bed",
    )

    private val STARTER_NORM_SET: Set<String> = STARTER_CANONICALS.map(::normalizeKey).toSet()

    // Pass 1: normalize dotted meridiems ("9 p.m.", "11 a.m.") before splitting clauses so
    // sentence-ending dot matching never splits inside a.m./p.m. or leaks "m" into unmatchedClauses.
    private val DOTTED_MERIDIEM_REGEX = Regex(
        """(?<=\d|\s)([ap])\.m\.(?!\w)""",
        RegexOption.IGNORE_CASE,
    )

    // Pass 1: split on commas, semicolons, newlines, periods NOT between two digits, or conjunctions.
    private val CLAUSE_SPLIT_REGEX = Regex(
        """(?:\r?\n|[,;]|(?<!\d)\.(?!\d)|(?<=\d)\.(?!\d)|(?<!\d)\.(?=\d)|\b(?:and|but|then|plus)\b)""",
        RegexOption.IGNORE_CASE,
    )

    // Pass 2: clause-scoped negation cues (careful not to match 0 inside 9:00 or 0.5; handles "0mg").
    private val NEGATION_REGEX = Regex(
        """(?:\b(?:no|not|didn['’]?t|don['’]?t|haven['’]?t|without|zero|skipped|avoided|none|never|cut\s+out)\b|(?<![:.\d])\b0(?:\.0+)?(?:mg|g|mcg|ug|ml|oz|iu)?\b(?![:.\d]))""",
        RegexOption.IGNORE_CASE,
    )

    // Pass 3: explicit clock times and relative cues.
    private val CLOCK_12H_REGEX = Regex(
        """\b(\d{1,2})(?:[:.](\d{2}))?\s*(a\.?m\.?|p\.?m\.?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CLOCK_COLON_REGEX = Regex(
        """(?:\bat\s+)?\b(\d{1,2}):(\d{2})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CLOCK_AT_DOT_REGEX = Regex(
        """\bat\s+(\d{1,2})\.(\d{2})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CLOCK_AT_HOUR_REGEX = Regex(
        """\bat\s+(\d{1,2})\b(?!\s*(?:mg|g|mcg|ug|ml|oz|iu|%|h|hr|hrs|hour|hours|min|mins|minute|minutes|x|times|cups?|shots?|glasses?|drinks?|beers?|coffees?|espressos?|teas?)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val DOSE_REGEX = Regex(
        """\b(\d+(?:\.\d+)?)\s*(mg|g|mcg|ug|ml|oz|iu)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val LEADING_QUESTION_PREFIX_REGEX = Regex(
        """^did\s+you\s+(?:drink\s+any|have|view\s+a|eat|feel|use\s+a|share\s+your|take|read|do|get|go|practice|try|experience)\s+""",
        RegexOption.IGNORE_CASE,
    )

    private val WORD_COUNTS: Map<String, Int> = mapOf(
        "a" to 1,
        "an" to 1,
        "one" to 1,
        "single" to 1,
        "two" to 2,
        "double" to 2,
        "couple" to 2,
        "three" to 3,
        "triple" to 3,
        "four" to 4,
        "five" to 5,
        "six" to 6,
    )

    // Starter lexicon patterns.
    private val DECAF_REGEX = Regex("""\bdecaf(?:feinated)?\b""", RegexOption.IGNORE_CASE)
    private val ENERGY_DRINK_REGEX = Regex(
        """\b(?:energy\s+drinks?|red\s+bulls?|monsters?|celsius)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ESPRESSO_REGEX = Regex(
        """\b(?:espressos?|espresso\s+shots?|coffee\s+shots?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOT_REGEX = Regex("""\bshots?\b""", RegexOption.IGNORE_CASE)
    private val COFFEE_REGEX = Regex(
        """\b(?:coffees?|lattes?|americanos?|cappuccinos?|flat\s+whites?|cold\s+brews?|macchiatos?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TEA_REGEX = Regex(
        """\b(?:matcha|green\s+tea|black\s+tea|iced\s+tea|chai|teas?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CAFFEINE_WORD_REGEX = Regex("""\bcaffein(?:e|ated)\b""", RegexOption.IGNORE_CASE)

    private val ALCOHOL_DIRECT_REGEX = Regex(
        """\b(?:alcohol|beers?|wines?|cocktails?|whiskeys?|whiskys?|gin|vodka|tequila|rum|bourbon|champagne|cider|sake|booze)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ALCOHOL_DRINK_REGEX = Regex(
        """(?<!\b(?:energy|sports|electrolyte|protein|water|soft|fizzy|recovery)\s)\bdrinks?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ALCOHOL_SOBER_REGEX = Regex(
        """\b(?:sober|alcohol[\s-]free|dry\s+day|teetotal)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val MEAL_REGEX = Regex(
        """\b(?:dinner|supper|late\s+meal|early\s+meal|meal|ate|eat|eating|snack(?:ed|ing)?|dessert|food)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FASTED_REGEX = Regex(
        """\b(?:fasted|fasting|early\s+dinner|early\s+meal)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LATE_MEAL_HINT_REGEX = Regex(
        """\b(?:late\s+(?:dinner|meal|supper|snack|eating|food)|ate\s+late|close\s+to\s+bed(?:time)?|before\s+bed|pre-?bed)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val STRESSED_POS_REGEX = Regex(
        """\b(?:stressed|stress|anxious|anxiety|overwhelmed|high\s+pressure|tense|burn(?:ed|t)\s+out)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val STRESSED_NEG_REGEX = Regex(
        """\b(?:calm|relaxed|low\s+stress|stress[\s-]free|unstressed)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val MAGNESIUM_REGEX = Regex(
        """\b(?:magnesium|mag|glycinate|threonate)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SCREEN_IN_BED_REGEX = Regex(
        """\b(?:screens?\s+in\s+bed|phone\s+in\s+bed|scroll(?:ed|ing)\s+in\s+bed|tv\s+in\s+bed|laptop\s+in\s+bed|ipad\s+in\s+bed|doomscroll(?:ed|ing)?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SAUNA_REGEX = Regex(
        """\b(?:sauna|steam\s+room|infrared\s+sauna)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SHARE_BED_POS_REGEX = Regex(
        """\b(?:shared?\s+(?:my\s+)?bed|partner\s+in\s+bed|slept\s+with\s+(?:my\s+)?partner)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SHARE_BED_NEG_REGEX = Regex(
        """\b(?:slept\s+alone|solo\s+sleep|bed\s+alone)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SICK_REGEX = Regex(
        """\b(?:sick|ill|illness|fever|flu|sore\s+throat|unwell|headache|migraine|congested|runny\s+nose|nauseous)\b|\bcold\b(?!\s+(?:plunge|shower|bath|water|brew|exposure|tub|immersion|therapy|weather|room|air)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val READ_BEFORE_BED_REGEX = Regex(
        """\b(?:read(?:ing)?\s+before\s+bed|read(?:ing)?\s+in\s+bed|book\s+in\s+bed|read(?:ing)?\s+a\s+book)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val EVENING_CONTEXT_REGEX = Regex(
        """\b(?:dinner|supper|late|evening|night|tonight|snack|dessert|bed|bedtime|wine|beer|alcohol|cocktail|whiskey)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val LATE_CAFFEINE_HINT_REGEX = Regex(
        """\b(?:late|afternoon|evening|night|before\s+bed|pre-?bed)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EARLY_CAFFEINE_HINT_REGEX = Regex(
        """\b(?:before\s+noon|pre-?noon|morning(?:\s+only)?|breakfast|early)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Hoisted helper regexes to avoid per-clause compilation.
    private val DURATION_MINUTES_REGEX = Regex(
        """\b(\d+(?:\.\d+)?)\s*(?:min|mins|minutes?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val STANDALONE_NUMBER_REGEX = Regex("""\b(\d+(?:\.\d+)?)\b""")
    private val COUNT_MODIFIER_SUFFIX_REGEX = Regex(
        """(?:\b(?:cups?|mugs?|glasses?|cans?|bottles?|shots?|large|small|iced|hot|late|early|morning|afternoon|of)\s*)+$""",
        RegexOption.IGNORE_CASE,
    )
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val REL_BEFORE_BED_REGEX = Regex("""\b(?:before\s+bed|pre-?bed|close\s+to\s+bed(?:time)?)\b""")
    private val REL_BEFORE_NOON_REGEX = Regex("""\b(?:before\s+noon|pre-?noon)\b""")
    private val REL_EARLY_AFTERNOON_REGEX = Regex("""\bearly\s+afternoon\b""")
    private val REL_AFTERNOON_REGEX = Regex("""\bafternoon\b""")
    private val REL_MORNING_REGEX = Regex("""\bmorning\b|\bbreakfast\b""")
    private val REL_EVENING_REGEX = Regex("""\bevening\b|\blate\b|\btonight\b|\bnight\b""")
    private val MORNING_HINT_REGEX = Regex("""\b(?:morning|breakfast|before\s+noon|pre-?noon)\b""")

    // Optional mood extraction patterns (used by Concierge Check-In without altering `parse()`).
    private val MOOD_OUT_OF_FIVE_REGEX = Regex(
        """\b(?:mood|feeling|felt)\s*(?:is|was|:|=|at|of)?\s*(\d+(?:\.\d+)?)\s*(?:/|out\s+of)\s*5\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MOOD_OUT_OF_TEN_REGEX = Regex(
        """\b(?:mood|feeling|felt)\s*(?:is|was|:|=|at|of)?\s*(\d+(?:\.\d+)?)\s*(?:/|out\s+of)\s*10\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MOOD_BARE_NUMBER_REGEX = Regex(
        """\bmood\s*(?:is|was|:|=|of)?\s*([1-5](?:\.\d+)?)\b(?!\s*(?:/|out\s+of))""",
        RegexOption.IGNORE_CASE,
    )
    private val MOOD_VERY_HIGH_REGEX = Regex(
        """\b(?:felt|feeling)\s+(?:great|amazing|awesome|fantastic|energized)\b|\b(?:great|amazing|awesome|fantastic)\s+mood\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MOOD_HIGH_REGEX = Regex(
        """\b(?:felt|feeling)\s+(?:good|upbeat|happy|positive|solid)\b|\b(?:good|positive|happy)\s+mood\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MOOD_NEUTRAL_REGEX = Regex(
        """\b(?:felt|feeling)\s+(?:okay|ok|alright|fine|so-so|meh)\b|\b(?:okay|ok|average|neutral)\s+mood\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MOOD_LOW_REGEX = Regex(
        """\b(?:felt|feeling)\s+(?:low|down|wiped\s+out|drained|sluggish|groggy|bad|rough)\b|\b(?:low|bad|rough)\s+mood\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MOOD_VERY_LOW_REGEX = Regex(
        """\b(?:felt|feeling)\s+(?:exhausted|awful|terrible|miserable)\b|\b(?:terrible|awful|miserable)\s+mood\b|\bexhausted\b""",
        RegexOption.IGNORE_CASE,
    )

    private val DEFAULT_CAFFEINE_HOUR = LocalTime.of(10, 0)
    private val LATE_CAFFEINE_CUTOFF = LocalTime.of(14, 0)
    private val EVENING_HOUR = LocalTime.of(21, 0)

    private data class TimeHint(
        val epochSec: Long,
        val localTime: LocalTime,
        val isExplicitClock: Boolean,
        val isExplicitEarly: Boolean = false,
        val isExplicitLate: Boolean = false,
        /** The words tie it to bedtime. */
        val isBeforeBed: Boolean = false,
        /** The words tie it to a bedtime that nobody gave, so [epochSec] is the evening's usual hour. */
        val isGuess: Boolean = false,
    )

    private data class DoseCue(
        val value: Double,
        val unit: String,
        val rawText: String,
    )

    private data class PendingProposal(
        val descriptor: JournalCatalogDescriptor,
        var answeredYes: Boolean,
        var numericValue: Double?,
        val notes: MutableList<String>,
        val clauses: MutableList<String>,
    )

    /**
     * Parses a single conversational check-in [sentence] into structured journal proposals,
     * caffeine dose events, last-meal timing, and any transparently preserved unmatched clauses.
     *
     * [plannedBedtimeEpochSec] is a bedtime that was logged or planned, or null. No other time is put in its place here: what the
     * sentence gives is saved, so a stand-in would become a record.
     */
    fun parse(
        sentence: String,
        date: LocalDate,
        zone: ZoneId,
        plannedBedtimeEpochSec: Long?,
        catalog: List<JournalCatalogDescriptor> = emptyList(),
        caffeineAssessor: (doses: List<DoseEvent>, bedtimeEpochSec: Long) -> CaffeineBedtimeAssessment?,
    ): ParsedCheckInDraft {
        if (sentence.isBlank()) {
            return ParsedCheckInDraft(
                rawSentence = sentence,
                journalProposals = emptyList(),
                caffeineDoses = emptyList(),
                mealTiming = null,
                unmatchedClauses = emptyList(),
            )
        }

        val catalogByNorm = LinkedHashMap<String, JournalCatalogDescriptor>()
        for (item in catalog) {
            val norm = normalizeKey(item.canonical)
            if (norm.isNotEmpty() && norm !in catalogByNorm) {
                catalogByNorm[norm] = item
            }
        }
        for (item in catalog) {
            for (alias in item.aliases) {
                val normAlias = normalizeKey(alias)
                if (normAlias.isNotEmpty() && normAlias !in catalogByNorm) {
                    catalogByNorm[normAlias] = item
                }
            }
        }
        val customCatalog = catalog.filter { item ->
            normalizeKey(item.canonical) !in STARTER_NORM_SET &&
                item.aliases.none { normalizeKey(it) in STARTER_NORM_SET }
        }

        fun descriptorForStarter(canonical: String): JournalCatalogDescriptor {
            val existing = catalogByNorm[normalizeKey(canonical)]
            return existing ?: JournalCatalogDescriptor(
                canonical = canonical,
                displayName = STARTER_DEFAULT_DISPLAY[canonical] ?: canonical,
            )
        }

        // Pass 1: Clause segmentation
        val clauses = segmentClauses(sentence)

        val proposalsByKey = LinkedHashMap<String, PendingProposal>()
        val caffeineDoses = mutableListOf<CaffeineDoseProposal>()
        val caffeineClauses = mutableListOf<String>()
        var hasExplicitLateCaffeineCue = false
        var hasExplicitEarlyCaffeineCue = false
        var hasNegatedCaffeineClause = false
        var negatedCaffeineClause: String? = null
        var bestMealTiming: MealTimingProposal? = null
        val unmatched = mutableListOf<String>()

        fun upsertProposal(
            descriptor: JournalCatalogDescriptor,
            answeredYes: Boolean,
            numericValue: Double?,
            noteSnippet: String?,
            sourceClause: String,
            accumulateNumeric: Boolean = false,
        ) {
            val key = normalizeKey(descriptor.canonical)
            val existing = proposalsByKey[key]
            if (existing == null) {
                val notes = mutableListOf<String>()
                if (!noteSnippet.isNullOrBlank()) notes.add(noteSnippet)
                proposalsByKey[key] = PendingProposal(
                    descriptor = descriptor,
                    answeredYes = answeredYes,
                    numericValue = if (descriptor.isNumeric) numericValue else null,
                    notes = notes,
                    clauses = mutableListOf(sourceClause),
                )
            } else {
                existing.answeredYes = existing.answeredYes || answeredYes
                if (descriptor.isNumeric && numericValue != null) {
                    existing.numericValue = if (accumulateNumeric && existing.numericValue != null) {
                        existing.numericValue!! + numericValue
                    } else {
                        numericValue
                    }
                }
                if (!noteSnippet.isNullOrBlank() && noteSnippet !in existing.notes) {
                    existing.notes.add(noteSnippet)
                }
                if (sourceClause !in existing.clauses) {
                    existing.clauses.add(sourceClause)
                }
            }
        }

        for (clause in clauses) {
            var matched = false
            // Pass 2: Clause-scoped negation
            val negated = hasClauseNegation(clause)
            // Pass 3: Explicit time & dose cues
            val doseCue = extractDoseCue(clause)
            val alcoholPresent = isAlcoholClause(clause)
            val caffeineMatch = extractCaffeineMatch(clause, doseCue, alcoholPresent)
            val mealPresent = isMealClause(clause)

            val timeHint = extractTimeHint(
                clause = clause,
                date = date,
                zone = zone,
                plannedBedtimeEpochSec = plannedBedtimeEpochSec,
                isCaffeineContext = caffeineMatch != null,
                isMealContext = mealPresent,
            )

            // --- Starter 1: Caffeine & Late Caffeine ---
            if (caffeineMatch != null) {
                matched = true
                if (negated || caffeineMatch.isDecaf) {
                    hasNegatedCaffeineClause = true
                    if (negatedCaffeineClause == null) negatedCaffeineClause = clause
                } else {
                    val effectiveEpoch = timeHint?.epochSec ?: epochFor(date, DEFAULT_CAFFEINE_HOUR, zone)
                    caffeineDoses.add(
                        CaffeineDoseProposal(
                            count = caffeineMatch.count,
                            doseMgEach = caffeineMatch.doseMgEach,
                            inferredEpochSec = effectiveEpoch,
                            label = caffeineMatch.label,
                            timeIsGuess = timeHint == null || timeHint.isGuess,
                        ),
                    )
                    caffeineClauses.add(clause)
                    if (LATE_CAFFEINE_HINT_REGEX.containsMatchIn(clause) || timeHint?.isExplicitLate == true) {
                        hasExplicitLateCaffeineCue = true
                    }
                    if (EARLY_CAFFEINE_HINT_REGEX.containsMatchIn(clause) || timeHint?.isExplicitEarly == true) {
                        hasExplicitEarlyCaffeineCue = true
                    }
                }
            }

            // --- Starter 2: Alcohol ---
            if (alcoholPresent) {
                matched = true
                val desc = descriptorForStarter(CANONICAL_ALCOHOL)
                val sober = ALCOHOL_SOBER_REGEX.containsMatchIn(clause)
                val yes = if (sober) negated else !negated
                val units = if (yes) extractCount(clause, ALCOHOL_DIRECT_REGEX, ALCOHOL_DRINK_REGEX).toDouble() else 0.0
                val note = if (yes) {
                    if (units > 1.0) "${units.toInt()} drinks · $clause" else clause
                } else {
                    clause
                }
                upsertProposal(
                    descriptor = desc,
                    answeredYes = yes,
                    numericValue = if (yes) units else 0.0,
                    noteSnippet = note,
                    sourceClause = clause,
                    accumulateNumeric = true,
                )
            }

            // --- Starter 3: Meal Timing & Late Meal ---
            if (mealPresent) {
                val desc = descriptorForStarter(CANONICAL_LATE_MEAL)
                val isFastedOrEarly = FASTED_REGEX.containsMatchIn(clause)
                val isExplicitLateMeal = LATE_MEAL_HINT_REGEX.containsMatchIn(clause)

                val mealEpoch: Long? = when {
                    timeHint != null -> timeHint.epochSec
                    isExplicitLateMeal && !negated -> epochFor(date, EVENING_HOUR, zone)
                    isFastedOrEarly && !negated && clause.lowercase(Locale.US).contains("early") ->
                        epochFor(date, LocalTime.of(18, 30), zone)
                    else -> null
                }

                if (mealEpoch != null && !negated) {
                    matched = true
                    val classification = when {
                        plannedBedtimeEpochSec != null -> Pharmacokinetics.classifyMealTiming(mealEpoch, plannedBedtimeEpochSec).classification
                        timeHint?.isBeforeBed == true -> MealTimingClass.LATE_MEAL
                        else -> null
                    }
                    val isLate = classification == MealTimingClass.LATE_MEAL
                    val proposal = MealTimingProposal(inferredEpochSec = mealEpoch, classification = classification, countsAsConfounder = isLate)
                    val currentBest = bestMealTiming
                    if (currentBest == null || proposal.inferredEpochSec >= currentBest.inferredEpochSec) {
                        bestMealTiming = proposal
                    }
                    val formattedTime = formatLocalTime(mealEpoch, zone)
                    when {
                        isLate || isExplicitLateMeal -> upsertProposal(
                            descriptor = desc,
                            answeredYes = true,
                            numericValue = null,
                            noteSnippet = "meal at $formattedTime",
                            sourceClause = clause,
                        )
                        classification == MealTimingClass.OPTIMAL_FASTED || isFastedOrEarly -> upsertProposal(
                            descriptor = desc,
                            answeredYes = false,
                            numericValue = null,
                            noteSnippet = "meal at $formattedTime",
                            sourceClause = clause,
                        )
                    }
                } else if (negated || isFastedOrEarly) {
                    matched = true
                    upsertProposal(
                        descriptor = desc,
                        answeredYes = false,
                        numericValue = null,
                        noteSnippet = clause,
                        sourceClause = clause,
                    )
                }
            }

            // --- Starter 4: Stressed ---
            if (STRESSED_POS_REGEX.containsMatchIn(clause) || STRESSED_NEG_REGEX.containsMatchIn(clause)) {
                matched = true
                val desc = descriptorForStarter(CANONICAL_STRESSED)
                val isCalmWord = STRESSED_NEG_REGEX.containsMatchIn(clause)
                val yes = if (isCalmWord) negated else !negated
                val contextNote = extractContextSnippet(clause, STRESSED_POS_REGEX) ?: clause
                upsertProposal(
                    descriptor = desc,
                    answeredYes = yes,
                    numericValue = null,
                    noteSnippet = contextNote,
                    sourceClause = clause,
                )
            }

            // --- Starter 5: Magnesium ---
            if (MAGNESIUM_REGEX.containsMatchIn(clause)) {
                matched = true
                val desc = descriptorForStarter(CANONICAL_MAGNESIUM)
                val yes = !negated
                val num = if (yes && doseCue != null) convertDoseForUnit(doseCue, desc.unit) else null
                val note = when {
                    !yes -> clause
                    doseCue != null -> doseCue.rawText
                    else -> null
                }
                upsertProposal(
                    descriptor = desc,
                    answeredYes = yes,
                    numericValue = num,
                    noteSnippet = note,
                    sourceClause = clause,
                )
            }

            // --- Starter 6: Screen in bed ---
            if (SCREEN_IN_BED_REGEX.containsMatchIn(clause)) {
                matched = true
                upsertProposal(
                    descriptor = descriptorForStarter(CANONICAL_SCREEN_IN_BED),
                    answeredYes = !negated,
                    numericValue = null,
                    noteSnippet = clause,
                    sourceClause = clause,
                )
            }

            // --- Starter 7: Sauna ---
            if (SAUNA_REGEX.containsMatchIn(clause)) {
                matched = true
                val desc = descriptorForStarter(CANONICAL_SAUNA)
                val yes = !negated
                val minutes = if (yes) extractDurationMinutes(clause) else null
                upsertProposal(
                    descriptor = desc,
                    answeredYes = yes,
                    numericValue = minutes,
                    noteSnippet = if (minutes != null) "${minutes.toInt()}m" else clause,
                    sourceClause = clause,
                )
            }

            // --- Starter 8: Share bed ---
            if (SHARE_BED_POS_REGEX.containsMatchIn(clause) || SHARE_BED_NEG_REGEX.containsMatchIn(clause)) {
                matched = true
                val alone = SHARE_BED_NEG_REGEX.containsMatchIn(clause)
                val yes = if (alone) negated else !negated
                upsertProposal(
                    descriptor = descriptorForStarter(CANONICAL_SHARE_BED),
                    answeredYes = yes,
                    numericValue = null,
                    noteSnippet = clause,
                    sourceClause = clause,
                )
            }

            // --- Starter 9: Sick or ill ---
            if (SICK_REGEX.containsMatchIn(clause)) {
                matched = true
                upsertProposal(
                    descriptor = descriptorForStarter(CANONICAL_SICK),
                    answeredYes = !negated,
                    numericValue = null,
                    noteSnippet = clause,
                    sourceClause = clause,
                )
            }

            // --- Starter 10: Read before bed ---
            if (READ_BEFORE_BED_REGEX.containsMatchIn(clause)) {
                matched = true
                upsertProposal(
                    descriptor = descriptorForStarter(CANONICAL_READ_BEFORE_BED),
                    answeredYes = !negated,
                    numericValue = null,
                    noteSnippet = clause,
                    sourceClause = clause,
                )
            }

            // --- Custom Catalog Matching (displayName, stripped canonical, aliases) ---
            val customMatches = matchCustomCatalog(clause, customCatalog)
            for (custom in customMatches) {
                matched = true
                val yes = !negated
                val num = if (yes && custom.isNumeric) {
                    doseCue?.let { convertDoseForUnit(it, custom.unit) }
                        ?: extractDurationMinutes(clause)
                        ?: extractStandaloneNumber(clause)
                } else {
                    null
                }
                val note = when {
                    !yes -> clause
                    doseCue != null -> doseCue.rawText
                    else -> clause
                }
                upsertProposal(
                    descriptor = custom,
                    answeredYes = yes,
                    numericValue = num,
                    noteSnippet = note,
                    sourceClause = clause,
                )
            }

            if (!matched) {
                unmatched.add(clause)
            }
        }

        // Pass 4 (Pharmacokinetics): resolve "Did you have caffeine late in the day?" from all doses.
        val lateCafDesc = descriptorForStarter(CANONICAL_LATE_CAFFEINE)
        if (caffeineDoses.isNotEmpty()) {
            val doseEvents = caffeineDoses.mapIndexed { idx, d ->
                DoseEvent(
                    id = "parsed_caf_$idx",
                    compoundId = Pharmacokinetics.CAFFEINE.id,
                    compoundName = d.label,
                    doseMg = d.totalMg,
                    takenAtEpochSec = d.inferredEpochSec,
                    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                )
            }
            val assessment = plannedBedtimeEpochSec?.let { caffeineAssessor(doseEvents, it) }
            val totalMg = assessment?.totalDailyMg ?: doseEvents.sumOf { it.doseMg }
            val cautionMg = Pharmacokinetics.CAFFEINE.bedtimeCautionMg ?: 50.0
            val anyAtOrAfterCutoff = caffeineDoses.any { dose ->
                val local = Instant.ofEpochSecond(dose.inferredEpochSec).atZone(zone).toLocalTime()
                !local.isBefore(LATE_CAFFEINE_CUTOFF)
            }
            val isLate = (assessment != null && assessment.residualMgAtBedtime >= cautionMg) ||
                anyAtOrAfterCutoff ||
                hasExplicitLateCaffeineCue

            val combinedClauses = caffeineClauses.joinToString("; ")
            if (isLate) {
                upsertProposal(
                    descriptor = lateCafDesc,
                    answeredYes = true,
                    numericValue = totalMg,
                    noteSnippet = combinedClauses,
                    sourceClause = caffeineClauses.first(),
                )
            } else if (hasExplicitEarlyCaffeineCue || hasNegatedCaffeineClause ||
                caffeineDoses.all { Instant.ofEpochSecond(it.inferredEpochSec).atZone(zone).toLocalTime().isBefore(LATE_CAFFEINE_CUTOFF) }
            ) {
                upsertProposal(
                    descriptor = lateCafDesc,
                    answeredYes = false,
                    numericValue = totalMg,
                    noteSnippet = combinedClauses,
                    sourceClause = caffeineClauses.first(),
                )
            }
        } else if (hasNegatedCaffeineClause && negatedCaffeineClause != null) {
            upsertProposal(
                descriptor = lateCafDesc,
                answeredYes = false,
                numericValue = 0.0,
                noteSnippet = negatedCaffeineClause,
                sourceClause = negatedCaffeineClause,
            )
        }

        val proposals = proposalsByKey.values.map { p ->
            JournalProposal(
                canonical = p.descriptor.canonical,
                displayName = p.descriptor.displayName.ifBlank { p.descriptor.canonical },
                answeredYes = p.answeredYes,
                numericValue = p.numericValue,
                noteSnippet = p.notes.takeIf { it.isNotEmpty() }?.joinToString("; "),
                sourceClause = p.clauses.joinToString("; "),
                origin = JournalProposalOrigin.LOCAL,
            )
        }

        return ParsedCheckInDraft(
            rawSentence = sentence,
            journalProposals = proposals,
            caffeineDoses = caffeineDoses,
            mealTiming = bestMealTiming,
            unmatchedClauses = unmatched,
        )
    }

    /** Pass 1 helper: deterministic clause splitter preserving `9:30`, `9.30 pm`, `9 p.m.`, and decimals. */
    internal fun segmentClauses(sentence: String): List<String> {
        val normalized = DOTTED_MERIDIEM_REGEX.replace(sentence) { m -> "${m.groupValues[1]}m" }
        return CLAUSE_SPLIT_REGEX.split(normalized)
            .map { it.trim().trimEnd('.', ',', ';') }
            .filter { it.isNotEmpty() }
    }

    /** Pass 2 helper: strictly clause-scoped negation detection. */
    internal fun hasClauseNegation(clause: String): Boolean = NEGATION_REGEX.containsMatchIn(clause)

    /** Unicode-safe key normalizer mirroring `normJournalKey` without Android ICU regex quirks. */
    internal fun normalizeKey(raw: String): String = buildString {
        var prevSpace = true
        for (c in raw) {
            if (c.isWhitespace()) {
                if (!prevSpace) append(' ')
                prevSpace = true
            } else {
                append(c)
                prevSpace = false
            }
        }
    }.trim().lowercase(Locale.US)

    private fun extractDoseCue(clause: String): DoseCue? {
        val m = DOSE_REGEX.find(clause) ?: return null
        val value = m.groupValues[1].toDoubleOrNull() ?: return null
        val unit = m.groupValues[2].lowercase(Locale.US)
        return DoseCue(value = value, unit = unit, rawText = "${m.groupValues[1]}$unit")
    }

    private fun convertDoseForUnit(cue: DoseCue, targetUnit: String?): Double {
        val normTarget = targetUnit?.trim()?.lowercase(Locale.US) ?: return cue.value
        return when {
            normTarget == cue.unit -> cue.value
            normTarget == "mg" && cue.unit == "g" -> cue.value * 1000.0
            normTarget == "g" && cue.unit == "mg" -> cue.value / 1000.0
            else -> cue.value
        }
    }

    private fun extractDurationMinutes(clause: String): Double? {
        val m = DURATION_MINUTES_REGEX.find(clause) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    private fun extractStandaloneNumber(clause: String): Double? {
        // Skip clock times like 9:30 or 9.30 pm
        val cleaned = CLOCK_12H_REGEX.replace(
            CLOCK_COLON_REGEX.replace(clause, " "),
            " ",
        )
        val m = STANDALONE_NUMBER_REGEX.find(cleaned) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    private data class CaffeineMatch(
        val count: Int,
        val doseMgEach: Double,
        val label: String,
        val isDecaf: Boolean = false,
    )

    private fun extractCaffeineMatch(
        clause: String,
        doseCue: DoseCue?,
        alcoholPresent: Boolean,
    ): CaffeineMatch? {
        val isDecaf = DECAF_REGEX.containsMatchIn(clause)
        val hasEnergy = ENERGY_DRINK_REGEX.containsMatchIn(clause)
        val hasEspresso = ESPRESSO_REGEX.containsMatchIn(clause) ||
            (!alcoholPresent && !clause.lowercase(Locale.US).contains("flu") && SHOT_REGEX.containsMatchIn(clause))
        val hasCoffee = COFFEE_REGEX.containsMatchIn(clause)
        val hasTea = TEA_REGEX.containsMatchIn(clause)
        val hasCaffeineWord = CAFFEINE_WORD_REGEX.containsMatchIn(clause)

        if (!hasEnergy && !hasEspresso && !hasCoffee && !hasTea && !hasCaffeineWord && !isDecaf) {
            return null
        }
        if (isDecaf) {
            return CaffeineMatch(count = 0, doseMgEach = 0.0, label = "Decaf", isDecaf = true)
        }

        // Explicit mg caffeine (e.g. "200mg caffeine") overrides beverage defaults; 0mg -> negated/zero.
        if (hasCaffeineWord && doseCue != null && (doseCue.unit == "mg" || doseCue.unit == "g")) {
            val mg = if (doseCue.unit == "g") doseCue.value * 1000.0 else doseCue.value
            if (mg <= 0.0) {
                return CaffeineMatch(count = 0, doseMgEach = 0.0, label = "Caffeine", isDecaf = true)
            }
            return CaffeineMatch(count = 1, doseMgEach = mg, label = "Caffeine")
        }

        return when {
            hasEnergy -> CaffeineMatch(
                count = extractCount(clause, ENERGY_DRINK_REGEX),
                doseMgEach = 160.0,
                label = "Energy drink",
            )
            hasEspresso -> CaffeineMatch(
                count = extractCount(clause, ESPRESSO_REGEX, SHOT_REGEX),
                doseMgEach = 75.0,
                label = "Espresso",
            )
            hasCoffee -> {
                val lower = clause.lowercase(Locale.US)
                val label = when {
                    lower.contains("latte") -> "Latte"
                    lower.contains("americano") -> "Americano"
                    else -> "Coffee"
                }
                CaffeineMatch(
                    count = extractCount(clause, COFFEE_REGEX),
                    doseMgEach = Pharmacokinetics.CAFFEINE.defaultDoseMg, // 100.0 mg
                    label = label,
                )
            }
            hasTea -> {
                val label = if (clause.lowercase(Locale.US).contains("matcha")) "Matcha" else "Tea"
                CaffeineMatch(
                    count = extractCount(clause, TEA_REGEX),
                    doseMgEach = 50.0,
                    label = label,
                )
            }
            else -> CaffeineMatch(
                count = 1,
                doseMgEach = Pharmacokinetics.CAFFEINE.defaultDoseMg,
                label = "Caffeine",
            )
        }
    }

    private fun isAlcoholClause(clause: String): Boolean =
        ALCOHOL_DIRECT_REGEX.containsMatchIn(clause) ||
            ALCOHOL_DRINK_REGEX.containsMatchIn(clause) ||
            ALCOHOL_SOBER_REGEX.containsMatchIn(clause)

    private fun isMealClause(clause: String): Boolean =
        MEAL_REGEX.containsMatchIn(clause) || FASTED_REGEX.containsMatchIn(clause)

    private fun extractCount(clause: String, vararg targetRegexes: Regex): Int {
        for (rx in targetRegexes) {
            val m = rx.find(clause) ?: continue
            val prefix = clause.substring(0, m.range.first).trim()
            if (prefix.isEmpty()) continue
            // Look at the trailing tokens immediately preceding the item (skip optional "cups of", "large iced", etc.)
            val cleanedPrefix = prefix.replace(COUNT_MODIFIER_SUFFIX_REGEX, "").trim()
            val lastToken = cleanedPrefix.split(WHITESPACE_REGEX).lastOrNull()?.lowercase(Locale.US) ?: continue
            lastToken.toIntOrNull()?.takeIf { it in 1..20 }?.let { return it }
            WORD_COUNTS[lastToken]?.let { return it }
        }
        return 1
    }

    private fun extractTimeHint(
        clause: String,
        date: LocalDate,
        zone: ZoneId,
        plannedBedtimeEpochSec: Long?,
        isCaffeineContext: Boolean,
        isMealContext: Boolean,
    ): TimeHint? {
        // 1. Explicit 12h clock with am/pm (e.g. "9:30pm", "9.30 pm", "2pm")
        CLOCK_12H_REGEX.find(clause)?.let { m ->
            val rawHour = m.groupValues[1].toIntOrNull()
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val isPm = m.groupValues[3].lowercase(Locale.US).startsWith("p")
            if (rawHour != null && rawHour in 1..12 && minute in 0..59) {
                val hour24 = when {
                    isPm && rawHour < 12 -> rawHour + 12
                    !isPm && rawHour == 12 -> 0
                    else -> rawHour
                }
                val lt = LocalTime.of(hour24, minute)
                return TimeHint(
                    epochSec = epochFor(date, lt, zone),
                    localTime = lt,
                    isExplicitClock = true,
                    isExplicitEarly = hour24 < 12,
                    isExplicitLate = hour24 >= 14,
                )
            }
        }

        // 2. Explicit colon clock or "at 9.30" or "at 9"
        val bareMatch = CLOCK_COLON_REGEX.find(clause)
            ?: CLOCK_AT_DOT_REGEX.find(clause)
            ?: CLOCK_AT_HOUR_REGEX.find(clause)
        if (bareMatch != null) {
            val rawHour = bareMatch.groupValues[1].toIntOrNull()
            val minute = if (bareMatch.groupValues.size > 2) bareMatch.groupValues[2].toIntOrNull() ?: 0 else 0
            if (rawHour != null && rawHour in 0..23 && minute in 0..59) {
                val disambiguated = disambiguateBareHour(
                    rawHour = rawHour,
                    clause = clause,
                    isCaffeineContext = isCaffeineContext,
                    isMealContext = isMealContext,
                )
                val lt = LocalTime.of(disambiguated, minute)
                return TimeHint(
                    epochSec = epochFor(date, lt, zone),
                    localTime = lt,
                    isExplicitClock = true,
                    isExplicitEarly = disambiguated < 12,
                    isExplicitLate = disambiguated >= 14,
                )
            }
        }

        // 3. Named relative time cues
        val lower = clause.lowercase(Locale.US)
        return when {
            REL_BEFORE_BED_REGEX.containsMatchIn(lower) -> {
                val sec = plannedBedtimeEpochSec?.let { it - 45L * 60L } ?: epochFor(date, EVENING_HOUR, zone)
                val lt = Instant.ofEpochSecond(sec).atZone(zone).toLocalTime()
                TimeHint(sec, lt, isExplicitClock = false, isExplicitLate = true, isBeforeBed = true, isGuess = plannedBedtimeEpochSec == null)
            }
            REL_BEFORE_NOON_REGEX.containsMatchIn(lower) -> {
                val lt = LocalTime.of(11, 0)
                TimeHint(epochFor(date, lt, zone), lt, isExplicitClock = false, isExplicitEarly = true)
            }
            REL_EARLY_AFTERNOON_REGEX.containsMatchIn(lower) -> {
                val lt = LocalTime.of(13, 30)
                TimeHint(epochFor(date, lt, zone), lt, isExplicitClock = false)
            }
            REL_AFTERNOON_REGEX.containsMatchIn(lower) -> {
                val lt = LocalTime.of(15, 30)
                TimeHint(epochFor(date, lt, zone), lt, isExplicitClock = false, isExplicitLate = true)
            }
            REL_MORNING_REGEX.containsMatchIn(lower) -> {
                val lt = LocalTime.of(8, 30)
                TimeHint(epochFor(date, lt, zone), lt, isExplicitClock = false, isExplicitEarly = true)
            }
            REL_EVENING_REGEX.containsMatchIn(lower) -> {
                val lt = EVENING_HOUR
                TimeHint(epochFor(date, lt, zone), lt, isExplicitClock = false, isExplicitLate = true)
            }
            else -> null
        }
    }

    private fun disambiguateBareHour(
        rawHour: Int,
        clause: String,
        isCaffeineContext: Boolean,
        isMealContext: Boolean,
    ): Int {
        if (rawHour >= 13 || rawHour == 0) return rawHour
        val lower = clause.lowercase(Locale.US)
        val hasMorningHint = MORNING_HINT_REGEX.containsMatchIn(lower)
        if (hasMorningHint) return rawHour
        val hasAfternoonHint = lower.contains("afternoon")
        if (hasAfternoonHint && rawHour in 1..6) return rawHour + 12
        val hasEveningContext = EVENING_CONTEXT_REGEX.containsMatchIn(lower) || isMealContext
        if (hasEveningContext && rawHour in 5..11) return rawHour + 12
        if (isCaffeineContext && rawHour in 1..6) return rawHour + 12
        return rawHour
    }

    private fun extractContextSnippet(clause: String, keywordRegex: Regex): String? {
        val m = keywordRegex.find(clause) ?: return null
        val tail = clause.substring(m.range.last + 1).trim()
        return tail.takeIf { it.isNotEmpty() }
    }

    private fun matchCustomCatalog(
        clause: String,
        customCatalog: List<JournalCatalogDescriptor>,
    ): List<JournalCatalogDescriptor> {
        if (customCatalog.isEmpty()) return emptyList()
        val normClause = normalizeKey(clause)
        if (normClause.isEmpty()) return emptyList()

        val hits = mutableListOf<Pair<Int, JournalCatalogDescriptor>>()
        for (item in customCatalog) {
            val candidates = buildSet {
                val disp = normalizeKey(item.displayName).trimEnd('?')
                if (disp.length >= 2) add(disp)
                val strippedCanonical = normalizeKey(item.canonical)
                    .trimEnd('?')
                    .replace(LEADING_QUESTION_PREFIX_REGEX, "")
                    .trim()
                if (strippedCanonical.length >= 2) add(strippedCanonical)
                for (alias in item.aliases) {
                    val normAlias = normalizeKey(alias).trimEnd('?')
                    if (normAlias.length >= 2) add(normAlias)
                }
            }
            var bestLen = 0
            for (phrase in candidates) {
                val rx = Regex("""(?<![a-z0-9])${Regex.escape(phrase)}(?![a-z0-9])""")
                if (rx.containsMatchIn(normClause) && phrase.length > bestLen) {
                    bestLen = phrase.length
                }
            }
            if (bestLen > 0) {
                hits.add(bestLen to item)
            }
        }
        return hits.sortedByDescending { it.first }.map { it.second }.distinctBy { normalizeKey(it.canonical) }
    }

    /**
     * Pure deterministic mood extractor returning a score in `1.0..5.0`, or `null` if no mood
     * rating or mood keyword appears in [sentence]. Explicit numeric ratings (e.g. `"mood 4 out of 5"`,
     * `"mood 4/5"`, `"mood 8/10"`) take precedence over qualitative cues (`"felt great"`, `"exhausted"`).
     * Clause-scoped negation prevents `"not great"` from falsely scoring 5.0.
     */
    fun extractMoodScore(sentence: String): Double? {
        if (sentence.isBlank()) return null
        val clauses = segmentClauses(sentence)
        // Pass A: explicit numeric rating (highest priority)
        for (clause in clauses) {
            MOOD_OUT_OF_FIVE_REGEX.find(clause)?.let { m ->
                val v = m.groupValues[1].toDoubleOrNull()
                if (v != null && v.isFinite() && v in 1.0..5.0) return v
            }
            MOOD_OUT_OF_TEN_REGEX.find(clause)?.let { m ->
                val v = m.groupValues[1].toDoubleOrNull()
                if (v != null && v.isFinite() && v in 1.0..10.0) {
                    val scaled = kotlin.math.round((v / 2.0) * 10.0) / 10.0
                    return scaled.coerceIn(1.0, 5.0)
                }
            }
            MOOD_BARE_NUMBER_REGEX.find(clause)?.let { m ->
                val v = m.groupValues[1].toDoubleOrNull()
                if (v != null && v.isFinite() && v in 1.0..5.0) return v
            }
        }
        // Pass B: qualitative mood keywords (clause-scoped negation respected)
        for (clause in clauses) {
            val negated = hasClauseNegation(clause)
            when {
                MOOD_VERY_LOW_REGEX.containsMatchIn(clause) -> return if (negated) 3.5 else 1.0
                MOOD_LOW_REGEX.containsMatchIn(clause) -> return if (negated) 3.5 else 2.0
                MOOD_VERY_HIGH_REGEX.containsMatchIn(clause) -> return if (negated) 2.5 else 5.0
                MOOD_HIGH_REGEX.containsMatchIn(clause) -> return if (negated) 2.5 else 4.0
                MOOD_NEUTRAL_REGEX.containsMatchIn(clause) -> return 3.0
            }
        }
        return null
    }

    /** True when [clause] carries only a mood rating/keyword handled by [extractMoodScore]. */
    fun isMoodClause(clause: String): Boolean {
        if (clause.isBlank()) return false
        return MOOD_OUT_OF_FIVE_REGEX.containsMatchIn(clause) ||
            MOOD_OUT_OF_TEN_REGEX.containsMatchIn(clause) ||
            MOOD_BARE_NUMBER_REGEX.containsMatchIn(clause) ||
            MOOD_VERY_HIGH_REGEX.containsMatchIn(clause) ||
            MOOD_HIGH_REGEX.containsMatchIn(clause) ||
            MOOD_NEUTRAL_REGEX.containsMatchIn(clause) ||
            MOOD_LOW_REGEX.containsMatchIn(clause) ||
            MOOD_VERY_LOW_REGEX.containsMatchIn(clause)
    }

    private fun epochFor(date: LocalDate, time: LocalTime, zone: ZoneId): Long =
        date.atTime(time).atZone(zone).toEpochSecond()

    private fun formatLocalTime(epochSec: Long, zone: ZoneId): String {
        val lt = Instant.ofEpochSecond(epochSec).atZone(zone).toLocalTime()
        return String.format(Locale.US, "%02d:%02d", lt.hour, lt.minute)
    }
}
