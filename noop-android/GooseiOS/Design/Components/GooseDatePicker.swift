import GooseBiohack
import SwiftUI

/// A date that can be years back: a date of birth, a blood result. The phone's own wheel, inside a sheet. For a day of the
/// last months use `GooseMonth`. The twin of `GooseDatePicker.kt`: same name, same parameters.
///
/// - `label`: what it asks for, read aloud. Nothing draws it: the sheet has the title.
/// - `day`: the chosen date. `nil` until the user moves the wheel.
/// - `opensAt`: where the wheel stands while there is no date. It is a likely place and not a choice: the caller's button says
///   what is missing until `choose` has run.
/// - `latest`: the last day that can be chosen. A `day` after it is not shown as chosen: the wheel stands on `latest`.
/// - `choose`: the date the user moved to. Keep it and give it back as `day`, also when the page refuses it.
struct GooseDatePicker: View {
    let label: String
    let day: PkLocalDate?
    let opensAt: PkLocalDate
    let latest: PkLocalDate
    let choose: (PkLocalDate) -> Void

    /// Day before month, on a calendar with no time zone, so a date stays the date it shows.
    var body: some View {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .gmt
        let opens = min(day ?? opensAt, latest)
        return DatePicker(label, selection: Binding(get: {
            Self.midnight(opens)
        }, set: { turned in
            let picked = PkLocalDate(epochSec: Int64(turned.timeIntervalSince1970), zone: .utc)
            if picked != day { choose(picked) }
        }), in: ...Self.midnight(latest), displayedComponents: .date)
            .datePickerStyle(.wheel)
            .labelsHidden()
            .environment(\.calendar, calendar)
            .environment(\.timeZone, .gmt)
            .environment(\.locale, Locale(identifier: "en_GB"))
            .frame(maxWidth: .infinity)
    }

    private static func midnight(_ day: PkLocalDate) -> Date {
        Date(timeIntervalSince1970: TimeInterval(day.epochDay * 86_400))
    }
}
