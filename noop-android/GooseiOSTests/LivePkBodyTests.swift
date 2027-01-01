import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import Testing
import WhoopStore
@testable import GooseiOS

/// The one PK truth on the iPhone's live path (PK parity spec §1.1): the wearer's own weight and sex reach every curve
/// the bundle draws, and only the ethanol model reads them.
///
/// The worked case is the spec's: two 14 g drinks, three hours and ninety minutes before a 22:00 bedtime. A 92 kg man
/// peaks at 0.0290 g/dL where the standard 75 kg "unspecified" body peaks at 0.0407 — the expected values are derived
/// here from the engine's own ethanol model, never pinned as bare numbers.
struct LivePkBodyTests {
    private static let bedtime: Int64 = 1_773_007_200 // 2026-03-08 22:00 UTC
    private static let now: Int64 = bedtime - 3_600
    private static let drinkGrams = 14.0

    private static var doses: [GooseDoseRecord] {
        [GooseDoseRecord(id: "caf-1", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: bedtime - 8 * 3_600),
         GooseDoseRecord(id: "eth-1", compoundId: "ethanol", amount: drinkGrams, unit: .g, takenAtEpochSec: bedtime - 3 * 3_600),
         GooseDoseRecord(id: "eth-2", compoundId: "ethanol", amount: drinkGrams, unit: .g, takenAtEpochSec: bedtime - 90 * 60)]
    }

