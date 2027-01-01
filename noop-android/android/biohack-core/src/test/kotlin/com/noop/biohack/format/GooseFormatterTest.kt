package com.noop.biohack.format

import com.noop.biohack.GoldenJson
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * [GooseFormatter] and [GooseStrapState] against `Tools/parity_cases/format/goose_formatter.json`, the table the Swift
 * `GooseFormatterTests` reads too.
 */
class GooseFormatterTest {

    /** Every call the table must hold, so a function without rows fails. */
    private val calls = setOf(
        "shortDate", "longDate", "weekday", "axisDate", "month", "dayTitle", "time", "timeWithSeconds", "timeRange", "timeWithPlace", "dateTime",
        "onThisPhone", "synced",
        "duration", "minutesOfWhole", "halfLife", "ago", "within", "remaining", "amount", "dose", "draw", "drawDetail", "drawChanged",
        "dosesLeft", "savedSentence", "savedVial", "interval", "howOften",
        "programRow", "compounds", "restOrSickLeftOut", "restOrSickAmong", "savedProgram", "cardSnoozed", "doseSnoozed", "assumed", "bedtimeFrom", "assumesBedtime", "setBedtimeButton", "portions", "mixedStrength",
        "strengthChanged", "strengthDiffers", "strengthQuestion", "fullVialQuestion", "alreadyDrawn", "level", "levelRange", "levelUnit", "bloodAlcohol", "percent", "heartRate", "hrv",
        "breathing", "strain", "temperatureDifference", "energy", "difference", "range", "points", "site", "source", "noValue",
        "missing", "needs", "doseMark", "strapState", "strapAlarm",
        "times", "amountLeft", "leastAmount", "strength", "route", "temperatureRange", "sameDose", "timesUsual",
        "forDose", "drawLabel", "routeAndSite", "doseNumber", "removedDose", "beforeEdit", "afterMixing",
        "enterAtLeast", "lastDay", "vialExpired", "takenFromExpired", "button", "logAgainButton", "deleteDoseButton",
        "deleteButton", "deleteProgramButton", "saveStrengthButton", "useTimeButton", "dosesDue", "dueSince",
        "widgetDose", "comingUp", "takeLine", "dosesToday", "savedInPart", "savedAt", "takenRow",
        "lateDose", "dayCounts", "stepOfProgram", "stepLine", "stepDoses", "stepState", "programNotEditable",
        "deletedDose", "deletedEntry", "deleted", "deletedProgram", "vialBackTo", "vialHasLeft", "dosesStay",
        "dosesStillName", "wentWith", "deletedMealJournalShut", "notUndone", "lastUsed", "loading", "noWeekChange",
        "nightsScored", "nights",
        "step", "leftIn", "moreThanLeft", "bloodAlcoholRange", "almostGone", "onBoardAt", "doseAdds", "rangeAtBed", "assumes",
        "netEnergy", "usual", "alsoDue", "widgetNext", "hasExpired", "tooLittleLeft", "canBeUsed", "chosenFrom", "mixedRow",
        "vialListed", "closedOn", "newVial", "nameTaken", "leftWas", "leftOfFull", "typedNow", "notCounted", "tookFromButton",
        "useVialButton", "keepVialButton", "listedUnder", "siteNext", "siteUsed", "tookDoses", "savedNotice", "sessions",
        "ofNeeded", "deleteProgramQuestion", "deleteProgramWarning", "deletePresetQuestion",
        "forgetStrapQuestion", "removeSourceQuestion",
        "tellStrapQuestion", "tellStrap", "tellStrapCost", "tellStrapNow", "tellStrapNotOffered", "tellStrapButton", "rawRecordingGoesOn",
        "removeSourceWarning", "removeSourceButton", "restoreQuestion", "restoreWarning", "assumesButton", "change",
        "lengthChange", "scaleEnd", "programWhen", "wasDue", "usualInGoose", "notInPlot", "linesAt", "nightFromDose", "undone", "counted", "dayRange", "days", "mostDigits", "tooManyDigits", "takesDigits", "mostBarcodeDigits", "tooManyBarcodeDigits", "takesBarcode", "isWholeBarcode", "bodyMass", "height", "year", "years", "place", "build", "licenceParagraphs", "enter", "bodyLimits", "bodyFields", "bodyRead", "bodyWrongField", "body", "bodyValue", "bodyKept", "bodyDigits", "ageAllowed", "ageYears",
        "restoreTakenBackTitle", "restoreTakenBack", "journalNotRead", "journalNotWritten", "savedAndNot", "stepDidNotWork",
        "numberStays", "journalDidNotOpen", "journalNotUpdatedYet", "journalNotReadable", "noJournalInIt", "withoutDoses", "restoreWithoutDoses", "fullerBackupStays", "anyoneCanRead",
        "doseRow", "chooseVial", "loggedDifferent", "vialCanBeUsed", "dosesThatDay", "skippedDoses", "programsNotRead", "doseLogged", "vialsHaveLeft", "withUndo", "efficient", "levelNow", "levelAt", "againstLimit", "eaten", "inRange", "answered", "showMore", "gooseSays",
        "at", "dayDidNotLoad", "usualDifference", "lastScore", "nightsSoFar", "moreToFirstScore", "confidence", "slept", "noSleepTimes", "vitalsInRange",
        "need", "lengthRange", "lengthDifference", "stage", "afterFallingAsleep", "tonight", "thisNight", "thisNightHasNone", "possibleNap", "deleteNapButton", "endsOn", "ofWhatYouNeeded", "since", "sinceDay", "bed", "nightsAmong", "defaultNeed",
        "inBed", "bedtimePassed", "shareOfNeed", "nothingRings", "below", "useMinuteButton", "savedNight", "stretchesChanged", "deleteNightButton",
        "quietOnSilent", "whatVibrates", "hidesDoseNames", "opensWithScreenLock", "needsScreenLock", "whereDaysComeFrom", "strapAndItsLogs", "savedThere", "notSavedThere",
        "strapRow", "wake", "trials", "crashLogs", "version", "healthspanAge",
        "batteryLasts", "batteryRate", "batteryUnit", "batteryCharged", "bothClocks", "clockSet",
        "levelTitle", "levelTitleAt", "typedDoseNotKept", "nowAt", "peakAt", "onBoardRow", "takenDetail", "dueRow", "logAgainLine", "doses", "inPlot", "onlyInPlot", "hasItsColour", "nextRow", "running", "inUse", "takenIn", "halfLifeRange", "nightsCompared", "comparedNights", "feltStrength", "stepOf", "discardEdit",
        "forecastAtBed", "forecastPeak", "searchCompounds", "count", "routeAndVial", "siteLastUsed", "siteSuggested", "hasTooLittle", "expiredWithLeft", "notDrawnFrom", "useBy", "logsWithNoVial", "takenQuestion", "takenTogether", "savedLinesListed", "closeWithoutLogging", "discardButton", "doseNotSaved", "usualRoute", "savesRecipe", "noteAndMore", "compoundRepeated", "fillsDue", "severalFarAbove", "refusal", "tooLittleForAll", "compoundGone",
        "strainOf21", "daysScored", "zone", "zoneBeats", "zoneTimes", "sessionThatDay", "session", "inSessions", "highestHeartRate", "fromTo", "dosesTaken", "steps", "distance", "restingHeartRate", "filledFromSession", "timesResting", "sessionTimes", "savedSession", "savedNap", "useTimesButton", "itStarted", "pace", "split", "sessionHours", "peakAndAverage", "outOf10", "deleteSession", "sessionsImported", "strainToday", "zoneNow", "fromYourWeight",
    )

    private class Shown(
        val text: String?,
        val readout: GooseReadout? = null,
        val draw: GooseDraw? = null,
        val strap: GooseStrapState? = null,
    )

    @Test
    fun theFormatterWritesEveryRowOfTheSharedTable() {
        val table = GoldenJson.parse(File(GoldenJson.dir("format"), "goose_formatter.json").readText()) as List<*>
        val rows = table.map { Row(it as Map<*, *>) }
        assertEquals(calls, rows.map { it.str("call") }.toSet())
        rows.forEachIndexed { index, row ->
            val call = row.str("call")
            val input = row.row("in")
            val shown = show(call, input)
            val label = "row ${index + 1}, $call ${input.fields}"
            assertEquals(label, row.optStr("text"), shown.text)
            assertEquals("$label: a readout has a spoken form in the table", row.has("spoken"), shown.readout != null)
            shown.readout?.let {
                assertEquals("$label, spoken", row.str("spoken"), it.spoken)
                assertTrue("$label: nothing to draw", it.parts.isNotEmpty())
                assertEquals("$label, parts", row.fields["parts"], it.parts.map { part -> listOf(part.number, part.unit) })
            }
            shown.draw?.let {
                val forms = mapOf(
                    "vial" to it.vial, "strength" to it.strength?.text, "line" to it.line, "label" to it.label,
                    "sentence" to it.sentence, "detail" to it.detail, "short" to it.short, "problem" to it.problem,
                )
                for ((name, text) in forms) {
                    assertTrue("$label: the table does not say $name", row.has(name))
                    assertEquals("$label, $name", row.optStr(name), text)
                }
            }
            shown.strap?.let {
                assertEquals("$label, mark", row.str("mark"), tableName(it.mark))
                assertEquals("$label, tapOpens", row.str("tapOpens"), tableName(it.tapOpens))
            }
        }
    }

