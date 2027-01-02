import Foundation
import GooseAppState
import XCTest

final class PhaseOutputModeTests: XCTestCase {
    func testPersistenceRoundTripsEveryModeAndFallsBackForInvalidValues() throws {
        let suite = "PhaseOutputModeTests.\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        for mode in PhaseOutputMode.allCases {
            defaults.set(mode.rawValue, forKey: PhaseOutputMode.persistenceKey)
            XCTAssertEqual(PhaseOutputMode(persistedValue: defaults.string(forKey: PhaseOutputMode.persistenceKey)), mode)
            let encoded = try JSONEncoder().encode(mode)
            XCTAssertEqual(try JSONDecoder().decode(PhaseOutputMode.self, from: encoded), mode)
        }

        defaults.set("invalid", forKey: PhaseOutputMode.persistenceKey)
        XCTAssertEqual(PhaseOutputMode(persistedValue: defaults.string(forKey: PhaseOutputMode.persistenceKey)), .hapticAndPiezo)
        XCTAssertNil(PhaseOutputMode(rawValue: "invalid"))
        XCTAssertThrowsError(try JSONDecoder().decode(PhaseOutputMode.self, from: Data(#""invalid""#.utf8)))
        defaults.removeObject(forKey: PhaseOutputMode.persistenceKey)
        XCTAssertEqual(PhaseOutputMode(persistedValue: defaults.string(forKey: PhaseOutputMode.persistenceKey)), .hapticAndPiezo)
    }
}
