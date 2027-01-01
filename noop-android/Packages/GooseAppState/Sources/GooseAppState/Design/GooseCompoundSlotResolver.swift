import GooseBiohack

/// Swift port of `GooseCompoundColors.canonicalKey` / `slotFor` (GooseCompoundColors.kt): one colour slot per compound,
/// the same on both platforms. Ids, aliases and display names land on the catalog id; anything else is placed by
/// FNV-1a over the UTF-16 code units of its normalised name (R6 §1.6 H3). Kotlin semantics are kept exactly: `trim()`
/// and the id/alias lookup are `GooseBiohack`'s (`KotlinText`, `PkCompoundCatalog.findByIdOrAlias`), string keys compare
/// by UTF-16 units (Swift `==` would also match canonical equivalents), and the hash wraps in `Int32`.
enum GooseCompoundSlotResolver {
    static var paletteSize: Int { GooseColorRoles.dark.compoundPalette.count }

    /// The palette slot for an id, alias or name. `paletteSize` must be positive (Kotlin `require`).
    static func slot(for idOrName: String, paletteSize: Int = paletteSize) -> Int {
        precondition(paletteSize > 0, "paletteSize must be positive")
        let key = canonicalKey(idOrName)
        if let fixed = GooseCompoundSlots.fixed[key] { return fixed % paletteSize }
        return Int((fnv1a32UTF16(key) & Int32.max) % Int32(truncatingIfNeeded: paletteSize))
    }

    static func color(for idOrName: String, in roles: GooseColorRoles = .dark) -> RGBA8 {
        roles.compoundPalette[slot(for: idOrName, paletteSize: roles.compoundPalette.count)]
    }

    /// The key a compound is coloured by: the catalog id when known, else the normalised name.
    static func canonicalKey(_ idOrName: String) -> String {
        let normalised = normalise(idOrName)
        if let id = findByIdOrAlias(normalised) ?? findByIdOrAlias(idOrName) { return id }
        if let id = idByDisplayName[Array(normalised.utf16)] { return id }
        // "Tirzepatide 5 mg" style names: try the leading word.
        let head = normalised.split(separator: "_", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        if !head.isEmpty, head != normalised, let id = findByIdOrAlias(head) { return id }
        return normalised
    }

    /// FNV-1a 32-bit over UTF-16 code units, wrapping like Kotlin `Int` (`(h xor ch.code) * prime`).
    static func fnv1a32UTF16(_ key: String) -> Int32 {
        var h = GooseCompoundSlots.fnvOffset
        for unit in key.utf16 { h = (h ^ Int32(unit)) &* GooseCompoundSlots.fnvPrime }
        return h
    }

    /// Kotlin `trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_')`.
    static func normalise(_ text: String) -> String {
        var out: [UInt8] = []
        var pendingSeparator = false
        for byte in KotlinText.lowercaseUS(KotlinText.trim(text)).utf8 {
            let alnum = (0x61...0x7A).contains(byte) || (0x30...0x39).contains(byte)
            if !alnum {
                pendingSeparator = true
                continue
            }
            if pendingSeparator, !out.isEmpty { out.append(0x5F) }
            pendingSeparator = false
            out.append(byte)
        }
        return String(decoding: out, as: UTF8.self)
    }

    /// `PkCompoundCatalog.findByIdOrAlias`, as its catalog id.
    static func findByIdOrAlias(_ idOrAlias: String) -> String? { PkCompoundCatalog.findByIdOrAlias(idOrAlias)?.id }

    /// Kotlin `associate`: a later display name wins.
    private static let idByDisplayName: [[UInt16]: String] = {
        var map: [[UInt16]: String] = [:]
        for spec in PkCompoundCatalog.all { map[Array(normalise(spec.name).utf16)] = spec.id }
        return map
    }()
}