    private fun show(call: String, i: Row): Shown = when (call) {
        "shortDate" -> Shown(GooseFormatter.shortDate(i.day("day"), i.day("today")))
        "longDate" -> Shown(GooseFormatter.longDate(i.day("day")))
        "weekday" -> Shown(GooseFormatter.weekday(i.day("day")))
        "axisDate" -> Shown(GooseFormatter.axisDate(i.day("day")))
        "month" -> Shown(GooseFormatter.month(i.int("year"), i.int("month")))
        "dayTitle" -> Shown(GooseFormatter.dayTitle(i.day("day"), i.day("today")))
        "time" ->
            if (i.has("moment")) Shown(GooseFormatter.time(i.moment("moment"), i.zone()))
            else Shown(GooseFormatter.time(minutesAfterMidnight = i.int("minutesAfterMidnight")))
        "timeWithSeconds" -> Shown(GooseFormatter.timeWithSeconds(i.moment("moment"), i.zone()))
        "timeRange" -> Shown(GooseFormatter.timeRange(i.moment("start"), i.moment("end"), i.zone()))
        "timeWithPlace" -> Shown(
            GooseFormatter.timeWithPlace(i.moment("moment"), i.optDbl("loggedOffsetSec")?.toInt(), i.zone(), i.optStr("place")),
        )
        "dateTime" ->
            if (i.has("loggedOffsetSec")) {
                Shown(
                    GooseFormatter.dateTime(
                        i.moment("moment"), i.zone(), i.day("today"), i.int("loggedOffsetSec"), i.optStr("place"),
                    ),
                )
            } else {
                Shown(GooseFormatter.dateTime(i.moment("moment"), i.zone(), i.day("today")))
            }
        "onThisPhone" -> Shown(
            GooseFormatter.onThisPhone(i.moment("moment"), i.optDbl("loggedOffsetSec")?.toInt(), i.zone(), i.day("today")),
        )
        "synced" -> Shown(GooseFormatter.synced(i.optStr("moment")?.let { epoch(it) }, i.moment("now"), i.zone()))
        "duration" -> number(GooseFormatter.duration(i.dbl("minutes")))
        "doses" -> number(GooseFormatter.doses(i.int("count")))
        "strainOf21" -> number(GooseFormatter.strainOf21(i.dbl("strain")))
        "steps" -> number(GooseFormatter.steps(i.dbl("count")))
        "distance" -> number(GooseFormatter.distance(i.dbl("metres"), i.bool("miles")))
        "lengthRange" -> number(GooseFormatter.lengthRange(i.dbl("low"), i.dbl("high")))
        "lengthDifference" -> number(GooseFormatter.lengthDifference(i.dbl("minutes"), i.str("against")))
        "nightsSoFar" -> number(GooseFormatter.nightsSoFar(i.int("have"), i.int("need")))
        "slept" -> number(GooseFormatter.slept(i.dbl("minutes"), i.dbl("needed")))
        "halfLife" -> number(GooseFormatter.halfLife(i.dbl("hours")))
        "ago" ->
            if (i.has("day")) Shown(GooseFormatter.ago(i.day("day"), i.day("today")))
            else Shown(GooseFormatter.ago(i.moment("moment"), i.moment("now")))
        "within" -> Shown(GooseFormatter.within(i.moment("moment"), i.moment("now")))
        "remaining" -> Shown(GooseFormatter.remaining(i.int("minutes")))
        "amount" ->
            if (i.has("typed")) number(GooseFormatter.amount(typed = i.optStr("typed"), unit = i.unit()))
            else number(i.amount())
        "draw" -> draw(i).let { Shown(it.value.text, it.value, it) }
        "drawDetail" -> {
            val made = draw(i.row("draw"))
            if (i.has("withStrength")) Shown(made.detail(i.plannedDose(), i.bool("withStrength")))
            else Shown(made.detail(i.plannedDose()))
        }
        "interval" -> Shown(GooseFormatter.interval(i.optDbl("hours")))
        "howOften" -> Shown(GooseFormatter.howOften(howOften(i.row("often"))))
        "programRow" -> {
            val timing = when {
                i.has("starts") -> GooseProgramTiming.Starts(i.moment("starts"))
                i.has("paused") -> GooseProgramTiming.Paused(i.day("paused"))
                else -> GooseProgramTiming.Running(howOften(i.row("often")), i.ints("times"), i.optStr("next")?.let { epoch(it) })
            }
            Shown(GooseFormatter.programRow(i.str("what"), timing, i.zone(), i.day("today")))
        }
        "compounds" -> Shown(GooseFormatter.compounds(i.int("count")))
        "restOrSickLeftOut" -> Shown(GooseFormatter.restOrSickLeftOut(i.int("count")))
        "restOrSickAmong" -> Shown(GooseFormatter.restOrSickAmong(i.int("count")))
        "nightFromDose" -> Shown(GooseFormatter.nightFromDose(i.int("night")))
        "bodyMass" -> number(GooseFormatter.bodyMass(i.dbl("kilograms"), bodyUnits(i)))
        "height" -> number(GooseFormatter.height(i.dbl("centimetres"), bodyUnits(i)))
        "body" -> number(GooseFormatter.body(bodyValue(i), bodyUnits(i)))
        "year" -> Shown(GooseFormatter.year(i.int("year")))
        "batteryLasts" -> number(GooseFormatter.batteryLasts(i.dbl("hours")))
        "healthspanAge" -> number(GooseFormatter.healthspanAge(i.dbl("number")))
        "years" -> number(GooseFormatter.years(i.int("count")))
        "place" -> Shown(GooseFormatter.place(i.str("zone")))
        "build" -> Shown(GooseFormatter.build(i.str("number")))
        "licenceParagraphs" -> Shown(GooseFormatter.licenceParagraphs(i.str("text")).joinToString("\n\n"))
        "enter" -> Shown(GooseFormatter.enter(bodyNumber(i), bodyUnits(i)))
        "bodyLimits" -> bodyNumber(i).limits.let { Shown(GooseFormatter.range(it.start, it.endInclusive, null).text) }
        "bodyFields" -> Shown(bodyNumber(i).fields(bodyUnits(i)).joinToString(", "))
        // A number is given with its unit, which no sentence can be taken for.
        "bodyRead" -> when (val entry = bodyNumber(i).read(i.strings("typed"), bodyUnits(i))) {
            is GooseBodyEntry.Typed -> Shown(entry.body.typedText)
            is GooseBodyEntry.Refused -> Shown(entry.sentence)
        }
        "bodyValue" -> Shown(fiveDecimals(bodyValue(i).value))
        "bodyKept" -> Shown(
            bodyNumber(i).kept(i.optStr("typed"), i.optDbl("value"))?.let { it.typedText ?: "a number alone, ${fiveDecimals(it.value)}" },
        )
        "bodyWrongField" -> Shown(bodyNumber(i).wrongField(i.strings("typed"), bodyUnits(i)).toString())
        "bodyDigits" -> Shown(bodyValue(i).digits(bodyUnits(i)).joinToString(", "))
        "ageAllowed" -> Shown("${GooseAge.allowed.first} to ${GooseAge.allowed.last}")
        "ageYears" -> Shown(GooseAge.years(i.day("from"), i.day("to")).toString())
        "counted" -> Shown(GooseFormatter.counted(i.int("count"), i.str("word")))
        "dayRange" -> Shown(GooseFormatter.dayRange(i.day("first"), i.day("last"), i.day("today")))
        "days" -> Shown(GooseFormatter.days(i.strings("days").map { LocalDate.parse(it) }, i.day("today")))
        "mostDigits" -> Shown(GooseFormatter.mostDigits.toString())
        "tooManyDigits" -> Shown(GooseFormatter.tooManyDigits)
        "takesDigits" -> Shown(GooseFormatter.takesDigits(i.str("typed"), i.str("before")).toString())
        "mostBarcodeDigits" -> Shown(GooseFormatter.mostBarcodeDigits.toString())
        "tooManyBarcodeDigits" -> Shown(GooseFormatter.tooManyBarcodeDigits)
        "takesBarcode" -> Shown(GooseFormatter.takesBarcode(i.str("typed"), i.str("before")).toString())
        "isWholeBarcode" -> Shown(GooseFormatter.isWholeBarcode(i.str("digits")).toString())
        "linesAt" -> Shown(GooseFormatter.linesAt(i.ints("percents").map { GooseFormatter.percent(it.toDouble()) }))
        "notInPlot" -> Shown(GooseFormatter.notInPlot(i.strings("names")))
        "savedProgram" -> {
            if (i.has("doses")) {
                val doses = (i.fields["doses"] as List<*>).map { Row(it as Map<*, *>) }
                    .map { GooseProgramDose(it.amount(), it.str("compound"), it.route()) }
                Shown(
                    GooseFormatter.savedProgram(
                        name = i.str("name"), doses = doses, often = howOften(i.row("often")), times = i.ints("times"),
                        starts = i.day("starts"), ends = i.optDay("ends"), today = i.day("today"),
                    ).joinToString("\n"),
                )
            } else {
                val steps = (i.fields["steps"] as List<*>).map { Row(it as Map<*, *>) }
                    .map { GooseProgramStep(it.amount(), it.optDbl("doses")?.toInt()) }
                val program = GooseSavedProgram(
                    compound = i.str("compound"), route = Route.valueOf(i.str("route")), steps = steps,
                    often = howOften(i.row("often")), times = i.ints("times"), starts = i.day("starts"), ends = i.optDay("ends"),
                )
                Shown(GooseFormatter.savedProgram(program, i.day("today")).joinToString("\n"))
            }
        }
        "cardSnoozed" -> Shown(GooseFormatter.cardSnoozed(i.moment("due"), i.moment("until"), i.zone()))
        "doseSnoozed" -> Shown(GooseFormatter.doseSnoozed(i.moment("due"), i.moment("until"), i.zone()))
        "assumed" -> number(
            GooseFormatter.assumed(GooseReadout(listOf(GooseReadoutPart(i.int("number").toString(), i.optStr("unit"))))),
        )
        "assumesBedtime" -> Shown(GooseFormatter.assumesBedtime(i.moment("moment"), i.zone()))
        "setBedtimeButton" -> Shown(GooseFormatter.setBedtimeButton)
        "bedtimeFrom" -> Shown(GooseFormatter.bedtimeFrom(i.optDbl("nights")?.toInt()))
        "portions" -> Shown(GooseFormatter.portions(i.dbl("count")))
        "mixedStrength" -> Shown(GooseFormatter.mixedStrength(i.optDbl("number"), i.unit()!!, i.optDbl("water")))
        "strengthChanged" -> Shown(
            GooseFormatter.strengthChanged(draw(i.row("was")), draw(i.row("now")), if (i.has("number")) i.amount() else null),
        )
        "strengthDiffers" -> Shown(
            GooseFormatter.strengthDiffers(draw(i.row("last")), draw(i.row("now")), if (i.has("number")) i.amount() else null),
        )
        "strengthQuestion" -> Shown(
            GooseFormatter.strengthQuestion(i.dbl("now"), i.dbl("was"), i.unit()!!, i.optStr("vial")),
        )
        "fullVialQuestion" -> Shown(GooseFormatter.fullVialQuestion(i.amount()))
        "alreadyDrawn" -> Shown(GooseFormatter.alreadyDrawn(i.dbl("number"), i.unit()!!))
        "savedVial" -> {
            val vial = GooseSavedVial(
                name = i.str("name"), amount = i.dbl("number"), unit = i.unit()!!, compound = i.str("compound"),
                waterMilliliters = i.optDbl("water"), dose = i.plannedDose(), draw = draw(i.row("draw")),
                mixed = i.optDay("mixed"), useBy = i.optDay("useBy"), left = i.dbl("left"),
            )
            Shown(GooseFormatter.savedVial(vial, i.day("today")).joinToString("\n"))
        }
        "minutesOfWhole" -> {
            val seconds = (i.fields["seconds"] as List<*>).map { (it as Number).toInt() }
            Shown(GooseFormatter.minutesOfWhole(seconds).joinToString("\n") { it.text })
        }
        "drawChanged" -> Shown(
            GooseFormatter.drawChanged(draw(i.row("was")), draw(i.row("now")), if (i.has("number")) i.amount() else null),
        )
        "dose" -> Shown(GooseFormatter.dose(i.amount(), i.str("compound")))
        "dosesLeft" -> Shown(GooseFormatter.dosesLeft(i.int("doses"), i.optDay("useBy"), i.day("today")))
        "savedSentence" -> {
            val doses = (i.fields["doses"] as List<*>).map { savedDose(Row(it as Map<*, *>)) }
            val lines = if (i.has("takenAt")) {
                GooseFormatter.savedSentence(
                    doses, i.moment("takenAt"), i.zone(), i.day("today"), i.optDbl("loggedOffsetSec")?.toInt(), i.optStr("place"),
                )
            } else {
                GooseFormatter.savedSentence(doses, null, ZoneId.of("UTC"), LocalDate.parse("2026-12-22"))
            }
            Shown(lines.joinToString("\n"))
        }
        "level" ->
            if (i.has("estimated")) number(GooseFormatter.level(i.dbl("number"), i.unit()!!, i.bool("estimated")))
            else number(GooseFormatter.level(i.dbl("number"), i.unit()!!))
        "levelRange" ->
            if (i.has("estimated")) number(GooseFormatter.levelRange(i.dbl("low"), i.dbl("high"), i.unit()!!, i.bool("estimated")))
            else number(GooseFormatter.levelRange(i.dbl("low"), i.dbl("high"), i.unit()!!))
        "levelUnit" -> Shown(GooseFormatter.levelUnit(i.dbl("number"), i.unit()!!).symbol)
        "bloodAlcohol" -> number(GooseFormatter.bloodAlcohol(i.dbl("number")))
        "bloodAlcoholRange" -> number(GooseFormatter.bloodAlcoholRange(i.dbl("low"), i.dbl("high")))
        "percent" -> number(GooseFormatter.percent(i.dbl("number")))
        "heartRate" -> number(GooseFormatter.heartRate(i.dbl("bpm")))
        "hrv" -> number(GooseFormatter.hrv(i.dbl("ms")))
        "breathing" -> number(GooseFormatter.breathing(i.dbl("perMinute")))
        "strain" -> number(GooseFormatter.strain(i.dbl("number")))
        "temperatureDifference" -> number(
            GooseFormatter.temperatureDifference(
                i.dbl("celsius"),
                GooseTemperatureUnit.entries.single { tableName(it) == i.str("unit") },
            ),
        )
        "energy" ->
            if (i.has("estimated")) number(GooseFormatter.energy(i.dbl("kcal"), i.bool("estimated")))
            else number(GooseFormatter.energy(i.dbl("kcal")))
        "netEnergy" -> Shown(GooseFormatter.netEnergy(i.dbl("kcal"), i.bool("estimated")))
        "usual" -> Shown(
            GooseFormatter.usual(
                GooseFormatter.range(i.dbl("low"), i.dbl("high"), i.optStr("unit")),
                i.optDbl("difference")?.let { GooseFormatter.difference(it, 0, "7 days") },
            ),
        )
        "assumes" -> Shown(
            GooseFormatter.assumes(i.optDbl("kilograms")?.toInt(), i.optDbl("centimetres")?.toInt(), i.optDbl("years")?.toInt()),
        )
        "assumesButton" -> Shown(
            GooseFormatter.assumesButton(
                i.optDbl("kilograms")?.toInt(), i.optDbl("centimetres")?.toInt(), i.optDbl("years")?.toInt(),
            ),
        )
        "change" ->
            if (i.has("decimals")) {
                number(GooseFormatter.change(i.dbl("from"), i.dbl("to"), i.optStr("unit"), i.int("decimals")))
            } else {
                number(GooseFormatter.change(i.dbl("from"), i.dbl("to"), i.optStr("unit")))
            }
        "lengthChange" -> number(GooseFormatter.lengthChange(i.dbl("from"), i.dbl("to")))
        "scaleEnd" ->
            if (i.has("decimals")) number(GooseFormatter.scaleEnd(i.dbl("number"), i.str("unit"), i.int("decimals")))
            else number(GooseFormatter.scaleEnd(i.dbl("number"), i.str("unit")))
        "programWhen" -> Shown(
            GooseFormatter.programWhen(
                howOften(i.row("often")), i.ints("times"), i.optStr("next")?.let { epoch(it) }, i.zone(), i.day("today"),
            ),
        )
        "step" -> number(GooseFormatter.step(number = i.dbl("number"), unit = i.str("unit")))
        "timesUsual" -> Shown(GooseFormatter.timesUsual(i.amount(), i.dbl("times")))
        "takeLine" ->
            if (i.has("doses")) Shown(GooseFormatter.takeLine(i.int("doses"), i.moment("now"), i.zone(), i.bool("siteMissing")))
            else Shown(GooseFormatter.takeLine(i.amount(), i.str("compound"), i.moment("now"), i.zone(), i.bool("siteMissing")))
        "moreThanLeft" -> Shown(
            GooseFormatter.moreThanLeft(i.dbl("number"), i.unit()!!, i.dbl("left"), DoseUnit.valueOf(i.str("leftUnit"))),
        )
        "difference" -> number(GooseFormatter.difference(i.dbl("number"), i.int("decimals"), i.str("against")))
        "range" ->
            if (i.has("plus")) number(GooseFormatter.range(i.dbl("low"), i.dbl("high"), i.optStr("unit"), plus = true))
            else if (i.has("decimals")) number(GooseFormatter.range(i.dbl("low"), i.dbl("high"), i.optStr("unit"), i.int("decimals")))
            else number(GooseFormatter.range(i.dbl("low"), i.dbl("high"), i.optStr("unit")))
        "points" -> number(GooseFormatter.points(i.dbl("number")))
        "site" -> Shown(GooseFormatter.site(i.optStr("code")))
        "source" -> Shown(GooseFormatter.source(GooseValueSource.entries.single { tableName(it) == i.str("source") }))
        "noValue" -> Shown(GooseFormatter.noValue)
        "restoreTakenBackTitle" -> Shown(GooseFormatter.restoreTakenBackTitle)
        "restoreTakenBack" -> Shown(GooseFormatter.restoreTakenBack)
        "journalNotRead" -> Shown(GooseFormatter.journalNotRead)
        "journalNotWritten" -> Shown(GooseFormatter.journalNotWritten)
        "savedAndNot" -> Shown(GooseFormatter.savedAndNot(i.strings("saved"), i.strings("notSaved")))
        "stepDidNotWork" -> Shown(GooseFormatter.stepDidNotWork)
        "numberStays" -> Shown(GooseFormatter.numberStays(i.str("question"), i.dbl("number")))
        "journalDidNotOpen" -> Shown(GooseFormatter.journalDidNotOpen(i.str("title")))
        "journalNotUpdatedYet" -> Shown(GooseFormatter.journalNotUpdatedYet)
        "journalNotReadable" -> Shown(GooseFormatter.journalNotReadable)
        "noJournalInIt" -> Shown(GooseFormatter.noJournalInIt)
        "withoutDoses" -> Shown(GooseFormatter.withoutDoses(i.str("why"), last = i.bool("last")))
        "restoreWithoutDoses" -> Shown(GooseFormatter.restoreWithoutDoses(i.str("why")))
        "fullerBackupStays" -> Shown(GooseFormatter.fullerBackupStays(i.str("why")))
        "anyoneCanRead" -> Shown(GooseFormatter.anyoneCanRead)
        "missing" -> Shown(missing(i).text)
        "needs" -> Shown(GooseFormatter.needs(needs(i)))
        "doseMark" -> Shown(GooseDoseMark.entries.single { tableName(it) == i.str("mark") }.text)
        "strapAlarm" -> GooseFormatter.strapAlarm(strapAlarm(i), i.moment("now"), i.zone(), i.day("today")).let {
            Shown(listOfNotNull((if (it.needsLook) "• " else "") + it.value, it.line, "asks".takeIf { _ -> it.asks }).joinToString("\n"))
        }
        "strapState" -> GooseStrapState.resolve(
            GooseStrapFacts(
                sample = i.bool("sample"), paired = i.bool("paired"), allowed = i.bool("allowed"),
                bluetoothOn = i.bool("bluetoothOn"), linked = i.bool("linked"), ready = i.bool("ready"),
                worn = i.fields["worn"] as Boolean?, syncing = i.bool("syncing"), battery = i.optDbl("battery"),
            ),
        ).let { Shown(it.text, strap = it) }
        "times" -> Shown(GooseFormatter.times(i.ints("minutes")))
        "amountLeft" ->
            if (i.has("typed")) number(GooseFormatter.amountLeft(i.dbl("number"), i.unit()!!, DoseUnit.valueOf(i.str("typed"))))
            else number(GooseFormatter.amountLeft(i.dbl("number"), i.unit()!!))
        "leastAmount" -> number(GooseFormatter.leastAmount(i.dbl("number"), i.unit()!!))
        "strength" -> number(GooseFormatter.strength(i.optDbl("number"), i.unit()!!))
        "route" -> Shown(GooseFormatter.route(i.route()))
        "temperatureRange" -> number(
            GooseFormatter.temperatureRange(
                i.dbl("low"), i.dbl("high"), GooseTemperatureUnit.entries.single { tableName(it) == i.str("unit") },
            ),
        )
        else -> Shown(sentence(call, i))
    }

