import SwiftUI
import GooseDesignSystem

public enum LatestCaffeineSheetIntent { case close }

public struct LatestCaffeineSheet: View {
    public struct Read {
        let latest, bedtime: String
        let doseMg, atBedMg, halfLifeHours, thresholdMg: String
        let passed: Bool

        public init(latest: String, bedtime: String, doseMg: String, atBedMg: String,
                    halfLifeHours: String, thresholdMg: String, passed: Bool) {
            self.latest = latest
            self.bedtime = bedtime
            self.doseMg = doseMg
            self.atBedMg = atBedMg
            self.halfLifeHours = halfLifeHours
            self.thresholdMg = thresholdMg
            self.passed = passed
        }
    }

    private let read: Read
    private let send: (LatestCaffeineSheetIntent) -> Void

    public init(read: Read, send: @escaping (LatestCaffeineSheetIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    Text("Latest caffeine").font(FoodType.pageTitle)
                    Spacer()
                    Button { send(.close) } label: {
                        Image(systemName: "xmark").frame(width: 44, height: 44)
                    }.accessibilityLabel("Close")
                }
                fact("Latest time", read.latest)
                if read.passed { Text("That time has passed").font(FoodType.detail) }
                fact("Last oral dose", read.doseMg)
                fact("Target at bed", read.thresholdMg)
                fact("Bedtime", read.bedtime)
                fact("From logged doses at bed", read.atBedMg)
                fact("Half-life", read.halfLifeHours)
                Text("The time estimate models one dose of the last recorded size. It leaves bedtime unchanged.")
                    .font(FoodType.detail).foregroundStyle(FoodTokens.textSecondary())
            }.padding(20)
        }
        .foregroundStyle(FoodTokens.textPrimary)
        .background(FoodTokens.sheet)
    }

    @ViewBuilder
    private func fact(_ label: String, _ value: String) -> some View {
        Divider().overlay(FoodTokens.line())
        HStack {
            Text(label).font(FoodType.rowTitle)
            Spacer()
            Text(value).font(FoodType.body).foregroundStyle(FoodTokens.textSecondary())
        }.frame(minHeight: 36)
    }
}
