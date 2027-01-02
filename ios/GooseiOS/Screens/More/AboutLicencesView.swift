import GooseAppState
import GooseBiohack
import SwiftUI

/// More, About: what this build is, and the licences that ship with it. Each licence opens its own text, one push down.
/// The twin of `AboutScreen.kt`.
struct AboutLicencesView: View {
    /// What one licence covers, and the bundled files with its text.
    struct Licence: Identifiable {
        struct Part {
            let file: String
            /// Only where the page has more than one.
            var title: String?
            /// Stands before the text of the file.
            var text: [String] = []
        }

        let title: String
        let detail: String
        let parts: [Part]
        /// The route names a licence by its first file.
        var id: String { parts[0].file }
    }

    static let licences = [
        // The two required notices stand word for word with the licence that requires them, as in `AboutScreen.kt`.
        Licence(title: "Goose", detail: "PolyForm Noncommercial License 1.0.0", parts: [.init(file: "LICENSE", text: [
            "Required Notice: Copyright 2026 NoopApp",
            "Required Notice: Copyright 2026 DX23876 (NOOP Forge) – https://github.com/DX23876/noop",
            "Covers original NOOP and NOOP Forge application code and documentation. Noncommercial personal and research use only; commercial redistribution is not permitted under PolyForm Noncommercial 1.0.0.",
        ])]),
        Licence(title: "Typefaces", detail: "SIL Open Font License 1.1", parts: [
            .init(file: "SpaceGrotesk-OFL.txt", title: "Space Grotesk"), .init(file: "Inter-OFL.txt", title: "Inter"),
            .init(file: "RobotoMono-OFL.txt", title: "Roboto Mono"), .init(file: "PlusJakartaSans-OFL.txt", title: "Plus Jakarta Sans"),
        ]),
        Licence(title: "Code under the MIT License", detail: "GRDB, ZIPFoundation and other parts", parts: [
            .init(file: "GRDB-LICENSE.txt", title: "GRDB"), .init(file: "ZIPFoundation-LICENSE.txt", title: "ZIPFoundation"),
            .init(file: "NOTICE", title: "All parts"),
        ]),
        Licence(title: "Code under the Apache License", detail: "Version 2.0", parts: [
            .init(file: "SwiftCrypto-LICENSE.txt", title: "Swift Crypto and Swift ASN.1"),
            .init(file: "SwiftCrypto-NOTICE.txt", title: "Notices of Swift Crypto"),
            .init(file: "SwiftASN1-NOTICE.txt", title: "Notices of Swift ASN.1"),
        ]),
        Licence(title: "Data sets and references", detail: "Foods, compounds and formulas", parts: [.init(file: "ATTRIBUTION.md")]),
    ]

    static var licenceFiles: [String] { licences.flatMap { $0.parts.map(\.file) } }

    /// A value of the installed app, or nil when the bundle carries none (a test host).
    private static func installed(_ key: String) -> String? { Bundle.main.infoDictionary?[key] as? String }

    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        GooseSettingsPage(header: GooseHeader(title: "About", back: GooseAction(label: "Back") { dismiss() }), sections: [
            GooseSettingsSection {
                version
                GooseListRow(title: "Stays on this phone", detail: "No account. Backups go only where you choose", kind: .fact(""))
                GooseListRow(title: "Not a medical device", detail: "Numbers are for your own record", kind: .fact(""))
            },
            GooseSettingsSection("Licences") {
                ForEach(Self.licences) { licence in
                    GooseListRow(title: licence.title, detail: licence.detail, kind: .link(nil)) {
                        navigator?.open(.licence(name: licence.id))
                    }
                    .accessibilityIdentifier(licence.id)
                }
            },
        ])
        .accessibilityIdentifier("screen.aboutLicences")
    }

    private var version: some View {
        GooseListRow(title: "Version", detail: Self.installed("CFBundleVersion").map { GooseFormatter.build($0) },
                     kind: Self.installed("CFBundleShortVersionString").map { GooseRowKind.fact($0) } ?? .reading(.missing(.notLoaded)))
            .accessibilityIdentifier("about.version")
    }
}

/// The text of one licence, read off the main actor. `name` is the licence's id.
struct LicenceText: View {
    let name: String

    @Environment(\.dismiss) private var dismiss
    /// By file: nothing while it is read, and no paragraphs when it could not be.
    @State private var texts: [String: [String]] = [:]
    @State private var tries = 0

    private var licence: AboutLicencesView.Licence? { AboutLicencesView.licences.first { $0.id == name } }
    private var parts: [AboutLicencesView.Licence.Part] { licence?.parts ?? [.init(file: name)] }

    var body: some View {
        GooseSettingsPage(header: GooseHeader(title: licence?.title ?? name, back: GooseAction(label: "Back") { dismiss() }),
                          sections: parts.map { part in
            GooseSettingsSection(part.title) { text(of: part) }
        })
        .task(id: tries) {
            for part in parts { texts[part.file] = await Self.load(part.file) }
        }
        .accessibilityIdentifier("screen.licence")
    }

    /// One thing to the page, so no line is drawn between two paragraphs.
    private func text(of part: AboutLicencesView.Licence.Part) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            paragraphs(part.text)
            if let read = texts[part.file] {
                if read.isEmpty {
                    GooseProblemLine(text: "This licence did not load.", retry: GooseAction(label: "Try again") { tries += 1 })
                } else {
                    paragraphs(read)
                }
            } else {
                GooseListRow(title: "Reading the text", kind: .reading(.loading))
            }
        }
    }

    private func paragraphs(_ paragraphs: [String]) -> some View {
        ForEach(paragraphs.indices, id: \.self) { GooseText(paragraphs[$0], role: .body) }
    }

    /// Nothing when the file could not be read.
    nonisolated static func load(_ file: String) async -> [String] {
        let url = Bundle.main.url(forResource: file, withExtension: nil, subdirectory: "Licenses")
        guard let text = url.flatMap({ try? String(contentsOf: $0, encoding: .utf8) }) else { return [] }
        return GooseFormatter.licenceParagraphs(text)
    }
}
