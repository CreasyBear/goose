import SwiftUI

public struct MarkerRead: Sendable {
    public struct Draw: Sendable {
        public let key, name, day, unit: String
        public let value: Double?
        public let text, previousDay: String?
        public let change: Double?

        public init(key: String, name: String, day: String, unit: String, value: Double?,
                    text: String?, previousDay: String?, change: Double?) {
            self.key = key
            self.name = name
            self.day = day
            self.unit = unit
            self.value = value
            self.text = text
            self.previousDay = previousDay
            self.change = change
        }

        private func number(_ value: Double) -> String {
            let raw = String(value)
            return raw.hasSuffix(".0") ? String(raw.dropLast(2)) : raw
        }

        var result: String {
            let reading = value.map(number) ?? text ?? "—"
            return unit.isEmpty ? reading : "\(reading) \(unit)"
        }

        var spokenResult: String {
            guard value == nil else { return result }
            let operators = [("<=", "Less than or equal to"), (">=", "Greater than or equal to"),
                             ("≤", "Less than or equal to"), ("≥", "Greater than or equal to"),
                             ("<", "Less than"), (">", "Greater than")]
            let label = result.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let (symbol, words) = operators.first(where: { label.hasPrefix($0.0) }) else { return result }
            return words + " " + label.dropFirst(symbol.count).trimmingCharacters(in: .whitespaces)
        }

        var delta: String? {
            guard value != nil, let change, let previousDay, !unit.isEmpty else { return nil }
            return "\(change > 0 ? "+" : "")\(number(change)) \(unit) vs \(previousDay)"
        }
    }

    let histories: [[Draw]]
    let selected: String?
    public init(draws: [Draw], selected: String?) {
        let grouped = Dictionary(grouping: draws, by: \.key)
        self.histories = grouped.keys.sorted().compactMap { grouped[$0] }
        self.selected = selected.flatMap { grouped[$0] == nil ? nil : $0 } ?? grouped.keys.sorted().first
    }
}

public enum MarkerLibraryIntent { case select(String) }

public struct MarkerLibrary: View {
    let read: MarkerRead
    let send: (MarkerLibraryIntent) -> Void

    public init(read: MarkerRead, send: @escaping (MarkerLibraryIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s8) {
            if read.histories.isEmpty {
                Text("No results yet").font(.headline)
                Text("Import a lab file to see each marker over time, with the unit and date from your report.")
                    .foregroundStyle(BehavioursDesign.textSecondary)
            } else {
                ForEach(read.histories.indices, id: \.self) { index in
                    let draws = read.histories[index]
                    if let last = draws.last {
                        Button {
                            send(.select(last.key))
                        } label: {
                            HStack {
                                Text(last.name)
                                Spacer()
                                Text(last.result).monospacedDigit().accessibilityLabel(last.spokenResult)
                                Image(systemName: last.key == read.selected ? "chevron.down" : "chevron.right")
                                    .font(.caption)
                            }
                            .frame(minHeight: BehavioursDesign.minTapTarget)
                            .contentShape(Rectangle())
                        }
                        .accessibilityIdentifier("marker.\(last.key)")
                        if read.selected == last.key {
                            ForEach(draws.indices.reversed(), id: \.self) { i in
                                let draw = draws[i]
                                let date = Text(draw.day)
                                let result = Text(draw.result).accessibilityLabel(draw.spokenResult)
                                VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                                    ViewThatFits(in: .horizontal) {
                                        HStack {
                                            date.fixedSize(horizontal: true, vertical: false)
                                            Spacer()
                                            result.fixedSize(horizontal: true, vertical: false)
                                        }
                                        VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                                            date
                                            result
                                        }
                                    }
                                    if let delta = draw.delta {
                                        Text(delta).accessibilityIdentifier("marker.delta.\(draw.key).\(draw.day)")
                                    }
                                }
                                .font(.subheadline.monospacedDigit())
                                .foregroundStyle(BehavioursDesign.textSecondary)
                                .padding(.vertical, BehavioursDesign.s4)
                            }
                        }
                        BehavioursRowHairline()
                    }
                }
            }
        }
        .buttonStyle(BehavioursPressButtonStyle())
        .foregroundStyle(BehavioursDesign.textPrimary)
    }
}
