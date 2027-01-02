import CoreGraphics
import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
import UIKit
@testable import GooseiOS

/// The goose of the dial: whole device pixels, and the rows of its sheet of pictures. The rows are read from the atlas itself, so a changed
/// atlas or frame table fails here before it can draw the goose over the Recovery figure.
@MainActor
struct TodayDialWellTests {
    /// Texel rows of the 40-row sprite cell, counted from its top.
    private enum Rows {
        static let standingRimTopRow = 7
        /// `IDLE_PERCH` frame 3, the raised head.
        static let raisedHeadTopRow = 4
        /// `HONK_JUMP` frames 0 and 2.
        static let honkTopRow = 3
        static let spriteBottomRow = 36
        /// The bicycle, the lowest thing the bare goose carries.
        static let mountBottomRow = 40
        /// The highest row it draws: a honk frame, jumping, gazing up, mid pet bounce.
        static let gooseTopRow = honkTopRow - 1 - 4 - 1 - 1
        /// Under the bicycle's last row, its rim, crouching, gazing down.
        static let gooseBottomEdgeRow = mountBottomRow + 1 + 2 + 1 + 1
        /// For each row from `gooseTopRow`: how many texels from the middle the goose can reach on either side.
        static let gooseHalfWidthByRow: [Int] = [
            15, 16, 17, 18, 18, 19, 19, 19, 19, 19, 19, 19, 19, 19, 19, 18, 18, 19, 20, 20, 20, 20, 20, 20, 20, 19, 18, 17, 17,
            17, 16, 15, 15, 15, 15, 15, 15, 16, 16, 16, 16, 16, 16, 16, 16, 15, 14, 12, 11,
        ]

        /// A head prop's highest drawn row (its rim's top edge) in a pose, and its half-width there, in texels.
        struct HeadPropTop: Equatable, Sendable {
            enum Pose: Equatable, Sendable { case rest, jump }
            let prop: TwinProp
            let pose: Pose
            let topEdgeRow: Int
            let halfWidth: Int
        }

        /// Head props are not budgeted. They follow the head socket, whose y is 8 in `IDLE_PERCH` frames 0–2 and 4 in frame
        /// 3 and every `HONK_JUMP` frame. `.rest`: the raised head with the bob, gaze and pet offsets; `.jump`: a honk frame
        /// with the jump, gaze and pet offsets.
        static let headPropTops: [HeadPropTop] = [
            .init(prop: .tinfoilCrown, pose: .rest, topEdgeRow: -12, halfWidth: 6),
            .init(prop: .tinfoilCrown, pose: .jump, topEdgeRow: -15, halfWidth: 7),
            .init(prop: .admiralBicorne, pose: .rest, topEdgeRow: -11, halfWidth: 6),
            .init(prop: .admiralBicorne, pose: .jump, topEdgeRow: -14, halfWidth: 7),
            .init(prop: .sleepCap, pose: .rest, topEdgeRow: -9, halfWidth: 8),
            .init(prop: .sleepCap, pose: .jump, topEdgeRow: -12, halfWidth: 9),
            .init(prop: .miningHeadlamp0142, pose: .rest, topEdgeRow: -9, halfWidth: 20),
            .init(prop: .miningHeadlamp0142, pose: .jump, topEdgeRow: -12, halfWidth: 21),
            .init(prop: .captainsHat, pose: .rest, topEdgeRow: -6, halfWidth: 10),
            .init(prop: .captainsHat, pose: .jump, topEdgeRow: -9, halfWidth: 11),
            .init(prop: .triAeroHelmet, pose: .rest, topEdgeRow: -5, halfWidth: 10),
            .init(prop: .triAeroHelmet, pose: .jump, topEdgeRow: -8, halfWidth: 11),
        ]
    }

    /// A 168 pt porthole is 336 px at @2x (336 / 73 = 4 px a texel) and 504 px at @3x (504 / 73 = 6 px). Both are 2 pt.
    @Test func theGooseIsTwoPointsATexelOnEveryIPhone() {
        for (scale, pixels) in [(2.0, 4), (3.0, 6)] {
            #expect(Int(GooseTwinDialApertureView.portholeDiameter * scale) / GooseTwinDialApertureView.monolithSpan == pixels)
        }
        // The dial gives the porthole its whole size.
        #expect(GooseDialSize.pond >= CGFloat(GooseTwinDialApertureView.portholeDiameter))
    }

