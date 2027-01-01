import Foundation
import GooseBiohack
import Testing
@testable import GooseAppState

struct WordedDoseRecordProjectionTests {
    @Test func journalQuantityPreservesExactDecimalTextAndRejectsMalformedCodablePayloads() throws {
        let twoScoops = try JournalQuantity(amount: "2", unit: "scoops")
        let trailingZeroScoops = try JournalQuantity(amount: "2.50", unit: "scoops")

        let encoded = try JSONEncoder().encode(trailingZeroScoops)
        let decoded = try JSONDecoder().decode(JournalQuantity.self, from: encoded)
        #expect(decoded == trailingZeroScoops)
        #expect(decoded.amount == "2.50" && decoded.unit == "scoops")
        #expect(twoScoops.readout.text == "2 scoops")
        #expect(decoded.readout.text == "2.50 scoops")
        #expect(decoded.readout.parts == [GooseReadoutPart(number: "2.50", unit: "scoops")])
        #expect(GooseFormatter.dose(decoded.readout, compound: "Magnesium Glycinate") == "2.50 scoops Magnesium Glycinate")

        for invalidJson in [
            #"{"amount":"0","unit":"scoops"}"#,
            #"{"amount":"-2","unit":"scoops"}"#,
            #"{"amount":"2","unit":"   "}"#,
            #"{"amount":"two","unit":"scoops"}"#,
        ] {
            #expect(throws: DecodingError.self) {
                _ = try JSONDecoder().decode(JournalQuantity.self, from: Data(invalidJson.utf8))
            }
        }
    }

    @Test func oldCodableRecordsDecodeWithoutJournalQuantityAndNilOmitsWireKey() throws {
        let legacyJson = #"{"id":"legacy-mag","compoundId":"magnesium_glycinate","amount":400,"unit":"MG","takenAtEpochSec":1797994800,"route":"ORAL"}"#
        let legacy = try JSONDecoder().decode(GooseDoseRecord.self, from: Data(legacyJson.utf8))
        #expect(legacy.journalQuantity == nil)
        #expect(legacy.amount == 400 && legacy.unit == .mg && legacy.route == .oral)
        #expect(legacy.amountText == "400 mg")

        let legacyReencoded = String(decoding: try JSONEncoder().encode(legacy), as: UTF8.self)
        #expect(!legacyReencoded.contains("journalQuantity"))

        let absent = GooseDoseRecord(
            id: "absent-mag", compoundId: "magnesium_glycinate", amount: 0, unit: .mg,
            takenAtEpochSec: 1_797_994_800, route: .oral, doseUnknown: true
        )
        let absentEncoded = String(decoding: try JSONEncoder().encode(absent), as: UTF8.self)
        #expect(!absentEncoded.contains("journalQuantity"))

        let worded = GooseDoseRecord(
            id: "worded-mag", compoundId: "magnesium_glycinate", amount: 0, unit: .mg,
            takenAtEpochSec: 1_797_994_800, route: nil, doseUnknown: true, routeUnrecorded: true,
            journalQuantity: try JournalQuantity(amount: "2.50", unit: "scoops")
        )
        let wordedData = try JSONEncoder().encode(worded)
        let wordedDecoded = try JSONDecoder().decode(GooseDoseRecord.self, from: wordedData)
        #expect(wordedDecoded == worded)
        #expect(wordedDecoded.journalQuantity?.amount == "2.50")
        #expect(wordedDecoded.journalQuantity?.unit == "scoops")
        #expect(wordedDecoded.route == nil && wordedDecoded.routeUnrecorded == true)
    }

    @Test func wordedAbsentUnreadableAndNumericRecordsStayDistinctAndWordedNeverEntersCalculations() throws {
        let takenAt: Int64 = 1_797_994_800
        let scoops = try JournalQuantity(amount: "2", unit: "scoops")
        let decimalScoops = try JournalQuantity(amount: "2.50", unit: "scoops")

        let worded = GooseDoseRecord(
            id: "d-worded", compoundId: "caffeine", amount: 0, unit: .mg,
            takenAtEpochSec: takenAt, route: .oral, doseUnknown: true, journalQuantity: scoops
        )
        let wordedWithoutExplicitFlag = GooseDoseRecord(
            id: "d-worded-implicit", compoundId: "caffeine", amount: 120, unit: .mg,
            takenAtEpochSec: takenAt, route: .oral, doseUnknown: nil, journalQuantity: decimalScoops
        )
        let genuinelyAbsent = GooseDoseRecord(
            id: "d-absent", compoundId: "caffeine", amount: 0, unit: .mg,
            takenAtEpochSec: takenAt, route: .oral, doseUnknown: true
        )
        let unreadable = GooseDoseRecord(
            id: "d-unreadable", compoundId: "caffeine", amount: 0, unit: .mg,
            takenAtEpochSec: takenAt, route: .oral, doseUnknown: true, unreadable: true, journalQuantity: scoops
        )
        let numeric = GooseDoseRecord(
            id: "d-numeric", compoundId: "caffeine", amount: 100, unit: .mg,
            takenAtEpochSec: takenAt, route: .oral, doseUnknown: false
        )

        #expect(worded.amountText == "2 scoops")
        #expect(wordedWithoutExplicitFlag.amountText == "2.50 scoops")
        #expect(genuinelyAbsent.amountText == "amount not recorded")
        #expect(unreadable.amountText == "cannot be read")
        #expect(numeric.amountText == "100 mg")

        for record in [worded, wordedWithoutExplicitFlag] {
            let pk = try record.pkInput()
            #expect(pk.doseUnknown)
            #expect(pk.quantity.amount == 0)
            #expect(ScheduleDose(record).quantity == nil)
            #expect(DoseDueSlots.DoseEvidence(record).quantity == nil)
        }
        let unreadablePk = try unreadable.pkInput()
        #expect(unreadablePk.isUnreadable)

        let todayWordedOnly = try TodaySnapshot.build(TodayInputs(
            zone: GooseZoneRecord(offsetSec: 0),
            nowEpochSec: takenAt + 1_800,
            plannedBedtimeEpochSec: takenAt + 6 * 3_600,
            doses: [worded, wordedWithoutExplicitFlag]
        ))
        #expect(todayWordedOnly.caffeine.activeNowMg == 0)
        #expect(todayWordedOnly.caffeine.atBedtimeMg == 0)
        #expect(todayWordedOnly.channels.isEmpty)
        #expect(todayWordedOnly.doseMarks.count == 2)
    }
}
