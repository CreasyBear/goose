import GooseBiohack
import Testing
@testable import GooseiOS

/// The two phones' dials agree. `GooseDialTest.kt` has the same five moments and the same five angles.
struct GooseDialTests {
    @Test func fiveTimesOfOneDayStandAtTheSameAnglesAsOnTheOtherPhone() throws {
        let perth = try #require(PkZone.identifier("Australia/Perth"))
        // Tue 22 December 2026 in Perth. Degrees clockwise from the top.
        let angles: [(moment: Int64, angle: Double)] = [
            (1_797_868_800, 180), // 00:00
            (1_797_890_400, 270), // 06:00
            (1_797_912_000, 0), // 12:00
            (1_797_933_600, 90), // 18:00
            (1_797_944_400, 135), // 21:00
        ]
        for (moment, angle) in angles {
            #expect(abs(GooseDialClock.angle(moment, zone: perth) - angle) < 1e-6, "at \(moment)")
        }
    }
}
