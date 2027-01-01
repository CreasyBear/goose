import GooseAppState
import SwiftUI

/// Starts a section: its title, how many there are, and at the right one quiet button or one short fact. It brings the 8
/// above the first row with it. The twin of `GooseSectionHeader.kt`.
///
/// - `count`: only where it says something the rows do not. It follows the last word of the title.
/// - `fact`: which time the section is about, `22:18 to 06:45` or `Sun 20 Dec`, from the formatter. It opens nothing. A
///   section has a button or a fact, never both: with both given, only the button is drawn.
/// - What stands at the right goes under the title, at the left, when both do not fit on one line.
/// - `opensPage`: the button opens a page, so it has a chevron. `icon`: it acts at once.
/// - `detail`: only to say what a plot shows. Never a subtitle.
struct GooseSectionHeader: View {
    @Environment(\.gooseTheme) private var theme

    let title: String
    var count: Int?
    var action: GooseAction?
    var detail: String?
    var fact: String?
    var opensPage = false
    var icon: GooseIcon?

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
            if action == nil, fact == nil {
                heading
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s12) {
                        heading
                        Spacer(minLength: 0)
                        // The button's tap area is higher than the title. It adds no height, so the first row stays 8 below.
                        if action != nil { atTheRight.fixedSize().frame(height: 0) } else { atTheRight.fixedSize() }
                    }
                    // Without room for both on one line, the title never wraps to make some.
                    VStack(alignment: .leading, spacing: action == nil ? GooseSpacing.s4 : 0) {
                        heading
                        atTheRight
                    }
                }
            }
            if let detail {
                GooseText(detail, role: .detail)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.bottom, GooseSpacing.s8)
    }

    private var heading: some View {
        words
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private var atTheRight: some View {
        if let action {
            GooseButton(action, kind: .quiet, opensPage: opensPage, icon: icon)
        } else if let fact {
            GooseText(fact, role: .body)
        }
    }

    /// The title, and the count after its last word, also when the title wraps: they are one text.
    @ViewBuilder private var words: some View {
        if let count {
            // Joined from two pieces, so it takes `GooseText`'s breaks and its style by hand. The count is the section title's role
            // at weight 400, and the space before it never breaks, so it keeps the last word company.
            let number = GooseAccessibilityFormat.groupedInt(count)
            (Text(verbatim: GooseText.keepTogether(title))
                + Text(verbatim: "\u{A0}" + number).fontWeight(.regular).foregroundStyle(theme.color(.textTertiary)))
                .gooseType(.sectionTitle)
                .accessibilityLabel(Text(verbatim: "\(title), \(number)"))
        } else {
            GooseText(title, role: .sectionTitle)
        }
    }
}
