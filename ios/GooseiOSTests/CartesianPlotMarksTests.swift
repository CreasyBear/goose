import CoreGraphics
import Foundation
import GooseAppState
import SwiftUI
import Testing
@testable import GooseiOS

/// What the Cartesian engine marks on a lane, read from its own functions: where the scrub reticles sit on a stack,
/// which bars a stack draws, and the ink of a lane's caption (grey unless a screen says whose lane it is).
@MainActor
struct CartesianPlotMarksTests {
    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }
        return root
    }

    /// Two series of daily bars at `0`, `1 000` and `2 000` ms, in a 200 × 100 pt value rect.
    private static func lane(_ mode: PlotSpec.Mode, _ a: [Double?], _ b: [Double?])
        -> (lane: CartesianResolvedLane, projection: CartesianProjection) {
        func series(_ values: [Double?], _ source: String, _ signal: GooseColorRole) -> PlotSpec.Lane {
            PlotSpec.Lane(samples: values.enumerated().map {
                PlotSpec.Sample(utcMs: Int64($0.offset) * 1_000, value: $0.element, source: source, unit: "%")
            }, signal: signal)
        }
        let plot = PlotSpec(mode: mode, domain: 0...2_000,
                            lanes: [series(a, "a", .signalRecoveryHigh), series(b, "b", .signalSleep)], spoken: "Stack")
        let trace = CorePlotTrace(plot)
        let bounds = trace.yBounds(for: plot) ?? 0...1
        let resolved = CartesianResolvedLane(lane: CompositePlotSpec.Lane(id: "stack", plot: plot), trace: trace,
                                             yBounds: bounds)
        return (resolved, CartesianProjection(domain: 0...2_000, rect: CGRect(x: 0, y: 0, width: 200, height: 100),
                                              yBounds: bounds))
    }

    // MARK: - Reticles

    @Test func aStackedBarsReticleSitsOnTheTopOfTheStack() throws {
        let (lane, projection) = Self.lane(.stackedBars, [10, 30, 5], [20, 50, 0])
        // The y axis is the stack's sum: the tallest stack is 30 + 50 = 80.
        #expect(lane.yBounds == 0...80)

        // On day 1 the stack is 30 + 50: one reticle, on its top, in the colour of the top segment (series b).
        let day1 = CartesianNeedle.reticles(lane, projection: projection, at: 1_000, domain: 0...2_000)
        #expect(day1.count == 1)
        let top = try #require(day1.first)
        #expect(top.point.y == projection.y(80))
        #expect(top.point.x == projection.x(1_000))
        #expect(top.series == 1)
        // Not on either series' own value.
        #expect(top.point.y != projection.y(30) && top.point.y != projection.y(50))

        // A needle between two bars reads the nearer one: 1 400 ms is nearer day 1.
        #expect(CartesianNeedle.reticles(lane, projection: projection, at: 1_400, domain: 0...2_000) == day1)

        // On day 2 series b is zero and draws no segment: the stack top is series a's 5, ringed in a's colour.
        let day2 = try #require(CartesianNeedle.reticles(lane, projection: projection, at: 2_000, domain: 0...2_000).first)
        #expect(day2.point.y == projection.y(5))
        #expect(day2.series == 0)
    }

    @Test func aDayWithEveryShareAtZeroRestsItsReticleOnZero() throws {
        let (lane, projection) = Self.lane(.stackedBars, [0, 30, 5], [0, 50, 0])
        let reticles = CartesianNeedle.reticles(lane, projection: projection, at: 0, domain: 0...2_000)
        #expect(reticles.count == 1)
        #expect(try #require(reticles.first).point.y == projection.y(0))
    }

    @Test func aLineLaneKeepsOneReticlePerSeriesOnItsOwnValue() {
        let (lane, projection) = Self.lane(.line, [10, 30, 5], [20, 50, 0])
        let reticles = CartesianNeedle.reticles(lane, projection: projection, at: 1_000, domain: 0...2_000)
        #expect(reticles.map(\.series) == [0, 1])
        #expect(reticles.map(\.point.y) == [projection.y(30), projection.y(50)])
    }

    @Test func aStackReticleIsRingedInItsSegmentsPaintAndALineReticleKeepsItsRole() {
        let theme = GooseSwiftUITheme.standard
        let palette = theme.roles.compoundPalette
        func plot(_ mode: PlotSpec.Mode) -> PlotSpec {
            PlotSpec(mode: mode, domain: 0...1_000, lanes: [
                PlotSpec.Lane(samples: [], signal: .signalRecoveryHigh, compoundSlot: 3),
                PlotSpec.Lane(samples: [], signal: .signalSleep),
            ], spoken: "Rings")
        }
        // A stack segment is painted in its compound slot (`CartesianLaneRender.color`): its reticle ring matches it.
        let stack = plot(.stackedBars)
        #expect(CartesianNeedle.ringColor(stack, series: 0, theme: theme) == Color(goose: palette[3]))
        #expect(CartesianNeedle.ringColor(stack, series: 0, theme: theme)
                == theme.color(.signalRecoveryHigh, compoundSlot: 3))
        // A series with no slot is its role either way.
        #expect(CartesianNeedle.ringColor(stack, series: 1, theme: theme) == theme.color(.signalSleep))
        // Every other mode keeps the ring it always had: the series' role, slot or not.
        for mode in [PlotSpec.Mode.line, .distribution, .stage] {
            #expect(CartesianNeedle.ringColor(plot(mode), series: 0, theme: theme) == theme.color(.signalRecoveryHigh))
        }
    }

    // MARK: - Bars

    @Test func aZeroBarDrawsNothingAndItsNeighboursKeepTheirWidth() throws {
        let (lane, projection) = Self.lane(.stackedBars, [10, 30, 5], [20, 0, 40])
        let render = CartesianLaneRender(model: lane.lane.plot, trace: lane.trace, projection: projection, style: .auto,
                                         theme: .standard, displayScale: 3)
        let rects = GooseCartesianPlotRenderers.barRects(render, stacked: true)
        #expect(rects.count == 2)
        // Series a draws all three days; series b draws days 0 and 2 only: no rectangle, not even a hairline, on day 1.
        #expect(rects[0].count == 3)
        #expect(rects[1].count == 2)
        #expect(zip(rects[1].map(\.midX), [projection.x(0), projection.x(2_000)]).allSatisfy { abs($0 - $1) < 1e-9 })
        #expect(!rects[1].contains { abs($0.midX - projection.x(1_000)) < 0.5 })
        // The zero keeps its slot: every bar of both series is three slots wide at 72 %, 200 / 3 × 0.72 = 48 pt.
        let width = projection.rect.width / 3 * 0.72
        for rect in rects.flatMap({ $0 }) { #expect(abs(rect.width - width) < 1e-9, "\(rect)") }
        // Day 1's stack is series a's 30 alone; day 2's b segment stacks on a's 5.
        #expect(abs(rects[0][1].minY - projection.y(30)) < 1e-9)
        #expect(abs(rects[1][1].minY - projection.y(45)) < 1e-9 && abs(rects[1][1].maxY - projection.y(5)) < 1e-9)
    }

    // MARK: - Caption

    @Test func aLaneCaptionIsGreyUnlessTheLaneGivesItAColour() {
        let theme = GooseSwiftUITheme.standard
        let plot = Self.lane(.line, [10, 30, 5], [20, 50, 0]).lane.lane.plot
        let grey = CompositePlotSpec.Lane(id: "hrv", title: "HRV", unit: "47 ms", plot: plot)
        #expect(grey.captionColor == nil)
        #expect(grey.captionInk(theme) == theme.roles[.coreMeta])
        #expect(grey.caption == "HRV · 47 ms")
        #expect(CompositePlotSpec.Lane(id: "bare", plot: plot).caption == nil)

        let ink = theme.roles.compoundPalette[3]
        let coloured = grey.captioned(ink)
        #expect(coloured.captionColor == ink)
        #expect(coloured.captionInk(theme) == ink)
        #expect(coloured.caption == grey.caption && coloured.id == grey.id && coloured.style == grey.style)
        #expect(coloured.captioned(nil).captionInk(theme) == theme.roles[.coreMeta])

        // The composite keeps it when it moves a lane onto its own domain, and when a screen maps its lanes.
        let composite = CompositePlotSpec(domain: 0...4_000, lanes: [coloured, grey], spoken: "Two")
        #expect(composite.lanes[0].plot.domain == 0...4_000)
        #expect(composite.lanes.map(\.captionColor) == [ink, nil])
        let mapped = composite.mapLanes { index, lane in index == 1 ? lane.captioned(ink) : lane }
        #expect(mapped.lanes.map(\.captionColor) == [ink, ink])
        #expect(mapped.lanes.map(\.id) == composite.lanes.map(\.id) && mapped.spoken == composite.spoken)
    }

}
