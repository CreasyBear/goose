import GooseAppState
import GooseBiohack
import SwiftUI

/// The 36h Timeline's axis: the 24 hours before an anchor instant and the 12 after it, 129,600 seconds in all. The
/// anchor is now on the present day and a past day's own last second otherwise. Nothing here is ever clamped to a day.
struct GooseTimelineDomain: Equatable, Sendable {
    static let title = "36h Timeline"
    static let pastSeconds: Int64 = 86_400
    static let futureSeconds: Int64 = 43_200
    static let spanSeconds: Int64 = pastSeconds + futureSeconds
    /// Hours from the anchor at which the ruler puts a tick.
    static let tickHours = [-24, -18, -12, -6, 0, 6, 12]

    let anchorEpochSec: Int64

    init(anchorEpochSec: Int64) { self.anchorEpochSec = anchorEpochSec }

    /// The live query's own window (`GooseCircadianWindow`), so the screen and the read agree to the second.
    init(_ window: GooseCircadianWindow) { anchorEpochSec = window.range.lowerBound + Self.pastSeconds }

    var range: Range<Int64> {
        let (start, startOverflow) = anchorEpochSec.subtractingReportingOverflow(Self.pastSeconds)
        let (end, endOverflow) = anchorEpochSec.addingReportingOverflow(Self.futureSeconds)
        return (startOverflow ? .min : start)..<(endOverflow ? .max : end)
    }
    var domainMs: ClosedRange<Int64> { (range.lowerBound * 1_000)...(range.upperBound * 1_000) }

    /// Drawing and hit testing reserve identical space for the four sleep labels and HR ticks.
    static func plotRect(width: CGFloat, projected: Bool) -> CGRect {
        let left: CGFloat = 42
        let right: CGFloat = projected ? 48 : 34
        return CGRect(x: left, y: 0, width: max(1, width - left - right), height: 1)
    }

    var anchorFraction: Double { Double(Self.pastSeconds) / Double(Self.spanSeconds) }

    /// Where `epochSec` sits on the axis: 0 at 24 hours before the anchor, 1 at 12 hours after. Not clamped.
    func fraction(_ epochSec: Int64) -> Double {
        let window = range
        return (Double(epochSec) - Double(window.lowerBound)) / max(1, Double(window.upperBound) - Double(window.lowerBound))
    }

    func epochSec(atFraction fraction: Double) -> Int64 {
        let window = range
        guard fraction.isFinite else { return window.lowerBound }
        let span = window.upperBound - window.lowerBound
        return window.lowerBound + Int64((min(max(fraction, 0), 1) * Double(span)).rounded())
    }

    func x(_ epochSec: Int64, in rect: CGRect) -> CGFloat { rect.minX + CGFloat(fraction(epochSec)) * rect.width }

    /// `−24h`, `−6h`, `Now`, `+12h`: the ruler's own words for an hour offset.
    static func tickLabel(hours: Int, anchorWord: String) -> String {
        hours == 0 ? anchorWord : "\(hours > 0 ? "+" : "−")\(abs(hours))h"
    }
}

/// The ruler along the top of the timeline: a tick every six hours labelled by its distance from the anchor, and the
/// anchor's own clock time.
enum GooseTimelineRuler {
    static let height: CGFloat = 20
    static let bottomAxisHeight: CGFloat = 22

