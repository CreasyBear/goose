import Combine
import CoreBluetooth
import GooseAppState
import GooseScreens
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import UIKit
import WhoopStore

/// Strap: its charge and how long that lasts, what was read from it, what it is, and the way to disconnect or forget it. The twin
/// of `StrapHubScreen.kt`.
///
/// The state is the one of every header (`GooseStrapNow`). In the sample the page shows the sample person's strap, which has no link:
/// what would reach the real one is there and does nothing.
///
/// While `GooseBleSafetyGates.historyAckOffered` is true, the page asks whether Goose may tell the strap what is saved (default No)
/// and lets the wearer change that answer under Strap settings.
struct StrapHubAndDevicesScreen: View {
    /// What waits for the user's answer, over the page.
    private enum Question {
        case forget, settings, historyAck, clearSyncHold
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strapNow: GooseStrapNow?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    @State private var link = StrapLinkFacts()
    @State private var snapshot: (source: UInt64, sample: Bool, value: StrapReads)?
    private var reads: StrapReads {
        guard let snapshot, snapshot.source == model.liveSourceGeneration, snapshot.sample == model.inSample else { return StrapReads() }
        return snapshot.value
    }
    /// A failed read must never leave a previous strap's details actionable.
    @State private var notRead = false
    @State private var question: Question?
    /// "Pair strap" was tapped here, and no strap has answered yet.
    @State private var looksForOne: Bool
    @State private var notForgotten = false
    @State private var showsSources = false

    init(pairingStandby: Bool = false) {
        _looksForOne = State(initialValue: pairingStandby)
    }

    var body: some View {
        page
            .gooseQuestion(asked)
            .gooseDataSourcesSheet(isPresented: $showsSources)
            .onChange(of: model.strap.map { ObjectIdentifier($0) }, initial: true) { readLink() }
            // `objectWillChange` comes before the change, so the facts are read on the next turn of the main queue.
            .onReceive(linkChanges) { readLink() }
            .task(id: "\(model.mode.rawValue)|\(model.liveSourceGeneration)|\(model.bundleSerial)|\(link.connected)|\(link.rangeNewest ?? 0)|\(link.isBehind)") {
                await read()
            }
            .accessibilityIdentifier("screen.strapHubAndDevices")
    }

    // MARK: - What the page goes by

    private var status: GooseStrapStatus { strapNow?.shown(inSample: model.inSample) ?? .unlinked }

    private var isPaired: Bool { model.inSample || status.state != .nonePaired }
    private var isLive: Bool { link.connected && !model.inSample }
    private var now: Int64 { model.sessionSnapshot().epochSeconds }
    private var zone: PkZone { model.presentBundle?.inputs.today.zone.pkZone ?? .timeZone(model.sessionSnapshot().zone) }

    /// The charges of this link, and else the stored ones: the last one stands with its age while the strap is away.
    private var battery: StrapBattery? {
        StrapBattery(isLive && !link.charges.isEmpty ? link.charges : reads.charges, ratedHours: reads.ratedHours,
                     now: now, isCharging: isLive && link.charging)
    }

    private var linkChanges: AnyPublisher<Void, Never> {
        guard let live = model.strap?.live else { return Empty().eraseToAnyPublisher() }
        return live.objectWillChange.receive(on: DispatchQueue.main).map { _ in }.eraseToAnyPublisher()
    }

    /// A heart rate that arrives each second changes none of it, and so draws nothing again.
    private func readLink() {
        let next = model.strap.map { StrapLinkFacts($0.live) } ?? StrapLinkFacts()
        if next != link { link = next }
        if next.connected { looksForOne = false }
    }

    private func read() async {
        model.strap?.ble.refreshPersistedSyncHold()
        let source = model.liveSourceGeneration, sample = model.inSample, serial = model.bundleSerial
        let next = await StrapReads.read(model)
        guard !Task.isCancelled, source == model.liveSourceGeneration, sample == model.inSample, serial == model.bundleSerial else { return }
        notRead = next == nil
        snapshot = next.map { (source, sample, $0) }
    }

    // MARK: - The page

    private var header: GooseHeader {
        GooseHeader(title: "Strap", back: GooseAction(label: "Back") { dismiss() }, trailing: .strap(strapNow?.state ?? .nonePaired))
    }

    @ViewBuilder private var page: some View {
        if isPaired {
            let battery = self.battery
            GooseDetailPage(header: header, card: { card }, figure: { figure(battery) }, stateLine: {
                if notRead {
                    GooseProblemLine(text: "Goose could not read what it has of the strap.", retry: GooseAction(label: "Try again") { Task { await read() } })
                } else if isLive, link.charging {
                    GooseText("Charging", role: .detail)
                }
            }, history: {
                if let battery { plot(battery) }
            }, parts: [sync, thisStrap], switches: [settings], earlier: otherDevices, related: [related], last: { forget })
        } else {
            GooseDetailPage(header: header, card: { card }, figure: { EmptyView() }, stateLine: {
                GooseText("Put the strap in pairing mode and keep it close. Goose looks for it only after you tap", role: .detail)
            }, parts: [withStrap, withoutStrap], switches: unpairedSwitches, earlier: otherDevices)
        }
    }

    // MARK: - What the user has to do