    /** The calls of `GooseFormatterDoses.kt`. All of them give text. */
    private fun sentence(call: String, i: Row): String? = when (call) {
        "sameDose" -> GooseFormatter.sameDose(i.amount(), i.bool("drawKept"))
        "forDose" -> GooseFormatter.forDose(i.amount(), i.str("compound"))
        "drawLabel" -> GooseFormatter.drawLabel(i.amount(), i.str("vial"))
        "routeAndSite" -> GooseFormatter.routeAndSite(i.route(), i.optStr("code"))
        "doseNumber" -> GooseFormatter.doseNumber(i.int("place"), i.bool("setBelow"))
        "removedDose" -> GooseFormatter.removedDose(i.amount(), i.str("compound"))
        "beforeEdit" -> GooseFormatter.beforeEdit(i.amount(), draw(i.row("draw")), i.dbl("change"), i.unit()!!)
        "afterMixing" -> GooseFormatter.afterMixing(i.int("days"))
        "enterAtLeast" -> GooseFormatter.enterAtLeast(i.dbl("number"), i.unit()!!)
        "lastDay" -> GooseFormatter.lastDay(i.day("day"), i.day("today"))
        "vialExpired" -> GooseFormatter.vialExpired(i.str("vial"), i.day("lastDay"), i.day("today"))
        "takenFromExpired" -> GooseFormatter.takenFromExpired(i.str("vial"), i.day("lastDay"), i.day("today"))
        "button" -> {
            val action = GooseDoseAction.entries.single { tableName(it) == i.str("action") }
            when {
                i.has("doses") -> GooseFormatter.button(action, i.int("doses"))
                else -> GooseFormatter.button(action, i.amount())
            }
        }
        "logAgainButton" -> GooseFormatter.logAgainButton(i.amount(), i.str("compound"))
        "deleteDoseButton" -> GooseFormatter.deleteDoseButton(
            i.amount(), i.moment("moment"), i.zone(), i.day("today"), i.offset(), i.optStr("place"),
        )
        "deleteButton" -> GooseFormatter.deleteButton(i.str("name"))
        "deleteProgramButton" -> GooseFormatter.deleteProgramButton(i.str("compound"))
        "saveStrengthButton" -> GooseFormatter.saveStrengthButton(GooseFormatter.strength(i.dbl("number"), i.unit()!!))
        "useTimeButton" -> GooseFormatter.useTimeButton(i.moment("moment"), i.zone(), i.day("today"))
        "dosesDue" -> GooseFormatter.dosesDue(i.int("count"))
        "dueSince" -> GooseFormatter.dueSince(i.moment("moment"), i.zone(), i.bool("overdue"))
        "alsoDue" -> GooseFormatter.alsoDue(i.amount(), i.str("compound"), i.moment("since"), i.zone())
        "widgetDose" -> GooseFormatter.widgetDose(
            i.amount(), i.moment("due"), i.bool("overdue"), i.optStr("until")?.let { epoch(it) }, i.zone(),
        )
        "widgetNext" -> GooseFormatter.widgetNext(i.amount(), i.moment("next"), i.zone(), i.day("today"))
        "comingUp" -> GooseFormatter.comingUp(i.moment("moment"), i.moment("now"), i.zone(), i.day("today"))
        "dosesToday" -> {
            val next = when (val text = i.str("next")) {
                "none" -> GooseNextDose.None
                "noSchedule" -> GooseNextDose.NoSchedule
                else -> GooseNextDose.At(epoch(text))
            }
            GooseFormatter.dosesToday(i.int("taken"), next, i.zone())
        }
        "savedInPart" -> GooseFormatter.savedInPart(i.int("saved"), i.int("of"))
        "savedAt" -> GooseFormatter.savedAt(i.moment("moment"), i.amount(), i.optStr("vial"), i.zone())
        "takenRow" -> GooseFormatter.takenRow(
            i.moment("moment"), i.route(), i.optStr("vial"), i.zone(), i.offset(), i.optStr("place"),
        )
        "lateDose" -> GooseFormatter.lateDose(i.moment("taken"), i.moment("due"), i.amount(), i.zone())
        "dayCounts" -> GooseFormatter.dayCounts(
            i.day("day"), i.day("today"), i.int("taken"), i.int("late"), i.int("skipped"), i.int("missed"), i.int("planned"),
        )
        "stepOfProgram" -> GooseFormatter.stepOfProgram(i.int("step"), i.int("of"))
        "stepLine" -> GooseFormatter.stepLine(i.int("step"), i.int("of"), i.amount())
        "stepDoses" -> GooseFormatter.stepDoses(i.int("logged"), i.int("of"))
        "stepState" -> {
            val state = when (val name = i.str("state")) {
                "onTime" -> GooseStepState.OnTime(i.milligrams("next"), i.int("left"), i.optDay("day"))
                "missed" -> GooseStepState.Missed(i.milligrams("current"), i.day("day"), i.int("left"), i.milligrams("next"))
                "skipped" -> GooseStepState.Skipped(i.milligrams("current"), i.int("left"), i.milligrams("next"))
                "moved" -> GooseStepState.Moved(
                    i.milligrams("next"), i.int("doses"), i.milligrams("current"),
                    if (i.fields["draw"] == null) null else draw(i.row("draw")),
                )
                "last" -> GooseStepState.Last(i.milligrams("current"))
                else -> error("unknown state $name")
            }
            GooseFormatter.stepState(state, i.day("today"))
        }
        "programNotEditable" -> GooseFormatter.programNotEditable(
            when (val reason = i.str("reason")) {
                "interval" -> GooseProgramLimit.Interval(i.optDbl("hours"))
                "stepTimes" -> GooseProgramLimit.StepTimes
                "stepIntervals" -> GooseProgramLimit.StepIntervals
                "stepsInCycle" -> GooseProgramLimit.StepsInCycle
                "trialParts" -> GooseProgramLimit.TrialParts
                else -> error("unknown reason $reason")
            },
        )
        "deletedDose" -> GooseFormatter.deletedDose(
            i.amount(), i.str("compound"), i.moment("moment"), i.zone(), i.day("today"), i.offset(), i.optStr("place"),
        )
        "deletedEntry" -> GooseFormatter.deletedEntry(i.str("name"), i.moment("moment"), i.zone(), i.day("today"))
        "deleted" -> GooseFormatter.deleted(i.str("name"))
        "deletedProgram" -> GooseFormatter.deletedProgram(i.str("compound"))
        "vialBackTo" -> GooseFormatter.vialBackTo(i.str("vial"), i.dbl("number"), i.unit()!!)
        "vialHasLeft" -> GooseFormatter.vialHasLeft(i.str("vial"), i.dbl("number"), i.unit()!!)
        "dosesStay" -> GooseFormatter.dosesStay(i.int("count"))
        "dosesStillName" -> GooseFormatter.dosesStillName(i.int("count"))
        "wentWith" -> GooseFormatter.wentWith(i.int("programs"), i.strings("vials"), i.int("doses"))
        "deletedMealJournalShut" -> GooseFormatter.deletedMealJournalShut(i.str("name"), i.moment("moment"), i.zone(), i.day("today"))
        "undone" -> when {
            i.has("missed") -> GooseFormatter.undoneMissed(i.day("missed"), i.day("today"))
            i.has("due") -> GooseFormatter.undoneDue(i.strings("due"))
            i.has("areDoses") -> GooseFormatter.undoneAdded(i.strings("added"), i.bool("areDoses"))
            i.has("added") -> GooseFormatter.undoneAdded(i.strings("added"))
            i.has("deleted") -> GooseFormatter.undoneDeleted(i.str("deleted"))
            else -> GooseFormatter.undoneChanged(i.str("changed"))
        }
        "notUndone" -> GooseFormatter.notUndone(i.str("name"), i.moment("moment"), i.zone())
        "lastUsed" -> GooseFormatter.lastUsed(i.day("day"), i.day("today"))
        "loading" -> GooseFormatter.loading(i.day("day"), i.day("today"))
        "dayDidNotLoad" -> GooseFormatter.dayDidNotLoad(i.day("day"), i.day("today"))
        "at" -> GooseFormatter.at(i.moment("moment"), i.zone())
        "usualDifference" -> GooseFormatter.usualDifference(
            GooseFormatter.temperatureRange(i.dbl("low"), i.dbl("high"), GooseTemperatureUnit.Celsius),
        )
        "lastScore" -> GooseFormatter.lastScore(i.day("day"), i.day("today"))
        "moreToFirstScore" -> GooseFormatter.moreToFirstScore(i.int("nights"))
        "confidence" -> GooseFormatter.confidence(
            GooseConfidence.entries.single { tableName(it) == i.str("confidence") }, i.int("baselineNights"),
        )
        "noSleepTimes" -> GooseFormatter.noSleepTimes(i.moment("start"), i.moment("end"), i.zone())
        "need" -> GooseFormatter.need(i.dbl("minutes"))
        "stage" -> GooseFormatter.stage(i.dbl("minutes"), i.dbl("ofNight"), i.str("usual"))
        "afterFallingAsleep" -> GooseFormatter.afterFallingAsleep(i.moment("moment"), i.moment("fellAsleep"))
        "tonight" -> GooseFormatter.tonight(i.moment("start"), i.moment("end"), i.zone())
        "thisNight" -> GooseFormatter.thisNight(
            GooseFormatter.duration(i.dbl("to")), GooseFormatter.lengthChange(i.dbl("from"), i.dbl("to")),
        )
        "thisNightHasNone" -> GooseFormatter.thisNightHasNone(GooseMissing.TooFewCleanBeats)
        "endsOn" -> GooseFormatter.endsOn(i.day("day"), i.day("today"))
        "ofWhatYouNeeded" -> GooseFormatter.ofWhatYouNeeded(i.dbl("percent"))
        "since" -> when {
            i.has("day") -> GooseFormatter.since(i.day("day"), i.day("today"))
            i.has("today") -> GooseFormatter.since(i.moment("moment"), i.zone(), i.day("today"))
            else -> GooseFormatter.since(i.moment("moment"), i.zone())
        }
        "sinceDay" -> GooseFormatter.since(i.day("day"), i.day("today"))
        "bed" -> GooseFormatter.bed(i.moment("moment"), i.zone())
        "nightsAmong" -> GooseFormatter.nightsAmong(i.int("nights"), i.day("first"), i.day("last"), i.day("today"))
        "defaultNeed" -> GooseFormatter.defaultNeed(i.dbl("minutes"), i.int("ownAfter"))
        "inBed" -> GooseFormatter.inBed(i.dbl("minutes"))
        "bedtimePassed" -> GooseFormatter.bedtimePassed(i.dbl("minutes"))
        "shareOfNeed" -> GooseFormatter.shareOfNeed(i.dbl("percent"))
        "nothingRings" -> GooseFormatter.nothingRings(i.int("minute"))
        "below" -> GooseFormatter.below(GooseFormatter.amount(i.dbl("limit"), DoseUnit.MG))
        "useMinuteButton" -> GooseFormatter.useMinuteButton(i.int("minute"))
        "savedNight" -> GooseFormatter.savedNight(i.day("day"), i.moment("start"), i.moment("end"), i.zone(), i.day("today"))
        "stretchesChanged" -> GooseFormatter.stretchesChanged(i.int("count"))
        "deleteNightButton" -> GooseFormatter.deleteNightButton(i.day("day"), i.day("today"))
        "possibleNap" -> GooseFormatter.possibleNap(i.moment("start"), i.moment("end"), i.zone())
        "deleteNapButton" -> GooseFormatter.deleteNapButton(i.moment("start"), i.moment("end"), i.zone())
        "quietOnSilent" -> GooseFormatter.quietOnSilent
        "whatVibrates" -> GooseFormatter.whatVibrates
        "hidesDoseNames" -> GooseFormatter.hidesDoseNames(i.bool("alerts"))
        "opensWithScreenLock" -> GooseFormatter.opensWithScreenLock
        "needsScreenLock" -> GooseFormatter.needsScreenLock
        "whereDaysComeFrom" -> GooseFormatter.whereDaysComeFrom
        "strapAndItsLogs" -> GooseFormatter.strapAndItsLogs
        "savedThere" -> GooseFormatter.savedThere(i.strings("names"))
        "notSavedThere" -> GooseFormatter.notSavedThere(i.strings("names"), i.str("store"))
        "batteryRate" -> GooseFormatter.batteryRate(i.bool("isMeasured"))
        "batteryUnit" -> GooseFormatter.batteryUnit
        "batteryCharged" -> GooseFormatter.batteryCharged(i.moment("moment"), i.optDbl("from"), i.zone(), i.day("today"))
        "bothClocks" -> GooseFormatter.bothClocks(i.moment("strap"), i.moment("phone"), i.zone(), i.day("today"))
        "clockSet" -> GooseFormatter.clockSet(i.moment("moment"), i.dbl("bySec").toLong(), i.zone(), i.day("today"))
        "strapRow" -> GooseFormatter.strapRow(i.str("state"), i.optStr("synced"))
        "wake" -> GooseFormatter.wake(i.int("minutes"))
        "trials" -> GooseFormatter.trials(i.int("running"), i.int("startingLater"))
        "crashLogs" -> GooseFormatter.crashLogs(i.int("count"))
        "version" -> GooseFormatter.version(i.str("name"))
        "vitalsInRange" -> GooseFormatter.vitalsInRange(i.int("count"), i.int("judged"))
        "noWeekChange" -> GooseFormatter.noWeekChange(GooseUncomparedMetric.entries.single { tableName(it) == i.str("metric") })
        "nights" -> GooseFormatter.nights(i.int("scored"), GooseFormatter.percent(i.dbl("average")), i.int("imported"))
        "daysScored" -> GooseFormatter.daysScored(i.int("scored"), GooseFormatter.strain(i.dbl("average")), i.int("imported"))
        "zone" -> GooseFormatter.zone(i.int("number"))
        "zoneBeats" -> GooseFormatter.zoneBeats(if (i.has("first")) i.int("first") else null, if (i.has("last")) i.int("last") else null)
        "zoneTimes" -> GooseFormatter.zoneTimes((i.fields["seconds"] as List<*>).map { (it as Number).toInt() }).joinToString("\n") { it.text }
        "sessionThatDay" -> GooseFormatter.sessionThatDay(
            i.moment("start"), i.moment("end"), if (i.has("kcal")) GooseFormatter.energy(i.dbl("kcal")) else null,
            if (i.has("peak")) i.dbl("peak") else null, i.zone(),
        )
        "session" -> GooseFormatter.session(
            i.moment("start"), i.dbl("minutes"), if (i.has("kcal")) GooseFormatter.energy(i.dbl("kcal")) else null, i.zone(), i.day("today"),
        )
        "restingHeartRate" -> GooseFormatter.restingHeartRate(i.dbl("bpm"), i.int("nights"))
        "sessionHours" -> GooseFormatter.sessionHours(i.moment("start"), i.moment("end"), i.dbl("minutes"), i.zone())
        "peakAndAverage" -> GooseFormatter.peakAndAverage(
            if (i.has("peak")) i.dbl("peak") else null, if (i.has("average")) i.dbl("average") else null,
        )
        "outOf10" -> GooseFormatter.outOf10(i.dbl("rating"))
        "deleteSession" -> GooseFormatter.deleteSession(i.str("name"), i.moment("start"), i.zone(), i.day("today"))
        "sessionsImported" -> GooseFormatter.sessionsImported(i.int("imported"), i.int("count"))
        "strainToday" -> GooseFormatter.strainToday(i.dbl("strain"))
        "zoneNow" -> GooseFormatter.zoneNow(
            i.int("number"), if (i.has("first")) i.int("first") else null, if (i.has("last")) i.int("last") else null,
        )
        "fromYourWeight" -> GooseFormatter.fromYourWeight(i.dbl("minutes"))
        "pace" -> GooseFormatter.pace(i.dbl("secondsPerKm"), i.bool("miles"))
        "split" -> GooseFormatter.split(i.int("number"), i.dbl("metres"), i.bool("isWhole"), i.bool("miles"))
        "itStarted" -> GooseFormatter.itStarted(i.moment("moment"), i.zone(), i.day("today"))
        "filledFromSession" -> GooseFormatter.filledFromSession(i.moment("start"), i.zone(), i.day("today"))
        "timesResting" -> GooseFormatter.timesResting(i.dbl("times"))
        "sessionTimes" -> GooseFormatter.sessionTimes(i.moment("start"), i.moment("end"), i.zone(), i.day("today"))
        "savedSession" -> GooseFormatter.savedSession(
            i.str("name"), i.dbl("minutes"), if (i.has("kcal")) GooseFormatter.energy(i.dbl("kcal"), estimated = true) else null, i.moment("start"), i.moment("end"),
            if (i.has("rating")) GooseFormatter.outOf10(i.dbl("rating")) else null, i.bool("hasNote"), i.zone(), i.day("today"),
        )
        "savedNap" -> GooseFormatter.savedNap(i.dbl("minutes"), i.moment("start"), i.moment("end"), i.zone(), i.day("today"))
        "useTimesButton" -> GooseFormatter.useTimesButton(i.moment("start"), i.moment("end"), i.zone(), i.day("today"))
        "inSessions" -> GooseFormatter.inSessions(i.int("count"))
        "highestHeartRate" -> GooseFormatter.highestHeartRate(i.dbl("bpm"))
        "fromTo" -> GooseFormatter.fromTo(i.moment("first"), i.moment("last"), i.zone())
        "dosesTaken" -> GooseFormatter.dosesTaken(i.int("count"))
        "nightsScored" -> GooseFormatter.nightsScored(i.int("nights"), i.dbl("average"))
        "wasDue" -> GooseFormatter.wasDue(i.moment("moment"), i.zone())
        "usualInGoose" -> GooseFormatter.usualInGoose(i.optDbl("hours"))
        "leftIn" -> GooseFormatter.leftIn(i.str("vial"))
        "almostGone" -> GooseFormatter.almostGone(i.strings("compounds"))
        "onBoardAt" -> GooseFormatter.onBoardAt(i.moment("moment"), i.zone())
        "doseAdds" -> GooseFormatter.doseAdds(GooseFormatter.level(i.dbl("number"), i.unit()!!))
        "rangeAtBed" -> GooseFormatter.rangeAtBed(GooseFormatter.levelRange(i.dbl("low"), i.dbl("high"), i.unit()!!))
        "hasExpired" -> GooseFormatter.hasExpired(i.str("vial"))
        "tooLittleLeft" -> GooseFormatter.tooLittleLeft(i.str("vial"))
        "canBeUsed" -> GooseFormatter.canBeUsed(i.int("vials"))
        "chosenFrom" -> GooseFormatter.chosenFrom(GooseFormatter.strength(i.dbl("number"), i.unit()!!), i.int("vials"))
        "mixedRow" -> GooseFormatter.mixedRow(i.optDay("mixed"), i.int("doses"), i.optDay("useBy"), i.day("today"))
        "vialListed" -> GooseFormatter.vialListed(i.str("compound"), i.optDay("mixed"), i.day("today"))
        "closedOn" -> GooseFormatter.closedOn(i.day("day"), i.day("today"))
        "newVial" -> GooseFormatter.newVial(i.str("vial"), i.optStr("compound"))
        "nameTaken" -> GooseFormatter.nameTaken(i.str("vial"))
        "leftWas" -> GooseFormatter.leftWas(i.dbl("left"), i.dbl("drawn"), i.unit()!!)
        "leftOfFull" -> GooseFormatter.leftOfFull(i.dbl("left"), i.dbl("full"), i.unit()!!)
        "typedNow" -> GooseFormatter.typedNow(i.str("vial"))
        "notCounted" -> GooseFormatter.notCounted(i.int("doses"))
        "tookFromButton" -> GooseFormatter.tookFromButton(i.str("vial"))
        "useVialButton" -> GooseFormatter.useVialButton(i.str("vial"))
        "keepVialButton" -> GooseFormatter.keepVialButton(i.str("vial"))
        "listedUnder" -> GooseFormatter.listedUnder(i.day("day"), i.day("today"))
        "siteNext" -> GooseFormatter.siteNext(i.optStr("code"))
        "siteUsed" -> GooseFormatter.siteUsed(i.day("day"), i.day("today"))
        "tookDoses" -> GooseFormatter.tookDoses(i.int("doses"), i.moment("moment"), i.zone())
        "savedNotice" -> GooseFormatter.savedNotice(i.str("name"))
        "sessions" -> GooseFormatter.sessions(i.int("count"))
        "ofNeeded" -> GooseFormatter.ofNeeded(i.dbl("minutes"))
        "doseRow" -> GooseFormatter.doseRow(i.amount(), Route.valueOf(i.str("route")))
        "chooseVial" -> GooseFormatter.chooseVial(i.strings("compounds"), i.int("doses"))
        "loggedDifferent" -> GooseFormatter.loggedDifferent(i.str("compound"))
        "vialCanBeUsed" -> GooseFormatter.vialCanBeUsed(i.str("vial"))
        "dosesThatDay" -> GooseFormatter.dosesThatDay(i.int("taken"), i.int("skipped"), i.int("missed"))
        "programsNotRead" -> GooseFormatter.programsNotRead(i.int("count"))
        "skippedDoses" -> GooseFormatter.skippedDoses(i.int("doses"))
        "doseLogged" -> GooseFormatter.doseLogged(i.str("name"))
        "vialsHaveLeft" -> GooseFormatter.vialsHaveLeft(
            i.strings("vials").zip(i.fields["left"] as List<*>) { vial, left -> GooseVialLeft(vial, (left as Number).toDouble(), i.unit()!!) },
        )
        "withUndo" -> GooseFormatter.withUndo(i.strings("changes"))
        "efficient" -> GooseFormatter.efficient(i.dbl("number"))
        "levelNow" -> GooseFormatter.levelNow(
            GooseFormatter.level(i.dbl("number"), i.unit()!!), i.optDbl("limit")?.let { GooseFormatter.amount(it, i.unit()) },
        )
        "levelAt" -> GooseFormatter.levelAt(GooseFormatter.level(i.dbl("number"), i.unit()!!), i.moment("moment"), i.zone())
        "againstLimit" -> GooseFormatter.againstLimit(i.amount(), i.bool("isAbove"))
        "eaten" -> GooseFormatter.eaten(i.dbl("number"))
        "inRange" -> GooseFormatter.inRange(i.int("count"), i.int("of"))
        "answered" -> GooseFormatter.answered(i.int("count"), i.int("of"))
        "showMore" -> GooseFormatter.showMore(i.int("count"))
        "gooseSays" -> GooseFormatter.gooseSays(gooseSays(i))
        "levelTitle" -> GooseFormatter.levelTitle(i.moment("moment"), i.bool("atBed"), i.zone(), i.optStr("compound"))
        "typedDoseNotKept" -> GooseFormatter.typedDoseNotKept
        "levelTitleAt" -> GooseFormatter.levelTitleAt(i.moment("moment"), i.zone(), i.optStr("compound"))
        "nowAt" -> GooseFormatter.nowAt(i.moment("moment"), i.zone())
        "peakAt" -> GooseFormatter.peakAt(GooseFormatter.level(i.dbl("number"), i.unit()!!), i.moment("moment"), i.zone())
        "onBoardRow" -> GooseFormatter.onBoardRow(
            route = i.optStr("route")?.let { Route.valueOf(it) }, halfLifeHours = i.optDbl("halfLifeHours"),
            below = i.optDbl("limit")?.let { GooseFormatter.amount(it, DoseUnit.MG) }, belowAt = i.optStr("belowAt")?.let { epoch(it) },
            lastDose = i.optDay("lastDose"), zone = i.zone(), today = i.day("today"),
        )
        "takenDetail" -> GooseFormatter.takenDetail(
            i.moment("moment"), i.route(), i.bool("hasVial"), i.bool("hasCurve"), i.zone(), i.offset(), i.optStr("place"),
        )
        "dueRow" -> GooseFormatter.dueRow(i.moment("moment"), i.amount(), i.zone())
        "logAgainLine" -> GooseFormatter.logAgainLine(i.route())
        "inPlot" -> GooseFormatter.inPlot(i.int("drawn"), i.int("all"))
        "onlyInPlot" -> GooseFormatter.onlyInPlot(i.str("compound"))
        "hasItsColour" -> GooseFormatter.hasItsColour(i.str("compound"))
        "nextRow" -> GooseFormatter.nextRow(i.moment("moment"), i.zone(), i.day("today"))
        "running" -> GooseFormatter.running(i.int("count"))
        "inUse" -> GooseFormatter.inUse(i.int("count"))
        "takenIn" -> GooseFormatter.takenIn(i.int("days"), i.int("taken"), i.int("due"), i.optDbl("percent"))
        "halfLifeRange" -> GooseFormatter.halfLifeRange(i.dbl("low"), i.dbl("high"))
        "nightsCompared" -> GooseFormatter.nightsCompared(i.int("needed"), i.bool("without"))
        "comparedNights" -> GooseFormatter.comparedNights(i.int("with"), i.int("without"))
        "feltStrength" -> GooseFormatter.feltStrength(i.int("strength"))
        "stepOf" -> GooseFormatter.stepOf(i.int("step"), i.int("of"))
        "discardEdit" -> GooseFormatter.discardEdit(i.amount(), i.optStr("vial"))
        "forecastAtBed" -> GooseFormatter.forecastAtBed(levelRange(i), GooseFormatter.level(i.dbl("adds"), i.unit()!!))
        "forecastPeak" -> GooseFormatter.forecastPeak(
            GooseFormatter.level(i.dbl("peak"), i.unit()!!), i.day("day"), i.day("today"), levelRange(i), GooseFormatter.level(i.dbl("adds"), i.unit()!!),
        )
        "searchCompounds" -> GooseFormatter.searchCompounds(i.int("number"))
        "count" -> GooseFormatter.count(i.int("number"))
        "routeAndVial" -> GooseFormatter.routeAndVial(i.route(), i.optStr("vial"))
        "siteLastUsed" -> GooseFormatter.siteLastUsed(i.day("day"), i.day("today"))
        "siteSuggested" -> GooseFormatter.siteSuggested(i.optDay("day"), i.day("today"))
        "hasTooLittle" -> GooseFormatter.hasTooLittle(GooseFormatter.amountLeft(i.dbl("left"), i.unit()!!, DoseUnit.valueOf(i.str("typed"))))
        "expiredWithLeft" -> GooseFormatter.expiredWithLeft(i.day("day"), GooseFormatter.amountLeft(i.dbl("left"), i.unit()!!), i.day("today"))
        "useBy" -> GooseFormatter.useBy(i.day("day"), i.day("today"))
        "notDrawnFrom" -> GooseFormatter.notDrawnFrom(i.day("day"), i.day("today"))
        "logsWithNoVial" -> GooseFormatter.logsWithNoVial(i.amount())
        "takenQuestion" -> GooseFormatter.takenQuestion(i.str("vial"))
        "takenTogether" -> GooseFormatter.takenTogether(i.str("when"), i.int("doses"))
        "savedLinesListed" -> GooseFormatter.savedLines(i.strings("lines"), i.day("day"), i.day("today")).joinToString(" | ")
        "closeWithoutLogging" -> GooseFormatter.closeWithoutLogging(i.int("doses"), i.strings("vials"))
        "discardButton" -> GooseFormatter.discardButton(i.int("doses"))
        "doseNotSaved" -> GooseFormatter.doseNotSaved(i.optStr("why"))
        "usualRoute" -> GooseFormatter.usualRoute(i.route())
        "savesRecipe" -> GooseFormatter.savesRecipe(i.str("name"))
        "noteAndMore" -> GooseFormatter.noteAndMore(i.strings("parts"))
        "compoundRepeated" -> GooseFormatter.compoundRepeated(
            i.str("compound"), i.doubles("amounts").map { GooseFormatter.amount(number = it, unit = i.unit()) },
            i.optDbl("total")?.let { GooseFormatter.amount(number = it, unit = i.unit()) },
        )
        "fillsDue" -> GooseFormatter.fillsDue(i.amount(), i.str("compound"), i.moment("due"), i.bool("taken"), i.zone(), i.day("today"))
        "severalFarAbove" -> GooseFormatter.severalFarAbove(i.int("count"))
        "refusal" -> GooseFormatter.refusal(i.str("reason"), i.optStr("vial"), i.optDay("day"))
        "tooLittleForAll" -> GooseFormatter.tooLittleForAll(i.str("vial"))
        "compoundGone" -> GooseFormatter.compoundGone()
        "deleteProgramQuestion" -> GooseFormatter.deleteProgramQuestion(i.str("compound"))
        "deleteProgramWarning" -> GooseFormatter.deleteProgramWarning(i.int("doses"))
        "deletePresetQuestion" -> GooseFormatter.deletePresetQuestion(i.amount(), i.str("compound"))
        "rawRecordingGoesOn" -> GooseFormatter.rawRecordingGoesOn()
        "tellStrapQuestion" -> GooseFormatter.tellStrapQuestion()
        "tellStrap" -> GooseFormatter.tellStrap()
        "tellStrapCost" -> GooseFormatter.tellStrapCost(i.bool("on"))
        "tellStrapNow" -> GooseFormatter.tellStrapNow(i.bool("on"))
        "tellStrapNotOffered" -> GooseFormatter.tellStrapNotOffered()
        "tellStrapButton" -> GooseFormatter.tellStrapButton(i.bool("on"))
        "forgetStrapQuestion" -> GooseFormatter.forgetStrapQuestion(i.str("name"))
        "removeSourceQuestion" -> GooseFormatter.removeSourceQuestion(i.str("name"))
        "removeSourceWarning" -> GooseFormatter.removeSourceWarning(i.int("nights"), i.int("sessions"))
        "removeSourceButton" -> GooseFormatter.removeSourceButton(i.int("nights"), i.int("sessions"))
        "restoreQuestion" -> GooseFormatter.restoreQuestion(i.day("day"), i.day("today"))
        "restoreWarning" -> GooseFormatter.restoreWarning(i.int("doses"), i.int("nights"))
        else -> error("no function for $call")
    }

