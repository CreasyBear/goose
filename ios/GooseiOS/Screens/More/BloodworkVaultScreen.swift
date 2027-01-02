import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import StrandImport
import SwiftUI
import UniformTypeIdentifiers
import WhoopStore
import struct GooseScreens.MarkerLibrary

struct BloodworkCsvImportContext: Equatable, Sendable {
    let storeId: UUID
    let liveSourceGeneration: UInt64
    let modeGeneration: UInt64
    let writerGeneration: UInt64
}

struct BloodworkCsvImportSummary: Equatable, Sendable {
    let inserted: Int
    let unchanged: Int
    let skipped: Int
    let notMeasured: Int
}

enum BloodworkImportFailure: Error, Equatable, Sendable {
    case fileTooLarge
    case deniedInSampleOrFixture
}

/// Off-main Bloodwork reader/writer for CSV markers & BiomarkerVault panels (IOS1 compliant).
enum BloodworkVaultWorker {
    static func loadPoints(whoop: WhoopStore, biohack: SqliteBiohackStore) async throws -> MarkerRead {
        let registry = whoop.deviceRegistry
        let active = try registry.activeDeviceId() ?? GooseStrapLink.canonicalDeviceId
        let reader = StoreReader(
            store: whoop,
            activeDeviceId: active,
            registeredWhoopIds: try registry.all().filter { $0.brand.caseInsensitiveCompare("WHOOP") == .orderedSame }.map(\.id)
        )
        var rows: [LabMarkerRow] = []
        var seen = Set<String>()
        for source in [active, WhoopStore.labBookSourceId] + reader.importedReadIds where seen.insert(source).inserted {
            rows += try await whoop.labMarkers(deviceId: source, category: LabMarkerCategory.bloodPanel.rawValue)
        }

        let panels = try await biohack.listBiomarkerPanels()
        let secondary = rows.map { row in
            let reading = BiomarkerReading(markerKey: row.markerKey, displayName: row.markerKey,
                                           value: row.value ?? .nan, unit: row.unit, date: row.day,
                                           qualifier: BiomarkerBridge.labQualifier(row.note),
                                           valueText: row.valueText, referenceText: row.referenceText)
            return BiomarkerPanel(panelId: row.id, date: row.day, labName: row.source, readings: [reading])
        }
        return try await bloodMarkers(.panels(primary: panels, secondary: secondary))
    }

    static func importCsv(whoop: WhoopStore, data: Data) async throws -> BloodworkCsvImportSummary {
        let parsed = LabMarkerCsvImport.parse(data: data)
        guard !parsed.fileTooLarge else {
            throw BloodworkImportFailure.fileTooLarge
        }
        return try await importParsedCsv(parsed, into: whoop)
    }

    static func importParsedCsv(_ parsed: LabMarkerCsvResult, into whoop: WhoopStore) async throws -> BloodworkCsvImportSummary {
        let candidates = parsed.readings.map { row in
            LabMarkerCsvCandidate(
                markerKey: row.markerKey,
                category: row.category.rawValue,
                day: row.day,
                value: row.value,
                unit: row.unit,
                note: row.note,
                referenceText: nil
            )
        }
        let outcome = try await whoop.importLabMarkerCsv(
            candidates,
            deviceId: WhoopStore.labBookSourceId,
            source: LabMarkerCsvImport.sourceId
        )
        return BloodworkCsvImportSummary(
            inserted: outcome.inserted,
            unchanged: outcome.unchanged,
            skipped: parsed.skippedRows,
            notMeasured: parsed.notMeasured
        )
    }

    /// Captures the live-store admission and source generation when the user initiates CSV import (`LAB-035`).
    @MainActor
    static func captureContext(from model: GooseAppModel) throws -> BloodworkCsvImportContext {
        guard !model.isFixtureLaunch, !model.inSample, model.liveSourcesAllowed, model.mode == .live else {
            throw BloodworkImportFailure.deniedInSampleOrFixture
        }
        let coordinator = model.sources.liveStore
        guard !model.isSwitchingSample, model.store === coordinator else {
            throw GooseWriterAdmission.Refusal.stale
        }
        return BloodworkCsvImportContext(
            storeId: coordinator.id,
            liveSourceGeneration: model.liveSourceGeneration,
            modeGeneration: model.sources.modeGeneration,
            writerGeneration: coordinator.admission.generation
        )
    }

