import struct StrandAnalytics.GooseInstant
import Foundation
import StrandCore
import StrandAnalytics
import WhoopStore
@testable import GooseBiohack
import Testing

// `GooseFormatter` and `GooseStrapState` against `testdata/parity_cases/format/goose_formatter.json`, the table the Kotlin
// `GooseFormatterTest` reads too.

/// Every call the table must hold, so a function without rows fails.
private let calls: Set<String> = [
    "shortDate", "longDate", "weekday", "axisDate", "month", "dayTitle", "time", "timeWithSeconds", "timeRange", "timeWithPlace", "dateTime",
    "onThisPhone", "synced",
    "duration", "minutesOfWhole", "halfLife", "ago", "within", "remaining", "amount", "dose", "draw", "drawDetail", "drawChanged",
    "dosesLeft", "savedSentence", "savedVial", "interval", "howOften",
    "programRow", "compounds", "savedProgram", "cardSnoozed", "doseSnoozed", "assumed", "bedtimeFrom", "assumesBedtime", "setBedtimeButton", "portions", "mixedStrength",
    "strengthChanged", "strengthDiffers", "strengthQuestion", "fullVialQuestion", "alreadyDrawn", "level", "levelRange", "levelUnit", "bloodAlcohol", "percent", "heartRate", "hrv",
    "breathing", "strain", "temperatureDifference", "energy", "difference", "range", "points", "site", "source", "noValue",
    "missing", "needs", "doseMark", "strapState", "strapAlarm",
    "times", "amountLeft", "leastAmount", "strength", "route", "temperatureRange", "sameDose", "timesUsual", "forDose",
    "drawLabel", "routeAndSite", "doseNumber", "removedDose", "beforeEdit", "afterMixing", "enterAtLeast", "lastDay",
    "vialExpired", "takenFromExpired", "button", "logAgainButton", "deleteDoseButton", "deleteButton",
    "deleteProgramButton", "saveStrengthButton", "useTimeButton", "dosesDue", "dueSince", "widgetDose",
    "comingUp", "takeLine", "dosesToday", "savedInPart", "savedAt", "takenRow", "lateDose", "dayCounts",
    "stepOfProgram", "stepLine", "stepDoses", "stepState", "programNotEditable", "deletedDose", "deletedEntry",
    "deleted", "deletedProgram", "vialBackTo", "vialHasLeft", "dosesStay", "dosesStillName", "wentWith",
    "deletedMealJournalShut", "notUndone", "noWeekChange", "restOrSickLeftOut", "restOrSickAmong",
    "lastUsed", "loading", "nightsScored", "nights",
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
]

private struct Shown {
    var text: String?
    var readout: GooseReadout?
    var draw: GooseDraw?
    var strap: GooseStrapState?
}

@Test func theFormatterWritesEveryRowOfTheSharedTable() throws {
    let file = noopAndroidRoot.appendingPathComponent("testdata/parity_cases/format/goose_formatter.json")
    let rows = try OrgJson.parseArray(String(contentsOf: file, encoding: .utf8)).map { try $0.object() }
    let called = Set(try rows.map { try $0.str("call") })
    #expect(called == calls)
    for (index, row) in rows.enumerated() {
        let call = try row.str("call")
        let input = try row.obj("in")
        let shown = try show(call, input)
        let label = "row \(index + 1), \(call) \(try input.toString())"
        #expect(shown.text == (try row.optText("text")), "\(label)")
        #expect((shown.readout != nil) == (row.opt("spoken") != nil), "\(label): a readout has a spoken form in the table")
        if let readout = shown.readout {
            #expect(readout.spoken == (try row.str("spoken")), "\(label), spoken")
            #expect(!readout.parts.isEmpty, "\(label): nothing to draw")
            let expected = try row.arr("parts").map { part -> [String?] in
                let pair = try part.array()
                return [try pair[0].string(), try pair[1].optionalString()]
            }
            let drawn = readout.parts.map { part -> [String?] in [part.number, part.unit] }
            #expect(drawn == expected, "\(label), parts")
        }
        if let draw = shown.draw {
            let forms: [(String, String?)] = [("vial", draw.vial), ("strength", draw.strength?.text), ("line", draw.line),
                                              ("label", draw.label), ("sentence", draw.sentence), ("detail", draw.detail), ("short", draw.short),
                                              ("problem", draw.problem)]
            for (name, text) in forms {
                #expect(text == (try row.optText(name)), "\(label), \(name)")
            }
        }
        if let strap = shown.strap {
            #expect(strap.mark.rawValue == (try row.str("mark")), "\(label), mark")
            #expect(strap.tapOpens.rawValue == (try row.str("tapOpens")), "\(label), tapOpens")
        }
    }
}