    /// One at most. Without Bluetooth nothing else can be put right, so that comes first.
    @ViewBuilder private var card: some View {
        if model.inSample {
            EmptyView()
        } else if status.link == .bluetoothRefused {
            GooseCard(title: "Bluetooth not allowed", lines: ["Goose reaches the strap over Bluetooth. Allow it in Settings."],
                      buttons: [button("Open Settings", .main, run: openSettings)])
        } else if status.link == .bluetoothOff {
            GooseCard(title: "Bluetooth off", lines: ["Goose reaches the strap over Bluetooth. Turn it on in Control Centre or in Settings."],
                      buttons: [button("Open Settings", .main, run: openSettings)])
        } else if link.refusesPairing {
            GooseCard(title: "The strap does not pair", lines: [
                "Close the WHOOP app, and forget the strap in the iPhone's Bluetooth settings.",
                "Tap the strap until its lights flash blue, then connect it here.",
            ], buttons: [button("Connect strap", .main, run: connect)])
        } else if let asked = link.clockQuestion {
            let words = ClockQuestion(differenceSec: asked.differenceSec)
            GooseCard(title: words.title, lines: [
                GooseFormatter.bothClocks(strap: Int64(asked.strapUnix), phone: Int64(asked.phoneUnix), zone: zone, today: model.today),
                words.body,
            ] + (StrapClockQuestion.waitsForHistory(asked.differenceSec) ? ["It is set once all the strap's history is here."] : []), buttons: [
                button(words.keepLabel, .secondary) { model.strap?.ble.answerClockQuestion(set: false) },
                button(words.setLabel, .main) { model.strap?.ble.answerClockQuestion(set: true) },
            ])
            .accessibilityIdentifier("strap.clockQuestion")
        } else if !isPaired {
            GooseCard(title: "Pair your strap", lines: [
                looksForOne ? "Goose is looking for a strap nearby. The first one that answers is paired."
                    : "Heart rate, sleep, strain and recovery come from your WHOOP strap. Doses work without one.",
            ], buttons: [
                button("Import data", .secondary) { showsSources = true },
                button(looksForOne ? "Look again" : "Pair strap", .main) {
                    looksForOne = true
                    connect()
                },
            ])
            .accessibilityIdentifier("strap.pair")
        } else if GooseBleSafetyGates.historyAckOffered, model.strapControls.contains(.historyAckGate), model.bleGates.historyAck == nil {
            GooseCard(title: GooseFormatter.tellStrapQuestion(), lines: [
                GooseFormatter.tellStrapCost(on: true),
                GooseFormatter.tellStrapCost(on: false),
            ], buttons: [
                button(GooseFormatter.tellStrapButton(on: true), .destructive) { setHistoryAck(true) },
                button(GooseFormatter.tellStrapButton(on: false), .main) { setHistoryAck(false) },
            ])
            .accessibilityIdentifier("strap.memory.card")
        }
    }

    private func button(_ label: String, _ kind: GooseButtonKind, run: @escaping @MainActor () -> Void) -> GooseSheetButton {
        GooseSheetButton(action: GooseAction(label: label, run: run), kind: kind)
    }

    private func openSettings() {
        if let settings = URL(string: UIApplication.openSettingsURLString) { openURL(settings) }
    }

    private func connect() {
        guard model.strapControls.contains(.connect) else { return }
        model.connectStrap()
    }

    private func setHistoryAck(_ on: Bool) {
        guard !model.inSample, model.strapControls.contains(.historyAckGate) else { return }
        model.bleGates.historyAckEnabled = on
    }

    // MARK: - The charge

    private func figure(_ battery: StrapBattery?) -> some View {
        // The link's own word comes before the last one that was stored.
        let charge = status.link == .connected ? status.batteryPct ?? battery?.level : battery?.level
        return GooseFigure(shown: charge.map { GooseShown.value(GooseFormatter.percent($0)) } ?? (reads.isRead ? .missing(.notKnown) : notRead ? .missing(.notLoaded) : .loading),
                           size: .large, supporting: battery.flatMap(beside))
    }

    /// How long the charge lasts while the strap is there, and when it was read while it is not.
    private func beside(_ battery: StrapBattery) -> GooseSupporting? {
        if isLive {
            guard !link.charging, let estimate = battery.estimate else { return nil }
            return .reading(label: "Lasts about", shown: .value(GooseFormatter.batteryLasts(hours: estimate.remainingHours)),
                            line: GooseFormatter.batteryRate(isMeasured: estimate.source == .measured))
        }
        let time = GooseReadout(parts: [GooseReadoutPart(number: GooseFormatter.time(battery.readAt, zone: zone))])
        return .reading(label: "Read at", shown: .value(time),
                        line: GooseFormatter.shortDate(PkLocalDate(epochSec: battery.readAt, zone: zone), today: model.today))
    }

    private func plot(_ battery: StrapBattery) -> some View {
        let line = battery.line
        return VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            edgeToEdge {
                GooseDayLine(lines: [line.series], unit: GooseFormatter.batteryUnit, scale: 0...100, longestSilence: StrapBattery.longestSilence,
                             start: line.start, end: line.end, zone: zone, now: now, height: .large,
                             guide: { GooseFormatter.percent($0).parts.first?.number ?? GooseFormatter.noValue },
                             read: { moment in
                                 line.value(at: moment).map { [(name: "", shown: .value(GooseFormatter.percent($0)))] } ?? []
                             }, emptyReason: .notKnown)
            }
            if let charged = battery.charged {
                GooseText(GooseFormatter.batteryCharged(charged.at, from: charged.from, zone: zone, today: model.today), role: .detail)
            }
        }
    }

