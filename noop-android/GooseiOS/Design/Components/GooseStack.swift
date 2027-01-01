import GooseAppState
import GooseBiohack
import SwiftUI

/// Several plots on one axis, one under the other, with one pair of beams through all of them. The twin of `GooseStack.kt`:
/// same name, same parameters.
///
/// The plots run over the same span, each on its own axis: one can have a clock and the next days. It draws the beams, a mark and
/// the times once. The plots, lanes and trend lanes inside it leave theirs out. A finger on
/// any of them moves the one beam, and each that can be read shows its own value at that place.
///
/// - `read`: any value that no plot inside shows for itself, with the time or the date. The stack says the place by itself. It
///   says "No reading" only when this gives nothing there.
/// - `spoken`: what a screen reader calls the stack. Without it, its span, from edge to edge. It always says the names of the beams
///   and of a mark, and steps along the axis.
/// - `today`: over several days, whether the date under a finger needs its year. Without it the year is always there.
/// - `plots`: each has its own name, value and scale. They stand 24 apart. One with nothing to show gives its own frame a
///   reason, and the others go on.
/// - `events`: a `GooseEventLine` on the same clock.
struct GooseStack<Plots: View, Events: View>: View {
    private let axis: GooseChartAxis
    private let beams: [GooseBeam]
    private let read: ((GoosePlotPosition) -> GoosePlotReading?)?
    private let spoken: String?
    private let today: PkLocalDate?
    private let plots: Plots
    private let events: Events

    @State private var finger = GoosePlotFinger()

    init(axis: GooseChartAxis, beams: [GooseBeam] = [], read: ((GoosePlotPosition) -> GoosePlotReading?)? = nil,
         spoken: String? = nil, today: PkLocalDate? = nil, @ViewBuilder plots: () -> Plots,
         @ViewBuilder events: () -> Events) {
        self.axis = axis
        self.beams = beams
        self.read = read
        self.spoken = spoken
        self.today = today
        self.plots = plots()
        self.events = events()
    }

    var body: some View {
        let shown = axis.shown(beams)
        let ticks = axis.ticks()
        let cursor = GoosePlotCursor(span: GoosePlotSpan(own: axis), read: read, part: .stack, today: today)
        let me = ObjectIdentifier(finger)
        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
            GoosePlotTopLine(unit: "", axis: axis, beams: shown, finger: finger)
                .overlay {
                    GoosePlotReader(name: spoken ?? axis.spanned(today: today), beams: shown, cursor: cursor, finger: finger,
                                    plot: me)
                }
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                VStack(alignment: .leading, spacing: GooseSpacing.s24) { plots }
                events
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .environment(\.gooseStackPlace, GooseStackPlace(finger: finger, reads: read != nil, axis: axis))
            .background { GooseBeams(axis: axis, beams: shown, finger: finger) }
            if !ticks.isEmpty { GoosePlotTicks(axis: axis, ticks: ticks) }
        }
        .overlay(alignment: .topLeading) {
            GoosePlotReadout(cursor: cursor, finger: finger, plot: me)
        }
        .accessibilityElement(children: .contain)
    }
}

extension GooseStack where Events == EmptyView {
    init(axis: GooseChartAxis, beams: [GooseBeam] = [], read: ((GoosePlotPosition) -> GoosePlotReading?)? = nil,
         spoken: String? = nil, today: PkLocalDate? = nil, @ViewBuilder plots: () -> Plots) {
        self.init(axis: axis, beams: beams, read: read, spoken: spoken, today: today, plots: plots, events: { EmptyView() })
    }
}
