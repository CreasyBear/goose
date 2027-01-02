import GooseAppState
import GooseCore
import GooseBiohack
import GooseScreens
import SwiftUI

/// Setup's fixed words and identifiers, so the screen's copy can be checked as data.
enum GooseSetupLayout {
    static let wordmark = "GOOSE"
    static let title = "Connect a source"
    static let subtitle = "Everything stays on this iPhone. No account, no cloud."
    static let skip = "Skip"
    static let consent = "I accept the Terms of Use"
    static let termsLink = "Terms ›"
    static let consentNeeded = "Accept the terms to connect a source or skip."
    static let footer = GooseMoreLayout.footer
    static let termsVersion = GooseAppModel.termsVersion

    static func sourceId(_ kind: GooseSourceKind) -> String { "setup.source.\(kind.rawValue)" }
    static func versionLabel(_ version: String = termsVersion) -> String { GooseFormatter.version(version) }

    /// Every word Setup can show: its own, the source rows', and everything a tap on a row can put on screen.
    static var copy: [String] {
        [wordmark, title, subtitle, skip, consent, termsLink, consentNeeded, versionLabel(), footer,
         GooseFormatter.tellStrapQuestion(), GooseFormatter.tellStrapCost(on: true), GooseFormatter.tellStrapCost(on: false),
         GooseFormatter.tellStrapButton(on: true), GooseFormatter.tellStrapButton(on: false)]
            + GooseSourceKind.allCases.flatMap { [$0.title, $0.scope] }
            + GooseSourceLayout.copy + GooseSourceFlow.copy + GooseAppModel.importCopy
    }
}

enum GooseSetupGate {
    static func canProceed(kind: GooseSourceKind?, agreed: Bool) -> Bool {
        let version = GooseSetupLayout.termsVersion
        let read = GooseCore.setup(SetupQuery(generation: 0, termsVersion: version, consentAccepted: agreed,
                                              completed: false, checked: agreed))
        return read.decision(kind == .sample ? .sample : .liveSource, generation: 0, termsVersion: version) == .proceed
    }
}

