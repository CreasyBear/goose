import SwiftUI

public enum HealthPrivacyPageIntent { case settings, back }

public struct HealthPrivacyPage: View {
    let read: DataSettingsRead
    let send: (HealthPrivacyPageIntent) -> Void

    public init(read: DataSettingsRead, send: @escaping (HealthPrivacyPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            if let restriction = read.restriction {
                Text(restriction)
            } else {
                Text("Goose can request").font(.headline)
                Text("Apple Health keeps your read permissions private. Check each category in Health.")
                    .foregroundStyle(BehavioursDesign.textSecondary)
                    .accessibilityIdentifier("privacyHealth.readAccess")
                category("Sleep", "Sleep times and stages")
                category("Workouts", "Sessions, steps and energy")
                category("Heart health", "Heart rate, resting rate, HRV and VO₂ max")
                category("Other vitals", "Oxygen, breathing rate and body temperature")
                category("Body measurements", "Weight, body fat, lean mass and BMI")
                Text("Sharing with Apple Health").font(.headline).padding(.top, BehavioursDesign.s12)
                if let status = read.status { Text(status).accessibilityIdentifier("privacyHealth.sharing") }
                Text("Review access in Settings → Privacy & Security → Health → Goose. Turning off access leaves earlier imports on this phone.")
                    .foregroundStyle(BehavioursDesign.textSecondary)
                if let notice = read.notice { Text(notice) }
                DataAction(title: "Open iOS Settings", id: "privacyHealth.openSettings", enabled: read.canOpenSettings) { send(.settings) }
            }
            DataAction(title: "Back", id: "privacyHealth.back", enabled: true) { send(.back) }
        }
    }

    private func category(_ title: String, _ detail: String) -> some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
            Text(title).font(.body.weight(.medium))
            Text(detail).font(.subheadline).foregroundStyle(BehavioursDesign.textSecondary)
        }.frame(minHeight: BehavioursDesign.minTapTarget)
    }
}
