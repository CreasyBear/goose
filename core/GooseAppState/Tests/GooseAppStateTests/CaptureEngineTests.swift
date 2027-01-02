import Foundation
import GooseAppState
import GooseBiohack
import StrandCore
import Testing

@Suite struct CaptureEngineTests {
    private let day = CivilDate(iso: "2026-01-16")!
    private let caffeine = CaptureTemplate.dose(.init(compoundId: "caffeine", amount: .milligrams(Milligrams(200)!)))
    private let magnesium = CaptureTemplate.dose(.init(compoundId: "magnesium_glycinate", amount: .milligrams(Milligrams(400)!)))
    private let oats = CaptureTemplate.meal(.init(name: "oats", grams: 80))
    private let eggs = CaptureTemplate.meal(.init(name: "eggs", count: 2))

    private func at(_ minutes: Int, days: Int = 0, offset: Int = 60) -> CaptureInstant {
        CaptureInstant(utcSeconds: day.utcMidnightEpochSeconds + days * 86_400 + (minutes - offset) * 60, tzOffsetMinutes: offset)!
    }

    @Test func parsedUnitsAndWallTimes() {
        let now = at(10 * 60)
        let dose: (String, CanonicalDoseAmount) -> CaptureDose = { CaptureDose(compoundId: $0, amount: $1) }
        #expect(SmartCaptureParser.parse("200mg caff 7:15", now: now) == .dose(dose("caffeine", .milligrams(Milligrams(200)!)), at: at(435)))
        #expect(SmartCaptureParser.parse("5g creatine", now: now) == .dose(dose("creatine_monohydrate", .milligrams(Milligrams(5_000)!)), at: now))
        #expect(SmartCaptureParser.parse("mag glycinate 400mg -30m", now: now) == .dose(dose("magnesium_glycinate", .milligrams(Milligrams(400)!)), at: at(570)))
        #expect(SmartCaptureParser.parse("espresso 65mg yesterday 14:00", now: now) == .dose(dose("caffeine", .milligrams(Milligrams(65)!)), at: at(840, days: -1)))
        #expect(SmartCaptureParser.parse("2000 IU vit d now", now: now) == .dose(dose("vitamin_d3", .internationalUnits(InternationalUnits(2_000)!)), at: now))
        #expect(SmartCaptureParser.parse("1000µg caffeine 7:15am", now: now) == .dose(dose("caffeine", .milligrams(Milligrams(1)!)), at: at(435)))
        #expect(SmartCaptureParser.parse("2 eggs + sourdough 8:30", now: now) == .meal([.init(name: "eggs", count: 2), .init(name: "sourdough")], at: at(510)))
        #expect(SmartCaptureParser.parse("oats 80g 7:45", now: now) == .meal([.init(name: "oats", grams: 80)], at: at(465)))
        #expect(SmartCaptureParser.parse("oats 80 g 2:30pm", now: now) == .meal([.init(name: "oats", grams: 80)], at: at(870)))
        #expect(SmartCaptureParser.parse("oats -15m", now: now) == .meal([.init(name: "oats")], at: at(585)))
        let rolled = SmartCaptureParser.parse("5g creatine -1h", now: at(270))
        #expect(rolled == .dose(dose("creatine_monohydrate", .milligrams(Milligrams(5_000)!)), at: at(210)))
        #expect(rolled.logicalDay?.civilDate == day.addingDays(-1))
    }

    @Test(arguments: ["-5g creatine", "0mg caff", "inf mg caffeine", "NaNmg caff", "1e300g creatine 26:00",
                      "1e309g creatine", "1e308g creatine", "5 grains creatine", "creatine 5", "5ml creatine",
                      "2000 mg vit d", "2mg unknown compound", "5g unknown", "oats 80oz", "oats -80g",
                      "caff + 5g creatine", "5g creatine yesterday", "oats 0:15am", "oats 7:99", "oats -99999999999999999999h",
                      "oats\neggs", "2 eggs +"])
    func unsafeLinesNeedDisambiguation(_ line: String) {
        if case .needsDisambiguation = SmartCaptureParser.parse(line, now: at(600)) { return }
        Issue.record("Unexpectedly accepted \(line)")
    }