    private fun levelRange(i: Row): GooseReadout? =
        if (i.has("low")) GooseFormatter.levelRange(i.dbl("low"), i.dbl("high"), i.unit()!!) else null

    private fun gooseSays(i: Row): GooseSays {
        val first = i.optDbl("first")
        val second = i.optDbl("second")
        return when (i.str("what")) {
            "honk" -> GooseSays.Honk
            "notWorn" -> GooseSays.NotWorn
            "runningHard" -> GooseSays.RunningHard(first, second)
            "fullOfCaffeine" -> GooseSays.FullOfCaffeine(first?.let { GooseFormatter.level(it, DoseUnit.MG) })
            "asleep" -> GooseSays.Asleep(first, second)
            "fed" -> GooseSays.Fed(first)
            "breathingSlowly" -> GooseSays.BreathingSlowly(first)
            else -> GooseSays.Other(first, second)
        }
    }

    private fun bodyNumber(i: Row) = GooseBodyNumber.entries.single { tableName(it) == i.str("number") }

    /** The number the user typed, or a number alone. */
    private fun bodyValue(i: Row): GooseBodyValue {
        if (!i.has("typed")) return GooseBodyValue(bodyNumber(i), i.dbl("value"))
        val words = i.str("typed").split(' ')
        val units = if (words[1] == "lb" || words[1] == "ft") GooseBodyUnits.Imperial else GooseBodyUnits.Metric
        return (bodyNumber(i).read(words.filterIndexed { index, _ -> index % 2 == 0 }, units) as GooseBodyEntry.Typed).body
    }

