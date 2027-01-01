/// These native links only navigate. No payload can stand for a dose confirmation.
public enum GooseLaunchDestination: String, Sendable {
    case today = "goose://today"
    case dose = "goose://shortcut/dose"
    case journalDoses = "goose://journal/doses"
}