    /// Executes an admitted live-only CSV import bound to `context`, rechecking Sample isolation, live source
    /// generation, mode generation, and writer admission generation inside the exclusive writer lease before mutating.
    @MainActor
    static func performImportCsv(
        model: GooseAppModel,
        data: Data,
        context: BloodworkCsvImportContext? = nil
    ) async throws -> BloodworkCsvImportSummary {
        guard !model.isFixtureLaunch, !model.inSample, model.liveSourcesAllowed, model.mode == .live else {
            throw BloodworkImportFailure.deniedInSampleOrFixture
        }
        let expected = try context ?? captureContext(from: model)
        let coordinator = model.sources.liveStore
        guard !model.isSwitchingSample,
              model.store === coordinator,
              coordinator.id == expected.storeId,
              model.liveSourceGeneration == expected.liveSourceGeneration,
              model.sources.modeGeneration == expected.modeGeneration,
              coordinator.admission.isCurrent(expected.writerGeneration) else {
            throw GooseWriterAdmission.Refusal.stale
        }

        let parsed = LabMarkerCsvImport.parse(data: data)
        guard !parsed.fileTooLarge else {
            throw BloodworkImportFailure.fileTooLarge
        }

        let summary = try await coordinator.withStrapStore(.archiveImport) { whoop, generation in
            try await MainActor.run {
                guard !model.isFixtureLaunch, !model.inSample, model.liveSourcesAllowed, model.mode == .live else {
                    throw BloodworkImportFailure.deniedInSampleOrFixture
                }
                guard !model.isSwitchingSample,
                      model.store === coordinator,
                      coordinator.id == expected.storeId,
                      model.liveSourceGeneration == expected.liveSourceGeneration,
                      model.sources.modeGeneration == expected.modeGeneration,
                      generation == expected.writerGeneration,
                      coordinator.admission.isCurrent(generation) else {
                    throw GooseWriterAdmission.Refusal.stale
                }
            }
            let result = try await Self.importParsedCsv(parsed, into: whoop)
            if result.inserted > 0 {
                await coordinator.onStoreCommitted(generation: generation)
            }
            return result
        }
        if summary.inserted > 0 {
            model.refresh()
        }
        return summary
    }

    static func formatImportNotice(_ summary: BloodworkCsvImportSummary) -> String {
        let skippedSuffix = summary.skipped > 0 ? " · \(summary.skipped) skipped" : ""
        if summary.inserted == 0 {
            if summary.unchanged > 0 {
                return "Already imported · nothing new (\(summary.unchanged) unchanged)" + skippedSuffix
            }
            return "No markers imported" + skippedSuffix
        }
        if summary.unchanged > 0 {
            return "Imported \(summary.inserted) new marker(s) · \(summary.unchanged) unchanged" + skippedSuffix
        }
        return "Imported \(summary.inserted) marker(s)" + skippedSuffix
    }

    private static func formatReading(_ value: Double, _ unit: String) -> String {
        let trimmed = unit.trimmingCharacters(in: .whitespacesAndNewlines)
        let number = String(format: "%g", locale: Locale(identifier: "en_US_POSIX"), value)
        return trimmed.isEmpty ? number : "\(number) \(trimmed)"
    }