    private fun fiveDecimals(value: Double): String = GooseFormatter.trimmed(GooseFormatter.fixed(value, 5))

    private fun bodyUnits(i: Row) = GooseBodyUnits.entries.single { tableName(it) == i.str("units") }

    private fun number(readout: GooseReadout) = Shown(readout.text, readout)

    private fun howOften(i: Row): GooseHowOften = when {
        i.has("weekdays") -> GooseHowOften.Weekdays(i.ints("weekdays").toSet())
        i.has("on") -> GooseHowOften.Cycle(i.int("on"), i.int("off"), i.optDbl("day")?.toInt())
        else -> GooseHowOften.Interval(i.optDbl("hours"))
    }

    private fun draw(i: Row): GooseDraw {
        val unit = i.optStr("strengthUnit")
            ?: return GooseFormatter.draw(i.optDbl("units"), i.optDbl("milliliters"), i.optStr("vial"), i.optDbl("strength"))
        return GooseFormatter.draw(
            i.optDbl("units"), i.optDbl("milliliters"), i.optStr("vial"), i.optDbl("strength"), DoseUnit.valueOf(unit),
        )
    }

    /** A site, a draw or an expired vial that the row leaves out is one the user left out. */
    private fun savedDose(i: Row) = GooseSavedDose(
        amount = i.amount(),
        compound = i.str("compound"),
        route = Route.valueOf(i.str("route")),
        site = i.optStr("site"),
        draw = if (i.has("draw")) draw(i.row("draw")) else null,
        vialExpired = i.has("vialExpired"),
    )