/// The source flow stays mounted while the terms sheet or a native picker is up.
struct SetupScreen: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(\.gooseSourceServices) private var services
    @State private var flow = GooseSourceFlow()
    @State private var checked: Bool?
    @State private var notice: String?
    @State private var termsOpen = false
    @State private var asksStrapMemory = false

    static func shouldAskStrapMemory(gates: GooseBleSafetyGates, inSample: Bool) -> Bool {
        GooseBleSafetyGates.historyAckOffered && !inSample && gates.historyAck == nil
    }

    var body: some View {
        let session = EntrySession(model)
        let query = SetupQuery(generation: session.generation, termsVersion: GooseSetupLayout.termsVersion,
                               consentAccepted: model.consentAccepted, completed: model.onboardingCompleted,
                               checked: checked ?? model.consentAccepted)
        let read = GooseCore.setup(query)
        let page = GooseScreens.SetupRead(
            version: GooseSetupLayout.versionLabel(read.request.termsVersion), title: GooseSetupLayout.title,
            subtitle: query.completed && !query.consentAccepted ? "Terms updated. Accept them to continue." : GooseSetupLayout.subtitle,
            consent: GooseSetupLayout.consent, skip: GooseSetupLayout.skip, footer: GooseSetupLayout.footer,
            checked: read.request.checked, notice: notice
        )
        let gated = gatedServices(query, session)
        GooseSettingsPage(header: GooseHeader(title: "Goose"), card: {
            VStack(alignment: .leading, spacing: 16) {
                SetupPixelGooseMark().frame(width: 84, height: 84).accessibilityHidden(true)
                SetupPage(read: page, send: { intent in
                    switch intent {
                    case .check(let value):
                        checked = value
                        notice = nil
                    case .terms: termsOpen = true
                    case .skip:
                        asksStrapMemory = false
                        if authorize(.skip, query, session) { model.completeOnboarding() }
                    case .pair:
                        guard authorize(.liveSource, query, session) else { return }
                        chooseStrap(session: session)
                    case .sample:
                        asksStrapMemory = false
                        flow.actions(gated).sample?()
                    }
                }) {
                    GooseSourceSlab(flow: flow, identifier: GooseSetupLayout.sourceId, healthStatusBeforeAsking: false)
                        .environment(\.gooseSourceServices, gated)
                }
            }
        }, sections: [])
        .gooseQuestion(strapMemoryQuestion(session))
        .gooseSourcePresentations(flow, services: gated)
        .onChange(of: model.inSample) { _, sample in if sample { asksStrapMemory = false } }
        .onChange(of: model.liveSourceGeneration) { _, _ in asksStrapMemory = false }
        .sheet(isPresented: $termsOpen) {
            GooseSettingsPage(header: GooseHeader(title: "Terms of Use"), card: {
                TermsPage(read: page) { intent in
                    switch intent {
                    case .close: termsOpen = false
                    case .accept:
                        if authorize(.acceptTerms, query, session) {
                            checked = true
                            termsOpen = false
                        }
                    }
                }
            }, sections: [])
            .accessibilityIdentifier("screen.terms")
        }
        .background {
            if let strap = model.strap {
                SetupStrapArrival(live: strap.live) {
                    guard !asksStrapMemory, authorize(.complete, query, session) else { return }
                    model.completeOnboardingWithStrap()
                }
            }
        }
        .accessibilityIdentifier("screen.setup")
    }

    private func gatedServices(_ query: SetupQuery, _ session: EntrySession) -> GooseSourceServices {
        var gated = services
        gated.authorizeLiveSource = { authorize(.liveSource, query, session) }
        gated.liveSourcesAllowed = {
            session.current(model) && model.consentAccepted && (services.liveSourcesAllowed?() ?? true)
        }
        if services.connectStrap != nil {
            gated.connectStrap = { chooseStrap(session: session) }
        }
        if let start = services.startSample {
            gated.startSample = {
                asksStrapMemory = false
                if authorize(.sample, query, session) { start() }
            }
        }
        return gated
    }

    private func chooseStrap(session: EntrySession) {
        guard session.current(model), !model.inSample else { return }
        if Self.shouldAskStrapMemory(gates: model.bleGates, inSample: model.inSample) {
            asksStrapMemory = true
        } else {
            model.connectStrap()
            model.completeOnboardingWithStrap()
        }
    }

    private func strapMemoryQuestion(_ session: EntrySession) -> GooseSheetQuestion? {
        guard asksStrapMemory, Self.shouldAskStrapMemory(gates: model.bleGates, inSample: model.inSample) else { return nil }
        return GooseSheetQuestion(
            title: GooseFormatter.tellStrapQuestion(),
            sentences: [
                GooseFormatter.tellStrapCost(on: true),
                GooseFormatter.tellStrapCost(on: false),
            ],
            buttons: [
                GooseSheetButton(action: GooseAction(label: GooseFormatter.tellStrapButton(on: true)) {
                    answerStrapMemory(on: true, session: session)
                }, kind: .destructive),
                GooseSheetButton(action: GooseAction(label: GooseFormatter.tellStrapButton(on: false)) {
                    answerStrapMemory(on: false, session: session)
                }, kind: .main),
            ]
        )
    }

    private func answerStrapMemory(on: Bool, session: EntrySession) {
        asksStrapMemory = false
        guard session.current(model), !model.inSample, model.strapControls.contains(.historyAckGate) else { return }
        model.bleGates.historyAckEnabled = on
        model.connectStrap()
        model.completeOnboardingWithStrap()
    }

    private func authorize(_ action: SetupAction, _ shown: SetupQuery, _ session: EntrySession) -> Bool {
        guard session.current(model), model.arrival == .setup else { return false }
        func resolve() -> SetupDecision {
            let query = SetupQuery(generation: shown.generation, termsVersion: shown.termsVersion,
                                   consentAccepted: model.consentAccepted, completed: model.onboardingCompleted,
                                   checked: checked ?? model.consentAccepted)
            return GooseCore.setup(query).decision(action, generation: session.generation,
                                                   termsVersion: GooseSetupLayout.termsVersion)
        }
        switch resolve() {
        case .refused: return false
        case .needsConsent:
            notice = GooseSetupLayout.consentNeeded
            return false
        case .recordConsent:
            model.acceptConsent()
            guard resolve() == .proceed else {
                notice = "Your acceptance could not be saved. Try again."
                return false
            }
        case .proceed: break
        }
        notice = nil
        return true
    }
}

