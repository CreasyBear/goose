import GooseAppState
import struct GooseAppState.TrendsRead
import GooseBiohack
import GooseScreens
import SwiftUI

/// The page reads the same measured lanes as the secondary composite instruments.
enum ExposurePhysiologyCard {
    static func plotHeight(_ model: ExposurePhysiologyModel, hidden: Set<String>) -> CGFloat {
        CGFloat(model.activeLanes.count) * 58 + (model.exposurePlot(hidden: hidden) == nil ? 0 : 70) + 52
    }

    static func metricKey(_ lane: ExposurePhysiologyModel.PhysioLane) -> String {
        switch lane.lane {
        case .recovery: "recovery"
        case .sleep: "sleep_total_min"
        case .hrv: "hrv"
        case .restingHr: "rhr"
        case .spo2: "spo2"
        case nil: "strain"
        }
    }

    static func projection(_ model: ExposurePhysiologyModel, read: TrendsRead,
                           index: Int?, changes: String, theme: GooseSwiftUITheme) -> GooseScreens.TrendsRead {
        let axis = (0..<model.days).map { GooseFormat.monthDay(model.startDay.plusDays(Int64($0))) }
        var plots: [TrendPlot] = []
        if let id = read.compoundId {
            let level = model.series(id)?.percent ?? []
            plots.append(TrendPlot(TrendsCompoundColors.name(id), unit: "% of peak", values: level, line: level,
                                   note: level.isEmpty ? "No estimate" : "Estimated daily level", tint: theme.color(TrendsCompoundColors.role(id, in: model.roles))))
        }
        for lane in model.physiology {
            let raw = lane.values.map { $0.isFinite ? Double($0) : nil }
            let line = lane.rolling7.map { $0.isFinite ? Double($0) : nil }
            let labels = raw.indices.map { day in
                lane.text(at: day).map { $0 + (lane.lane == nil ? lane.unit : "") + model.suffix(lane, at: day) } ?? model.missingWords(lane, at: day)
            }
            let count = model.finished(lane).count
            let note = !lane.hasData ? "No readings" : "\(count) of \(model.days) days"
            plots.append(TrendPlot(lane.title, unit: lane.sampleUnit, values: raw, line: line, labels: labels,
                                   note: note, tint: theme.color(lane.role)))
        }
        return .init(days: model.days, axis: axis, plots: plots,
                     options: model.compounds.map { TrendChoice($0, TrendsCompoundColors.name($0)) },
                     current: read.compoundId, index: index, changes: changes)
    }
}