    private fun missing(i: Row): GooseMissing = when (val reason = i.str("reason")) {
        "notWorn" -> GooseMissing.NotWorn
        "noSleep" -> GooseMissing.NoSleep
        "settling" -> GooseMissing.Settling
        "tooFewNights" -> GooseMissing.TooFewNights(i.int("have"), i.int("need"))
        "tooFewDays" -> GooseMissing.TooFewDays(i.int("have"), i.int("need"))
        "starts" -> GooseMissing.Starts(GooseFormatter.dateTime(i.moment("moment"), i.zone(), i.day("today")))
        "nothingDue" -> GooseMissing.NothingDue
        "noNights" -> GooseMissing.NoNights
        "notEnoughHeartRate" -> GooseMissing.NotEnoughHeartRate
        "tooFewCleanBeats" -> GooseMissing.TooFewCleanBeats
        "watchOnly" -> GooseMissing.WatchOnly
        "notLogged" -> GooseMissing.NotLogged
        "notRecorded" -> GooseMissing.NotRecorded
        "notMeasured" -> GooseMissing.NotMeasured
        "tooFewDoseNights" -> GooseMissing.TooFewDoseNights(i.int("have"), i.int("need"))
        "notLoaded" -> GooseMissing.NotLoaded
        "noStrap" -> GooseMissing.NoStrap
        "noCurve" -> GooseMissing.NoCurve
        "notKnown" -> GooseMissing.NotKnown
        else -> error("unknown reason $reason")
    }

