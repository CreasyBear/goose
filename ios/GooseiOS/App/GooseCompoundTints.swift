import GooseAppState
import GooseBiohack

/// One compound, one colour, on every door: the compound's place (`GooseSnapshotBundle.compoundSlots`), which the store
/// gives it when it is first logged and never changes. Today's dial, Journal's deck and hero and Trends' exposure ribbon,
/// legend and overlay paint it from `GooseColorRoles.compoundPalette`. The Core-14 plot, meter and marker take the slot as
/// a `GooseSeriesTint`; the role beside it is only the fallback of a consumer that reads no slot.
enum GooseCompoundTints {
    /// The nearest role to each of the four colours, in their order.
    private static let nearestRoles: [GooseColorRole] = [.signalAmber, .signalDestructive, .signalOxygen, .signalStrain]

    /// The colour of each place: the token list.
    static var displayPalette: [RGBA8] { GooseColorRoles.dark.compoundPalette }

    static var paletteSize: Int { displayPalette.count }

    /// A compound with no place: no curve, or never logged. It has no colour of its own.
    static let unplaced = GooseSeriesTint(role: .textTertiary)

    static func normalised(_ slot: Int) -> Int { ((slot % paletteSize) + paletteSize) % paletteSize }

    /// The tint of one palette slot.
    static func tint(slot: Int) -> GooseSeriesTint {
        let slot = normalised(slot)
        return GooseSeriesTint(role: nearestRoles[slot % nearestRoles.count], compoundSlot: slot)
    }

    /// `compoundId`'s tint under the bundle's slots.
    static func tint(_ compoundId: String, slots: [String: Int]) -> GooseSeriesTint {
        let slot = slots[GooseCompoundPalette.key(compoundId)]
            ?? slots[GooseCompoundPalette.key(DoseDueSlots.canonicalCompoundId(compoundId))]
        return slot.map(tint(slot:)) ?? unplaced
    }

    /// The nearest named tone to a place for a view such as `GooseTrendsLaneSpec` that takes only named tones.
    /// It hangs on the place alone, and it is not the place's exact colour: anything that can take `GooseSeriesTint` does.
    static func core21(_ tint: GooseSeriesTint) -> Core21Color {
        let nearest: [Core21Color] = [.caffeineAmber, .semaRose, .oxygenBpc, .melatoninLavender]
        return tint.compoundSlot.map { nearest[normalised($0) % nearest.count] } ?? .inkTertiary
    }

    /// The same for the faint wash behind a card. None for a compound with no place.
    static func wash(_ tint: GooseSeriesTint) -> GooseWashTone? {
        let nearest: [GooseWashTone] = [.caffeine, .sema, .oxygenBpc, .melatonin]
        return tint.compoundSlot.map { nearest[normalised($0) % nearest.count] }
    }

    /// The tint of every compound in `keys`. It depends on nothing but the compound: not on the set, its order or the page.
    static func assign(_ keys: [String], slots: [String: Int]) -> [String: GooseSeriesTint] {
        Dictionary(keys.map { ($0, tint($0, slots: slots)) }, uniquingKeysWith: { first, _ in first })
    }
}
