import Foundation
import Testing
@testable import GooseAppState
import GooseBiohack
import StrandCore
import WhoopStore

// Which nights are with a compound, without it or a gap has one answer, and the three always add up to the window.

/// A strap's store where "sick" was answered yes on some days and Rest mode was on for a stretch.
struct RestAndSickDays {
    let reader: StoreReader
    private let store: WhoopStore, key: String

    init(sick: [String], rest: ClosedRange<String>) async throws {
        store = try await WhoopStore.inMemory()
        reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let owner = try #require(SleepOverrideDevice("my-whoop"))
        key = owner.prefix(.restMode) + rest.lowerBound
        let window = SleepOverrideDevice.RestWindow(deviceToken: owner.token, startDay: rest.lowerBound, endDay: rest.upperBound)
        try store.setThrowing(key, value: String(decoding: JSONEncoder().encode(window), as: UTF8.self))
        _ = try await store.upsertJournal(sick.map { JournalEntry(day: $0, question: "Feeling sick?", answeredYes: true, notes: nil) },
                                          deviceId: JournalRead.nativeSource)
    }

    /// The record of Rest mode is damaged, so nobody can say which days count.
    func damage() throws { try store.setThrowing(key, value: "{") }
}

@Test func aNightWithoutTheStrapIsAGapWhetherADoseCameBeforeItOrNot() {
    let end = PkLocalDate(iso: "2026-03-08")!, window = DoseNights.window(endingOn: end, days: 5)
    #expect(window.map(\.description) == ["2026-03-04", "2026-03-05", "2026-03-06", "2026-03-07", "2026-03-08"])
    // Taken on 3, 5 and 8 March. The strap was off for the nights that ended on 6 and 7 March. The night after the 8th is to come.
    let doses = ["2026-03-03", "2026-03-05", "2026-03-08"].compactMap(PkLocalDate.init(iso:))
    let off = ["2026-03-06", "2026-03-07"]
    let taken = DoseNights.taken(doseDays: doses, window: window) { !off.contains($0.description) }
    #expect(taken == [true, false, nil, nil, false])

    // The night of 5 March has a resting heart rate and no HRV, so for HRV it is a gap as well.
    let input = DoseDetailInputs(compoundId: "ashwagandha", startDayIso: "2026-03-04", doseTaken: taken, outcomes: [
        .init(key: "hrv", polarity: .higherIsFavorable, values: [70, nil, nil, nil, 74]),
        .init(key: "rhr", polarity: .lowerIsFavorable, values: [55, 56, nil, nil, 54]),
    ])
    #expect(input.nightCounts.map { [$0.with, $0.without, $0.gaps, $0.leftOut] } == [[1, 1, 3, 0], [1, 2, 2, 0]])

    // The nights themselves, for a page to draw. The 5th has no HRV and says nothing of one.
    let nights = input.nights
    #expect(nights.map(\.dayIso) == window.map(\.description) && nights.map(\.kind) == [.with, .without, .gap, .gap, .without])
    #expect(nights.map(\.values) == [["hrv": 70, "rhr": 55], ["rhr": 56], [:], [:], ["hrv": 74, "rhr": 54]])
}

@Test func aNightOfARestOrSickDayIsAGapAndThePageCanSayWhy() async throws {
    let days = try await RestAndSickDays(sick: ["2026-10-02"], rest: "2026-10-04"..."2026-10-05")
    let window = DoseNights.window(endingOn: PkLocalDate(iso: "2026-10-10")!, days: 10)
    // The strap was off for the night of the 8th. The HRV is 60 on every night but the three of a sick or rest day.
    let away = ["2026-10-02", "2026-10-04", "2026-10-05"]
    let hrv: [Double?] = window.map { $0.description == "2026-10-08" ? nil : away.contains($0.description) ? 10.0 : 60 }
    // Taken on 1, 2 and 6 October, so the nights of the 2nd, the 3rd and the 7th answer a dose.
    let doses = ["2026-10-01", "2026-10-02", "2026-10-06"].compactMap(PkLocalDate.init(iso:))
    var input = DoseDetailInputs(compoundId: "ashwagandha", startDayIso: "2026-10-01",
                                 doseTaken: DoseNights.taken(doseDays: doses, window: window) { $0.description != "2026-10-08" },
                                 outcomes: [.init(key: "hrv", polarity: .higherIsFavorable, values: hrv)])
    await input.askDaysLeftOut(reader: days.reader)
    let count = try #require(input.nightCounts.first)
    #expect([count.with, count.without, count.gaps, count.leftOut] == [2, 4, 4, 3] as [Int])
    #expect(count.with + count.without + count.gaps == window.count)
    // The list says the same, night by night. The 2nd came after a dose and was a sick day, so it is on no side and has no value.
    let kinds: [DoseNights.Night.Kind] = [.without, .leftOut, .with, .leftOut, .leftOut, .without, .with, .gap, .without, .without]
    #expect(input.nights.map(\.kind) == kinds && input.nights[1].values.isEmpty)
    let tab = try #require(try DoseDetailSnapshot.build(input).tabs.first)
    #expect([tab.meanWith, tab.meanWithout, tab.meanDiff] == [60, 60, 0])

    // Not read is not "none": there is no number, and it says so.
    try days.damage()
    await input.askDaysLeftOut(reader: days.reader)
    let unread = try DoseDetailSnapshot.build(input)
    #expect(input.nights.isEmpty)
    #expect(input.daysLeftOutUnread && input.nightCounts.isEmpty && unread.tabs.isEmpty && unread.kde == nil && unread.impact.isEmpty)
}

@Test func aHabitIsNotBlamedForASickNight() async throws {
    let days = try await RestAndSickDays(sick: ["2026-10-02"], rest: "2026-10-04"..."2026-10-05")
    // A habit on every other day for ten weeks. Only the three nights of a sick or rest day differ, two of them after a yes.
    let start = PkLocalDate(iso: "2026-08-01")!, away = ["2026-10-02", "2026-10-04", "2026-10-05"]
    let hrv: [Double?] = (0..<70).map { away.contains(start.plusDays(Int64($0)).description) ? 10.0 : 60 }
    var input = DoseDetailInputs(compoundId: "caffeine", startDayIso: start.description, doseTaken: hrv.map { _ in nil },
                                 outcomes: [.init(key: "hrv", polarity: .higherIsFavorable, values: hrv)],
                                 behaviours: [.init(canonical: "late meal", answers: (0..<70).map { $0 % 2 == 0 })], bootstrapIterations: 200)
    let every = try #require(try DoseDetailSnapshot.build(input).impact.first)
    #expect(every.ranked && every.effectDelta != 0 && every.leftOut == 0)
    await input.askDaysLeftOut(reader: days.reader)
    let asked = try #require(try DoseDetailSnapshot.build(input).impact.first)
    #expect(asked.ranked && asked.effectDelta == 0 && asked.leftOut == 3)
    #expect(asked.nYes + asked.nNo < every.nYes + every.nNo)
}