/// A restore changes writer admission. A trip through Sample also invalidates callbacks.
@MainActor
struct EntrySession: Equatable {
    let generation: Int64
    private let source, mode: UInt64

    init(_ model: GooseAppModel) {
        generation = Int64(exactly: GooseWriterAdmission.shared.generation) ?? -1
        source = model.liveSourceGeneration
        mode = model.sources.modeGeneration
    }

    func current(_ model: GooseAppModel, locked: Bool = false) -> Bool {
        guard generation >= 0, self == EntrySession(model), !model.inSample,
              GooseWriterAdmission.shared.acceptsLiveWork else { return false }
        switch model.localDataStatus {
        case .journalShut: return false
        case .lockedOrUnavailable: return locked
        case .available, .empty: return !locked
        case nil: return false
        }
    }
}

/// Crisp 16×16 white Pixel Goose mascot matching Doop `onboarding-setup` using Core-21 theme tokens.
struct SetupPixelGooseMark: View {
    @Environment(\.gooseCoreTheme) private var theme

    private static let pixels: [(Int, Int, Int)] = [
        // 0 = white, 1 = shadow, 2 = void eye, 3 = amber beak/feet
        (9, 0, 0), (10, 0, 0), (11, 0, 0), (12, 0, 0),
        (8, 1, 0), (9, 1, 1), (10, 1, 1), (11, 1, 1), (12, 1, 1), (13, 1, 0),
        (8, 2, 0), (9, 2, 1), (10, 2, 0), (11, 2, 2), (12, 2, 0), (13, 2, 0),
        (8, 3, 0), (9, 3, 0), (10, 3, 0), (11, 3, 0), (12, 3, 0), (13, 3, 3), (14, 3, 3), (15, 3, 3),
        (9, 4, 0), (10, 4, 0), (11, 4, 0),
        (9, 5, 1), (10, 5, 0), (11, 5, 0),
        (9, 6, 1), (10, 6, 0), (11, 6, 0),
        (0, 7, 0), (1, 7, 0), (4, 7, 0), (5, 7, 0), (6, 7, 0), (7, 7, 0), (8, 7, 0), (9, 7, 0), (10, 7, 0), (11, 7, 0),
        (1, 8, 0), (2, 8, 0), (3, 8, 0), (4, 8, 1), (5, 8, 1), (6, 8, 1), (7, 8, 1), (8, 8, 0), (9, 8, 1), (10, 8, 0), (11, 8, 0),
        (2, 9, 0), (3, 9, 0), (4, 9, 1), (5, 9, 2), (6, 9, 0), (7, 9, 2), (8, 9, 1), (9, 9, 0), (10, 9, 0), (11, 9, 0),
        (2, 10, 0), (3, 10, 0), (4, 10, 0), (5, 10, 1), (6, 10, 1), (7, 10, 0), (8, 10, 0), (9, 10, 0), (10, 10, 0), (11, 10, 0),
        (3, 11, 1), (4, 11, 0), (5, 11, 0), (6, 11, 0), (7, 11, 0), (8, 11, 0), (9, 11, 0), (10, 11, 1),
        (5, 12, 0), (8, 12, 0),
        (5, 13, 3), (8, 13, 3),
        (4, 14, 3), (9, 14, 3),
        (4, 15, 3), (5, 15, 3), (9, 15, 3), (10, 15, 3),
    ]

    var body: some View {
        Canvas { context, size in
            let cellW = size.width / 16.0
            let cellH = size.height / 16.0
            let palette = [
                theme.inkPrimary,
                theme.core21Color(.inkTitleTail),
                theme.void,
                theme.core21Color(.caffeineAmber),
            ]
            for (x, y, idx) in Self.pixels {
                let rect = CGRect(x: CGFloat(x) * cellW, y: CGFloat(y) * cellH, width: cellW, height: cellH)
                context.fill(Path(rect), with: .color(palette[idx]))
            }
        }
    }
}

/// Watches the strap link Setup started: once it connects, Setup is done.
private struct SetupStrapArrival: View {
    @ObservedObject var live: LiveState
    let arrived: () -> Void

    var body: some View {
        Color.clear.onChange(of: live.connected, initial: true) { _, connected in if connected { arrived() } }
    }
}
