import Foundation
import GooseAppState
import SwiftUI
import Testing
@testable import GooseiOS

/// Which characters the 5×7 matrix draws, and what `GooseHeroNumeral` does with a value that has others: every digit run
/// stays in the matrix with the unit letters beside it.
struct GooseNumberRoleTests {

    // MARK: Composed hero

    @Test func aValueTheMatrixDrawsWholeIsOneNumeralWithItsUnitLettersInDots() throws {
        // Android's rule (`canRenderDotMatrix`): every character has a glyph, so the whole value is one matrix and no
        // unit run is split off. Splitting `7h 47m` again (or dropping `h` or `%` from the table) fails this.
        for value in ["7h 47m", "84%", "5/7", "12/14", "7.5 h", "+3", "−3", "-3", "14:28", "1,837", "86"] {
            #expect(GooseHeroNumeral.form(value) == .matrix, "\(value)")
            #expect(CoreMatrix.layout(value, pitch: 4) != nil, "\(value)")
        }
    }

    @Test func anAmountDrawsItsNumberInTheMatrixAndItsUnitBesideIt() throws {
        // A letter the matrix lacks (`g`, `b`, `p`, `i`, `n`, `k`) keeps the composed form: digits in dots, the unit
        // letters beside them in the unit style. Drawing these whole would push them into the sans fallback.
        #expect(GooseHeroNumeral.form("2.4 mg") == .composed([.digits("2.4"), .unit("mg")]))
        #expect(GooseHeroNumeral.form("142 bpm") == .composed([.digits("142"), .unit("bpm")]))
        #expect(GooseHeroNumeral.form("100 bpm") == .composed([.digits("100"), .unit("bpm")]))
        #expect(GooseHeroNumeral.form("1,837 kcal / day") == .composed([.digits("1,837"), .unit("kcal / day")]))
        #expect(GooseHeroNumeral.form("-3.5 kg") == .composed([.digits("-3.5"), .unit("kg")]))
        #expect(GooseHeroNumeral.form("3 h 20 min")
                == .composed([.digits("3"), .unit("h"), .digits("20"), .unit("min")]))
        #expect(GooseHeroNumeral.form("12 %") == .matrix)
    }

    @Test func aValueWithAGlyphTheMatrixLacksStillKeepsItsDigitsInTheMatrix() throws {
        // The unit marks the matrix draws (`/`, `%`, `h`, `m`) still split off as unit runs once a value cannot be drawn
        // whole, so it composes as it always has (`20min` is `20` and `min`, never `20m` and `in`).
        let runs = GooseHeroNumeral.runs("5/7 days")
        #expect(runs == [.digits("5"), .unit("/"), .digits("7"), .unit("days")])
        #expect(GooseHeroNumeral.form("5/7 days") == .composed(runs))
        #expect(GooseHeroNumeral.runs("20min") == [.digits("20"), .unit("min")])
        #expect(GooseHeroNumeral.runs("65mg") == [.digits("65"), .unit("mg")])
        for case .digits(let text) in runs { #expect(CoreMatrix.layout(text, pitch: 4) != nil, "\(text)") }
        // Punctuation the matrix draws joins a number only inside or before one: the hyphen in `mg-eq` stays a letter.
        #expect(GooseHeroNumeral.runs("4 mg-eq") == [.digits("4"), .unit("mg-eq")])
        #expect(GooseHeroNumeral.runs("≈ 2.4 mg") == [.unit("≈"), .digits("2.4"), .unit("mg")])
    }

    @Test func theMatrixSaysWhichCharactersItDraws() {
        for character in Array("0123456789:.,·+−-–%/hm ") { #expect(CoreMatrix.draws(character), "\(character)") }
        for character in Array("—abgs≈") { #expect(!CoreMatrix.draws(character), "\(character)") }
    }
}