    private static func reads(weighInKg: Double? = nil, dayWeightKg: Double? = nil, profileWeightKg: Double? = nil,
                              sex: String? = nil) -> GooseLiveInputs.Reads {
        var r = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: Double(now)), timeZone: .gmt, doses: doses,
                                      schedules: [], food: [], metrics: [])
        r.weighInKg = weighInKg
        r.dayWeightKg = dayWeightKg
        r.profileWeightKg = profileWeightKg
        r.profileSex = sex
        r.plannedBedtimeEpochSec = bedtime
        return r
    }

    /// The resolver's order and its two independent fallbacks, as Android resolves them.
    @Test func theBodyIsTheNewestMeasuredWeightAndTheStoredSexOrTheStandardBody() {
        typealias Live = GooseLiveInputs
        #expect(Live.bodyContext(weighInKg: 92, dayWeightKg: 80, profileWeightKg: 70, sex: "male")
                == PkBodyContext.resolved(weightKg: 92, sex: "male"))
        // The day series is used only where there is no weigh-in, the profile weight only where there is neither.
        #expect(Live.bodyContext(weighInKg: nil, dayWeightKg: 80, profileWeightKg: 70, sex: "female").weightKg == 80)
        #expect(Live.bodyContext(weighInKg: nil, dayWeightKg: nil, profileWeightKg: 70, sex: nil).weightKg == 70)
        // A weight that is not finite and above 0 is skipped, so the resolver's throwing path is never reached.
        #expect(Live.bodyContext(weighInKg: 0, dayWeightKg: -4, profileWeightKg: .nan, sex: "male").weightKg == 75)
        // Nothing stored at all is exactly the body every iPhone screen used before this lane.
        #expect(Live.bodyContext(weighInKg: nil, dayWeightKg: nil, profileWeightKg: nil, sex: nil) == .standard)
        #expect(Live.bodyContext(weighInKg: nil, dayWeightKg: nil, profileWeightKg: nil, sex: "   ").sex == "unspecified")
        #expect(Live.bodyContext(weighInKg: nil, dayWeightKg: nil, profileWeightKg: nil, sex: "female").sex == "female")
    }

    /// The live inputs carry the body to every input set that models a dose.
    @Test func theLiveInputsCarryTheWearersBody() {
        let heavy = GooseLiveInputs.make(Self.reads(weighInKg: 92, sex: "male"))
        let expected = PkBodyContext.resolved(weightKg: 92, sex: "male")
        #expect(heavy.today.bodyContext == expected)
        #expect(heavy.substances.bodyContext == expected)
        #expect(heavy.foodDay.bodyContext == expected)
        let empty = GooseLiveInputs.make(Self.reads())
        #expect(empty.today.bodyContext == .standard && empty.substances.bodyContext == .standard)
        #expect(empty.foodDay.bodyContext == .standard)
    }

    /// Two 14 g drinks through the live snapshot: the alcohol curve is the wearer's, and nothing else moves.
    @Test func anEthanolLevelThroughTheLiveSnapshotFollowsTheWearersBody() throws {
        let heavyInputs = GooseLiveInputs.make(Self.reads(weighInKg: 92, sex: "male"))
        let standardInputs = GooseLiveInputs.make(Self.reads())
        let heavy = try SubstancesSnapshot.build(heavyInputs.substances)
        let standard = try SubstancesSnapshot.build(standardInputs.substances)

        // What the engine's own ethanol model says, from the live inputs' body: each drink is an instant bolus
        // `delta C0 = g / (10 * W * r)` on top of what Michaelis-Menten decay left of the one before it.
        func bac(_ body: PkBodyContext, hoursAfterLastDrink: Double) -> Double {
            let step = PkEthanolModel.bolusDeltaBacGdL(Self.drinkGrams, body)
            let vmax = PkEthanolModel.michaelisVmaxGdLPerHour(body)
            let peak = PkEthanolModel.michaelisMentenConcentrationAfter(step, 1.5, vmaxGdLPerHour: vmax) + step
            return PkEthanolModel.michaelisMentenConcentrationAfter(peak, hoursAfterLastDrink, vmaxGdLPerHour: vmax)
        }
        let heavyBody = PkBodyContext.resolved(weightKg: 92, sex: "male")
        // The spec's worked peaks, derived here rather than pinned: 0.0290 g/dL for this wearer, 0.0407 for the
        // standard body (`bac(..., hoursAfterLastDrink: 0)` is the second bolus's peak).
        #expect((bac(heavyBody, hoursAfterLastDrink: 0) * 10_000).rounded() == 290)
        #expect((bac(.standard, hoursAfterLastDrink: 0) * 10_000).rounded() == 407)

        // What the Doses screen reads now, an hour after the last drink, is that model with the wearer's body.
        let heavyEth = try #require(heavy.onBoard.first { $0.compoundId == "ethanol" })
        let standardEth = try #require(standard.onBoard.first { $0.compoundId == "ethanol" })
        #expect(abs(heavyEth.activeNowCanonical - bac(heavyBody, hoursAfterLastDrink: 0.5)) < 1e-9)
        #expect(abs(standardEth.activeNowCanonical - bac(.standard, hoursAfterLastDrink: 0.5)) < 1e-9)
        // The sampled river follows the same body (its 512 samples span 21 days, so it reads at or under the peak).
        let heavyRiver = try #require(heavy.rivers.first { $0.compoundId == "ethanol" })
        let standardRiver = try #require(standard.rivers.first { $0.compoundId == "ethanol" })
        #expect(heavyRiver.peakCanonical < standardRiver.peakCanonical)
        #expect(heavyRiver.peakCanonical <= bac(heavyBody, hoursAfterLastDrink: 0))
        #expect(standardRiver.peakCanonical <= bac(.standard, hoursAfterLastDrink: 0))

        // A heavier body clears sooner, and the caffeine row is untouched by either body.
        #expect(heavyEth.activeNowCanonical < standardEth.activeNowCanonical)
        #expect(try #require(heavyEth.clearBelowEpochSec) < (try #require(standardEth.clearBelowEpochSec)))
        #expect(heavy.onBoard.first { $0.compoundId == "caffeine" } == standard.onBoard.first { $0.compoundId == "caffeine" })

        // Today's own snapshot draws the same ethanol channel from the same body, and its caffeine numbers do not move.
        let heavyToday = try TodaySnapshot.build(heavyInputs.today)
        let standardToday = try TodaySnapshot.build(standardInputs.today)
        #expect(heavyToday.caffeine.activeNowMg == standardToday.caffeine.activeNowMg)
        #expect(heavyToday.caffeine.atBedtimeMg == standardToday.caffeine.atBedtimeMg)
        let heavyEthanol = try #require(heavyToday.channels.first { $0.compoundId == "ethanol" })
        let standardEthanol = try #require(standardToday.channels.first { $0.compoundId == "ethanol" })
        #expect(heavyEthanol.peakInHistoryCanonical < standardEthanol.peakInHistoryCanonical)
    }

    /// A weigh-in is stored on NOOP's own weight lane and nowhere else (`CoreBody.weighIn`, the only writer), so it is
    /// found by that id, which the PK body and the Food and Activity sheets all read now. Under the active strap's id,
    /// which the two sheets read before, there is none. Fails if a writer moves weigh-ins onto the strap's id or the
    /// store stops filtering by device.
    @Test func aWeighInIsFoundOnNoopsWeightLaneAndNotUnderTheStrap() async throws {
        let store = try await WhoopStore.inMemory()
        let logged = await CoreBody.logWeight(store: store, kg: 92, at: Date(timeIntervalSince1970: TimeInterval(Self.now)),
                                              note: nil)
        #expect(logged)
        let onWeightLane = try await store.latestBodyWeight(deviceId: WhoopStore.noopWeightSourceId)
        #expect(onWeightLane?.weightKg == 92)
        let underStrap = try await store.latestBodyWeight(deviceId: GooseStrapLink.canonicalDeviceId)
        #expect(underStrap == nil)
    }

    /// What the pages hold reaches the core's record, once, and takes nothing out of it that this phone was never told.
    @Test func theBodyEnteredOnThePhoneReachesTheCore() async throws {
        let store = try await WhoopStore.inMemory(), suite = "goose.tests.body.\(UUID().uuidString)"
        let pages = try #require(UserDefaults(suiteName: suite)), now = Date(timeIntervalSince1970: TimeInterval(Self.now))
        defer { pages.removePersistentDomain(forName: suite) }
        #expect(try GooseBody.unsaved(in: store, entered: GooseBody.entered([pages], now: now)) == nil, "a body was made up")

        try CoreAnalysis.saveBodyDetailsChecked(BodyDetails(weightKg: 80, sex: "female"), to: store)
        pages.set(92.0, forKey: "profile.weightKg")
        pages.set(1990, forKey: "profile.birthYear")
        pages.set(30, forKey: "profile.ageYears")   // typed years ago: 36 in 2026
        let details = try #require(try GooseBody.unsaved(in: store, entered: GooseBody.entered([pages], now: now)))
        try CoreAnalysis.saveBodyDetailsChecked(details, to: store)
        #expect(CoreAnalysis.bodyDetails(from: store) == BodyDetails(weightKg: 92, ageYears: 36, sex: "female"))
        #expect(CoreAnalysis.loadLastProfile(from: store).body.maxHeartRate == nil)
        #expect(try GooseBody.unsaved(in: store, entered: GooseBody.entered([pages], now: now)) == nil, "each pass would score again")
        // The birthday is still to come: the typed age is right.
        #expect(GooseBody.age(35, born: 1990, now: now) == 35)
        // Once the day is known the age is right on every day, whatever the two older keys say.
        pages.set("1990-12-31", forKey: "profile.dateOfBirth")
        #expect(GooseBody.entered([pages], now: now).ageYears == 35)
        pages.set("1990-01-01", forKey: "profile.dateOfBirth")
        #expect(GooseBody.entered([pages], now: now).ageYears == 36)
        // Healthspan was given 36 since, and works out the same year. Its answer is the newer one.
        pages.set("1990-12-31", forKey: "profile.dateOfBirth")
        try giveOnHealthspan(36, on: "2026-03-08", in: pages)
        #expect(GooseBody.entered([pages], now: now).ageYears == 36)
        // Healthspan has set another year since, so the day no longer counts.
        pages.set("1990-01-01", forKey: "profile.dateOfBirth")
        try giveOnHealthspan(38, on: "2026-03-08", in: pages)
        #expect(GooseBody.entered([pages], now: now).ageYears == 38)
    }

    /// What Healthspan does with an age that is tapped there.
    private func giveOnHealthspan(_ age: Int, on day: String, in pages: UserDefaults) throws {
        let birth = GooseBirth(text: pages.string(forKey: GooseBirth.key)) ?? GooseBirth(year: nil, age: nil)
        let today = try #require(PkLocalDate(iso: day))
        pages.set(birth.giving(age: age, on: today).text, forKey: GooseBirth.key)
    }

    /// A day from Profile and an age from Healthspan: the newest answer counts, and time alone changes nothing about that.
    @Test func theNewestAnswerSaysWhenSomebodyWasBorn() {
        func day(_ iso: String) -> PkLocalDate { PkLocalDate(iso: iso)! }
        let born = GooseBirth(day: day("1990-12-31"))
        #expect(born.years(on: day("2026-12-30")) == 35)
        #expect(born.years(on: day("2026-12-31")) == 36)

        // The eve of the birthday. The day gives 36 only tomorrow, so 36 is another answer, and tomorrow it still is.
        let eve = born.giving(age: 36, on: day("2026-12-30"))
        #expect(eve.day == nil)
        #expect(eve.years(on: day("2026-12-30")) == 36)
        #expect(eve.day == nil && eve.years(on: day("2026-12-31")) == 36)

        // On the birthday one tap too far and back: 35 is not what the day gives now, although it was when the day was saved.
        let back = born.giving(age: 36, on: day("2026-12-31")).giving(age: 35, on: day("2026-12-31"))
        #expect(back.day == nil)
        #expect(back.years(on: day("2026-12-31")) == 35)

        // The same across a year: 34, and then the age that the day gave when it was saved.
        let later = GooseBirth(day: day("1990-01-01"))
            .giving(age: 34, on: day("2025-06-01")).giving(age: 35, on: day("2026-06-01"))
        #expect(later.day == nil)
        #expect(later.years(on: day("2026-06-01")) == 35)
        #expect(later.year == 1991)

        // An age that the day gives at that moment is the same answer, so the day is not lost by a tap too far.
        #expect(born.giving(age: 35, on: day("2026-12-22")).day == born.day)
        #expect(born.giving(age: 34, on: day("2026-12-22")).giving(age: 35, on: day("2026-12-22")).day == born.day)

        // It is kept as it is.
        for answer in [born, eve, back, GooseBirth(year: nil, age: nil).giving(age: 40, on: day("2026-06-01"))] {
            #expect(GooseBirth(text: answer.text) == answer)
        }
        #expect(GooseBirth(text: "") == nil)
        #expect(GooseBirth(text: nil) == nil)
    }

    /// Settings have no edit of two keys. A new text goes in first, and the number is the change.
    @Test func aMeasureChangesWithOneEdit() {
        guard case .typed(let old) = GooseBodyNumber.weight.read(["60.25"], units: .metric),
              case .typed(let new) = GooseBodyNumber.weight.read(["127.89"], units: .imperial) else {
            Issue.record("not read")
            return
        }
        let texts = GooseKeptMeasure.texts(with: new, beside: old)
        // Until the number changes, whoever reads has the old pair whole.
        #expect(GooseKeptMeasure.read(.weight, value: old.value, texts: texts) == old)
        #expect(GooseKeptMeasure.read(.weight, value: new.value, texts: texts) == new)
        // A number that nobody typed here stands alone.
        #expect(GooseKeptMeasure.read(.weight, value: 70, texts: texts) == GooseBodyValue(.weight, value: 70))
        #expect(GooseKeptMeasure.read(.weight, value: 0, texts: texts) == nil)

        // Both give the same number: the new text counts at once.
        guard case .typed(let metric) = GooseBodyNumber.height.read(["177.8"], units: .metric),
              case .typed(let imperial) = GooseBodyNumber.height.read(["5", "10"], units: .imperial) else {
            Issue.record("not read")
            return
        }
        #expect(metric.value == imperial.value)
        let same = GooseKeptMeasure.texts(with: imperial, beside: metric)
        #expect(GooseKeptMeasure.read(.height, value: metric.value, texts: same) == imperial)
    }
}