private func show(_ call: String, _ i: OrgJsonObject) throws -> Shown {
    func words(_ text: String?) -> Shown { Shown(text: text) }
    func number(_ readout: GooseReadout) -> Shown { Shown(text: readout.text, readout: readout) }
    func day(_ key: String) throws -> PkLocalDate { try isoDate(try i.str(key)) }
    func moment(_ key: String) throws -> Int64 { try epoch(try i.str(key)) }
    func zone() throws -> PkZone { try #require(PkZone.identifier(try i.str("zone"))) }
    func unit() throws -> DoseUnit? { try i.optText("unit").flatMap(DoseUnit.init(rawValue:)) }

    switch call {
    case "shortDate": return words(GooseFormatter.shortDate(try day("day"), today: try day("today")))
    case "longDate": return words(GooseFormatter.longDate(try day("day")))
    case "weekday": return words(GooseFormatter.weekday(try day("day")))
    case "axisDate": return words(GooseFormatter.axisDate(try day("day")))
    case "month": return words(GooseFormatter.month(year: try i.int("year"), month: try i.int("month")))
    case "dayTitle": return words(GooseFormatter.dayTitle(try day("day"), today: try day("today")))
    case "time":
        if i.opt("moment") == nil { return words(GooseFormatter.time(minutesAfterMidnight: try i.int("minutesAfterMidnight"))) }
        return words(GooseFormatter.time(try moment("moment"), zone: try zone()))
    case "timeWithSeconds": return words(GooseFormatter.timeWithSeconds(try moment("moment"), zone: try zone()))
    case "timeRange":
        return words(GooseFormatter.timeRange(start: try moment("start"), end: try moment("end"), zone: try zone()))
    case "timeWithPlace":
        return words(GooseFormatter.timeWithPlace(try moment("moment"), loggedOffsetSec: try i.opt("loggedOffsetSec")?.optionalInt(),
                                                  zone: try zone(), place: try i.optText("place")))
    case "batteryCharged":
        return words(GooseFormatter.batteryCharged(try moment("moment"), from: try i.optNumber("from"), zone: try zone(), today: try day("today")))
    case "since":
        if i.opt("day") != nil { return words(GooseFormatter.since(try day("day"), today: try day("today"))) }
        if i.opt("today") != nil { return words(GooseFormatter.since(try moment("moment"), zone: try zone(), today: try day("today"))) }
        return words(GooseFormatter.since(try moment("moment"), zone: try zone()))
    case "bothClocks":
        return words(GooseFormatter.bothClocks(strap: try moment("strap"), phone: try moment("phone"), zone: try zone(), today: try day("today")))
    case "clockSet":
        return words(GooseFormatter.clockSet(try moment("moment"), bySec: Int64(try i.int("bySec")), zone: try zone(), today: try day("today")))
    case "dateTime":
        if i.opt("loggedOffsetSec") == nil {
            return words(GooseFormatter.dateTime(try moment("moment"), zone: try zone(), today: try day("today")))
        }
        return words(GooseFormatter.dateTime(try moment("moment"), zone: try zone(), today: try day("today"),
                                             loggedOffsetSec: try i.int("loggedOffsetSec"), place: try i.optText("place")))
    case "onThisPhone":
        return words(GooseFormatter.onThisPhone(try moment("moment"), loggedOffsetSec: try i.opt("loggedOffsetSec")?.optionalInt(),
                                                zone: try zone(), today: try day("today")))
    case "synced":
        let saved = try i.optText("moment").map { try epoch($0) }
        return words(GooseFormatter.synced(saved, now: try moment("now"), zone: try zone()))
    case "duration": return number(GooseFormatter.duration(minutes: try i.dbl("minutes")))
    case "doses": return number(GooseFormatter.doses(try i.int("count")))
    case "strainOf21": return number(GooseFormatter.strainOf21(try i.dbl("strain")))
    case "steps": return number(GooseFormatter.steps(try i.dbl("count")))
    case "distance": return number(GooseFormatter.distance(metres: try i.dbl("metres"), miles: try i.bool("miles")))
    case "daysScored":
        return words(GooseFormatter.daysScored(try i.int("scored"), average: GooseFormatter.strain(try i.dbl("average")), imported: try i.int("imported")))
    case "zone": return words(GooseFormatter.zone(try i.int("number")))
    case "zoneBeats":
        return words(GooseFormatter.zoneBeats(first: i.opt("first") == nil ? nil : try i.int("first"), last: i.opt("last") == nil ? nil : try i.int("last")))
    case "zoneTimes":
        return words(GooseFormatter.zoneTimes(seconds: try i.arr("seconds").map { try $0.int() }).map(\.text).joined(separator: "\n"))
    case "sessionThatDay":
        return words(GooseFormatter.sessionThatDay(start: try moment("start"), end: try moment("end"),
                                                   energy: i.opt("kcal") == nil ? nil : GooseFormatter.energy(kcal: try i.dbl("kcal")),
                                                   peak: i.opt("peak") == nil ? nil : try i.dbl("peak"), zone: try zone()))
    case "session":
        return words(GooseFormatter.session(start: try moment("start"), minutes: try i.dbl("minutes"),
                                            energy: i.opt("kcal") == nil ? nil : GooseFormatter.energy(kcal: try i.dbl("kcal")),
                                            zone: try zone(), today: try day("today")))
    case "restingHeartRate": return words(GooseFormatter.restingHeartRate(bpm: try i.dbl("bpm"), fromNights: try i.int("nights")))
    case "sessionHours":
        return words(GooseFormatter.sessionHours(start: try moment("start"), end: try moment("end"), minutes: try i.dbl("minutes"), zone: try zone()))
    case "peakAndAverage":
        return words(GooseFormatter.peakAndAverage(peak: i.opt("peak") == nil ? nil : try i.dbl("peak"),
                                                   average: i.opt("average") == nil ? nil : try i.dbl("average")))
    case "outOf10": return words(GooseFormatter.outOf10(try i.dbl("rating")))
    case "deleteSession":
        return words(GooseFormatter.deleteSession(try i.str("name"), start: try moment("start"), zone: try zone(), today: try day("today")))
    case "sessionsImported": return words(GooseFormatter.sessionsImported(try i.int("imported"), of: try i.int("count")))
    case "strainToday": return words(GooseFormatter.strainToday(try i.dbl("strain")))
    case "zoneNow":
        return words(GooseFormatter.zoneNow(try i.int("number"), first: i.opt("first") == nil ? nil : try i.int("first"),
                                            last: i.opt("last") == nil ? nil : try i.int("last")))
    case "fromYourWeight": return words(GooseFormatter.fromYourWeight(minutes: try i.dbl("minutes")))
    case "pace": return words(GooseFormatter.pace(secondsPerKm: try i.dbl("secondsPerKm"), miles: try i.bool("miles")))
    case "split":
        return words(GooseFormatter.split(try i.int("number"), metres: try i.dbl("metres"), isWhole: try i.bool("isWhole"), miles: try i.bool("miles")))
    case "itStarted": return words(GooseFormatter.itStarted(try moment("moment"), zone: try zone(), today: try day("today")))
    case "filledFromSession": return words(GooseFormatter.filledFromSession(try moment("start"), zone: try zone(), today: try day("today")))
    case "timesResting": return words(GooseFormatter.timesResting(try i.dbl("times")))
    case "sessionTimes": return words(GooseFormatter.sessionTimes(start: try moment("start"), end: try moment("end"), zone: try zone(), today: try day("today")))
    case "savedSession":
        return words(GooseFormatter.savedSession(try i.str("name"), minutes: try i.dbl("minutes"),
                                                 energy: i.opt("kcal") == nil ? nil : GooseFormatter.energy(kcal: try i.dbl("kcal"), estimated: true),
                                                 start: try moment("start"), end: try moment("end"),
                                                 effort: i.opt("rating") == nil ? nil : GooseFormatter.outOf10(try i.dbl("rating")),
                                                 hasNote: try i.bool("hasNote"), zone: try zone(), today: try day("today")))
    case "savedNap":
        return words(GooseFormatter.savedNap(minutes: try i.dbl("minutes"), start: try moment("start"), end: try moment("end"), zone: try zone(), today: try day("today")))
    case "useTimesButton": return words(GooseFormatter.useTimesButton(start: try moment("start"), end: try moment("end"), zone: try zone(), today: try day("today")))
    case "inSessions": return words(GooseFormatter.inSessions(try i.int("count")))
    case "highestHeartRate": return words(GooseFormatter.highestHeartRate(bpm: try i.dbl("bpm")))
    case "fromTo": return words(GooseFormatter.fromTo(first: try moment("first"), last: try moment("last"), zone: try zone()))
    case "dosesTaken": return words(GooseFormatter.dosesTaken(try i.int("count")))
    case "lengthRange": return number(GooseFormatter.lengthRange(low: try i.dbl("low"), high: try i.dbl("high")))
    case "lengthDifference": return number(GooseFormatter.lengthDifference(minutes: try i.dbl("minutes"), against: try i.str("against")))
    case "nightsSoFar": return number(GooseFormatter.nightsSoFar(try i.int("have"), need: try i.int("need")))
    case "slept": return number(GooseFormatter.slept(minutes: try i.dbl("minutes"), needed: try i.dbl("needed")))
    case "halfLife": return number(GooseFormatter.halfLife(hours: try i.dbl("hours")))
    case "ago":
        if i.opt("day") != nil { return words(GooseFormatter.ago(try day("day"), today: try day("today"))) }
        return words(GooseFormatter.ago(try moment("moment"), now: try moment("now")))
    case "within": return words(GooseFormatter.within(try moment("moment"), now: try moment("now")))
    case "remaining": return words(GooseFormatter.remaining(minutes: try i.int("minutes")))
    case "amount":
        if i.opt("typed") != nil { return number(GooseFormatter.amount(typed: try i.optText("typed"), unit: try unit())) }
        return number(GooseFormatter.amount(try i.optNumber("number"), unit: try unit()))
    case "draw":
        let made = try draw(i)
        return Shown(text: made.value.text, readout: made.value, draw: made)
    case "drawDetail":
        let made = try draw(try i.obj("draw")), dose = try plannedDose(i)
        if i.opt("withStrength") == nil { return words(made.detail(dose: dose)) }
        return words(made.detail(dose: dose, withStrength: try i.bool("withStrength")))
    case "interval": return words(GooseFormatter.interval(hours: try i.optNumber("hours")))
    case "howOften": return words(GooseFormatter.howOften(try howOften(try i.obj("often"))))
    case "programRow":
        let timing: GooseProgramTiming
        if i.opt("starts") != nil {
            timing = .starts(try moment("starts"))
        } else if i.opt("paused") != nil {
            timing = .paused(try day("paused"))
        } else {
            timing = .running(try howOften(try i.obj("often")), times: try i.arr("times").map { try $0.int() },
                              next: try i.optText("next").map { try epoch($0) })
        }
        return words(GooseFormatter.programRow(try i.str("what"), timing, zone: try zone(), today: try day("today")))
    case "compounds": return words(GooseFormatter.compounds(try i.int("count")))
    case "nightFromDose": return words(GooseFormatter.nightFromDose(try i.int("night")))
    case "bodyMass": return number(GooseFormatter.bodyMass(kilograms: try i.dbl("kilograms"), units: try bodyUnits(i)))
    case "height": return number(GooseFormatter.height(centimetres: try i.dbl("centimetres"), units: try bodyUnits(i)))
    case "body": return number(GooseFormatter.body(try bodyValue(i), units: try bodyUnits(i)))
    case "year": return words(GooseFormatter.year(try i.int("year")))
    case "batteryLasts": return number(GooseFormatter.batteryLasts(hours: try i.dbl("hours")))
    case "healthspanAge": return number(GooseFormatter.healthspanAge(try i.dbl("number")))
    case "years": return number(GooseFormatter.years(try i.int("count")))
    case "place": return words(GooseFormatter.place(zone: try i.str("zone")))
    case "build": return words(GooseFormatter.build(try i.str("number")))
    case "licenceParagraphs":
        return words(GooseFormatter.licenceParagraphs(try i.str("text")).joined(separator: "\n\n"))
    case "enter": return words(GooseFormatter.enter(try bodyNumber(i), units: try bodyUnits(i)))
    case "bodyLimits":
        let limits = try bodyNumber(i).limits
        return words(GooseFormatter.range(low: limits.lowerBound, high: limits.upperBound, unit: nil).text)
    case "bodyFields": return words(try bodyNumber(i).fields(try bodyUnits(i)).joined(separator: ", "))
    case "bodyRead":
        // A number is given with its unit, which no sentence can be taken for.
        switch try bodyNumber(i).read(try i.strings("typed"), units: try bodyUnits(i)) {
        case .typed(let body): return words(body.typedText)
        case .refused(let sentence): return words(sentence)
        }
    case "bodyValue": return words(javaFormatTrimmed(try bodyValue(i).value, 5))
    case "bodyKept":
        let body = try bodyNumber(i).kept(typed: try i.optText("typed"), value: try i.optNumber("value"))
        return words(body.map { $0.typedText ?? "a number alone, \(javaFormatTrimmed($0.value, 5))" })
    case "bodyWrongField": return words(String(try bodyNumber(i).wrongField(try i.strings("typed"), units: try bodyUnits(i))))
    case "bodyDigits": return words(try bodyValue(i).digits(try bodyUnits(i)).joined(separator: ", "))
    case "ageAllowed": return words("\(GooseAge.allowed.lowerBound) to \(GooseAge.allowed.upperBound)")
    case "ageYears": return words(String(GooseAge.years(from: try day("from"), to: try day("to"))))
    case "counted": return words(GooseFormatter.counted(try i.int("count"), try i.str("word")))
    case "dayRange": return words(GooseFormatter.dayRange(first: try day("first"), last: try day("last"), today: try day("today")))
    case "days": return words(GooseFormatter.days(try i.strings("days").map { try isoDate($0) }, today: try day("today")))
    case "mostDigits": return words(String(GooseFormatter.mostDigits))
    case "tooManyDigits": return words(GooseFormatter.tooManyDigits)
    case "takesDigits": return words(String(GooseFormatter.takesDigits(try i.str("typed"), before: try i.str("before"))))
    case "mostBarcodeDigits": return words(String(GooseFormatter.mostBarcodeDigits))
    case "tooManyBarcodeDigits": return words(GooseFormatter.tooManyBarcodeDigits)
    case "takesBarcode": return words(String(GooseFormatter.takesBarcode(try i.str("typed"), before: try i.str("before"))))
    case "isWholeBarcode": return words(String(GooseFormatter.isWholeBarcode(try i.str("digits"))))
    case "linesAt": return words(GooseFormatter.linesAt(try i.arr("percents").map { GooseFormatter.percent(try $0.double()) }))
    case "notInPlot": return words(GooseFormatter.notInPlot(try i.strings("names")))
    case "savedProgram":
        if i.opt("doses") != nil {
            let doses = try i.arr("doses").map { try $0.object() }.map { one in
                GooseProgramDose(amount: GooseFormatter.amount(try one.optNumber("number"), unit: DoseUnit(rawValue: try one.str("unit"))),
                                 compound: try one.str("compound"), route: try route(one))
            }
            let lines = GooseFormatter.savedProgram(
                name: try i.str("name"), doses: doses, often: try howOften(try i.obj("often")),
                times: try i.arr("times").map { try $0.int() }, starts: try day("starts"),
                ends: try i.optText("ends").map { try isoDate($0) }, today: try day("today"))
            return words(lines.joined(separator: "\n"))
        }
        let steps = try i.arr("steps").map { try $0.object() }.map { step in
            GooseProgramStep(amount: GooseFormatter.amount(try step.optNumber("number"), unit: DoseUnit(rawValue: try step.str("unit"))),
                             doses: try step.opt("doses") == nil ? nil : step.int("doses"))
        }
        let program = GooseSavedProgram(
            compound: try i.str("compound"), route: try #require(Route(rawValue: try i.str("route"))), steps: steps,
            often: try howOften(try i.obj("often")), times: try i.arr("times").map { try $0.int() }, starts: try day("starts"),
            ends: try i.optText("ends").map { try isoDate($0) })
        return words(GooseFormatter.savedProgram(program, today: try day("today")).joined(separator: "\n"))
    case "cardSnoozed":
        return words(GooseFormatter.cardSnoozed(dueSince: try moment("due"), until: try moment("until"), zone: try zone()))
    case "doseSnoozed":
        return words(GooseFormatter.doseSnoozed(due: try moment("due"), until: try moment("until"), zone: try zone()))
    case "assumed":
        let part = GooseReadoutPart(number: String(try i.int("number")), unit: try i.optText("unit"))
        return number(GooseFormatter.assumed(GooseReadout(parts: [part])))
    case "assumesBedtime": return words(GooseFormatter.assumesBedtime(try moment("moment"), zone: try zone()))
    case "setBedtimeButton": return words(GooseFormatter.setBedtimeButton)
    case "bedtimeFrom": return words(GooseFormatter.bedtimeFrom(usualOfNights: try i.optNumber("nights").map { Int($0) }))
    case "portions": return words(GooseFormatter.portions(try i.dbl("count")))
    case "mixedStrength":
        let vialUnit = try #require(try unit())
        return words(GooseFormatter.mixedStrength(try i.optNumber("number"), unit: vialUnit, waterMilliliters: try i.optNumber("water")))
    case "strengthChanged":
        let dose = try i.opt("number") == nil ? nil : GooseFormatter.amount(i.optNumber("number"), unit: unit())
        return words(GooseFormatter.strengthChanged(was: try draw(try i.obj("was")), now: try draw(try i.obj("now")), dose: dose))
    case "strengthDiffers":
        let dose = try i.opt("number") == nil ? nil : GooseFormatter.amount(i.optNumber("number"), unit: unit())
        return words(GooseFormatter.strengthDiffers(last: try draw(try i.obj("last")), now: try draw(try i.obj("now")), dose: dose))
    case "strengthQuestion":
        let vialUnit = try #require(try unit())
        return words(GooseFormatter.strengthQuestion(now: try i.dbl("now"), was: try i.dbl("was"), unit: vialUnit, vial: try i.optText("vial")))
    case "fullVialQuestion":
        return words(GooseFormatter.fullVialQuestion(amount: GooseFormatter.amount(try i.optNumber("number"), unit: try unit())))
    case "alreadyDrawn":
        let vialUnit = try #require(try unit())
        return words(GooseFormatter.alreadyDrawn(try i.dbl("number"), unit: vialUnit))
    case "savedVial":
        let vialUnit = try #require(try unit())
        let vial = GooseSavedVial(
            name: try i.str("name"), amount: try i.dbl("number"), unit: vialUnit, compound: try i.str("compound"),
            waterMilliliters: try i.optNumber("water"), dose: try plannedDose(i), draw: try draw(try i.obj("draw")),
            mixed: try i.optText("mixed").map { try isoDate($0) }, useBy: try i.optText("useBy").map { try isoDate($0) },
            left: try i.dbl("left"))
        return words(GooseFormatter.savedVial(vial, today: try day("today")).joined(separator: "\n"))
    case "minutesOfWhole":
        let seconds = try i.arr("seconds").map { try $0.int() }
        return words(GooseFormatter.minutesOfWhole(seconds: seconds).map(\.text).joined(separator: "\n"))
    case "drawChanged":
        let dose = i.opt("number") == nil ? nil : GooseFormatter.amount(try i.optNumber("number"), unit: try unit())
        return words(GooseFormatter.drawChanged(was: try draw(try i.obj("was")), now: try draw(try i.obj("now")), dose: dose))
    case "dose":
        let amount = GooseFormatter.amount(try i.optNumber("number"), unit: try unit())
        return words(GooseFormatter.dose(amount, compound: try i.str("compound")))
    case "dosesLeft":
        let useBy = try i.optText("useBy").map { try isoDate($0) }
        return words(GooseFormatter.dosesLeft(try i.int("doses"), useBy: useBy, today: try day("today")))
    case "savedSentence":
        let doses = try i.arr("doses").map { try savedDose(try $0.object()) }
        if i.opt("takenAt") == nil {
            let lines = GooseFormatter.savedSentence(doses, takenAt: nil, zone: .utc, today: try isoDate("2026-12-22"))
            return words(lines.joined(separator: "\n"))
        }
        let offset = try i.opt("loggedOffsetSec")?.optionalInt()
        let place = try i.optText("place")
        let lines = GooseFormatter.savedSentence(doses, takenAt: try moment("takenAt"), zone: try zone(), today: try day("today"),
                                                 loggedOffsetSec: offset, place: place)
        return words(lines.joined(separator: "\n"))
    case "level":
        let doseUnit = try #require(try unit())
        if i.opt("estimated") == nil { return number(GooseFormatter.level(try i.dbl("number"), unit: doseUnit)) }
        return number(GooseFormatter.level(try i.dbl("number"), unit: doseUnit, estimated: try i.bool("estimated")))
    case "levelRange":
        let doseUnit = try #require(try unit())
        let low = try i.dbl("low"), high = try i.dbl("high")
        if i.opt("estimated") == nil { return number(GooseFormatter.levelRange(low: low, high: high, unit: doseUnit)) }
        return number(GooseFormatter.levelRange(low: low, high: high, unit: doseUnit, estimated: try i.bool("estimated")))
    case "levelUnit": return words(GooseFormatter.levelUnit(try i.dbl("number"), unit: try #require(try unit())).symbol)
    case "bloodAlcohol": return number(GooseFormatter.bloodAlcohol(try i.dbl("number")))
    case "bloodAlcoholRange": return number(GooseFormatter.bloodAlcoholRange(low: try i.dbl("low"), high: try i.dbl("high")))
    case "percent": return number(GooseFormatter.percent(try i.dbl("number")))
    case "heartRate": return number(GooseFormatter.heartRate(bpm: try i.dbl("bpm")))
    case "hrv": return number(GooseFormatter.hrv(ms: try i.dbl("ms")))
    case "breathing": return number(GooseFormatter.breathing(perMinute: try i.dbl("perMinute")))
    case "strain": return number(GooseFormatter.strain(try i.dbl("number")))
    case "temperatureDifference":
        let scale = try #require(GooseTemperatureUnit(rawValue: try i.str("unit")))
        return number(GooseFormatter.temperatureDifference(celsius: try i.dbl("celsius"), unit: scale))
    case "energy":
        if i.opt("estimated") == nil { return number(GooseFormatter.energy(kcal: try i.dbl("kcal"))) }
        return number(GooseFormatter.energy(kcal: try i.dbl("kcal"), estimated: try i.bool("estimated")))
    case "netEnergy": return words(GooseFormatter.netEnergy(kcal: try i.dbl("kcal"), estimated: try i.bool("estimated")))
    case "usual":
        let range = GooseFormatter.range(low: try i.dbl("low"), high: try i.dbl("high"), unit: try i.optText("unit"))
        let change = try i.optNumber("difference").map { GooseFormatter.difference($0, decimals: 0, against: "7 days") }
        return words(GooseFormatter.usual(range, difference: change))
    case "assumes":
        return words(GooseFormatter.assumes(kilograms: try i.opt("kilograms")?.optionalInt(), centimetres: try i.opt("centimetres")?.optionalInt(),
                                            years: try i.opt("years")?.optionalInt()))
    case "assumesButton":
        return words(GooseFormatter.assumesButton(kilograms: try i.opt("kilograms")?.optionalInt(), centimetres: try i.opt("centimetres")?.optionalInt(),
                                                  years: try i.opt("years")?.optionalInt()))
    case "change":
        let from = try i.dbl("from"), to = try i.dbl("to"), changeUnit = try i.optText("unit")
        if i.opt("decimals") == nil { return number(GooseFormatter.change(from: from, to: to, unit: changeUnit)) }
        return number(GooseFormatter.change(from: from, to: to, unit: changeUnit, decimals: try i.int("decimals")))
    case "lengthChange": return number(GooseFormatter.lengthChange(from: try i.dbl("from"), to: try i.dbl("to")))
    case "scaleEnd":
        if i.opt("decimals") == nil { return number(GooseFormatter.scaleEnd(try i.dbl("number"), unit: try i.str("unit"))) }
        return number(GooseFormatter.scaleEnd(try i.dbl("number"), unit: try i.str("unit"), decimals: try i.int("decimals")))
    case "programWhen":
        let next = try i.optText("next").map { try epoch($0) }, times = try i.arr("times").map { try $0.int() }
        return words(GooseFormatter.programWhen(try howOften(try i.obj("often")), times: times, next: next, zone: try zone(),
                                                today: try day("today")))
    case "step": return number(GooseFormatter.step(try i.dbl("number"), unit: try i.str("unit")))
    case "difference":
        return number(GooseFormatter.difference(try i.dbl("number"), decimals: try i.int("decimals"), against: try i.str("against")))
    case "range":
        let low = try i.dbl("low"), high = try i.dbl("high"), rangeUnit = try i.optText("unit")
        if i.opt("plus") != nil { return number(GooseFormatter.range(low: low, high: high, unit: rangeUnit, plus: true)) }
        if i.opt("decimals") == nil { return number(GooseFormatter.range(low: low, high: high, unit: rangeUnit)) }
        return number(GooseFormatter.range(low: low, high: high, unit: rangeUnit, decimals: try i.int("decimals")))
    case "points": return number(GooseFormatter.points(try i.dbl("number")))
    case "site": return words(GooseFormatter.site(try i.optText("code")))
    case "source": return words(GooseFormatter.source(try #require(GooseValueSource(rawValue: try i.str("source")))))
    case "noValue": return words(GooseFormatter.noValue)
    case "restoreTakenBackTitle": return words(GooseFormatter.restoreTakenBackTitle)
    case "restoreTakenBack": return words(GooseFormatter.restoreTakenBack)
    case "journalNotRead": return words(GooseFormatter.journalNotRead)
    case "journalNotWritten": return words(GooseFormatter.journalNotWritten)
    case "savedAndNot": return words(GooseFormatter.savedAndNot(saved: try i.strings("saved"), notSaved: try i.strings("notSaved")))
    case "stepDidNotWork": return words(GooseFormatter.stepDidNotWork)
    case "numberStays": return words(GooseFormatter.numberStays(try i.str("question"), at: try i.dbl("number")))
    case "journalDidNotOpen": return words(GooseFormatter.journalDidNotOpen(try i.str("title")))
    case "journalNotUpdatedYet": return words(GooseFormatter.journalNotUpdatedYet)
    case "journalNotReadable": return words(GooseFormatter.journalNotReadable)
    case "noJournalInIt": return words(GooseFormatter.noJournalInIt)
    case "withoutDoses": return words(GooseFormatter.withoutDoses(try i.str("why"), last: try i.bool("last")))
    case "restoreWithoutDoses": return words(GooseFormatter.restoreWithoutDoses(try i.str("why")))
    case "fullerBackupStays": return words(GooseFormatter.fullerBackupStays(try i.str("why")))
    case "anyoneCanRead": return words(GooseFormatter.anyoneCanRead)
    case "missing": return words(try missing(i).text)
    case "needs": return words(GooseFormatter.needs(try needs(i)))
    case "doseMark": return words(try #require(GooseDoseMark(rawValue: try i.str("mark"))).text)
    case "strapAlarm":
        let shown = GooseFormatter.strapAlarm(try strapAlarm(i), now: try moment("now"), zone: try zone(), today: try day("today"))
        return words([(shown.needsLook ? "• " : "") + shown.value, shown.line, shown.asks ? "asks" : nil]
            .compactMap { $0 }.joined(separator: "\n"))
    case "strapState":
        let facts = GooseStrapFacts(
            sample: try i.bool("sample"), paired: try i.bool("paired"), allowed: try i.bool("allowed"),
            bluetoothOn: try i.bool("bluetoothOn"), linked: try i.bool("linked"), ready: try i.bool("ready"),
            worn: try i.opt("worn")?.optionalBool(), syncing: try i.bool("syncing"), battery: try i.optNumber("battery"))
        let at = try GooseInstant(validatingEpochSeconds: 1_700_000_000)
        let selected = StrapLinkSignals.Owner(source: "synthetic", generation: 4)
        var signals = StrapLinkSignals(owner: selected, observed: selected, at: at)
        signals.radioOn = facts.bluetoothOn || !facts.allowed
        signals.service = facts.allowed ? .available : .permissionRevoked
        signals.connected = facts.linked
        signals.encryptedBond = facts.ready
        signals.handshakeComplete = facts.ready
        signals.subscriptionsReady = facts.ready
        signals.syncing = facts.syncing
        let state = GooseStrapState.resolve(facts, status: StrapOperationalTruth.project(signals, now: at))
        #expect(state == GooseStrapState.resolve(facts))
        return Shown(text: state.text, strap: state)
    case "times": return words(GooseFormatter.times(try i.arr("minutes").map { try $0.int() }))
    case "amountLeft":
        let vialUnit = try #require(try unit())
        if i.opt("typed") == nil { return number(GooseFormatter.amountLeft(try i.dbl("number"), unit: vialUnit)) }
        let typed = try #require(DoseUnit(rawValue: try i.str("typed")))
        return number(GooseFormatter.amountLeft(try i.dbl("number"), unit: vialUnit, typed: typed))
    case "leastAmount": return number(GooseFormatter.leastAmount(try i.dbl("number"), unit: try #require(try unit())))
    case "strength": return number(GooseFormatter.strength(try i.optNumber("number"), unit: try #require(try unit())))
    case "route": return words(GooseFormatter.route(try route(i)))
    case "temperatureRange":
        let scale = try #require(GooseTemperatureUnit(rawValue: try i.str("unit")))
        return number(GooseFormatter.temperatureRange(low: try i.dbl("low"), high: try i.dbl("high"), unit: scale))
    default: return words(try sentence(call, i))
    }
}

private func bodyNumber(_ i: OrgJsonObject) throws -> GooseBodyNumber { try #require(GooseBodyNumber(rawValue: try i.str("number"))) }

/// The number the user typed, or a number alone.
private func bodyValue(_ i: OrgJsonObject) throws -> GooseBodyValue {
    if i.opt("typed") == nil { return GooseBodyValue(try bodyNumber(i), value: try i.dbl("value")) }
    let words = try i.str("typed").split(separator: " ").map(String.init)
    let units: GooseBodyUnits = ["lb", "ft"].contains(words[1]) ? .imperial : .metric
    guard case .typed(let body) = try bodyNumber(i).read(stride(from: 0, to: words.count, by: 2).map { words[$0] }, units: units) else {
        throw FixtureError("no field takes \(words)")
    }
    return body
}

private func bodyUnits(_ i: OrgJsonObject) throws -> GooseBodyUnits { try #require(GooseBodyUnits(rawValue: try i.str("units"))) }

private func route(_ i: OrgJsonObject) throws -> Route { try #require(Route(rawValue: try i.str("route"))) }

/// The calls of `GooseFormatterDoses.swift`. All of them give text.
private func sentence(_ call: String, _ i: OrgJsonObject) throws -> String? {
    func day(_ key: String) throws -> PkLocalDate { try isoDate(try i.str(key)) }
    func moment(_ key: String) throws -> Int64 { try epoch(try i.str(key)) }
    func zone() throws -> PkZone { try #require(PkZone.identifier(try i.str("zone"))) }
    func unit() throws -> DoseUnit { try #require(DoseUnit(rawValue: try i.str("unit"))) }
    func amount(_ key: String = "number") throws -> GooseReadout {
        GooseFormatter.amount(try i.optNumber(key), unit: try i.opt("unit") == nil ? .mg : unit())
    }
    func offset() throws -> Int? { try i.opt("loggedOffsetSec")?.optionalInt() }
    func place() throws -> String? { try i.optText("place") }

    switch call {
    case "sameDose": return GooseFormatter.sameDose(try amount(), drawKept: try i.bool("drawKept"))
    case "timesUsual": return GooseFormatter.timesUsual(try amount(), times: try i.dbl("times"))
    case "forDose": return GooseFormatter.forDose(try amount(), compound: try i.str("compound"))
    case "drawLabel": return GooseFormatter.drawLabel(dose: try amount(), vial: try i.str("vial"))
    case "routeAndSite": return GooseFormatter.routeAndSite(try route(i), code: try i.optText("code"))
    case "doseNumber": return GooseFormatter.doseNumber(try i.int("place"), setBelow: try i.bool("setBelow"))
    case "removedDose": return GooseFormatter.removedDose(try amount(), compound: try i.str("compound"))
    case "beforeEdit":
        return GooseFormatter.beforeEdit(try amount(), draw: try draw(try i.obj("draw")), change: try i.dbl("change"), unit: try unit())
    case "afterMixing": return GooseFormatter.afterMixing(days: try i.int("days"))
    case "enterAtLeast": return GooseFormatter.enterAtLeast(try i.dbl("number"), unit: try unit())
    case "lastDay": return GooseFormatter.lastDay(try day("day"), today: try day("today"))
    case "vialExpired": return GooseFormatter.vialExpired(try i.str("vial"), lastDay: try day("lastDay"), today: try day("today"))
    case "takenFromExpired":
        return GooseFormatter.takenFromExpired(try i.str("vial"), lastDay: try day("lastDay"), today: try day("today"))
    case "button":
        let action = try #require(GooseDoseAction(rawValue: try i.str("action")))
        if i.opt("doses") != nil { return GooseFormatter.button(action, doses: try i.int("doses")) }
        return GooseFormatter.button(action, amount: try amount())
    case "logAgainButton": return GooseFormatter.logAgainButton(try amount(), compound: try i.str("compound"))
    case "deleteDoseButton":
        return GooseFormatter.deleteDoseButton(try amount(), moment: try moment("moment"), zone: try zone(), today: try day("today"),
                                               loggedOffsetSec: try offset(), place: try place())
    case "deleteButton": return GooseFormatter.deleteButton(try i.str("name"))
    case "deleteProgramButton": return GooseFormatter.deleteProgramButton(try i.str("compound"))
    case "saveStrengthButton":
        return GooseFormatter.saveStrengthButton(GooseFormatter.strength(try i.dbl("number"), unit: try unit()))
    case "useTimeButton": return GooseFormatter.useTimeButton(try moment("moment"), zone: try zone(), today: try day("today"))
    case "dosesDue": return GooseFormatter.dosesDue(try i.int("count"))
    case "dueSince": return GooseFormatter.dueSince(try moment("moment"), zone: try zone(), overdue: try i.bool("overdue"))
    case "alsoDue":
        return GooseFormatter.alsoDue(try amount(), compound: try i.str("compound"), since: try moment("since"), zone: try zone())
    case "widgetDose":
        return GooseFormatter.widgetDose(try amount(), due: try moment("due"), overdue: try i.bool("overdue"),
                                         snoozedUntil: try i.optText("until").map { try epoch($0) }, zone: try zone())
    case "widgetNext":
        return GooseFormatter.widgetNext(try amount(), next: try moment("next"), zone: try zone(), today: try day("today"))
    case "comingUp":
        return GooseFormatter.comingUp(try moment("moment"), now: try moment("now"), zone: try zone(), today: try day("today"))
    case "wasDue": return GooseFormatter.wasDue(try moment("moment"), zone: try zone())
    case "usualInGoose": return GooseFormatter.usualInGoose(hours: try i.optNumber("hours"))
    case "takeLine":
        let now = try moment("now"), siteMissing = try i.bool("siteMissing")
        if i.opt("doses") != nil {
            return GooseFormatter.takeLine(doses: try i.int("doses"), now: now, zone: try zone(), siteMissing: siteMissing)
        }
        return GooseFormatter.takeLine(try amount(), compound: try i.str("compound"), now: now, zone: try zone(), siteMissing: siteMissing)
    case "dosesToday":
        let text = try i.str("next")
        let next: GooseNextDose = text == "none" ? .none : text == "noSchedule" ? .noSchedule : .at(try epoch(text))
        return GooseFormatter.dosesToday(taken: try i.int("taken"), next: next, zone: try zone())
    case "savedInPart": return GooseFormatter.savedInPart(saved: try i.int("saved"), of: try i.int("of"))
    case "savedAt":
        return GooseFormatter.savedAt(try moment("moment"), amount: try amount(), vial: try i.optText("vial"), zone: try zone())
    case "takenRow":
        return GooseFormatter.takenRow(try moment("moment"), route: try route(i), vial: try i.optText("vial"), zone: try zone(),
                                       loggedOffsetSec: try offset(), place: try place())
    case "lateDose":
        return GooseFormatter.lateDose(taken: try moment("taken"), due: try moment("due"), amount: try amount(), zone: try zone())
    case "dayCounts":
        return GooseFormatter.dayCounts(try day("day"), today: try day("today"), taken: try i.int("taken"), late: try i.int("late"),
                                        skipped: try i.int("skipped"), missed: try i.int("missed"), planned: try i.int("planned"))
    case "stepOfProgram": return GooseFormatter.stepOfProgram(step: try i.int("step"), of: try i.int("of"))
    case "stepLine": return GooseFormatter.stepLine(step: try i.int("step"), of: try i.int("of"), amount: try amount())
    case "stepDoses": return GooseFormatter.stepDoses(logged: try i.int("logged"), of: try i.int("of"))
    case "stepState":
        let state: GooseStepState
        switch try i.str("state") {
        case "onTime":
            state = .onTime(next: try amount("next"), left: try i.int("left"), day: try i.optText("day").map { try isoDate($0) })
        case "missed":
            state = .missed(current: try amount("current"), day: try day("day"), left: try i.int("left"), next: try amount("next"))
        case "skipped": state = .skipped(current: try amount("current"), left: try i.int("left"), next: try amount("next"))
        case "moved":
            let made = i.opt("draw") == nil || (try i.isNull("draw")) ? nil : try draw(i.obj("draw"))
            state = .moved(to: try amount("next"), doses: try i.int("doses"), current: try amount("current"), draw: made)
        case "last": state = .last(current: try amount("current"))
        default: throw FixtureError("unknown state")
        }
        return GooseFormatter.stepState(state, today: try day("today"))
    case "programNotEditable":
        let limit: GooseProgramLimit
        switch try i.str("reason") {
        case "interval": limit = .interval(hours: try i.optNumber("hours"))
        case "stepTimes": limit = .stepTimes
        case "stepIntervals": limit = .stepIntervals
        case "stepsInCycle": limit = .stepsInCycle
        case "trialParts": limit = .trialParts
        default: throw FixtureError("unknown reason")
        }
        return GooseFormatter.programNotEditable(limit)
    case "deletedDose":
        return GooseFormatter.deletedDose(try amount(), compound: try i.str("compound"), moment: try moment("moment"), zone: try zone(),
                                          today: try day("today"), loggedOffsetSec: try offset(), place: try place())
    case "deletedEntry":
        return GooseFormatter.deletedEntry(try i.str("name"), moment: try moment("moment"), zone: try zone(), today: try day("today"))
    case "deleted": return GooseFormatter.deleted(try i.str("name"))
    case "deletedProgram": return GooseFormatter.deletedProgram(try i.str("compound"))
    case "vialBackTo": return GooseFormatter.vialBackTo(try i.str("vial"), left: try i.dbl("number"), unit: try unit())
    case "vialHasLeft": return GooseFormatter.vialHasLeft(try i.str("vial"), left: try i.dbl("number"), unit: try unit())
    case "dosesStay": return GooseFormatter.dosesStay(try i.int("count"))
    case "dosesStillName": return GooseFormatter.dosesStillName(try i.int("count"))
    case "wentWith":
        return GooseFormatter.wentWith(programs: try i.int("programs"), vials: try i.strings("vials"), doses: try i.int("doses"))
    case "deletedMealJournalShut":
        return GooseFormatter.deletedMealJournalShut(
            try i.str("name"), moment: try moment("moment"), zone: try zone(), today: try day("today"))
    case "undone":
        if i.opt("missed") != nil { return GooseFormatter.undone(missed: try day("missed"), today: try day("today")) }
        if i.opt("due") != nil { return GooseFormatter.undone(due: try i.strings("due")) }
        if i.opt("added") != nil { return GooseFormatter.undone(added: try i.strings("added"), areDoses: try i.opt("areDoses") == nil ? true : i.bool("areDoses")) }
        if i.opt("deleted") != nil { return GooseFormatter.undone(deleted: try i.str("deleted")) }
        return GooseFormatter.undone(changed: try i.str("changed"))
    case "notUndone": return GooseFormatter.notUndone(try i.str("name"), moment: try moment("moment"), zone: try zone())
    case "lastUsed": return GooseFormatter.lastUsed(try day("day"), today: try day("today"))
    case "loading": return GooseFormatter.loading(try day("day"), today: try day("today"))
    case "dayDidNotLoad": return GooseFormatter.dayDidNotLoad(try day("day"), today: try day("today"))
    case "at": return GooseFormatter.at(try moment("moment"), zone: try zone())
    case "usualDifference":
        return GooseFormatter.usualDifference(GooseFormatter.temperatureRange(low: try i.dbl("low"), high: try i.dbl("high"), unit: .celsius))
    case "lastScore": return GooseFormatter.lastScore(try day("day"), today: try day("today"))
    case "moreToFirstScore": return GooseFormatter.moreToFirstScore(try i.int("nights"))
    case "confidence":
        return GooseFormatter.confidence(try #require(GooseConfidence(rawValue: try i.str("confidence"))), baselineNights: try i.int("baselineNights"))
    case "noSleepTimes": return GooseFormatter.noSleepTimes(start: try moment("start"), end: try moment("end"), zone: try zone())
    case "need": return GooseFormatter.need(minutes: try i.dbl("minutes"))
    case "stage": return GooseFormatter.stage(minutes: try i.dbl("minutes"), ofNight: try i.dbl("ofNight"), usual: try i.str("usual"))
    case "afterFallingAsleep": return GooseFormatter.afterFallingAsleep(try moment("moment"), fellAsleep: try moment("fellAsleep"))
    case "tonight": return GooseFormatter.tonight(bed: try moment("start"), wake: try moment("end"), zone: try zone())
    case "thisNight":
        let from = try i.dbl("from"), to = try i.dbl("to")
        return GooseFormatter.thisNight(GooseFormatter.duration(minutes: to), change: GooseFormatter.lengthChange(from: from, to: to))
    case "thisNightHasNone": return GooseFormatter.thisNightHasNone(.tooFewCleanBeats)
    case "endsOn": return GooseFormatter.endsOn(try day("day"), today: try day("today"))
    case "ofWhatYouNeeded": return GooseFormatter.ofWhatYouNeeded(percent: try i.dbl("percent"))
    case "sinceDay": return GooseFormatter.since(try day("day"), today: try day("today"))
    case "bed": return GooseFormatter.bed(at: try moment("moment"), zone: try zone())
    case "nightsAmong":
        return GooseFormatter.nightsAmong(try i.int("nights"), first: try day("first"), last: try day("last"), today: try day("today"))
    case "defaultNeed": return GooseFormatter.defaultNeed(minutes: try i.dbl("minutes"), ownAfter: try i.int("ownAfter"))
    case "inBed": return GooseFormatter.inBed(minutes: try i.dbl("minutes"))
    case "bedtimePassed": return GooseFormatter.bedtimePassed(sleepLeft: try i.dbl("minutes"))
    case "shareOfNeed": return GooseFormatter.shareOfNeed(percent: try i.dbl("percent"))
    case "nothingRings": return GooseFormatter.nothingRings(atMinute: try i.int("minute"))
    case "below": return GooseFormatter.below(GooseFormatter.amount(try i.dbl("limit"), unit: .mg))
    case "useMinuteButton": return GooseFormatter.useMinuteButton(try i.int("minute"))
    case "savedNight":
        return GooseFormatter.savedNight(try day("day"), start: try moment("start"), end: try moment("end"), zone: try zone(), today: try day("today"))
    case "stretchesChanged": return GooseFormatter.stretchesChanged(try i.int("count"))
    case "deleteNightButton": return GooseFormatter.deleteNightButton(try day("day"), today: try day("today"))
    case "possibleNap": return GooseFormatter.possibleNap(start: try moment("start"), end: try moment("end"), zone: try zone())
    case "deleteNapButton": return GooseFormatter.deleteNapButton(start: try moment("start"), end: try moment("end"), zone: try zone())
    case "quietOnSilent": return GooseFormatter.quietOnSilent
    case "whatVibrates": return GooseFormatter.whatVibrates
    case "hidesDoseNames": return GooseFormatter.hidesDoseNames(alerts: try i.bool("alerts"))
    case "opensWithScreenLock": return GooseFormatter.opensWithScreenLock
    case "needsScreenLock": return GooseFormatter.needsScreenLock
    case "whereDaysComeFrom": return GooseFormatter.whereDaysComeFrom
    case "strapAndItsLogs": return GooseFormatter.strapAndItsLogs
    case "savedThere": return GooseFormatter.savedThere(try i.strings("names"))
    case "notSavedThere": return GooseFormatter.notSavedThere(try i.strings("names"), store: try i.str("store"))
    case "batteryRate": return GooseFormatter.batteryRate(isMeasured: try i.bool("isMeasured"))
    case "batteryUnit": return GooseFormatter.batteryUnit
    case "strapRow": return GooseFormatter.strapRow(try i.str("state"), synced: try i.optText("synced"))
    case "wake": return GooseFormatter.wake(minutesAfterMidnight: try i.int("minutes"))
    case "trials": return GooseFormatter.trials(running: try i.int("running"), startingLater: try i.int("startingLater"))
    case "crashLogs": return GooseFormatter.crashLogs(try i.int("count"))
    case "version": return GooseFormatter.version(try i.str("name"))
    case "vitalsInRange": return GooseFormatter.vitalsInRange(try i.int("count"), of: try i.int("judged"))
    case "noWeekChange": return GooseFormatter.noWeekChange(try #require(GooseUncomparedMetric(rawValue: try i.str("metric"))))
    case "restOrSickLeftOut": return GooseFormatter.restOrSickLeftOut(try i.int("count"))
    case "restOrSickAmong": return GooseFormatter.restOrSickAmong(try i.int("count"))
    case "nights":
        return GooseFormatter.nights(scored: try i.int("scored"), average: GooseFormatter.percent(try i.dbl("average")),
                                     imported: try i.int("imported"))
    case "nightsScored": return GooseFormatter.nightsScored(try i.int("nights"), average: try i.dbl("average"))
    case "leftIn": return GooseFormatter.leftIn(try i.str("vial"))
    case "moreThanLeft":
        let leftUnit = try #require(DoseUnit(rawValue: try i.str("leftUnit")))
        return GooseFormatter.moreThanLeft(dose: try i.dbl("number"), unit: try unit(), left: try i.dbl("left"), leftUnit: leftUnit)
    case "almostGone": return GooseFormatter.almostGone(try i.strings("compounds"))
    case "onBoardAt": return GooseFormatter.onBoardAt(try moment("moment"), zone: try zone())
    case "doseAdds": return GooseFormatter.doseAdds(GooseFormatter.level(try i.dbl("number"), unit: try unit()))
    case "rangeAtBed":
        return GooseFormatter.rangeAtBed(GooseFormatter.levelRange(low: try i.dbl("low"), high: try i.dbl("high"), unit: try unit()))
    case "hasExpired": return GooseFormatter.hasExpired(try i.str("vial"))
    case "tooLittleLeft": return GooseFormatter.tooLittleLeft(try i.str("vial"))
    case "canBeUsed": return GooseFormatter.canBeUsed(try i.int("vials"))
    case "chosenFrom":
        return GooseFormatter.chosenFrom(GooseFormatter.strength(try i.dbl("number"), unit: try unit()), vials: try i.int("vials"))
    case "mixedRow":
        return GooseFormatter.mixedRow(mixed: try i.optText("mixed").map { try isoDate($0) }, doses: try i.int("doses"),
                                       useBy: try i.optText("useBy").map { try isoDate($0) }, today: try day("today"))
    case "vialListed":
        return GooseFormatter.vialListed(try i.str("compound"), mixed: try i.optText("mixed").map { try isoDate($0) }, today: try day("today"))
    case "closedOn": return GooseFormatter.closedOn(try day("day"), today: try day("today"))
    case "newVial": return GooseFormatter.newVial(try i.str("vial"), compound: try i.optText("compound"))
    case "nameTaken": return GooseFormatter.nameTaken(try i.str("vial"))
    case "leftWas": return GooseFormatter.leftWas(try i.dbl("left"), drawn: try i.dbl("drawn"), unit: try unit())
    case "leftOfFull": return GooseFormatter.leftOfFull(try i.dbl("left"), full: try i.dbl("full"), unit: try unit())
    case "typedNow": return GooseFormatter.typedNow(try i.str("vial"))
    case "notCounted": return GooseFormatter.notCounted(try i.int("doses"))
    case "tookFromButton": return GooseFormatter.tookFromButton(try i.str("vial"))
    case "useVialButton": return GooseFormatter.useVialButton(try i.str("vial"))
    case "keepVialButton": return GooseFormatter.keepVialButton(try i.str("vial"))
    case "listedUnder": return GooseFormatter.listedUnder(try day("day"), today: try day("today"))
    case "siteNext": return GooseFormatter.siteNext(try i.optText("code"))
    case "siteUsed": return GooseFormatter.siteUsed(try day("day"), today: try day("today"))
    case "tookDoses": return GooseFormatter.tookDoses(try i.int("doses"), moment: try moment("moment"), zone: try zone())
    case "savedNotice": return GooseFormatter.savedNotice(try i.str("name"))
    case "sessions": return GooseFormatter.sessions(try i.int("count"))
    case "ofNeeded": return GooseFormatter.ofNeeded(minutes: try i.dbl("minutes"))
    default: return try added(call, i)
    }
}

/// The sentences of a due card, of a notice, of Today's rows and of the goose.
private func added(_ call: String, _ i: OrgJsonObject) throws -> String? {
    func unit() throws -> DoseUnit { try #require(DoseUnit(rawValue: try i.str("unit"))) }
    func moment() throws -> Int64 { try epoch(try i.str("moment")) }
    func number(_ key: String) throws -> Double? { try i.opt(key) == nil ? nil : i.dbl(key) }
    func zone() throws -> PkZone { try #require(PkZone.identifier(try i.str("zone"))) }
    func level() throws -> GooseReadout { GooseFormatter.level(try i.dbl("number"), unit: try unit()) }

    switch call {
    case "doseRow":
        return GooseFormatter.doseRow(GooseFormatter.amount(try i.dbl("number"), unit: try unit()),
                                      route: try route(i))
    case "chooseVial": return GooseFormatter.chooseVial(for: try i.strings("compounds"), doses: try i.int("doses"))
    case "loggedDifferent": return GooseFormatter.loggedDifferent(try i.str("compound"))
    case "vialCanBeUsed": return GooseFormatter.vialCanBeUsed(try i.str("vial"))
    case "dosesThatDay":
        return GooseFormatter.dosesThatDay(taken: try i.int("taken"), skipped: try i.int("skipped"), missed: try i.int("missed"))
    case "programsNotRead": return GooseFormatter.programsNotRead(try i.int("count"))
    case "skippedDoses": return GooseFormatter.skippedDoses(try i.int("doses"))
    case "doseLogged": return GooseFormatter.doseLogged(try i.str("name"))
    case "vialsHaveLeft":
        let left = try i.doubles("left"), unit = try unit()
        return GooseFormatter.vialsHaveLeft(zip(try i.strings("vials"), left).map { GooseVialLeft(vial: $0, left: $1, unit: unit) })
    case "withUndo": return GooseFormatter.withUndo(try i.strings("changes"))
    case "efficient": return GooseFormatter.efficient(percent: try i.dbl("number"))
    case "levelNow":
        return GooseFormatter.levelNow(try level(), limitAtBed: try number("limit").map { GooseFormatter.amount($0, unit: try unit()) })
    case "levelAt": return GooseFormatter.levelAt(try level(), moment: try moment(), zone: try zone())
    case "againstLimit":
        return GooseFormatter.againstLimit(GooseFormatter.amount(try i.dbl("number"), unit: try unit()), isAbove: try i.bool("isAbove"))
    case "eaten": return GooseFormatter.eaten(kcal: try i.dbl("number"))
    case "inRange": return GooseFormatter.inRange(try i.int("count"), of: try i.int("of"))
    case "answered": return GooseFormatter.answered(try i.int("count"), of: try i.int("of"))
    case "showMore": return GooseFormatter.showMore(try i.int("count"))
    case "gooseSays":
        let first = try number("first"), second = try number("second")
        let what: GooseSays = switch try i.str("what") {
        case "honk": .honk
        case "notWorn": .notWorn
        case "runningHard": .runningHard(bpm: first, strain: second)
        case "fullOfCaffeine": .fullOfCaffeine(caffeine: first.map { GooseFormatter.level($0, unit: .mg) })
        case "asleep": .asleep(minutes: first, restingBpm: second)
        case "fed": .fed(kcal: first)
        case "breathingSlowly": .breathingSlowly(hrvMs: first)
        default: .other(recovery: first, hrvMs: second)
        }
        return GooseFormatter.gooseSays(what)
    default: return try journal(call, i)
    }
}

/// The sentences of a day in Journal and of one dose.
private func journal(_ call: String, _ i: OrgJsonObject) throws -> String? {
    func zone() throws -> PkZone { try #require(PkZone.identifier(try i.str("zone"))) }
    func moment() throws -> Int64 { try epoch(try i.str("moment")) }
    func day(_ key: String) throws -> PkLocalDate { try isoDate(try i.str(key)) }
    func number(_ key: String) throws -> Double? { try i.opt(key) == nil ? nil : i.dbl(key) }
    func words(_ key: String) throws -> String? { try i.opt(key) == nil ? nil : i.str(key) }
    func amount() throws -> GooseReadout { GooseFormatter.amount(try i.optNumber("number"), unit: DoseUnit(rawValue: try i.str("unit"))) }

    switch call {
    case "levelTitle":
        return GooseFormatter.levelTitle(try moment(), atBed: try i.bool("atBed"), zone: try zone(), compound: try words("compound"))
    case "typedDoseNotKept": return GooseFormatter.typedDoseNotKept
    case "levelTitleAt": return GooseFormatter.levelTitleAt(try moment(), zone: try zone(), compound: try words("compound"))
    case "nowAt": return GooseFormatter.nowAt(try moment(), zone: try zone())
    case "peakAt":
        return GooseFormatter.peakAt(GooseFormatter.level(try i.dbl("number"), unit: try #require(DoseUnit(rawValue: try i.str("unit")))),
                                     moment: try moment(), zone: try zone())
    case "onBoardRow":
        return GooseFormatter.onBoardRow(
            route: try words("route").flatMap(Route.init(rawValue:)), halfLifeHours: try number("halfLifeHours"),
            below: try number("limit").map { GooseFormatter.amount($0, unit: .mg) }, belowAt: try words("belowAt").map(epoch),
            lastDose: try words("lastDose").map(isoDate), zone: try zone(), today: try day("today"))
    case "takenDetail":
        return GooseFormatter.takenDetail(try moment(), route: try route(i), hasVial: try i.bool("hasVial"), hasCurve: try i.bool("hasCurve"),
                                          zone: try zone(), loggedOffsetSec: try number("loggedOffsetSec").map { Int($0) }, place: try words("place"))
    case "dueRow": return GooseFormatter.dueRow(try moment(), amount: try amount(), zone: try zone())
    case "logAgainLine": return GooseFormatter.logAgainLine(try route(i))
    case "inPlot": return GooseFormatter.inPlot(try i.int("drawn"), of: try i.int("all"))
    case "onlyInPlot": return GooseFormatter.onlyInPlot(try i.str("compound"))
    case "hasItsColour": return GooseFormatter.hasItsColour(try i.str("compound"))
    case "nextRow": return GooseFormatter.nextRow(try moment(), zone: try zone(), today: try day("today"))
    case "running": return GooseFormatter.running(try i.int("count"))
    case "inUse": return GooseFormatter.inUse(try i.int("count"))
    case "takenIn":
        return GooseFormatter.takenIn(days: try i.int("days"), taken: try i.int("taken"), due: try i.int("due"), percent: try number("percent"))
    case "halfLifeRange": return GooseFormatter.halfLifeRange(low: try i.dbl("low"), high: try i.dbl("high"))
    case "nightsCompared": return GooseFormatter.nightsCompared(needed: try i.int("needed"), without: try i.bool("without"))
    case "comparedNights": return GooseFormatter.comparedNights(with: try i.int("with"), without: try i.int("without"))
    case "feltStrength": return GooseFormatter.feltStrength(try i.int("strength"))
    case "stepOf": return GooseFormatter.stepOf(try i.int("step"), of: try i.int("of"))
    case "discardEdit": return GooseFormatter.discardEdit(try amount(), vial: try words("vial"))
    default: return try logSheet(call, i)
    }
}

/// The sentences of the Log sheet.
private func logSheet(_ call: String, _ i: OrgJsonObject) throws -> String? {
    func unit() throws -> DoseUnit { try #require(DoseUnit(rawValue: try i.str("unit"))) }
    func day(_ key: String) throws -> PkLocalDate { try isoDate(try i.str(key)) }
    func level(_ key: String) throws -> GooseReadout { GooseFormatter.level(try i.dbl(key), unit: try unit()) }
    func range() throws -> GooseReadout? {
        try i.opt("low") == nil ? nil : GooseFormatter.levelRange(low: i.dbl("low"), high: i.dbl("high"), unit: unit())
    }
    func amount(_ key: String) throws -> GooseReadout { GooseFormatter.amount(try i.optNumber(key), unit: try unit()) }

    switch call {
    case "forecastAtBed": return GooseFormatter.forecastAtBed(range: try range(), adds: try level("adds"))
    case "forecastPeak":
        return GooseFormatter.forecastPeak(try level("peak"), day: try day("day"), today: try day("today"), range: try range(), adds: try level("adds"))
    case "searchCompounds": return GooseFormatter.searchCompounds(try i.int("number"))
    case "count": return GooseFormatter.count(try i.int("number"))
    case "routeAndVial": return GooseFormatter.routeAndVial(try route(i), vial: try i.opt("vial") == nil ? nil : i.str("vial"))
    case "siteLastUsed": return GooseFormatter.siteLastUsed(try day("day"), today: try day("today"))
    case "siteSuggested": return GooseFormatter.siteSuggested(try i.opt("day") == nil ? nil : day("day"), today: try day("today"))
    case "hasTooLittle":
        return GooseFormatter.hasTooLittle(GooseFormatter.amountLeft(try i.dbl("left"), unit: try unit(), typed: DoseUnit(rawValue: try i.str("typed"))))
    case "expiredWithLeft":
        return GooseFormatter.expiredWithLeft(try day("day"), left: GooseFormatter.amountLeft(try i.dbl("left"), unit: try unit()), today: try day("today"))
    case "useBy": return GooseFormatter.useBy(try day("day"), today: try day("today"))
    case "notDrawnFrom": return GooseFormatter.notDrawnFrom(try day("day"), today: try day("today"))
    case "logsWithNoVial": return GooseFormatter.logsWithNoVial(try amount("number"))
    case "takenQuestion": return GooseFormatter.takenQuestion(try i.str("vial"))
    case "takenTogether": return GooseFormatter.takenTogether(try i.str("when"), doses: try i.int("doses"))
    case "savedLinesListed":
        return GooseFormatter.savedLines(try i.strings("lines"), listedUnder: try day("day"), today: try day("today")).joined(separator: " | ")
    case "closeWithoutLogging": return GooseFormatter.closeWithoutLogging(doses: try i.int("doses"), vials: try i.strings("vials"))
    case "discardButton": return GooseFormatter.discardButton(doses: try i.int("doses"))
    case "doseNotSaved": return GooseFormatter.doseNotSaved(try i.opt("why") == nil ? nil : i.str("why"))
    case "usualRoute": return GooseFormatter.usualRoute(try route(i))
    case "savesRecipe": return GooseFormatter.savesRecipe(try i.str("name"))
    case "noteAndMore": return GooseFormatter.noteAndMore(try i.strings("parts"))
    case "compoundRepeated":
        let typed = try unit()
        return GooseFormatter.compoundRepeated(try i.str("compound"), amounts: try i.doubles("amounts").map { GooseFormatter.amount($0, unit: typed) },
                                               total: try i.opt("total") == nil ? nil : amount("total"))
    case "fillsDue":
        return GooseFormatter.fillsDue(try amount("number"), compound: try i.str("compound"), due: try epoch(try i.str("due")), taken: try i.bool("taken"),
                                       zone: try #require(PkZone.identifier(try i.str("zone"))), today: try day("today"))
    case "severalFarAbove": return GooseFormatter.severalFarAbove(try i.int("count"))
    case "refusal":
        return GooseFormatter.refusal(try #require(DoseRefusal.Reason(rawValue: try i.str("reason"))), vial: try i.opt("vial") == nil ? nil : i.str("vial"),
                                      mixed: try i.opt("day") == nil ? nil : day("day"))
    case "tooLittleForAll": return GooseFormatter.tooLittleForAll(try i.str("vial"))
    case "compoundGone": return GooseFormatter.compoundGone()
    default: return try question(call, i)
    }
}

/// The calls under "What cannot be undone".
private func question(_ call: String, _ i: OrgJsonObject) throws -> String {
    func day(_ key: String) throws -> PkLocalDate { try isoDate(try i.str(key)) }
    func zone() throws -> PkZone { try #require(PkZone.identifier(try i.str("zone"))) }

    switch call {
    case "deleteProgramQuestion": return GooseFormatter.deleteProgramQuestion(try i.str("compound"))
    case "deleteProgramWarning": return GooseFormatter.deleteProgramWarning(doses: try i.int("doses"))
    case "deletePresetQuestion":
        let amount = GooseFormatter.amount(try i.optNumber("number"), unit: DoseUnit(rawValue: try i.str("unit")))
        return GooseFormatter.deletePresetQuestion(amount, compound: try i.str("compound"))
    case "rawRecordingGoesOn": return GooseFormatter.rawRecordingGoesOn()
    case "tellStrapQuestion": return GooseFormatter.tellStrapQuestion()
    case "tellStrap": return GooseFormatter.tellStrap()
    case "tellStrapCost": return GooseFormatter.tellStrapCost(on: try i.bool("on"))
    case "tellStrapNow": return GooseFormatter.tellStrapNow(on: try i.bool("on"))
    case "tellStrapNotOffered": return GooseFormatter.tellStrapNotOffered()
    case "tellStrapButton": return GooseFormatter.tellStrapButton(on: try i.bool("on"))
    case "forgetStrapQuestion": return GooseFormatter.forgetStrapQuestion(try i.str("name"))
    case "removeSourceQuestion": return GooseFormatter.removeSourceQuestion(try i.str("name"))
    case "removeSourceWarning": return GooseFormatter.removeSourceWarning(nights: try i.int("nights"), sessions: try i.int("sessions"))
    case "removeSourceButton": return GooseFormatter.removeSourceButton(nights: try i.int("nights"), sessions: try i.int("sessions"))
    case "restoreQuestion": return GooseFormatter.restoreQuestion(try day("day"), today: try day("today"))
    case "restoreWarning": return GooseFormatter.restoreWarning(doses: try i.int("doses"), nights: try i.int("nights"))
    default: throw FixtureError("no function for \(call)")
    }
}

private func draw(_ i: OrgJsonObject) throws -> GooseDraw {
    let units = try i.optNumber("units"), milliliters = try i.optNumber("milliliters"), vial = try i.optText("vial")
    let strength = try i.optNumber("strength")
    if i.opt("strengthUnit") == nil {
        return GooseFormatter.draw(units: units, milliliters: milliliters, vial: vial, strength: strength)
    }
    let strengthUnit = try #require(DoseUnit(rawValue: try i.str("strengthUnit")))
    return GooseFormatter.draw(units: units, milliliters: milliliters, vial: vial, strength: strength, strengthUnit: strengthUnit)
}

private func howOften(_ i: OrgJsonObject) throws -> GooseHowOften {
    if i.opt("weekdays") != nil { return .weekdays(Set(try i.arr("weekdays").map { try $0.int() })) }
    if i.opt("on") == nil { return .interval(hours: try i.optNumber("hours")) }
    return .cycle(on: try i.int("on"), off: try i.int("off"), day: try i.opt("day") == nil ? nil : i.int("day"))
}

/// `nil` when the row sets no dose.
private func plannedDose(_ i: OrgJsonObject) throws -> GooseReadout? {
    guard let number = try i.optNumber("dose") else { return nil }
    return GooseFormatter.amount(number, unit: try i.optText("doseUnit").flatMap { DoseUnit(rawValue: $0) })
}

/// A site, a draw or an expired vial that the row leaves out is one the user left out.
private func savedDose(_ i: OrgJsonObject) throws -> GooseSavedDose {
    let unit = try i.optText("unit").flatMap { DoseUnit(rawValue: $0) }
    return GooseSavedDose(amount: GooseFormatter.amount(try i.optNumber("number"), unit: unit), compound: try i.str("compound"),
                          route: try #require(Route(rawValue: try i.str("route"))),
                          site: try i.optText("site"),
                          draw: try i.opt("draw") == nil ? nil : draw(i.obj("draw")),
                          vialExpired: i.opt("vialExpired") != nil)
}

private func missing(_ i: OrgJsonObject) throws -> GooseMissing {
    switch try i.str("reason") {
    case "notWorn": .notWorn
    case "noSleep": .noSleep
    case "settling": .settling
    case "tooFewNights": .tooFewNights(have: try i.int("have"), need: try i.int("need"))
    case "tooFewDays": .tooFewDays(have: try i.int("have"), need: try i.int("need"))
    case "starts": .starts(dateTime: GooseFormatter.dateTime(try epoch(try i.str("moment")), zone: try #require(PkZone.identifier(try i.str("zone"))),
                                                             today: try isoDate(try i.str("today"))))
    case "nothingDue": .nothingDue
    case "noNights": .noNights
    case "notEnoughHeartRate": .notEnoughHeartRate
    case "tooFewCleanBeats": .tooFewCleanBeats
    case "watchOnly": .watchOnly
    case "notLogged": .notLogged
    case "notRecorded": .notRecorded
    case "notMeasured": .notMeasured
    case "tooFewDoseNights": .tooFewDoseNights(have: try i.int("have"), need: try i.int("need"))
    case "notLoaded": .notLoaded
    case "noStrap": .noStrap
    case "noCurve": .noCurve
    case "notKnown": .notKnown
    default: throw FixtureError("unknown reason")
    }
}

/// A moment that the row leaves out is one that nobody knows.
private func strapAlarm(_ i: OrgJsonObject) throws -> GooseStrapAlarm {
    func moment(_ key: String) throws -> Int64? { try i.opt(key) == nil ? nil : epoch(i.str(key)) }
    func sec() throws -> Int64 { try #require(try moment("sec")) }
    let state: GooseStrapAlarm.State
    switch try i.str("state") {
    case "off": state = .off
    case "working": state = .working
    case "set": state = .set(sec: try sec())
    case "strapAway": state = .strapAway(holds: try moment("sec"))
    case "needsPermission": state = .needsPermission
    case "clockQuestion": state = .clockQuestion(strapSec: try #require(try moment("strapClock")), phoneSec: try #require(try moment("phoneClock")))
    case "maybeStillOnStrap": state = .maybeStillOnStrap(sec: try sec())
    case "clearQuestion": state = .clearQuestion(sec: try sec())
    case "leftOnStrap": state = .leftOnStrap(sec: try sec())
    case "forAnotherStrap": state = .forAnotherStrap
    case "forNoStrapYet": state = .forNoStrapYet
    case "notKnown": state = .notKnown
    case "notConfirmed":
        switch try i.str("doubt") {
        case "strapHolds": state = .notConfirmed(.strapHolds(sec: try sec()))
        case "anotherAlarm": state = .notConfirmed(.anotherAlarm(sec: try moment("sec")))
        case "strapHoldsNothing": state = .notConfirmed(.strapHoldsNothing)
        case "refused": state = .notConfirmed(.refused)
        case "acceptedWithoutTime": state = .notConfirmed(.acceptedWithoutTime)
        case "answerNotReadable": state = .notConfirmed(.answerNotReadable)
        case "noAnswer": state = .notConfirmed(.noAnswer)
        case "clockNotRead": state = .notConfirmed(.clockNotRead)
        case "clockNotSet": state = .notConfirmed(.clockNotSet)
        default: throw FixtureError("unknown doubt")
        }
    default: throw FixtureError("unknown state")
    }
    return GooseStrapAlarm(state: state, alarmSec: try moment("alarm"), mayRingSec: try moment("mayRing"), sentAtSec: try moment("sentAt"),
                           isReachable: i.opt("isReachable") != nil, isTriedAgain: i.opt("isTriedAgain") != nil,
                           isOneWithoutStrap: i.opt("isOneWithoutStrap") != nil)
}

/// A count that the row leaves out is one that nobody gave.
private func needs(_ i: OrgJsonObject) throws -> GooseNeeds {
    func count(_ key: String) throws -> Int? { try i.opt(key) == nil ? nil : i.int(key) }
    switch try i.str("what") {
    case "hrvOfANight": return .hrvOfANight(minutes: try count("minutes"))
    case "restingHeartRate": return .restingHeartRate(minutes: try count("minutes"))
    case "recovery": return .recovery(has: try i.bool("has"), hasRestingHeartRate: try i.bool("hasRestingHeartRate"))
    case "average": return .average(percent: try count("percent"), of: try #require(GooseNeeds.Span(rawValue: try i.str("of"))))
    case "day": return .day(hours: try count("hours"), isToday: try i.bool("isToday"))
    default: throw FixtureError("unknown figure")
    }
}

/// `2026-12-22T21:07:00+08:00` or `2026-12-19T17:00+08:00` as seconds since 1970, matching Kotlin `OffsetDateTime.parse`.
private func epoch(_ iso: String) throws -> Int64 {
    let normalized = iso.replacingOccurrences(
        of: #"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2})(Z|[+-]\d{2}:\d{2})$"#,
        with: "$1:00$2",
        options: .regularExpression
    )
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = normalized.contains(".")
        ? [.withInternetDateTime, .withFractionalSeconds]
        : [.withInternetDateTime]
    guard let date = formatter.date(from: normalized) else { throw FixtureError("bad moment \(iso)") }
    return Int64(date.timeIntervalSince1970)
}

private extension OrgJsonObject {
    /// Matches Kotlin `Row.optStr`: returns `nil` when `key` is either omitted or JSON `null`.
    func optText(_ key: String) throws -> String? { try opt(key)?.optionalString() }
    /// Matches Kotlin `Row.optDbl`: returns `nil` when `key` is either omitted or JSON `null`.
    func optNumber(_ key: String) throws -> Double? { try opt(key)?.optionalDouble() }
}

@Test func fixtureReaderAcceptsOmittedSyncedAndMinuteOnlyTimestamps() throws {
    let omitted = try OrgJson.parseObject(#"{"state":"No strap paired"}"#)
    let explicitNull = try OrgJson.parseObject(#"{"state":"No strap paired","synced":null}"#)
    #expect(try show("strapRow", omitted).text == "No strap paired")
    #expect(try show("strapRow", explicitNull).text == "No strap paired")
    #expect(try epoch("2026-12-19T17:00+08:00") == epoch("2026-12-19T17:00:00+08:00"))
}

@Test func staleLinkCannotShowReadyAndChargingHasNoEstimatedTail() throws {
    let at = try GooseInstant(validatingEpochSeconds: 1_700_000_000)
    var signals = StrapLinkSignals(owner: .init(source: "strap", generation: 2),
                                   observed: .init(source: "strap", generation: 1), at: at)
    signals.connected = true
    signals.encryptedBond = true
    signals.handshakeComplete = true
    signals.subscriptionsReady = true
    #expect(StrapOperationalTruth.project(signals, now: at).state == .disconnected)
    let samples = [(ts: 300, soc: 92.0), (ts: 100, soc: 30.0), (ts: 200, soc: 95.0)]
    let line = try #require(BatteryEstimator.timeline(samples: samples, ratedHours: 108, now: 360, isCharging: false))
    #expect(line.last.soc == 92)
    #expect(line.trough?.ts == 100)
    #expect(line.peak?.ts == 200)
    #expect(line.estimatedTail.first?.ts == 360)
    let charging = BatteryEstimator.timeline(samples: samples, ratedHours: 108, now: 360, isCharging: true)
    #expect(charging?.estimatedTail.isEmpty == true)
}

@Test func replayReceiptPreservesOriginalBoundariesAndNeverAdvancesTrim() async throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let store = try await WhoopStore.inMemory()
    let archive = RawHistoryArchive(directory: directory)
    let owner = UUID()
    let now = 1_700_000_000
    func keep(_ frames: [[UInt8]], sequence: Int) async throws -> HistoryBlockReceipt {
        let block = HistoryBlock(frames, family: .whoop5, clock: .unread(at: now),
                                 oldestUnix: nil, newestUnix: nil, nowUnix: now)
        return try await block.keep(in: store, archive: archive, deviceId: "fixture",
                                    family: .whoop5, generation: 3, attempt: owner, sequence: sequence)
    }
    let one = try await keep([[1, 2], [3]], sequence: 1)
    let two = try await keep([[1], [2, 3]], sequence: 2)
    #expect(one.source == "fixture")
    #expect(one.generation == 3)
    #expect(one.attempt == owner)
    #expect(one.frameCount == 2)
    #expect(one.digest != two.digest)
    #expect(two.revision == one.revision + 1)
    let trim = try await store.cursor(WhoopStore.strapTrimCursor)
    #expect(trim == nil)
}
