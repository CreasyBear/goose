import GooseAppState
import GooseBiohack
import SwiftUI

// Today's header is `GooseHeader`. These two names stand here for pages of other areas that are not rebuilt yet, and go with their
// last caller.

/// The state of the strap beside an old date bar: the one chip, with the one state the shell keeps.
struct TodayStrapPill: View {
    let open: (() -> Void)?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?

    var body: some View { GooseChip(state: strap?.state ?? .nonePaired, open: open) }
}

enum TodayShortDateStepper {
    /// `Sun 20 Dec`
    static func shortDayLabel(dayIso: String, fallbackEpochSec: Int64, timeZone: TimeZone) -> String {
        PkLocalDate(iso: dayIso) == nil ? GooseFormat.day(fallbackEpochSec, timeZone) : GooseFormat.isoDay(dayIso)
    }
}
