import SwiftUI

public enum LiveHRPageIntent { case strap }

public struct LiveHRPage: View {
    let read: StressRead
    let send: (LiveHRPageIntent) -> Void
    public init(read: StressRead, send: @escaping (LiveHRPageIntent) -> Void) {
        self.read = read
        self.send = send
    }
    public var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Live heart rate").font(FoodType.sectionTitle)
            FoodDotMatrixFigure(text: read.bpm.map(String.init), unit: "bpm", heightPt: 56)
            Text(read.status).font(FoodType.body).foregroundStyle(FoodTokens.textSecondary())
            if let time = VitalTimeAxis(points: read.live.flatMap { $0 }, zone: read.timeZone) {
                VitalTrace(segments: read.live, time: time)
            }
            if read.canOpenStrap { Button("Strap") { send(.strap) }.frame(minHeight: 44) }
        }.foregroundStyle(FoodTokens.textPrimary)
    }
}