    // MARK: - Sync

    private var hasPersistedSyncHold: Bool {
        guard !model.inSample else { return false }
        return model.strap != nil ? link.hasPersistedSyncHold : reads.hasPersistedSyncHold
    }

    private var sync: GooseSection {
        let status = self.status, isSyncing = isLive && status.syncing
        // Reading what the strap holds changes nothing on it.
        let ask = isLive && !isSyncing ? GooseAction(label: "Sync now") { model.strap?.ble.syncNow() } : nil
        return GooseSection(isSyncing ? "Syncing" : "Sync", action: ask, icon: ask == nil ? nil : .again) {
            lastSync(status)
            if model.inSample {
                notInSample("Sync now")
            } else if let waits = reads.waiting(until: link.isBehind ? link.rangeNewest : nil) {
                GooseListRow(title: "Still on the strap", detail: GooseFormatter.since(waits.from, zone: zone, today: model.today),
                             kind: .fact(GooseFormatter.duration(minutes: Double(waits.until - waits.from) / 60).text))
            }
        } note: {
            if !syncLines.isEmpty {
                VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                    ForEach(syncLines, id: \.self) { GooseText($0, role: .detail) }
                }
                .accessibilityIdentifier("strap.syncLines")
            }
        } below: {
            if hasPersistedSyncHold {
                GooseButton(label: "Clear stuck sync hold", kind: .secondary, enabled: !isSyncing) {
                    question = .clearSyncHold
                }
                .accessibilityIdentifier("strap.clearSyncHold")
            }
        }
    }

    private func lastSync(_ status: GooseStrapStatus) -> GooseListRow {
        if let at = status.lastSyncedAt.map({ Int64($0) }) {
            return GooseListRow(title: "Last full sync", detail: GooseFormatter.dateTime(at, zone: zone, today: model.today),
                                kind: .fact(GooseFormatter.ago(at, now: now)))
        }
        return GooseListRow(title: "Last full sync", kind: .fact(status.lastSyncIsKnown ? "None" : GooseMissing.notKnown.text))
    }

    /// What held the last sync back, and what the strap keeps to itself.
    private var syncLines: [String] {
        guard !model.inSample else { return [] }
        var lines: [String] = []
        if let words = status.syncWords { lines.append(words) }
        if link.rawRecordingGoesOn { lines.append(GooseFormatter.rawRecordingGoesOn()) }
        // Not while it is known that everything arrived. A 5.0 or MG does not say what it still holds.
        if link.rangeNewest == nil || link.isBehind {
            if !GooseBleSafetyGates.historyAckOffered {
                lines.append(GooseFormatter.tellStrapNotOffered())
            } else if !model.bleGates.historyAckEnabled {
                lines.append(GooseFormatter.tellStrapNow(on: false))
            }
        }
        return lines
    }

    // MARK: - This strap

    private var thisStrap: GooseSection {
        GooseSection("This strap") {
            WristAlertsRow(identifier: "strap.wristAlerts")
            if model.inSample {
                notInSample("ECG recordings")
                notInSample("Motion recordings")
            } else {
                recordings
            }
            GooseListRow(title: "Model", kind: .fact(reads.device?.model ?? GooseMissing.notKnown.text))
            if model.inSample {
                notInSample("Firmware")
                notInSample("Clock")
                notInSample("Connection")
            } else {
                facts
            }
        } below: {
            linkButton
        }
    }

    @ViewBuilder private var recordings: some View {
        GooseListRow(title: "ECG recordings", kind: reads.ecg.map { GooseRowKind.link($0 == 0 ? "None" : GooseFormatter.count($0)) } ?? .link()) {
            navigator?.open(.ecgArchive)
        }
        .accessibilityIdentifier("strap.ecg")
        GooseListRow(title: "Motion recordings", kind: .link("Recorded readings")) { navigator?.open(.hardwareTelemetryTab(.imuScope)) }
            .accessibilityIdentifier("strap.motion")
    }

    /// The strap itself says these, so they stand only while it is there. Its firmware is asked for at each connection.
    @ViewBuilder private var facts: some View {
        if let firmware = link.firmware, !firmware.isEmpty {
            GooseListRow(title: "Firmware", kind: .fact(firmware))
        } else {
            GooseListRow(title: "Firmware", detail: link.connected ? nil : "Known once the strap is connected", kind: .fact(GooseMissing.notKnown.text))
        }
        if status.link == .connected {
            GooseListRow(title: "Clock", detail: link.clockSet.map {
                GooseFormatter.clockSet(Int64($0.atUnix), bySec: Int64($0.differenceSec), zone: zone, today: model.today)
            }, kind: .fact(clockWords))
            GooseListRow(title: "Connection", kind: .fact(link.bondIsProven ? "Secure" : "Not confirmed"))
        }
    }

    private var clockWords: String {
        if link.clockQuestion != nil { return "Not in step" }
        return switch link.clockNote {
        case .waitsForHistory: "Set after the history"
        case .notTaken: "Did not take the new time"
        case .notRead: "Did not say its time"
        case nil: "In step with this phone"
        }
    }

    @ViewBuilder private var linkButton: some View {
        if model.inSample {
            off("Connect strap")
        } else if link.connected {
            GooseButton(label: "Disconnect strap", kind: .secondary) {
                if model.strapControls.contains(.disconnect) { model.strap?.disconnect() }
            }
            .accessibilityIdentifier("strap.disconnect")
        } else {
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                if BleCentralSession.disconnectedByUser {
                    GooseText("Disconnected by you. Goose does not look for it until you connect.", role: .body)
                }
                GooseButton(label: "Connect strap", kind: .secondary, press: connect).accessibilityIdentifier("strap.connect")
            }
        }
    }

    /// A button that would reach the real strap.
    private func off(_ label: String) -> some View {
        VStack(spacing: GooseSpacing.s8) {
            GooseButton(label: label, kind: .secondary, enabled: false) {}
            GooseText(GooseInSample.note, role: .detail)
        }
    }

    // MARK: - Settings, other devices, related

    /// Turning it off works at once, also while the strap is away.
    private var settings: GooseSection {
        let isOn = model.bleGates.persistentStrapWritesEnabled
        return GooseSection("Strap settings") {
            if GooseBleSafetyGates.historyAckOffered {
                historyAckSettingRow
            }
            if model.inSample {
                notInSample("Change strap settings")
            } else if link.connected || isOn {
                GooseListRow(title: "Change strap settings", detail: "Lets Goose write its name and options", kind: .toggle(isOn: isOn, change: { on in
                    if on { question = .settings } else { model.bleGates.persistentStrapWritesEnabled = false }
                }))
                .accessibilityIdentifier("strap.settings")
            } else {
                GooseListRow(title: "Change strap settings", kind: .notYet("Needs the strap connected"))
            }
        }
    }

    private var unpairedSwitches: [GooseSection] {
        guard GooseBleSafetyGates.historyAckOffered else { return [] }
        return [GooseSection("Strap settings") { historyAckSettingRow }]
    }

    @ViewBuilder private var historyAckSettingRow: some View {
        if model.inSample {
            notInSample(GooseFormatter.tellStrap())
        } else {
            let ackOn = model.bleGates.historyAckEnabled
            GooseListRow(title: GooseFormatter.tellStrap(), detail: GooseFormatter.tellStrapNow(on: ackOn), kind: .toggle(isOn: ackOn, change: { on in
                guard model.strapControls.contains(.historyAckGate) else { return }
                if on { question = .historyAck } else { setHistoryAck(false) }
            }))
            .accessibilityIdentifier("strap.historyAck")
        }
    }

    /// Another strap or a gym machine in the list, also one that was taken out of it. Its days stay.
    private var otherDevices: [GooseSection] {
        guard !reads.others.isEmpty else { return [] }
        return [GooseSection("Other devices") {
            ForEach(reads.others) { device in
                GooseListRow(title: device.displayName, kind: .fact(Self.words(device.status)))
            }
        }]
    }

    private static func words(_ status: DeviceStatus) -> String {
        switch status {
        case .active: "In use"
        case .paired: "Not in use"
        case .archived: "Removed"
        }
    }

    private var related: GooseSection {
        GooseSection("Related") {
            if model.inSample { notInSample("Data sources") } else { dataSources }
        }
    }

    private var dataSources: GooseListRow { GooseListRow(title: "Data sources", kind: .link()) { showsSources = true } }

    private func notInSample(_ title: String) -> GooseListRow { GooseListRow(title: title, kind: .notYet(GooseInSample.note)) }

    // MARK: - No strap

    private var withStrap: GooseSection {
        GooseSection("With a strap") {
            GooseListRow(title: "Battery and sync", kind: .notYet("Needs a strap"))
            GooseListRow(title: "ECG and motion recordings", kind: .notYet("Needs a strap"))
            GooseListRow(title: "Wrist alerts", kind: .notYet("Needs a strap"))
        }
    }

    private var withoutStrap: GooseSection {
        GooseSection("Without a strap") {
            dataSources
            GooseListRow(title: "Apple Health", kind: .link()) { navigator?.open(.privacyHealthData) }
            bluetoothAccess
        }
    }

    /// Nothing asks for it here: the phone does, at the first tap on "Pair strap".
    private var bluetoothAccess: GooseListRow {
        switch CBCentralManager.authorization {
        case .notDetermined: GooseListRow(title: "Bluetooth access", kind: .fact("Not asked yet"))
        case .allowedAlways: GooseListRow(title: "Bluetooth access", kind: .link("Allowed"), open: openSettings)
        default: GooseListRow(title: "Bluetooth access", kind: .link("Not allowed"), open: openSettings)
        }
    }

    // MARK: - Forget

    @ViewBuilder private var forget: some View {
        if model.inSample {
            off("Forget strap")
        } else {
            VStack(alignment: .leading, spacing: 0) {
                GooseButton(label: "Forget strap", kind: .destructive) { question = .forget }.accessibilityIdentifier("strap.forget")
                if notForgotten {
                    GooseProblemLine(text: "Not forgotten. The strap is still paired.", retry: GooseAction(label: "Try again") { forgetIt() })
                }
            }
        }
    }

    private var asked: GooseSheetQuestion? {
        switch question {
        case nil: nil
        case .forget:
            GooseSheetQuestion(title: GooseFormatter.forgetStrapQuestion(reads.device?.displayName ?? "the strap"), sentences: [
                "Goose stops connecting to it. All its days stay on this phone. This cannot be undone, but the strap can be paired again.",
                "Forgetting the strap does not clear an alarm already on it. It may still buzz.",
            ], buttons: [
                button("Forget strap", .destructive) {
                    question = nil
                    forgetIt()
                },
                button("Keep strap", .main) { question = nil },
            ])
        case .settings:
            GooseSheetQuestion(title: "Change strap settings?", sentences: [
                "Goose can then write the strap's name and options. They are stored on the strap, and stay there also when this is off again.",
            ], buttons: [
                button("Turn on", .destructive) {
                    question = nil
                    guard model.strapControls.contains(.persistentWritesGate) else { return }
                    model.bleGates.persistentStrapWritesEnabled = true
                },
                button("Keep off", .main) { question = nil },
            ])
        case .historyAck:
            GooseSheetQuestion(title: GooseFormatter.tellStrapQuestion(), sentences: [
                GooseFormatter.tellStrapCost(on: true),
                GooseFormatter.tellStrapCost(on: false),
            ], buttons: [
                button(GooseFormatter.tellStrapButton(on: true), .destructive) {
                    question = nil
                    setHistoryAck(true)
                },
                button(GooseFormatter.tellStrapButton(on: false), .main) {
                    question = nil
                    setHistoryAck(false)
                },
            ])
        case .clearSyncHold:
            GooseSheetQuestion(title: "Clear stuck sync hold?", sentences: [
                "This clears the saved sync hold so Goose can resume draining your strap from its current position. All stored sleep, HRV, recovery, and dose data stay untouched.",
            ], buttons: [
                button("Clear hold", .destructive) {
                    question = nil
                    let targetId = reads.device?.id
                    Task {
                        let cleared = await model.clearStuckSyncHold(for: targetId)
                        if cleared { await read() }
                    }
                },
                button("Cancel", .main) { question = nil },
            ])
        }
    }

    /// First the list, then the link: a strap that is still in the list would be connected again. The entry stays and with it every
    /// day it recorded. It only names no strap any more, as in a new store, so the next one that is paired goes on with it.
    private func forgetIt() {
        guard !model.inSample, let device = reads.device, let peripheral = device.peripheralId else { return }
        notForgotten = false
        Task {
            do {
                try await model.forgetStrap(device.id, detach: peripheral)
            } catch {
                notForgotten = true
                return
            }
            strapNow?.follow(model.strap)
            await strapNow?.lookUp(model)
            await read()
        }
    }
}

