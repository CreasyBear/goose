import SwiftUI

public struct HealthspanRead: Sendable {
    let age: String?
    let example: Bool
    let profileAge: String?
    let nights: Int?
    let needed: Int
    let source: String
    let detail: String
    let rows: [VitalLine]
    public init(age: String?, profileAge: String?, nights: Int?, needed: Int,
                source: String, detail: String, rows: [VitalLine], example: Bool = false) {
        self.age = age
        self.example = example
        self.profileAge = profileAge
        self.nights = nights
        self.needed = needed
        self.source = source
        self.detail = detail
        self.rows = rows
    }
}

public enum HealthspanPageIntent { case metric(String), profile }

public struct HealthspanPage: View {
    let read: HealthspanRead
    let send: (HealthspanPageIntent) -> Void
    public init(read: HealthspanRead, send: @escaping (HealthspanPageIntent) -> Void) {
        self.read = read
        self.send = send
    }
    public var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(read.source).font(FoodType.body).foregroundStyle(FoodTokens.textSecondary())
                .accessibilityIdentifier("healthspan.source")
            Text(read.example ? "Example body age" : "Body age").font(FoodType.body)
            FoodDotMatrixFigure(text: read.age, unit: "years", heightPt: 56)
            Text(read.detail).font(FoodType.body).fixedSize(horizontal: false, vertical: true)
            Text("Recorded by your strap").font(FoodType.sectionTitle).padding(.top)
            if let nights = read.nights {
                Text("\(nights) of \(read.needed) nights").font(FoodType.value)
                ProgressView(value: Double(min(nights, read.needed)), total: Double(read.needed)).tint(FoodTokens.good)
            } else {
                Text("Night count unavailable").font(FoodType.body)
            }
            Text("Measurements").font(FoodType.sectionTitle).padding(.top)
            VStack(spacing: 0) {
                ForEach(read.rows) { line in VitalRow(line: line) { send(.metric($0)) } }
            }
            Button { send(.profile) } label: {
                HStack {
                    Text("Profile").font(FoodType.rowTitle)
                    Spacer()
                    Text(read.profileAge.map { "\($0) years" } ?? "Age not entered")
                    Image(systemName: "chevron.right").font(.caption)
                }.frame(minHeight: 44).contentShape(Rectangle())
            }.buttonStyle(.plain)
            DisclosureGroup("How it is worked out") {
                Text("Goose estimates body age from recorded sleep, activity and fitness over six months. Imported nights are shown separately. Age and sex come from Profile.").font(FoodType.body)
            }
        }.foregroundStyle(FoodTokens.textPrimary)
    }
}
