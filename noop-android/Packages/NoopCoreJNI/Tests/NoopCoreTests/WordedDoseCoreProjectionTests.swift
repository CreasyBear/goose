import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

final class WordedDoseCoreProjectionTests: XCTestCase {
    func testToGooseDosePreservesJournalQuantityDecimalTextRouteOriginAndUnreadableDistinction() throws {
        let takenAt: Int64 = 1_796_774_400
        let wordedEvent = try DoseEvent(
            "dose-worded", "magnesium_glycinate", "Magnesium Glycinate", 0, takenAt, 6.0,
            doseAmount: 0, doseUnit: .mg, doseUnknown: true,
            journalQuantity: try JournalQuantity(amount: "2.50", unit: "scoops"),
            utcOffsetSeconds: 28_800,
            routeOrigin: .omitted
        )
        let wordedRecord = CoreBiohack.toGooseDose(wordedEvent, customs: [], overrides: [:])
        XCTAssertEqual(wordedRecord.journalQuantity, try JournalQuantity(amount: "2.50", unit: "scoops"))
        XCTAssertEqual(wordedRecord.amountText, "2.50 scoops")
        XCTAssertEqual(wordedRecord.doseUnknown, true)
        XCTAssertNil(wordedRecord.route)
        XCTAssertEqual(wordedRecord.routeUnrecorded, true)
        XCTAssertTrue(try wordedRecord.pkInput().doseUnknown)
        XCTAssertNil(ScheduleDose(wordedRecord).quantity)

        let absentEvent = try DoseEvent(
            "dose-absent", "magnesium_glycinate", "Magnesium Glycinate", 0, takenAt, 6.0,
            doseAmount: 0, doseUnit: .mg, route: .oral, doseUnknown: true
        )
        let absentRecord = CoreBiohack.toGooseDose(absentEvent, customs: [], overrides: [:])
        XCTAssertNil(absentRecord.journalQuantity)
        XCTAssertEqual(absentRecord.amountText, "amount not recorded")

        var unreadableEvent = absentEvent
        unreadableEvent.id = "dose-unreadable"
        unreadableEvent.unreadable = UnreadableDose(amount: 64, unit: "MG")
        let unreadableRecord = CoreBiohack.toGooseDose(unreadableEvent, customs: [], overrides: [:])
        XCTAssertEqual(unreadableRecord.unreadable, true)
        XCTAssertEqual(unreadableRecord.amountText, "cannot be read")
    }
}