// MARK: - The question over a page

private struct QuestionOverPage: ViewModifier {
    /// As a sheet dims what stands above its question.
    private static let dimmed = 0.6

    let question: GooseSheetQuestion?

    @Environment(\.accessibilityReduceMotion) private var reduced
    /// The second tap of two must not answer.
    @State private var isSettled = false

    func body(content: Content) -> some View {
        content
            .opacity(question == nil ? 1 : Self.dimmed)
            .allowsHitTesting(question == nil)
            .accessibilityHidden(question != nil)
            .overlay(alignment: .bottom) {
                if let question {
                    GooseSheetAsk(question: question)
                        .allowsHitTesting(isSettled)
                        .transition(.move(edge: .bottom))
                        .accessibilityAction(.escape) { question.safe?.run() }
                        .task {
                            try? await Task.sleep(for: .milliseconds(350))
                            isSettled = true
                        }
                        .onDisappear { isSettled = false }
                }
            }
            .animation(GooseMotion.animation(GooseMotionTokens.sheet, reduceMotion: reduced), value: question != nil)
    }
}

extension View {
    /// `question` comes up from the bottom, over the page that asks it. Nothing under it can be tapped until it is answered.
    func gooseQuestion(_ question: GooseSheetQuestion?) -> some View { modifier(QuestionOverPage(question: question)) }
}

