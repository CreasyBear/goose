/// WHOOP 5/MG rev-3 GET_HELLO lock state.
enum HelloLockState: String, Sendable {
    case notInitialised = "NOT_INITIALISED"
    case locked = "LOCKED"
    case unlocked = "UNLOCKED"

    init(byte: UInt8) {
        if byte & 0x80 != 0 {
            self = .notInitialised
        } else if byte & 0x40 != 0 {
            self = .locked
        } else {
            self = .unlocked
        }
    }
}
