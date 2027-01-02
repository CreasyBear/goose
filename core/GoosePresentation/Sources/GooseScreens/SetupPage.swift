import SwiftUI

/// The native source rows own their permission and file-picker lifetimes.
public struct SetupRead: Sendable {
    public let version, title, subtitle, consent, skip, footer: String
    public let checked: Bool
    public let notice: String?

    public init(version: String, title: String, subtitle: String, consent: String,
                skip: String, footer: String, checked: Bool, notice: String?) {
        self.version = version
        self.title = title
        self.subtitle = subtitle
        self.consent = consent
        self.skip = skip
        self.footer = footer
        self.checked = checked
        self.notice = notice
    }
}

public enum SetupPageIntent { case check(Bool), terms, skip, pair, sample }

public struct SetupPage: View {
    let read: SetupRead
    let send: (SetupPageIntent) -> Void
    private let sources: AnyView

    public init(read: SetupRead, send: @escaping (SetupPageIntent) -> Void) {
        self.init(read: read, send: send) { EmptyView() }
    }

    public init<Content: View>(read: SetupRead, send: @escaping (SetupPageIntent) -> Void,
                               @ViewBuilder sources: () -> Content) {
        self.read = read
        self.send = send
        self.sources = AnyView(sources())
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(read.subtitle).font(FoodType.body).foregroundStyle(FoodTokens.textSecondary())
            Text(read.title).font(FoodType.sectionTitle).accessibilityAddTraits(.isHeader)
            sources
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text(read.consent).font(FoodType.rowTitle)
                    Text(read.version).font(FoodType.detail).foregroundStyle(FoodTokens.textSecondary())
                }
                .accessibilityHidden(true)
                Spacer(minLength: 8)
                // Keep the activation target on the native switch. VoiceOver gets
                // both lines once, with the system's own switch value and action.
                Toggle(isOn: Binding(get: { read.checked }, set: { send(.check($0)) })) {
                    Text("\(read.consent), \(read.version)")
                }
                .toggleStyle(.switch)
                .labelsHidden()
                .fixedSize()
                .accessibilityIdentifier("setup.consent")
            }
            .frame(minHeight: 48)
            if let notice = read.notice {
                Text(notice).font(FoodType.body).foregroundStyle(FoodTokens.low)
                    .accessibilityIdentifier("setup.notice")
            }
            FoodCapsuleButton(title: "Pair strap", kind: .main, accessibilityId: "setup.connectStart") { send(.pair) }
            FoodCapsuleButton(title: "Try sample data", kind: .secondary, accessibilityId: "setup.trySample") { send(.sample) }
            HStack {
                Button { send(.skip) } label: {
                    Text(read.skip).frame(minWidth: 48, minHeight: 48).contentShape(Rectangle())
                }.accessibilityIdentifier("setup.skip")
                Spacer()
                Button { send(.terms) } label: {
                    Text("Terms of Use").frame(minHeight: 48).contentShape(Rectangle())
                }.accessibilityIdentifier("setup.terms")
            }.buttonStyle(.plain).font(FoodType.button)
            Text(read.footer).font(FoodType.detail).foregroundStyle(FoodTokens.textSecondary())
        }.foregroundStyle(FoodTokens.textPrimary)
    }
}