// MARK: - What the page reads

/// What the page needs of the link. `LiveState` changes with every heart beat, and this does not.
private struct StrapLinkFacts: Equatable {
    var connected = false
    var charging = false
    var charges: [StrapCharge] = []
    var firmware: String?
    var bondIsProven = false
    var refusesPairing = false
    var clockQuestion: StrapClockQuestion?
    var clockNote: StrapClockNote?
    var clockSet: StrapClockChange?
    /// The strap's newest record, when it says which that is.
    var rangeNewest: Int?
    /// It holds newer records than this phone.
    var isBehind = false
    var rawRecordingGoesOn = false
    var hasPersistedSyncHold = false

    init() {}

    @MainActor
    init(_ live: LiveState) {
        connected = live.connected
        charging = live.charging == true
        charges = live.batterySamples.map { StrapCharge(at: Int64($0.ts), level: $0.soc) }
        firmware = live.strapFirmware
        bondIsProven = live.bondIsProven
        refusesPairing = live.pairingHint != nil || live.reconnectGuide != nil
        clockQuestion = live.clockQuestion
        clockNote = live.clockNote
        clockSet = live.clockSet
        rangeNewest = live.strapRange.flatMap { $0.newestUnix > 0 ? $0.newestUnix : nil }
        isBehind = live.historyPendingSync
        rawRecordingGoesOn = live.rawRecordingGoesOn
        hasPersistedSyncHold = live.hasPersistedSyncHold
    }
}

/// What the store has of the strap.
private struct StrapReads: Sendable {
    var isRead = false
    /// The strap that is paired. In the sample the sample person's.
    var device: PairedDevice?
    var others: [PairedDevice] = []
    var charges: [StrapCharge] = []
    var ecg: Int?
    /// The newest heart rate on this phone.
    var newestHere: Int64?
    var hasPersistedSyncHold = false