    /// The app's first start draws Today before the goose's pictures are read. The dial then has its whole size without it, and nothing in it
    /// moves when the goose comes.
    @Test func theDialStandsBeforeThereIsAGooseToDraw() {
        func size<Goose: View>(@ViewBuilder _ goose: @escaping () -> Goose) -> CGSize {
            UIHostingController(rootView: GooseDial(zone: .utc, dayStart: 1_772_928_000, isToday: false, now: 1_772_985_600, recovery: .loading,
                                                    read: { _ in [] }, openTimeline: {}, openPond: {}, pond: goose))
                .sizeThatFits(in: CGSize(width: 370, height: 2_000))
        }
        let without = size { EmptyView() }, with = size { Color.clear }
        #expect(without.height > 300 && without == with, "\(without) \(with)")
    }

    /// The rows above, read from `goose_twin_atlas.png` through the dial's own frame table, socket words and pose
    /// offsets (`GooseTwinPose.resolve`, `GooseTwinAtlasMapping.propOffset`): sprite rows per frame, the bicycle's
    /// lowest row, every row's half-width over every pose, and every hat's top. The SHA is the one both phones ship.
    @Test func theGooseRowsAreTheAtlasRows() throws {
        let atlas = try #require(GooseRaster.loadAtlasPng(url: try RepoFiles.url("ios/GooseiOS/Resources/Twin/goose_twin_atlas.png")))
        let cellSide = GooseTwinAtlasLut.charCellPx
        func cell(_ anim: TwinBaseAnim, _ frame: Int) -> [(x: Int, y: Int)] {
            let x0 = GooseTwinAtlasLut.animSrcX(anim, frame), y0 = GooseTwinAtlasLut.animSrcY(anim, frame)
            return (0..<cellSide).flatMap { y in (0..<cellSide).compactMap { x in atlas[x0 + x, y0 + y] >> 24 != 0 ? (x: x, y: y) : nil } }
        }
        func prop(_ prop: TwinProp, _ frame: Int) -> [(x: Int, y: Int)] {
            let side = GooseTwinAtlasLut.propSizePx(prop)
            let x0 = GooseTwinAtlasLut.propSrcX(prop, frame), y0 = GooseTwinAtlasLut.propSrcY(prop)
            return (0..<side).flatMap { y in (0..<side).compactMap { x in atlas[x0 + x, y0 + y] >> 24 != 0 ? (x: x, y: y) : nil } }
        }
        // `dilateAlphaMask4Neighbor`: the 1-texel rim.
        func rim(_ texels: [(x: Int, y: Int)]) -> [(x: Int, y: Int)] {
            var out = Set<[Int]>()
            for t in texels { for (dx, dy) in [(0, 0), (-1, 0), (1, 0), (0, -1), (0, 1)] { out.insert([t.x + dx, t.y + dy]) } }
            return out.map { (x: $0[0], y: $0[1]) }
        }
        func rows(_ texels: [(x: Int, y: Int)]) -> ClosedRange<Int>? {
            guard let top = texels.map({ $0.y }).min(), let bottom = texels.map({ $0.y }).max() else { return nil }
            return top...bottom
        }
        // The axis is between columns 19 and 20.
        func halfWidth(_ x: Int) -> Int { max(x + 1 - 20, 20 - x) }

        // Sprite rows.
        for frame in 0..<3 { #expect(rows(cell(.idlePerch, frame)) == 8...36, "IDLE f\(frame)") }
        #expect(rows(cell(.idlePerch, 3)) == Rows.raisedHeadTopRow...36)
        #expect(rows(rim(cell(.idlePerch, 0))) == Rows.standingRimTopRow...37)
        #expect(rows(cell(.honkJump, 0))?.lowerBound == Rows.honkTopRow)
        #expect(rows(cell(.honkJump, 2))?.lowerBound == Rows.honkTopRow)
        let goose = TwinBaseAnim.allCases.filter { $0 != .offWristSignpost }
        let lowest = goose.flatMap { anim in (0..<4).compactMap { rows(cell(anim, $0))?.upperBound } }.max()
        #expect(lowest == Rows.spriteBottomRow)

        // Every pose `GooseTwinPose.resolve` can give (any base loop, plus the honk frames), the bicycle on or off.
        var reach: [Int: Int] = [:]
        func add(_ texels: [(x: Int, y: Int)], dy: Set<Int>) {
            for y in dy { for dx in -2...2 { for t in texels { reach[t.y + y] = max(reach[t.y + y] ?? 0, halfWidth(t.x + dx)) } } }
        }
        let bikeFrames = GooseTwinAtlasLut.propFrameCount(.pixelRoadBicycle)
        var bikeBottom = Int.min
        for anim in goose {
            for frame in 0..<4 {
                var dy = Set<Int>()
                for gaze in -1...1 { for pet in [0, -1] { for crouch in [0, 2] {
                    for bob in (anim == .idlePerch && crouch == 0 ? [0, -1] : [0]) { dy.insert(gaze + pet + crouch + bob) }
                } } }
                let word = GooseTwinAtlasLut.socketWord(anim, frame)
                var shapes = [rim(cell(anim, frame))]
                for bikeFrame in 0..<bikeFrames {
                    let at = GooseTwinAtlasMapping.propOffset(.pixelRoadBicycle, socketWord: word)
                    let bike = prop(.pixelRoadBicycle, bikeFrame)
                    bikeBottom = max(bikeBottom, (bike.map { $0.y }.max() ?? 0) + at.y)
                    shapes.append(rim(bike).map { (x: $0.x + at.x, y: $0.y + at.y) })
                }
                for shape in shapes { add(shape, dy: dy) }
            }
        }
        for frame in 0..<4 {
            var dy = Set<Int>()
            for gaze in -1...1 { for pet in [0, -1] { for crouch in [0, 2] { dy.insert(gaze + pet + crouch - 4) } } }
            add(rim(cell(.honkJump, frame)), dy: dy)
        }
        #expect(bikeBottom == Rows.mountBottomRow)
        #expect(reach.keys.min() == Rows.gooseTopRow && reach.keys.max() == Rows.gooseBottomEdgeRow - 1)
        let measured = (Rows.gooseTopRow..<Rows.gooseBottomEdgeRow).map { reach[$0] ?? 0 }
        #expect(measured == Rows.gooseHalfWidthByRow, "\(measured)")

        // Every hat's top: the raised head (IDLE f3) at rest with bob, gaze and pet, and every honk frame jumping.
        for top in Rows.headPropTops {
            let frames: [(TwinBaseAnim, Int)] = top.pose == .rest
                ? [(TwinBaseAnim.idlePerch, 3)] : (0..<4).map { (TwinBaseAnim.honkJump, $0) }
            let dy = top.pose == .rest ? -3 : -6
            var best: (row: Int, halfWidth: Int)?
            for (anim, frame) in frames {
                let word = GooseTwinAtlasLut.socketWord(anim, frame)
                for propFrame in 0..<GooseTwinAtlasLut.propFrameCount(top.prop) {
                    let shape = rim(prop(top.prop, propFrame))
                    for dx in -2...2 {
                        let at = GooseTwinAtlasMapping.propOffset(top.prop, socketWord: word, charX: dx, charY: dy)
                        let placed = shape.map { (x: $0.x + at.x, y: $0.y + at.y) }
                        guard let row = placed.map({ $0.y }).min() else { continue }
                        let width = placed.filter { $0.y == row }.map { halfWidth($0.x) }.max() ?? 0
                        if let kept = best, row > kept.row || (row == kept.row && width <= kept.halfWidth) { continue }
                        best = (row, width)
                    }
                }
            }
            #expect(best?.row == top.topEdgeRow && best?.halfWidth == top.halfWidth, "\(top.prop) \(top.pose): \(String(describing: best))")
        }
    }
}
