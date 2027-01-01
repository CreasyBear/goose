import XCTest
import StrandAnalytics

final class TonightNeedTests: XCTestCase {
    private func sum(_ n: TonightNeed) -> Double { n.baseMinutes + (n.strainMinutes ?? 0) + (n.debtPartMinutes ?? 0) - n.napMinutes }

    func testAThirdOfTheDebtAndTheNapsGoIntoTonight() {
        let owed = TonightNeed.resolve(baseMinutes: 480, baseIsDefault: false, debtMinutes: 90, napMinutes: 0, nights: 14)
        XCTAssertEqual(owed.totalMinutes, 510, "SLEEP-046: 8 h and a debt of 1 h 30 m is 8 h 30 m")
        let rested = TonightNeed.resolve(baseMinutes: 480, baseIsDefault: false, debtMinutes: 90, napMinutes: 20, nights: 14)
        XCTAssertEqual(rested.totalMinutes, 490)
        XCTAssertEqual(rested.debtPartMinutes, 30)
        XCTAssertNil(rested.strainMinutes)
    }

    func testAnUnknownDebtIsMissingAndNotZero() throws {
        let new = TonightNeed.resolve(baseMinutes: 480, baseIsDefault: true, debtMinutes: nil, napMinutes: 20, nights: 5)
        XCTAssertNil(new.debtPartMinutes)
        XCTAssertEqual(new.totalMinutes, 460)
        XCTAssertTrue(new.baseIsDefault)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(new)) as? [String: Any])
        XCTAssertTrue(json["debtPartMinutes"] is NSNull)
        XCTAssertTrue(json["strainMinutes"] is NSNull, "the strain part is there, and empty")
        XCTAssertEqual(try JSONDecoder().decode(TonightNeed.self, from: JSONEncoder().encode(new)), new)
    }

    func testThePartsAlwaysAddUpToTheTotal() {
        for base in [300.0, 480, 570, 700] {
            for debt in [nil, 0, 19, 21, 90, 600] as [Double?] {
                for nap in [0.0, 25, 180, 600] {
                    for strain in [nil, 40, 200] as [Double?] {
                        let n = TonightNeed.resolve(baseMinutes: base, baseIsDefault: false, strainMinutes: strain,
                                                    debtMinutes: debt, napMinutes: nap, nights: 14)
                        XCTAssertEqual(sum(n), n.totalMinutes, accuracy: 1e-9)
                        XCTAssertTrue((360...660).contains(n.totalMinutes), "\(n)")
                        XCTAssertGreaterThanOrEqual(n.napMinutes, 0)
                    }
                }
            }
        }
    }
}