    /// What a full charge of this kind of strap usually lasts, for as long as its own use says nothing.
    var ratedHours: Double {
        device?.model.contains("4.0") == true ? BatteryEstimator.ratedLifeHoursWhoop4 : BatteryEstimator.ratedLifeHoursWhoop5
    }

    /// The part that is on the strap and not here. Nothing when the strap holds nothing newer, or did not say so.
    func waiting(until newest: Int?) -> (from: Int64, until: Int64)? {
        guard let newest, let newestHere, Int64(newest) > newestHere else { return nil }
        return (newestHere, Int64(newest))
    }

    /// Nothing when the store does not answer: then what stood there stays.
    @MainActor
    static func read(_ model: GooseAppModel) async -> StrapReads? {
        let inSample = model.inSample, now = Int(model.sessionNow().timeIntervalSince1970)
        return try? await model.readStrapStore { whoop in
            var out = StrapReads(isRead: true)
            let rows = try whoop.deviceRegistry.all()
            let straps = rows.filter { inSample ? SourceIdentity.isWhoop($0) : GooseStrapLink.isPaired($0) }
            out.device = straps.first { $0.status == .active } ?? straps.first
            // The entry of a new store names no strap, and what a file brought is a source and no device.
            out.others = rows.filter { row in
                row.id != out.device?.id && !row.isImportSource && (!SourceIdentity.isWhoop(row) || row.peripheralId != nil || row.status == .archived)
            }
            if !inSample { out.ecg = try? await whoop.ecgReadings().count }
            guard let device = out.device else { return out }
            out.charges = try await charges(of: device.id, in: whoop, until: now)
            out.newestHere = try await whoop.latestHRSampleTs(deviceId: device.id).map { Int64($0) }
            if !inSample {
                out.hasPersistedSyncHold = (try? await whoop.hasPersistedStrapHold(for: device.id)) ?? false
            }
            return out
        }
    }

    /// The charges of the last 14 days, all of them. A read gives the oldest first, so one with a limit would leave out the newest.
    private static func charges(of id: String, in store: WhoopStore, until now: Int) async throws -> [StrapCharge] {
        let limit = 2_000
        var charges: [StrapCharge] = [], from = now - 14 * 86_400
        while true {
            let rows = try await store.batterySamples(deviceId: id, from: from, to: now, limit: limit)
            charges += rows.compactMap { row in row.soc.map { StrapCharge(at: Int64(row.ts), level: $0) } }
            guard rows.count == limit, let last = rows.last else { return charges }
            from = last.ts + 1
        }
    }
}

struct StrapCharge: Hashable, Sendable {
    let at: Int64
    let level: Double
}

/// The charge since it was last charged. How long it lasts is `BatteryEstimator`'s answer, and the line after now is drawn to it.
struct StrapBattery {
    /// The strap can be away for days. Between two readings its charge only goes down, so they are joined.
    static let longestSilence = Int64(BatteryTimeline.longestSilence)

    let readAt: Int64
    let level: Double
    let estimate: BatteryEstimator.Estimate?
    /// When it was last charged, and from where. The first is not known when every reading since is of the same use.
    let charged: (at: Int64, from: Double?)?
    let line: Line

    init?(_ charges: [StrapCharge], ratedHours: Double, now: Int64, isCharging: Bool) {
        guard let timeline = BatteryEstimator.timeline(samples: charges.map { (Int($0.at), $0.level) },
                                                       ratedHours: ratedHours, now: Int(now), isCharging: isCharging) else { return nil }
        readAt = Int64(timeline.last.ts)
        level = timeline.last.soc
        estimate = timeline.estimate
        charged = timeline.peak.map { (at: Int64($0.ts), from: timeline.trough?.soc) }
        let points = timeline.readings + timeline.estimatedTail
        let series = GooseDayLineSeries(name: nil, readings: points.map { GooseDayLineReading(at: Int64($0.ts), value: $0.soc) },
                                        colour: .textPrimary, estimatedFrom: timeline.estimatedTail.isEmpty ? nil : readAt)
        line = Line(series: series, start: Int64(timeline.start), end: Int64(timeline.end), now: now)
    }

    struct Line {
        let series: GooseDayLineSeries
        let start: Int64
        let end: Int64
        fileprivate let now: Int64
        fileprivate let zone = PkZone.fixed(offsetSec: 0)

        /// What the line has at `moment`, read off as it is drawn.
        func value(at moment: Int64) -> Double? {
            GooseDayLineStretches(series, gaps: [], longestSilence: StrapBattery.longestSilence, axis: .clock(start: start, end: end, zone: zone), now: now)
                .value(at: moment)
        }
    }
}

// MARK: - ECG

extension GooseAppModel {
    /// A local archive can be read without a connected strap. Frozen and Sample
    /// screens never read recordings, even if a previous source still has a link.
    var canReadECGArchive: Bool { liveSourcesAllowed && !isFixtureLaunch }

    /// Seeded stores allow archive reads only. Recording also requires a ready owner and consent.
    var isPersonalECGArchive: Bool { canReadECGArchive && patientSeed == nil }
}

