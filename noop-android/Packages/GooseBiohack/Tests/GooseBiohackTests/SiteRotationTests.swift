import Testing
@testable import GooseBiohack

// A site rests from every needle, whatever was in it (K100), and its days are 04:00 days on the clock where each dose was taken.

private let clockThere = PkZone.fixed(offsetSec: 10 * 3_600)
private let today = PkLocalDate(iso: "2026-03-09")!

/// A time on the wall clock at +10:00, `daysAgo` days before 9 March 2026.
private func at(_ hour: Int64, _ minute: Int64 = 0, daysAgo: Int64 = 0) -> Int64 {
    today.plusDays(-daysAgo).atStartOfDay(clockThere) + hour * 3_600 + minute * 60
}

private func injection(_ id: String, _ compound: String, _ site: InjectionSite?, at sec: Int64, route: Route = .subcutaneous,
                       offset: Int = 36_000) throws -> DoseEvent {
    try DoseEvent(id, compound, compound, 0.25, sec, 4, doseAmount: 0.25, doseUnit: .mg, route: route, utcOffsetSeconds: offset, injectionSite: site)
}

@Test func anotherCompoundsInjectionCountsForTheNextSite() async throws {
    let now = at(8)
    let store = try SqliteBiohackStore(path: nil, zone: clockThere, clock: { now })
    // SUPPLY-037. Upper left was used last evening, by the one compound. The other was never injected.
    try await store.logDose(try injection("d", "tirzepatide_sc", .abdomenUL, at: at(21, daysAgo: 1)))
    // By a schedule that is due now, the way both phones ask.
    try await store.upsertSchedule(try DoseSchedule(
        id: "s", compoundId: "bpc_157", startEpochSec: at(8, daysAgo: 1),
        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(0.25, .mg), intervalHours: 24, durationDays: 28)], route: .subcutaneous))
    let due = try #require(try await DoseDueSlots.resolve(store: store, nowSec: now, zone: clockThere).due.first)
    #expect(due.compoundId == "bpc_157" && due.recommendedSite == .abdomenUR)

    // And by the picker, which says when that site was used and how long is left to rest (SUPPLY-038).
    let picker = InjectionSiteRotationAdvisor.rotationStatus(route: .subcutaneous, uses: try await store.siteUses(nowEpochSec: now), nowEpochSec: now)
    #expect(picker.lastUsedSite == .abdomenUL && picker.recommendedSite == .abdomenUR)
    #expect((picker.daysSinceBySite["ABDOMEN_UL"] ?? nil) == 1 && picker.cooldownDays == 7)
}

@Test func theDaysOfASiteAreDaysAndNotHours() throws {
    func daysAgo(_ taken: Int64, now: Int64, offset: Int = 36_000) throws -> Int? {
        let status = InjectionSiteRotationAdvisor.rotationStatus(
            route: .subcutaneous, history: [try injection("d", "bpc_157", .abdomenUL, at: taken, offset: offset)], nowEpochSec: now, zone: clockThere)
        return status.daysSinceBySite["ABDOMEN_UL"] ?? nil
    }
    // Last evening is a day ago in the morning, eleven hours later, and all day.
    #expect(try daysAgo(at(21, daysAgo: 1), now: at(8)) == 1)
    #expect(try daysAgo(at(21, daysAgo: 1), now: at(23, 59)) == 1)
    // The night belongs to the day before it, on both sides.
    #expect(try daysAgo(at(2), now: at(8)) == 1)
    #expect(try daysAgo(at(21, daysAgo: 1), now: at(3)) == 0)
    #expect(try daysAgo(at(5), now: at(23)) == 0)
    // A week is seven days, also when the hour has not come round yet.
    #expect(try daysAgo(at(21, daysAgo: 7), now: at(8)) == 7)
    // The clock is the one where the dose was taken. 05:00 here was 03:00 in Perth, in the night that belongs to the day before.
    #expect(try daysAgo(at(5), now: at(8), offset: 8 * 3_600) == 1)
    // 02:00 here was 06:00 in Honolulu, and at 08:00 here that day is still going on there.
    #expect(try daysAgo(at(2), now: at(8), offset: -10 * 3_600) == 0)
}

@Test func onlyANeedleUsesASite() throws {
    let now = at(8)
    func state(_ doses: [DoseEvent]) -> InjectionSiteHistoryState {
        InjectionSiteRotationAdvisor.rotationStatus(route: .subcutaneous, history: doses, nowEpochSec: now, zone: clockThere).historyState
    }
    #expect(state([try injection("a", "caffeine", nil, at: at(7), route: .oral)]) == .none)
    #expect(state([try injection("a", "nicotine", .oral, at: at(7), route: .buccal)]) == .none)
    #expect(state([try injection("a", "bpc_157", nil, at: at(7)), try injection("b", "tirzepatide_sc", nil, at: at(7, daysAgo: 3))])
        == .unsitedRecent(count: 2))
    #expect(state([try injection("a", "bpc_157", nil, at: at(7, daysAgo: 200))]) == .none)
    #expect(state([try injection("a", "bpc_157", .leftQuad, at: at(7, daysAgo: 200))]) == .known)
    #expect(state([try injection("a", "bpc_157", .leftQuad, at: now + 1)]) == .none)
}
