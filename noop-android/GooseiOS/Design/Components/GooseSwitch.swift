import GooseAppState
import SwiftUI

/// On or off, 52 by 32. On is Good, off is Pressed. The twin of `GooseSwitch.kt`.
///
/// It shows `isOn` and holds nothing itself, so give it the stored state: when a save fails, that state goes back and the
/// switch with it. `spoken` names what it turns on. In a row use `GooseListRow` with `toggle`: there the whole row flips it.
struct GooseSwitch: View {
    /// The least a finger needs, both ways.
    private static let tapTarget: CGFloat = 44

    let isOn: Bool
    var enabled = true
    let spoken: String
    let change: (Bool) -> Void

    var body: some View {
        Toggle(isOn: Binding(get: { isOn }, set: { change($0) })) {
            GooseSwitchFace(isOn: isOn, enabled: enabled)
                .frame(minHeight: Self.tapTarget)
                .contentShape(Rectangle())
        }
        .toggleStyle(GooseSwitchStyle())
        .disabled(!enabled)
        .accessibilityLabel(Text(verbatim: spoken))
    }
}

/// What is inside the toggle is what is tapped, with no switch of the system's beside it.
struct GooseSwitchStyle: ToggleStyle {
    func makeBody(configuration: Configuration) -> some View {
        Button { configuration.isOn.toggle() } label: { configuration.label }
            .buttonStyle(GoosePressStyle())
            .accessibilityRepresentation { Toggle(isOn: configuration.$isOn) { configuration.label } }
    }
}

/// The drawing alone, for a row that is the control itself.
struct GooseSwitchFace: View {
    private static let width: CGFloat = 52
    private static let height: CGFloat = 32
    private static let edge: CGFloat = 4
    private static let offOpacity = 0.4

    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.accessibilityReduceMotion) private var reduced

    let isOn: Bool
    var enabled = true

    var body: some View {
        Capsule()
            .fill(theme.color(isOn ? .good : .pressed))
            .overlay(alignment: isOn ? .trailing : .leading) {
                Circle().fill(theme.color(isOn ? .textOnMain : .textPrimary)).padding(Self.edge)
            }
            .frame(width: Self.width, height: Self.height)
            .opacity(enabled ? 1 : Self.offOpacity)
            .animation(GooseMotion.animation(GooseMotionTokens.coreFeedback, reduceMotion: reduced), value: isOn)
            .accessibilityHidden(true)
    }
}