    static func formatImportFailure(_ error: any Error) -> String {
        if let failure = error as? BloodworkImportFailure {
            switch failure {
            case .fileTooLarge:
                return "This CSV file is too large to import."
            case .deniedInSampleOrFixture:
                return "CSV import is enabled on live device data."
            }
        }
        if case let LabMarkerCsvImportError.ambiguousSameDayReadings(cells) = error {
            if let first = cells.first {
                let lhs = formatReading(first.firstValue, first.firstUnit)
                let rhs = formatReading(first.competingValue, first.competingUnit)
                if cells.count == 1 {
                    return "Import refused: file has conflicting same-day readings for \(first.markerKey) on \(first.day) (\(lhs) vs \(rhs)). Keep one reading per marker and date."
                }
                return "Import refused: file has conflicting same-day readings for \(cells.count) markers (including \(first.markerKey) on \(first.day): \(lhs) vs \(rhs)). Keep one reading per marker and date."
            }
            return "Import refused: file has conflicting same-day readings. Keep one reading per marker and date."
        }
        if case let LabMarkerCsvImportError.conflictingExistingReadings(conflicts) = error {
            return "Import refused: \(conflicts.count) marker(s) conflict with existing readings."
        }
        if error is GooseWriterAdmission.Refusal {
            return "Import cancelled because active data changed. Try again."
        }
        return "Could not import CSV."
    }
}

