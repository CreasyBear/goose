import Foundation
import WhoopStore

/// Looking for a strap, pairing it and forgetting it, for the pages. None of it reaches the user's strap from the sample.
extension GooseAppModel {
    /// Looks for the straps that are near. They stand in `strap?.live.strapSearch`, and nothing connects until one is picked. It ends by
    /// itself. The first time it is what makes the phone ask for Bluetooth.
    func lookForStraps() {
        guard !inSample, !isSwitchingSample else { return }
        sources.strapLink()?.look()
    }

    /// The page with the list closes.
    func stopLookingForStraps() { strap?.ble.stopLooking() }

    /// True iff the active live strap currently has a persisted sync hold (`strap_asked_*`).
    var hasPersistedSyncHold: Bool { !inSample && (strap?.ble.hasPersistedSyncHold == true) }

    /// Opt-in, user-confirmed manual recovery action: clears ONLY the persisted strap sync hold
    /// for the active strap without touching stored sleep, HRV, recovery, or dose data.
    /// Fails closed (`false`) in Sample mode, fixture launches, or while backfilling.
    @discardableResult
    func clearStuckSyncHold(for deviceId: String? = nil) async -> Bool {
        guard !inSample, !isSwitchingSample, !GooseBleSafetyGates.isSampleMode,
              !isFixtureLaunch, GooseInSample.files == .users else {
            return false
        }
        if let ble = strap?.ble {
            return await ble.clearStuckSyncHold()
        }
        let targetId = deviceId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        do {
            return try await writeBothStores { whoop, _ in
                let resolvedId: String
                if !targetId.isEmpty {
                    resolvedId = targetId
                } else {
                    let rows = try whoop.deviceRegistry.all()
                    let straps = rows.filter(GooseStrapLink.isPaired)
                    resolvedId = (straps.first { $0.status == .active } ?? straps.first)?.id ?? ""
                }
                guard !resolvedId.isEmpty else { return false }
                return try await whoop.clearPersistedStrapHoldAtomically(for: resolvedId)
            }
        } catch {
            return false
        }
    }

    /// The user picked `nearby`: it is the strap in use from now on, and Goose connects to it. With `replaces` it takes the place of the strap
    /// before it, and the days of both stand together. Without, it gets an entry of its own, for a second person. When this throws, the strap
    /// is not paired.
    func pairStrap(_ nearby: NearbyStrap, replaces: Bool = true) async throws {
        let generation = liveSourceGeneration
        guard !inSample, !isSwitchingSample, let link = sources.strapLink() else { throw GooseWriterAdmission.Refusal.stale }
        try await link.pair(nearby, replaces: replaces)
        guard !inSample, !isSwitchingSample, generation == liveSourceGeneration else { throw GooseWriterAdmission.Refusal.stale }
        BleCentralSession.disconnectedByUser = false
    }

    /// The device registry is authoritative. Record the intended peripheral before changing it so
    /// a killed process can finish the local cleanup, without clearing an alarm on the hardware.
    func forgetStrap(_ id: String, detach peripheral: String? = nil) async throws {
        guard !inSample, !isSwitchingSample, GooseInSample.files == .users else { throw GooseWriterAdmission.Refusal.stale }
        let source = liveSourceGeneration
        try await writeBothStores { whoop, _ in
            let list = whoop.deviceRegistry
            guard let entry = try list.all().first(where: { $0.id == id }), GooseStrapLink.isPaired(entry),
                  let target = entry.peripheralId, UUID(uuidString: target) != nil,
                  peripheral == nil || peripheral == target else { throw GooseWriterAdmission.Refusal.stale }
            try StrapRelease.record(target)
            if peripheral == nil { try list.archive(id) }
            else { try list.setPeripheralId(id, peripheralId: nil) }
        }
        guard source == liveSourceGeneration else { return }
        await finishStrapReleases()
    }

    var hasPendingStrapRelease: Bool { StrapRelease.pending?.isEmpty == false }

    /// A marker written before an interrupted archive is harmless. A still-paired strap always wins.
    func finishStrapReleases() async {
        guard !inSample, GooseInSample.files == .users, !isSwitchingSample,
              let pending = StrapRelease.pending, !pending.isEmpty else { return }
        let source = liveSourceGeneration, generation = store.admission.generation
        guard let paired = try? await readStrapStore({ whoop in
            try whoop.deviceRegistry.all().filter(GooseStrapLink.isPaired)
                .compactMap { $0.peripheralId?.lowercased() }
        }), source == liveSourceGeneration, store.admission.isCurrent(generation), !inSample, !isSwitchingSample else { return }
        for (url, peripheral) in pending {
            if !paired.contains(peripheral.lowercased()) {
                if let strap, strap.ble.connectedPeripheralUUID?.lowercased() == peripheral.lowercased() {
                    strap.forget(peripheralId: peripheral)
                } else {
                    BleCentralSession.forgetLast(peripheral)
                }
                GooseWristAlarm.shared.strapForgotten(peripheral)
            }
            try? FileManager.default.removeItem(at: url)
        }
    }
}

private enum StrapRelease {
    static func record(_ peripheral: String) throws {
        let url = try GooseInSample.folder(of: .users).appendingPathComponent(peripheral + ".release")
        try Data().write(to: url, options: [.atomic, .completeFileProtection])
    }

    static var pending: [(URL, String)]? {
        guard let folder = try? GooseInSample.folder(of: .users),
              let files = try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil) else { return nil }
        return files.compactMap { url in
            let id = url.deletingPathExtension().lastPathComponent
            guard url.pathExtension == "release", UUID(uuidString: id) != nil else { return nil }
            return (url, id)
        }
    }
}