/// A transport owner must recheck consent, MG capability and lease at start.
/// Cancelling a session must also cancel a start still waiting for the link.
@MainActor
protocol ECGRecordingOwner: AnyObject {
    var capability: GooseScreens.ECGRead.Capability { get }
    func start(id: UUID) throws -> AsyncThrowingStream<GooseScreens.ECGRead.Capture, Error>
    func cancel(id: UUID)
}

struct ECGArchiveScreen: View {
    static let offlineCapability = GooseScreens.ECGRead.Capability.unavailable(
        "Recording requires a supported MG clasp and capture service.")

    @Environment(GooseAppModel.self) private var model
    private let owner: (any ECGRecordingOwner)?

    init(owner: (any ECGRecordingOwner)? = nil) { self.owner = owner }

    var body: some View {
        Group {
            if !model.isPersonalECGArchive || !model.liveStrapControlsAllowed {
                ECGRecordings(owner: nil)
            } else if let owner {
                ECGRecordings(owner: owner)
            } else if let strap = model.strap {
                ConnectedECGRecordings(strap: strap, live: strap.live)
                    .id(ObjectIdentifier(strap))
            } else {
                ECGRecordings(owner: nil)
            }
        }
        .id("\(model.liveSourceGeneration)|\(model.mode.rawValue)|\(model.inSample)")
        .toolbar(.hidden, for: .navigationBar)
    }
}

private struct ConnectedECGRecordings: View {
    let strap: GooseStrapLink
    @ObservedObject var live: LiveState

    var body: some View {
        // Reading an archive must never initialize a central or ask for Bluetooth permission.
        ECGRecordings(owner: live.connected && live.encryptedBond ? strap.ble.ecgRecording : nil)
    }
}

