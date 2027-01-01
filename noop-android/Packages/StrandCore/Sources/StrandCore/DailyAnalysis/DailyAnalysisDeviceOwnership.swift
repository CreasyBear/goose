import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// Resolve the SINGLE device that owns `day` (invariant I2), so the day is scored from exactly one
    /// source, never a mix. A locked override wins first; otherwise devices are probed in priority order
    /// (0 = active strap, 1 = other live straps, 2 = imports, 3 = activity files,
    /// 4 = archived devices; lower wins) until one has HR for the day. Returns `fallbackDeviceId`
    /// when the registry has no owner, so the legacy single-source path is preserved.
    ///
    /// Single-device install: the only paired row is the seeded active 'my-whoop' (== `fallbackDeviceId`).
    /// The single-device shortcut returns `fallbackDeviceId` without a presence probe, preserving the
    /// caller's legacy reads. With multiple devices, each probe covers the window the caller reads.
    ///
    /// `nonisolated static` (FIX 1): the body touches NO `@Published`/instance-isolated state , only the
    /// passed-in `store` actor, the nonisolated `registry` struct, the value params, and `fallbackDeviceId`
    /// (the former `self.deviceId`). Making it `nonisolated` lets the off-main scan loop call it WITHOUT
    /// hopping back to the main actor each iteration, which is the whole point of FIX 1. Logic identical.
    package nonisolated static func resolveDayOwner(day: String, from: Int, to: Int, store: WhoopStore,
                                            devices: [PairedDevice], activeId: String,
                                            registry: DeviceRegistryStore,
                                            fallbackDeviceId: String) async -> String {
        // A locked override wins outright and skips the presence checks entirely.
        if let locked = (try? registry.dayOwner(day))?.deviceId {
            return locked
        }
        // No registry rows (shouldn't happen , v15 seeds one , but be safe): keep the legacy id.
        guard !devices.isEmpty else { return fallbackDeviceId }

        // #970: the default single-WHOOP install has exactly one device that IS the fallback id, so
        // the owner is a foregone conclusion — the resolver returns that id whether or not it has data in
        // this window (active priority 0 -> its id; or no candidate has data -> nil -> fallbackDeviceId,
        // both == fallbackDeviceId here). Skip the per-day LIMIT-1 HR probe in that case (called once per
        // scanned day, so it saves ~maxDays tiny reads per analyzeRecent). Byte-identical to the loop. The
        // guard is deliberately `== fallbackDeviceId`: a lone IMPORT device whose id differs would NOT be
        // byte-identical (no-data -> fallback, not its own id), so it must still take the probe path.
        if devices.count == 1, devices[0].id == fallbackDeviceId {
            return fallbackDeviceId
        }

        // Archived devices take part at the lowest priority (upstream dda7401f7): a replaced strap's
        // nights keep an owner instead of falling out of the analysis.
        var candidates: [DayOwnerResolver.Candidate] = []
        for d in devices {
            let isImport = d.sourceKind == .cloudImport || d.sourceKind == .fileImport
            // #137: an activity-file ride ranks BELOW whole-day imports (priority 3 vs 2), so a full-day
            // WHOOP CSV/cloud import keeps ownership of a day it has HR for; the ride only wins a day that
            // nothing else covers (a strap-less day). Kotlin RegistryDayOwnerSource mirrors this ordering.
            let priority: Int
            if d.id == activeId { priority = 0 }
            else if d.status == .archived { priority = 4 }
            else if d.sourceKind == .activityFile { priority = 3 }
            else if isImport { priority = 2 }
            else { priority = 1 }
            // Cheap presence check: a single HR row for this device in the night window is enough to
            // mark it a candidate. (LIMIT 1 , not the full pull the caller does once an owner is chosen.)
            let hasData = !((try? await store.hrSamples(deviceId: d.id, from: from, to: to, limit: 1)) ?? []).isEmpty
            candidates.append(DayOwnerResolver.Candidate(deviceId: d.id, priority: priority, hasData: hasData))
        }
        return DayOwnerResolver.resolve(day: day, lockedOwner: nil, candidates: candidates) ?? fallbackDeviceId
    }

    /// The strap family that wrote `owner`'s skin-temp rows (#938), so the nightly funnel converts the raw
    /// register on the right scale. The model-label → family mapping (and the `.whoop5` fallback for
    /// unknowns) lives in `DeviceFamily.forRegistryDevice` (#171, #1086).
    package nonisolated static func skinTempFamily(forOwner owner: String, devices: [PairedDevice]) -> DeviceFamily {
        let d = devices.first(where: { $0.id == owner })
        // Non-WHOOP owner (nil) shares the non-4.0 temp scale, so coalesce to `.whoop5` — same conversion
        // as before; the brand-aware resolver just no longer mislabels the owner as a WHOOP (#1086).
        return DeviceFamily.forRegistryDevice(model: d?.model, brand: d?.brand) ?? .whoop5
    }

    /// #1467: the skin-temp "worn" gate's timestamp tolerance for `owner` — 0 (exact match) for a WHOOP
    /// strap, whose HR and skin-temp are one co-sampled 1 Hz stream, so this is byte-identical to before
    /// this change for every WHOOP night. An Oura ring streams the two on independent clocks (dense HR,
    /// ~1/min skin-temp), so an exact-second match only ever caught ~40-55% of real worn samples — every
    /// one of 7 straight real nights landed just under `minSkinTempSamples`, ground-truthed against the
    /// Oura app's own reported skin-temp trend (queue 11b, `worklog/BOARD.md`). Same registry lookup
    /// `skinTempFamily` uses; deliberately its own small helper rather than folding into `DeviceFamily`,
    /// which has no Oura case (#1086) and a tolerance-in-seconds isn't a temperature-scale concern.
    package nonisolated static func skinTempWornToleranceSec(forOwner owner: String, devices: [PairedDevice]) -> Int {
        devices.first(where: { $0.id == owner })?.brand == "Oura"
            ? AnalyticsEngine.defaultOuraWornToleranceSec : 0
    }
}
