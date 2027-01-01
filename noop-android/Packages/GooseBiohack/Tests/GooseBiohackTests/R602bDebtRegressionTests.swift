import Foundation
@testable import GooseBiohack
import Testing

// R6-02b closes D41-2 (Kotlin `trim()` whitespace set) and D38 B3 (ordered views of the twin's unlock maps). Each test
// fails if its fix is reverted.

/// D41-2: Kotlin `Char.isWhitespace` is `Character.isWhitespace || isSpaceChar`. Foundation's `.whitespacesAndNewlines`
/// trims U+0085 and keeps the U+001C-U+001F separators, so the old `trimmingCharacters` port disagreed both ways.
@Test func kotlinTrimUsesTheJvmWhitespaceSet() {
    #expect(KotlinText.trim("\u{1C}\u{1D}caffeine\u{1E}\u{1F}") == "caffeine")
    #expect(KotlinText.trim("\u{A0}\u{2007}\u{202F}\u{3000}x\u{2028}\u{2029}") == "x")
    #expect(KotlinText.trim("\u{85}x\u{85}") == "\u{85}x\u{85}")
    #expect(KotlinText.trim("\u{180E}x") == "\u{180E}x")
    #expect(KotlinText.trim("\u{200B}x") == "\u{200B}x")  // zero-width space is Cf, not whitespace in Kotlin
    #expect(KotlinText.trim(" \t\n ") == "")
    #expect(KotlinText.trim("") == "")
    // A combining mark after a trimmed space stays: trimming works on UTF-16 units, not grapheme clusters.
    #expect(Array(KotlinText.trim(" \u{301}x").utf16) == [0x301, 0x78])

    #expect(PkCompoundCatalog.findByIdOrAlias("\u{1C}CAFFEINE\u{1F}")?.id == "caffeine")
    #expect(PkCompoundCatalog.findByIdOrAlias("\u{85}caffeine") == nil)
    #expect("\u{85}".isKotlinBlank == false)
    #expect("\u{1F}\u{A0}".isKotlinBlank)
    #expect(DoseUnit(code: "\u{1C}mcg") == .mcg)
}

/// D38 B3: `firstUnlockedDateByProp` is a Swift dictionary (random iteration order per launch); the ordered view walks
/// `TwinPropId.allCases`, the Kotlin bit order, every time.
@Test func firstUnlockedDatesHaveAStableDeclarationOrder() {
    let map: [TwinPropId: String] = [
        .polarizedYachtShades: "2026-11-03", .captainsHat: "2026-11-01", .sleepCap: "2026-11-02",
        .mokaEspressoPot: "2026-11-01", .knittedBayerBlanket: "2026-11-05",
    ]
    let eval = UnlockLedgerEvaluation(firstUnlockedDateByProp: map)
    let ordered = eval.firstUnlockedDatesInPropOrder
    #expect(ordered.map(\.prop) == [.captainsHat, .knittedBayerBlanket, .sleepCap, .mokaEspressoPot, .polarizedYachtShades])
    #expect(ordered.map(\.date) == ["2026-11-01", "2026-11-05", "2026-11-02", "2026-11-01", "2026-11-03"])
    let bits = ordered.map { $0.prop.bitIndex }
    #expect(bits == bits.sorted())
    // Rebuilding the map in another insertion order changes nothing.
    var shuffled: [TwinPropId: String] = [:]
    for (k, v) in map.sorted(by: { $0.key.rawValue > $1.key.rawValue }) { shuffled[k] = v }
    #expect(UnlockLedgerEvaluation(firstUnlockedDateByProp: shuffled).firstUnlockedDatesInPropOrder.map(\.prop)
        == ordered.map(\.prop))
}

@Test func ledgerUnlocksReadBackInDeclarationOrder() {
    let days = (0..<30).map { (k: Int) -> ArchiveDayRecord in
        let honoredRest = k % 3 == 0
        return ArchiveDayRecord(civilDateIso: PkLocalDate(epochDay: 20_400 + Int64(k)).description, wristValid: true, hrvRmssdMs: 60,
                         restingHrBpm: 52, sleepMinutes: 450, sleepHrCoverage: 1, dayStrain: honoredRest ? 4 : 12,
                         restModeHonored: honoredRest, hasConfirmedPkDose: true)
    }
    let eval = ActivityUnlockLedger.evaluate(days)
    let ordered = eval.firstUnlockedDatesInPropOrder
    #expect(ordered.count == eval.firstUnlockedDateByProp.count)
    #expect(ordered.count >= 3)
    #expect(ordered.map(\.prop) == TwinPropId.allCases.filter { eval.firstUnlockedDateByProp[$0] != nil })
    for (prop, date) in ordered { #expect(eval.firstUnlockedDateByProp[prop] == date) }
}

@Test func landmarksInOrderFollowDeclarationOrder() throws {
    let snap = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 1_780_000_000, civilDateIso: "2026-05-28",
                                           localMinuteOfDay: 600)
    let map = GoosePondWorldEngine.projectLandmarks(PondLandmarkUnlockInputs(ledger: UnlockLedgerEvaluation(), activeStackCount: 1),
                                                    snap)
    let ordered = GoosePondWorldEngine.landmarksInOrder(map)
    #expect(ordered.map(\.id) == PondLandmarkId.allCases.filter { map[$0] != nil })
    #expect(ordered.count == map.count)
}