    @Test func warmedParserLatency() {
        let lines = ["200mg caff 7:15", "5g creatine", "mag glycinate 400mg -30m", "espresso 65mg yesterday 14:00",
                     "2000 IU vit d", "2 eggs + sourdough 8:30", "oats 80g 7:45", "5 grains creatine"]
        let now = at(600)
        for line in lines {
            let expected = SmartCaptureParser.parse(line, now: now)
            let start = ContinuousClock.now
            var matches = 0
            for _ in 0..<500 where SmartCaptureParser.parse(line, now: now) == expected { matches += 1 }
            let elapsed = start.duration(to: .now).components
            let perParseMs = (Double(elapsed.seconds) * 1_000 + Double(elapsed.attoseconds) / 1e15) / 500
            print("capture parser \(line): \(perParseMs) ms/op")
            #expect(matches == 500)
            #expect(perParseMs < 1)
        }
    }

    @Test func circadianRanksStacksAndUsesFrequencyRecency() {
        let morning = CaptureStack(id: "am", name: "Morning stack", items: [caffeine, oats])
        let evening = CaptureStack(id: "pm", name: "Evening stack", items: [magnesium, eggs])
        let history = [CaptureEvent(item: caffeine, at: at(455, days: -1)), .init(item: caffeine, at: at(450, days: -2)),
                       .init(item: oats, at: at(450, days: -10)), .init(item: magnesium, at: at(1_290, days: -1)),
                       .init(item: magnesium, at: at(1_280, days: -2)), .init(item: eggs, at: at(1_295, days: -1))]
        let target = LogicalDay(civilDate: day)
        let am = CaptureRanker.rank(history: history, targetDay: target, hourOfDay: 7.5, stacks: [evening, morning], limit: 2)
        let pm = CaptureRanker.rank(history: history, targetDay: target, hourOfDay: 21.5, stacks: [morning, evening], limit: 2)
        #expect(am.recents.map(\.item) == [caffeine, oats])
        #expect(pm.recents.map(\.item) == [magnesium, eggs])
        #expect(am.stacks.map(\.stack) == [morning, evening])
        #expect(pm.stacks.map(\.stack) == [evening, morning])
        #expect(morning.expanded(at: at(450)).map(\.item) == [caffeine, oats])
        #expect(morning.expanded(at: at(450)).allSatisfy { $0.at == at(450) })
        #expect(CaptureRanker.hourAffinity(currentHour: 0.25, loggedHour: 23.75) > 0.7)
        let equalHours = [CaptureEvent(item: caffeine, at: at(450, days: -15)), .init(item: magnesium, at: at(450, days: -1))]
        #expect(CaptureRanker.rank(history: equalHours, targetDay: target, hourOfDay: 7.5, limit: 1).recents.first?.item == magnesium)
        #expect(CaptureRanker.rank(history: equalHours + [equalHours[0], equalHours[0]], targetDay: target,
                                  hourOfDay: 7.5, limit: 1).recents.first?.item == caffeine)
    }

    @Test func copyUsesAdjacentSlotsAndLogicalDay() {
        let morning = CaptureEvent(item: caffeine, at: at(449, days: -1))
        let duplicate = CaptureEvent(item: caffeine, at: at(451))
        let secondDose = CaptureEvent(item: caffeine, at: at(630, days: -1))
        let previousNight = CaptureEvent(item: magnesium, at: at(120))
        let meal = CaptureEvent(item: oats, at: at(452, days: -1))
        let repeatMeal = CaptureEvent(item: oats, at: at(472, days: -1))
        #expect(CaptureRanker.copyYesterday(history: [repeatMeal, previousNight, secondDose, duplicate, meal, morning],
                                           targetDay: LogicalDay(civilDate: day)) == [meal, secondDose, previousNight])
    }

    @Test func untappedDefaultNoIsAControlDayButUnconfiguredIsUnanswered() {
        let habit = DefaultNoJournalResolver.Habit(question: "Alcohol?", defaultNo: true)
        let other = DefaultNoJournalResolver.Habit(question: "Fever?", defaultNo: false)
        let defaultAnswer = DefaultNoJournalResolver.resolve(habit, explicitAnswer: nil)
        #expect(defaultAnswer.answer == .no && defaultAnswer.isDefault && defaultAnswer.recordRef == nil)
        #expect(DefaultNoJournalResolver.resolve(other, explicitAnswer: nil).answer == .unanswered)
        #expect(!DefaultNoJournalResolver.resolve(habit, explicitAnswer: false).isDefault)
        let ref = RecordRef(kind: "journal", ownerId: "noop-journal", recordId: "fixture", timestamp: 123)
        let tapped = DefaultNoJournalResolver.resolve(habit, explicitAnswer: true, recordRef: ref)
        #expect(tapped.answer == .yes && !tapped.isDefault && tapped.recordRef == ref)
    }
}