    static func draw(_ gc: GraphicsContext, in rect: CGRect, plot: CGRect, domain: GooseTimelineDomain, anchorWord: String,
                     bedEpochSec: Int64? = nil, timeZone: TimeZone, theme: GooseSwiftUITheme) {
        let font = GooseFonts.font(GooseTypeRole.coordinate.spec, fixedSize: 11)
        let anchorX = domain.x(domain.anchorEpochSec, in: rect)
        let bedX = bedEpochSec.map { domain.x($0, in: rect) }

        for hours in GooseTimelineDomain.tickHours {
            let epoch = domain.anchorEpochSec + Int64(hours) * 3_600
            let x = domain.x(epoch, in: rect)
            let isAnchor = hours == 0
            // The tick runs down through every band as a faint rule; the anchor's is the now line.
            gc.fill(Path(CGRect(x: x - 0.25, y: plot.minY, width: 0.5, height: plot.height)),
                    with: .color(theme.color(isAnchor ? .lineNow : .borderGraticuleFaint, opacity: isAnchor ? 0.7 : 1)))
            if !isAnchor, let bedX, abs(x - bedX) < 26 { continue }
            let words = isAnchor
                ? "\(anchorWord) · \(GooseFormat.clock24(epoch, timeZone))"
                : GooseTimelineDomain.tickLabel(hours: hours, anchorWord: anchorWord)
            let text = gc.resolve(Text(words).font(font).monospacedDigit()
                .foregroundStyle(theme.color(isAnchor ? .contentPrimary : .contentTertiary)))
            let width = text.measure(in: rect.size).width
            let centre = min(max(x, rect.minX + width / 2), rect.maxX - width / 2)
            if !isAnchor && abs(centre - anchorX) < 52 { continue }
            gc.draw(text, at: CGPoint(x: centre, y: rect.midY), anchor: .center)
        }

        if let bedX, bedX >= rect.minX, bedX <= rect.maxX, abs(bedX - anchorX) >= 44 {
            let bedText = gc.resolve(Text("Bed").font(font).foregroundStyle(theme.color(.lineBedtime)))
            let bw = bedText.measure(in: rect.size).width
            gc.draw(bedText, at: CGPoint(x: min(max(bedX, rect.minX + bw / 2), rect.maxX - bw / 2), y: rect.midY), anchor: .center)
        }
    }

    /// Bottom 36-hour graduated clock-time tick ruler (`implementation-spec.md` §02: hourly ticks + 6-hour 24h clock labels).
    static func drawBottomClockAxis(_ gc: GraphicsContext, in rect: CGRect, domain: GooseTimelineDomain,
                                    timeZone: TimeZone, theme: GooseSwiftUITheme) {
        let axisFont = GooseFonts.font(GooseTypeRole.axisTabular.spec, fixedSize: 10)
        gc.fill(Path(CGRect(x: rect.minX, y: rect.minY, width: rect.width, height: 0.5)),
                with: .color(theme.color(.borderGraticuleFaint)))

        let startHourEpoch = (domain.range.lowerBound / 3_600) * 3_600
        var tickEpoch = startHourEpoch
        while tickEpoch <= domain.range.upperBound {
            if tickEpoch >= domain.range.lowerBound {
                let x = domain.x(tickEpoch, in: rect)
                var cal = Calendar(identifier: .gregorian)
                cal.timeZone = timeZone
                let localHour = cal.component(.hour, from: Date(timeIntervalSince1970: TimeInterval(tickEpoch)))
                let isSixHour = localHour % 6 == 0
                let isThreeHour = localHour % 3 == 0
                let tickH: CGFloat = isSixHour ? 6 : (isThreeHour ? 4 : 2.5)
                gc.fill(
                    Path(CGRect(x: x - 0.35, y: rect.minY, width: 0.7, height: tickH)),
                    with: .color(theme.color(isSixHour ? .contentSecondary : .borderGraticuleFaint))
                )
                if isSixHour {
                    let lbl = gc.resolve(
                        Text(String(format: "%02d:00", localHour))
                            .font(axisFont)
                            .monospacedDigit()
                            .foregroundStyle(theme.color(.contentSecondary))
                    )
                    let lw = lbl.measure(in: rect.size).width
                    let clampedX = min(max(x, rect.minX + lw * 0.5), rect.maxX - lw * 0.5)
                    gc.draw(lbl, at: CGPoint(x: clampedX, y: rect.maxY), anchor: .bottom)
                }
            }
            tickEpoch += 3_600
        }
    }
}