private struct ECGRecordings: View {
    @Environment(\.scenePhase) private var scenePhase
    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.gooseTheme) private var theme
    let owner: (any ECGRecordingOwner)?
    @State private var answer: ECGProjection?
    @State private var selected: String?
    @State private var confirming: String?
    @State private var deleting = false
    @State private var failure: String?
    @State private var revision = 0
    @State private var sheet = false
    @State private var session: UUID?
    @State private var sessionOwner: (any ECGRecordingOwner)?
    @State private var capture: GooseScreens.ECGRead.Capture = .idle

    private var capability: GooseScreens.ECGRead.Capability {
        if model.inSample { return .sample }
        guard model.isPersonalECGArchive, model.liveStrapControlsAllowed, let owner else {
            return ECGArchiveScreen.offlineCapability
        }
        if sheet && capture == .retryAvailable {
            guard let session, sessionOwner === owner, let recording = owner as? MGECGRecordingOwner,
                  recording.canRetry(after: session) else { return .unavailable("This recording session has ended.") }
        }
        return owner.capability
    }

    private var read: GooseScreens.ECGRead {
        let time = model.sessionSnapshot()
        let strips = (answer?.archive ?? []).map { row in
            GooseScreens.ECGRead.Strip(id: row.id,
                date: GooseFormat.dayClock(Int64(row.startTs), time.zone, today: time.calendarDate),
                seconds: row.seconds, bpm: row.averageHr)
        }
        return .init(strips: strips, selectedID: selected, capability: capability, capture: capture)
    }

    var body: some View {
        VStack(spacing: GooseSpacing.s16) {
            HStack {
                Button {
                    if selected == nil { dismiss() } else { selected = nil; confirming = nil }
                } label: {
                    Image(systemName: "chevron.left").frame(width: 44, height: 44)
                }.accessibilityLabel("Back")
                Text(selected == nil ? "ECG recordings" : "ECG recording").font(.title2)
                Spacer()
            }
            ScrollView {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    if let failure {
                        Text(failure)
                        Button("Try again") { revision += 1 }
                    } else if let selected, model.canReadECGArchive {
                        if let detail = answer?.detail, detail.reading.id == selected {
                            instruments(detail)
                            ECGDetailPage(read: read) { intent in
                                if case .requestDeletion(let id) = intent, model.isPersonalECGArchive, !deleting { confirming = id }
                            }
                            .disabled(!model.isPersonalECGArchive)
                            if confirming == selected {
                                GooseAskFirst(title: GooseAskFirstWords.deleteTitle("this recording"),
                                              detail: "Its trace and measurements go with it.", id: "telemetry.ecg.delete",
                                              onConfirm: { delete(selected) }, onKeep: { confirming = nil })
                            }
                        } else { ProgressView("Reading trace") }
                    } else if answer != nil || !model.canReadECGArchive {
                        ECGArchivePage(read: read) { intent in
                            switch intent {
                            case .record:
                                guard capability == .ready else { return }
                                capture = .idle
                                sheet = true
                            case .open(let id): selected = id
                            }
                        }
                    } else { ProgressView("Reading ECG archive") }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, GooseSpacing.pageEdge)
            }
        }
        .foregroundStyle(theme.inkPrimary)
        .background(theme.void.ignoresSafeArea())
        .accessibilityIdentifier(selected == nil ? "screen.ecgArchive" : "screen.ecgDetail")
        .task(id: "\(selected ?? "")|\(revision)|\(model.bundleSerial)") { await reload() }
        .sheet(isPresented: $sheet, onDismiss: {
            cancelCapture()
            // A terminal trace can already be committed while the clasp stop is being verified.
            if case .recording = capture { revision += 1 }
        }) {
            ECGCapturePage(read: read) { intent in
                switch intent {
                case .start, .retry:
                    guard let owner, capability == .ready else { return }
                    if case .retry = intent {
                        guard capture == .retryAvailable, session != nil, sessionOwner === owner else { return }
                    } else {
                        guard capture == .idle, session == nil else { return }
                    }
                    let id = UUID()
                    if let recording = owner as? MGECGRecordingOwner {
                        guard let strap = model.strap, strap.ble.ecgRecording === recording else { return }
                        let generation = model.liveSourceGeneration
                        recording.approve(id: id, retryOf: session) { [weak model, weak strap] in
                            guard let model, let strap else { return false }
                            return model.liveSourceGeneration == generation && model.liveStrapControlsAllowed
                                && model.isPersonalECGArchive && model.strap === strap
                        }
                    }
                    capture = .waiting
                    sessionOwner = owner
                    session = id
                case .cancel:
                    cancelCapture()
                    sheet = false
                }
            }
            .task(id: session) { [id = session] in
                if let id { await record(id) }
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .background { cancelCapture(); sheet = false }
            }
            .onDisappear { cancelCapture() }
        }
        .onDisappear { cancelCapture() }
    }

    private func reload() async {
        guard model.canReadECGArchive else { answer = nil; return }
        let id = selected
        failure = nil
        do {
            let next = try await model.readStrapStore { store in
                try await ecg(.archive(store: store, selectedID: id))
            }
            guard !Task.isCancelled, selected == id else { return }
            answer = next
            if id != nil && next.detail == nil { selected = nil; confirming = nil }
        } catch {
            if !Task.isCancelled { failure = "Could not read ECG recordings." }
        }
    }

    private func delete(_ id: String) {
        guard model.isPersonalECGArchive, confirming == id, selected == id, !deleting else { return }
        confirming = nil
        guard let write = model.deleteRecording(id: id, source: model.mode) else {
            failure = "Could not delete the recording."
            return
        }
        deleting = true
        Task {
            defer { deleting = false }
            switch await write.value {
            case .saved:
                answer = nil
                if selected == id { selected = nil }
                revision += 1
            case .failed(let message), .partial(let message): failure = message
            }
        }
    }

    private func cancelCapture() {
        guard let id = session else { return }
        session = nil
        sessionOwner?.cancel(id: id)
        sessionOwner = nil
    }

    private func record(_ id: UUID) async {
        guard session == id, capture == .waiting else { return }
        guard !Task.isCancelled, let owner = sessionOwner, capability == .ready else {
            cancelCapture()
            capture = .failed("Recording unavailable.")
            return
        }
        // The sheet owns the offer until a fresh consent replaces the attempt or dismissal cancels it.
        defer { if session == id && capture != .retryAvailable { cancelCapture() } }
        do {
            for try await update in try owner.start(id: id) {
                guard !Task.isCancelled, session == id, model.isPersonalECGArchive else { return }
                capture = update
                switch update {
                case .retryAvailable: return
                case .saved: session = nil; sessionOwner = nil; revision += 1; return
                case .failed: revision += 1; return
                default: break
                }
            }
        } catch {}
        if session == id { capture = .failed("Recording interrupted. No completed trace was received.") }
    }

    @ViewBuilder
    private func instruments(_ detail: CoreEcg.Detail) -> some View {
        let start = Int64(detail.reading.startTs) * 1_000
        let samples = detail.samples.enumerated().map { index, sample in
            PlotSpec.Sample(utcMs: start + Int64(index * 1_000 / CoreEcg.sampleRate),
                            value: sample.map(Double.init), source: "Clasp", unit: "counts")
        }
        if let last = samples.last, last.utcMs > start, detail.samples.contains(where: { $0 != nil }) {
            GoosePlot(model: PlotSpec(mode: .line, domain: start...last.utcMs,
                lanes: [PlotSpec.Lane(samples: samples, signal: .coreFocus)], spoken: "Clasp ECG strip",
                axisFormat: .minutesSeconds, showsAxisLabels: true), twin: { EmptyView() }, send: { _ in })
                .frame(height: 160).accessibilityIdentifier("telemetry.ecg.plot")
            Text("Single lead · \(CoreEcg.sampleRate) Hz · Raw counts").font(.caption)
            if model.isPersonalECGArchive {
                ShareLink(item: traceCSV(detail)) { Label("Export CSV", systemImage: "square.and.arrow.up") }
            }
        } else { Text("No trace available") }
        if let analysis = detail.analysis {
            let pr = analysis.prMs.map { "\(Int($0.rounded())) ms" } ?? "—"
            let qrs = analysis.qrsMs.map { "\(Int($0.rounded())) ms" } ?? "—"
            let qtc = analysis.qtcFridericiaMs.map { "\(Int($0.rounded())) ms" } ?? "—"
            if analysis.template.count >= 2 {
                GooseEcgTemplateView(samples: analysis.template, headline: "PR \(pr) · QRS \(qrs) · QTcF \(qtc)",
                                     accent: .oxygenBpc, height: 84).accessibilityIdentifier("telemetry.ecg.template")
            }
            Text("Mean \(Int(analysis.meanHeartRate.rounded())) bpm · \(analysis.beatsDetected) beats")
        }
    }

    private func traceCSV(_ detail: CoreEcg.Detail) -> String {
        "elapsed_ms,raw_counts\n" + detail.samples.enumerated().map { index, value in
            "\(index * 1_000 / CoreEcg.sampleRate),\(value.map(String.init) ?? "")"
        }.joined(separator: "\n")
    }
}