    /** A moment that the row leaves out is one that nobody knows. */
    private fun strapAlarm(i: Row): GooseStrapAlarm {
        fun moment(key: String): Long? = if (i.has(key)) i.moment(key) else null
        fun sec(): Long = i.moment("sec")
        val state = when (val name = i.str("state")) {
            "off" -> GooseStrapAlarm.State.Off
            "working" -> GooseStrapAlarm.State.Working
            "set" -> GooseStrapAlarm.State.Set(sec())
            "strapAway" -> GooseStrapAlarm.State.StrapAway(moment("sec"))
            "needsPermission" -> GooseStrapAlarm.State.NeedsPermission
            "clockQuestion" -> GooseStrapAlarm.State.ClockQuestion(i.moment("strapClock"), i.moment("phoneClock"))
            "maybeStillOnStrap" -> GooseStrapAlarm.State.MaybeStillOnStrap(sec())
            "clearQuestion" -> GooseStrapAlarm.State.ClearQuestion(sec())
            "leftOnStrap" -> GooseStrapAlarm.State.LeftOnStrap(sec())
            "forAnotherStrap" -> GooseStrapAlarm.State.ForAnotherStrap
            "forNoStrapYet" -> GooseStrapAlarm.State.ForNoStrapYet
            "notKnown" -> GooseStrapAlarm.State.NotKnown
            "notConfirmed" -> GooseStrapAlarm.State.NotConfirmed(
                when (val doubt = i.str("doubt")) {
                    "strapHolds" -> GooseStrapAlarm.Doubt.StrapHolds(sec())
                    "anotherAlarm" -> GooseStrapAlarm.Doubt.AnotherAlarm(moment("sec"))
                    "strapHoldsNothing" -> GooseStrapAlarm.Doubt.StrapHoldsNothing
                    "refused" -> GooseStrapAlarm.Doubt.Refused
                    "acceptedWithoutTime" -> GooseStrapAlarm.Doubt.AcceptedWithoutTime
                    "answerNotReadable" -> GooseStrapAlarm.Doubt.AnswerNotReadable
                    "noAnswer" -> GooseStrapAlarm.Doubt.NoAnswer
                    "clockNotRead" -> GooseStrapAlarm.Doubt.ClockNotRead
                    "clockNotSet" -> GooseStrapAlarm.Doubt.ClockNotSet
                    else -> error("unknown doubt $doubt")
                },
            )
            else -> error("unknown state $name")
        }
        return GooseStrapAlarm(
            state, alarmSec = moment("alarm"), mayRingSec = moment("mayRing"), sentAtSec = moment("sentAt"),
            isReachable = i.has("isReachable"), isTriedAgain = i.has("isTriedAgain"), isOneWithoutStrap = i.has("isOneWithoutStrap"),
        )
    }