struct BloodworkVaultScreen: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.gooseTheme) private var theme
    @State private var selected: String?
    @State private var loaded: (source: String, draws: [BiomarkerDrawPointV4])?
    @State private var failed = false
    @State private var importingCsv = false
    @State private var pendingCsvContext: BloodworkCsvImportContext?
    @State private var importNotice: String?
    @State private var revision = 0

    init(initialMarkerKey: String? = nil) {
        _selected = State(initialValue: initialMarkerKey)
    }

    private var source: String { "\(model.mode.rawValue)|\(model.inSample)|\(model.liveSourceGeneration)|\(model.bundleSerial)|\(revision)" }
    private var writable: Bool { !model.isFixtureLaunch && model.liveSourcesAllowed }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Button { dismiss() } label: {
                    Image(systemName: "chevron.left").frame(width: 44, height: 44)
                }.accessibilityLabel("Back")
                Text("Blood markers").font(.title2)
                Spacer()
                if writable {
                    Button("Import CSV") { beginCsvImport() }
                        .frame(minHeight: 44).padding(.trailing, GooseSpacing.s16)
                }
            }
            ScrollView {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    if let importNotice { Text(importNotice) }
                    if let loaded, loaded.source == source {
                        if !loaded.draws.isEmpty {
                            markerTrend(loaded.draws)
                        }
                        MarkerLibrary(read: .init(draws: loaded.draws.map {
                            .init(key: $0.markerKey, name: $0.displayName, day: $0.date, unit: $0.unit,
                                  value: $0.value, text: $0.valueText, previousDay: $0.previousDate, change: $0.absoluteDelta)
                        }, selected: selected)) { intent in
                            if case .select(let key) = intent { selected = key }
                        }
                        if loaded.draws.isEmpty && writable {
                            Button("Import lab file") { beginCsvImport() }
                                .frame(maxWidth: .infinity, minHeight: 52)
                                .background(theme.core21HairlineSoft, in: Capsule())
                        }
                    } else if failed {
                        Text("Could not read lab results.")
                        Button("Try again") { revision += 1 }
                    } else {
                        ProgressView("Reading lab results")
                    }
                    if writable { GooseBloodworkVault() }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(GooseSpacing.pageEdge)
            }
        }
        .foregroundStyle(theme.inkPrimary)
        .background(theme.void.ignoresSafeArea())
        .toolbar(.hidden, for: .navigationBar)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.bloodworkVault")
        .task(id: source) { await reload() }
        .fileImporter(isPresented: $importingCsv, allowedContentTypes: [.commaSeparatedText, .plainText]) { result in
            Task { await handleCsvImport(result) }
        }
    }

    @ViewBuilder
    private func markerTrend(_ draws: [BiomarkerDrawPointV4]) -> some View {
        let key = selected.flatMap { key in draws.contains(where: { $0.markerKey == key }) ? key : nil }
            ?? draws.first?.markerKey
        let history = draws.filter { $0.markerKey == key }
        if let latest = history.last {
            let zone = model.selectedBundle?.timeZone ?? model.sessionSnapshot().zone
            if let plot = Self.markerPlot(history, zone: zone) {
                Text("\(latest.displayName) · \(latest.unit)").font(.headline)
                GoosePlot(model: plot, twin: { EmptyView() }, send: { _ in })
                    .frame(height: 124)
                    .accessibilityIdentifier("marker.trend")
            }
            if let reference = latest.referenceText, !reference.isEmpty {
                Text("Lab reference · \(reference)").font(.subheadline).foregroundStyle(theme.inkSecondary)
            } else if let spec = BiomarkerVault.specFor(latest.markerKey),
                      BiomarkerVault.areUnitsCompatible(latest.unit, spec.unit) {
                Text("Reference range · \(spec.standardBand.format(spec.unit))")
                    .font(.subheadline).foregroundStyle(theme.inkSecondary)
            }
        }
    }

    static func markerPlot(_ history: [BiomarkerDrawPointV4], zone: TimeZone) -> PlotSpec? {
        guard let latest = history.last else { return nil }
        let series = history.compactMap { draw -> PlotSpec.Sample? in
            guard BiomarkerVault.areUnitsCompatible(draw.unit, latest.unit) else { return nil }
            let day = DayWindow.civilInterval(for: draw.date, in: zone)
            return PlotSpec.Sample(utcMs: Int64(day.start.timeIntervalSince1970) * 1_000,
                                   value: draw.value, source: draw.markerKey, unit: draw.unit)
        }
        guard let first = series.first(where: { $0.value != nil }),
              let last = series.last(where: { $0.value != nil }), first.utcMs < last.utcMs else { return nil }
        // A nil sample breaks scrubbing at the limit. Dots keep isolated measurements visible.
        let hasGap = series.contains { $0.value == nil }
        return PlotSpec(mode: hasGap ? .scatter : .line, domain: first.utcMs...last.utcMs,
                        lanes: [PlotSpec.Lane(samples: series, signal: .signalLabActive)],
                        spoken: "\(latest.displayName) in \(latest.unit)", axisFormat: .calendarDays, showsAxisLabels: true)
    }

    private func reload() async {
        let request = source
        failed = false
        do {
            let answer: MarkerRead
            if model.isFixtureLaunch {
                answer = try await bloodMarkers(.snapshot(model.goldenFixtureV4?.trends.biomarkerDraws ?? []))
            } else if model.inSample {
                answer = try await model.readJournal { journal in
                    try await bloodMarkers(.panels(primary: try await journal.listBiomarkerPanels(), secondary: []))
                }
            } else {
                answer = try await model.readBothStores { whoop, biohack in
                    try await BloodworkVaultWorker.loadPoints(whoop: whoop, biohack: biohack)
                }
            }
            guard request == source, !Task.isCancelled else { return }
            loaded = (request, answer.draws)
        } catch {
            if request == source && !Task.isCancelled { failed = true }
        }
    }

    private func beginCsvImport() {
        do {
            pendingCsvContext = try BloodworkVaultWorker.captureContext(from: model)
            importingCsv = true
        } catch {
            pendingCsvContext = nil
            importNotice = BloodworkVaultWorker.formatImportFailure(error)
        }
    }

    private func handleCsvImport(_ result: Result<URL, Error>) async {
        let captured = pendingCsvContext
        pendingCsvContext = nil
        guard writable else {
            importNotice = "CSV import is enabled on live device data."
            return
        }
        guard let context = captured else {
            importNotice = BloodworkVaultWorker.formatImportFailure(GooseWriterAdmission.Refusal.stale)
            return
        }
        do {
            let url = try result.get()
            let access = url.startAccessingSecurityScopedResource()
            defer { if access { url.stopAccessingSecurityScopedResource() } }
            let data = try Data(contentsOf: url)
            let summary = try await BloodworkVaultWorker.performImportCsv(model: model, data: data, context: context)
            importNotice = BloodworkVaultWorker.formatImportNotice(summary)
            if summary.inserted > 0 {
                revision += 1
            }
        } catch {
            importNotice = BloodworkVaultWorker.formatImportFailure(error)
        }
    }
}
