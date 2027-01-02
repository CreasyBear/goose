import CoreGraphics
import Testing
@testable import GooseiOS

/// The iPhone's 5×7 glyph table (`CoreMatrix`) draws every numeral exactly as Android does: the open `0`, the round
/// `3`, the short minus, and the unit letters `h` and `m` in dots.
struct DotMatrixGlyphTableTests {
    /// Android's `GLYPH_MAP`, copied from
    /// `noop-android/android/app/src/main/java/com/noop/ui/designsystem/GooseDotMatrixText.kt` at commit `aafc396f6`.
    /// Each row is one raster row of the glyph (`#` lit, `.` dark); the comma's eighth row is its descender. The decimal
    /// point lights no cell: it is one wide dot between two columns, in `points`.
    private static let android: [Character: [String]] = [
        "0": [".###.", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."],
        "1": ["..#..", ".##..", "..#..", "..#..", "..#..", "..#..", ".###."],
        "2": [".###.", "#...#", "....#", "..##.", ".#...", "#....", "#####"],
        "3": [".###.", "#...#", "....#", "..##.", "....#", "#...#", ".###."],
        "4": ["...#.", "..##.", ".#.#.", "#..#.", "#####", "...#.", "...#."],
        "5": ["#####", "#....", "####.", "....#", "....#", "#...#", ".###."],
        "6": ["..##.", ".#...", "#....", "####.", "#...#", "#...#", ".###."],
        "7": ["#####", "....#", "...#.", "..#..", ".#...", ".#...", ".#..."],
        "8": [".###.", "#...#", "#...#", ".###.", "#...#", "#...#", ".###."],
        "9": [".###.", "#...#", "#...#", ".####", "....#", "...#.", ".##.."],
        ":": [".", ".", "#", ".", "#", ".", "."],
        ".": ["..", "..", "..", "..", "..", "..", ".."],
        "·": [".", ".", ".", "#", ".", ".", "."],
        ",": ["..", "..", "..", "..", "..", ".#", ".#", "#."],
        "+": [".....", "..#..", "..#..", "#####", "..#..", "..#..", "....."],
        "−": [".....", ".....", ".....", ".###.", ".....", ".....", "....."],
        "-": [".....", ".....", ".....", ".###.", ".....", ".....", "....."],
        "–": [".....", ".....", ".....", ".###.", ".....", ".....", "....."],
        "%": ["##..#", "##..#", "...#.", "..#..", ".#...", "#..##", "#..##"],
        "/": ["....#", "...#.", "...#.", "..#..", ".#...", ".#...", "#...."],
        "h": ["#....", "#....", "####.", "#...#", "#...#", "#...#", "#...#"],
        "m": [".....", ".....", "##.#.", "#.#.#", "#.#.#", "#...#", "#...#"],
    ]

    private struct Cell: Hashable {
        let column: Int
        let row: Int
    }

    private static func cells(_ rows: [String]) -> Set<Cell> {
        var lit: Set<Cell> = []
        for (row, pattern) in rows.enumerated() {
            for (column, mark) in pattern.enumerated() where mark == "#" { lit.insert(Cell(column: column, row: row)) }
        }
        return lit
    }

    @Test(arguments: Array("0123456789:.,·+−-–%/hm"))
    func everyGlyphLightsTheCellsAndColumnsAndroidDoes(_ character: Character) throws {
        let rows = try #require(Self.android[character])
        // At a pitch of 1 a dot's centre is its cell plus a half, and the width is the glyph's column count.
        let layout = try #require(CoreMatrix.layout(String(character), pitch: 1), "\(character) has no glyph")
        let lit = Set(layout.dots.map { Cell(column: Int($0.x.rounded(.down)), row: Int($0.y.rounded(.down))) })
        #expect(lit == Self.cells(rows), "\(character)")
        #expect(layout.dots.count == lit.count, "\(character) lights a cell twice")
        #expect(layout.size.width == CGFloat(rows[0].count), "\(character)")
        #expect(layout.points.count == (character == "." ? 1 : 0), "\(character)")
        #expect(CoreMatrix.draws(character), "\(character)")
    }

    @Test func theSpaceIsTwoDarkColumns() throws {
        // A space lights nothing, so on its own it is not a numeral; between glyphs it is two columns plus the gaps.
        #expect(CoreMatrix.layout(" ", pitch: 1) == nil)
        #expect(CoreMatrix.draws(" "))
        let spaced = try #require(CoreMatrix.layout("1 1", pitch: 1))
        #expect(spaced.size.width == CGFloat(5 + 1 + 2 + 1 + 5))
        let ones = Self.cells(Self.android["1"] ?? [])
        let shifted = Set(ones.map { Cell(column: $0.column + 9, row: $0.row) })
        let lit = Set(spaced.dots.map { Cell(column: Int($0.x.rounded(.down)), row: Int($0.y.rounded(.down))) })
        #expect(lit == ones.union(shifted))
    }

    @Test func aValueOfOnlyMatrixGlyphsIsDrawnWholeAndAnyOtherIsNot() {
        for value in ["7h 47m", "84%", "5/7", "7.5 h", "+3", "−3", "14:28", "1,837", "12 · 4"] {
            #expect(CoreMatrix.drawsWhole(value), "\(value)")
            #expect(CoreMatrix.layout(value, pitch: 4) != nil, "\(value)")
        }
        for value in ["", "   ", "—", "Pending", "2.4 mg", "142 bpm", "3 h 20 min", "kcal / day", "84 ms"] {
            #expect(!CoreMatrix.drawsWhole(value), "\(value)")
        }
    }
}