    /** A count that the row leaves out is one that nobody gave. */
    private fun needs(i: Row): GooseNeeds {
        fun count(key: String): Int? = i.optDbl(key)?.toInt()
        return when (val what = i.str("what")) {
            "hrvOfANight" -> GooseNeeds.HrvOfANight(count("minutes"))
            "restingHeartRate" -> GooseNeeds.RestingHeartRate(count("minutes"))
            "recovery" -> GooseNeeds.Recovery(i.bool("has"), i.bool("hasRestingHeartRate"))
            "average" -> GooseNeeds.Average(count("percent"), GooseNeeds.Span.entries.single { tableName(it) == i.str("of") })
            "day" -> GooseNeeds.Day(count("hours"), i.bool("isToday"))
            else -> error("unknown figure $what")
        }
    }

    /** One JSON object. A number may also be written `"NaN"` or `"Infinity"`. */
    private class Row(val fields: Map<*, *>) {
        fun has(key: String) = fields.containsKey(key)
        fun row(key: String) = Row(fields[key] as Map<*, *>)
        fun str(key: String) = fields[key] as String
        fun optStr(key: String) = fields[key] as String?
        fun bool(key: String) = fields[key] as Boolean
        fun optDbl(key: String): Double? = when (val value = fields[key]) {
            is Number -> value.toDouble()
            is String -> value.toDouble()
            else -> null
        }
        fun dbl(key: String) = checkNotNull(optDbl(key)) { "missing $key" }
        fun int(key: String) = dbl(key).toInt()
        fun ints(key: String): List<Int> = (fields[key] as List<*>).map { (it as Number).toInt() }
        fun doubles(key: String): List<Double> = (fields[key] as List<*>).map { (it as Number).toDouble() }
        fun strings(key: String): List<String> = (fields[key] as List<*>).map { it as String }
        fun day(key: String): LocalDate = LocalDate.parse(str(key))
        fun moment(key: String): Long = epoch(str(key))
        fun zone(): ZoneId = ZoneId.of(str("zone"))
        fun unit(): DoseUnit? = optStr("unit")?.let { DoseUnit.valueOf(it) }
        fun optDay(key: String): LocalDate? = optStr(key)?.let { LocalDate.parse(it) }

        /** Null when the row sets no dose. */
        fun plannedDose(): GooseReadout? =
            optDbl("dose")?.let { GooseFormatter.amount(number = it, unit = optStr("doseUnit")?.let { unit -> DoseUnit.valueOf(unit) }) }
        fun route(): Route = Route.valueOf(str("route"))
        fun offset(): Int? = optDbl("loggedOffsetSec")?.toInt()
        fun milligrams(key: String): GooseReadout = GooseFormatter.amount(number = optDbl(key), unit = DoseUnit.MG)
        fun amount(): GooseReadout = GooseFormatter.amount(number = optDbl("number"), unit = unit())
    }

    private companion object {
        /** `2026-12-22T21:07:00+08:00` as seconds since 1970. */
        fun epoch(iso: String): Long = OffsetDateTime.parse(iso).toEpochSecond()

        /** `FilledGood` as the table writes it: `filledGood`. */
        fun tableName(value: Enum<*>): String = value.name.replaceFirstChar { it.lowercaseChar() }
    }
}
