/// Whether Goose may vibrate: the switch Vibration on Settings. Everything that vibrates asks this at the moment it would, so the
/// switch acts at once and nobody keeps a copy of it.
@MainActor
enum GooseVibration {
    static var isOn: Bool { GooseAppDelegate.model.prefs.hapticsEnabled }
}
