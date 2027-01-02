import GooseAppState
import SwiftUI
import UniformTypeIdentifiers

struct GooseBloodworkVault: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(\.gooseTheme) private var theme
    @State private var reports: [URL] = []
    @State private var importing = false
    @State private var failure: String?

    var body: some View {
        GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
            VStack(alignment: .leading, spacing: 0) {
                GooseNumeral(value: "Reports", unit: nil, type: .cardTitle(primary: "Reports", secondary: "on this device"),
                             spoken: "Reports on this device").padding(12)
                if reports.isEmpty || !model.liveSourcesAllowed {
                    GooseState(model: StateSpec(kind: .empty, message: "No PDF reports saved.", compact: true)) { _ in }
                }
                ForEach(model.liveSourcesAllowed ? reports : [], id: \.self) { report in
                    GooseRow(model: RowSpec(title: report.deletingPathExtension().lastPathComponent, subtitle: "PDF report")) {
                        EmptyView()
                    } trailing: {
                        ShareLink(item: report) {
                            Image(systemName: "square.and.arrow.up")
                                .frame(minWidth: 44, minHeight: 44)
                                .accessibilityLabel("Share report")
                        }
                    } send: { _ in }
                    Divider().overlay(theme.color(.coreDivider)).padding(.leading, GooseSpacing.s16)
                }
                if let failure {
                    GooseState(model: StateSpec(kind: .errorRetry, message: failure, compact: true)) { _ in }
                }
                GoosePill(model: PillSpec(kind: .glass, actions: [CoreAction("bloodwork.import", "Import PDF", enabled: model.liveSourcesAllowed)])) {
                    _ in importing = true
                }
                .padding(12)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .task(id: model.liveSourceGeneration) { await reload() }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.pdf]) { result in
            Task {
                guard model.liveSourcesAllowed else { return }
                do {
                    let url = try result.get()
                    _ = try await Task.detached { try Self.save(url) }.value
                    await reload()
                } catch {
                    failure = "Couldn’t import this report."
                }
            }
        }
    }

    private func reload() async {
        guard model.liveSourcesAllowed else { reports = []; return }
        do {
            reports = try await Task.detached {
                try FileManager.default.contentsOfDirectory(at: Self.directory(), includingPropertiesForKeys: nil,
                                                            options: .skipsHiddenFiles)
                    .filter { $0.pathExtension.lowercased() == "pdf" }
                    .sorted { $0.lastPathComponent.localizedStandardCompare($1.lastPathComponent) == .orderedAscending }
            }.value
            failure = nil
        } catch {
            failure = "The vault could not be opened."
        }
    }

    enum ValidationError: Error, Equatable {
        case emptyFile
        case fileTooLarge
        case invalidPDF
    }

    nonisolated static let maxReportBytes = 50 * 1024 * 1024
    private nonisolated static let pdfMagic = Data("%PDF-".utf8)

    nonisolated static let folderName = "Bloodwork"

    nonisolated static func directory(of whose: GooseInSample.Files = GooseInSample.files) throws -> URL {
        var url = try GooseInSample.folder(of: whose).appending(path: folderName, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true,
                                                attributes: [.protectionKey: FileProtectionType.complete])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try url.setResourceValues(values)
        return url
    }

    nonisolated static func sanitizedTitle(for source: URL) -> String {
        let last = source.lastPathComponent
        let base = last.lowercased().hasSuffix(".pdf")
            ? String(last.dropLast(4))
            : source.deletingPathExtension().lastPathComponent
        var title = base
            .replacingOccurrences(of: "/", with: "-")
            .replacingOccurrences(of: "\\", with: "-")
            .replacingOccurrences(of: ":", with: "-")
            .replacingOccurrences(of: "\0", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        while title.hasPrefix(".") {
            title.removeFirst()
        }
        title = title.trimmingCharacters(in: .whitespacesAndNewlines)
        if title.isEmpty || title == "." || title == ".." {
            return "Bloodwork Report"
        }
        return title
    }

    /// Beside a report that has the name of `file` already.
    nonisolated static func anotherName(for file: URL) -> URL {
        let title = file.deletingPathExtension().lastPathComponent
        return file.deletingLastPathComponent().appending(path: "\(title) \(UUID().uuidString).pdf")
    }

    @discardableResult
    nonisolated static func save(_ source: URL, into directoryOverride: URL? = nil) throws -> URL {
        let accessed = source.startAccessingSecurityScopedResource()
        defer { if accessed { source.stopAccessingSecurityScopedResource() } }
        if let fileSize = try? source.resourceValues(forKeys: [.fileSizeKey]).fileSize,
           fileSize > maxReportBytes {
            throw ValidationError.fileTooLarge
        }
        let report = try Data(contentsOf: source, options: .mappedIfSafe)
        guard !report.isEmpty else { throw ValidationError.emptyFile }
        guard report.count <= maxReportBytes else { throw ValidationError.fileTooLarge }
        guard report.starts(with: pdfMagic) else { throw ValidationError.invalidPDF }

        let directory = try directoryOverride ?? directory()
        let title = sanitizedTitle(for: source)
        var target = directory.appending(path: "\(title).pdf")
        if FileManager.default.fileExists(atPath: target.path) { target = anotherName(for: target) }
        try report.write(to: target, options: [.atomic, .completeFileProtection])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? target.setResourceValues(values)
        return target
    }
}
