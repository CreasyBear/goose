import SwiftUI

public enum BreathePageIntent { case select(Int), start, stop, length(Int), vibration(Bool) }

public struct BreathePage: View {
    let read: StressRead
    let send: (BreathePageIntent) -> Void
    public init(read: StressRead, send: @escaping (BreathePageIntent) -> Void) {
        self.read = read
        self.send = send
    }
    public var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text("Breathing").font(FoodType.sectionTitle)
                Spacer()
                Text(read.elapsed).font(FoodType.value)
            }
            ZStack {
                Circle().stroke(FoodTokens.line(), lineWidth: 1)
                Circle().stroke(FoodTokens.textPrimary, lineWidth: 3).scaleEffect(0.58 + 0.39 * read.expansion)
                Text(read.phase).font(FoodType.rowTitle).multilineTextAlignment(.center)
            }.frame(height: 200).frame(maxWidth: .infinity)
            Picker("Pattern", selection: Binding(get: { read.selected }, set: { send(.select($0)) })) {
                ForEach(read.patterns.indices, id: \.self) { i in Text(read.patterns[i]).tag(i) }
            }.pickerStyle(.menu).disabled(read.running)
            Picker("Length", selection: Binding(get: { read.minutes }, set: { send(.length($0)) })) {
                ForEach([1, 3, 5, 10], id: \.self) { Text("\($0) min").tag($0) }
            }.pickerStyle(.segmented).disabled(read.running)
            Toggle("Vibration", isOn: Binding(get: { read.vibrate }, set: { send(.vibration($0)) }))
            Button {
                send(read.running ? .stop : .start)
            } label: {
                Text(read.running ? "Stop breathing" : "Start breathing")
                    .font(FoodType.button).foregroundStyle(FoodTokens.textOnMain)
                    .frame(maxWidth: .infinity, minHeight: 52).background(FoodTokens.textPrimary, in: Capsule())
            }.buttonStyle(.plain).disabled(read.patterns.isEmpty)
                .accessibilityIdentifier("stress.breathe.toggle")
            Text("Works without a strap.").font(FoodType.detail).foregroundStyle(FoodTokens.textSecondary())
        }.foregroundStyle(FoodTokens.textPrimary)
    }
}
