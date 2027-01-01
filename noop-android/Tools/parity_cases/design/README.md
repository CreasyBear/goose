# Design parity cases

`compound_slots_1000.json` pins the compound colour resolver (`GooseCompoundColors.kt` on Android,
`GooseCompoundSlotResolver.swift` in `GooseAppState`) across platforms. It is written by
`tools/gen_design_tokens.py --write` and checked by `--check` (`scripts/check design-tokens`).

- **Synthetic only.** Names are catalog ids, display names and aliases with case, whitespace and dose-suffix
  variants, punctuation, empty and blank strings, non-ASCII and UTF-16 surrogate pairs, then seeded pseudo-words up
  to 1,000. No personal data.
- **Three-way agreement.** The generator's Python reference writes `canonicalKey`, `fnv` (signed FNV-1a 32 over the
  key's UTF-16 units) and `slot`; `DesignTokensParityTest.kt` and `DesignTokensParityTests.swift` each re-derive all
  three from their own production code and require 1000/1000.
- **`rawHashCases`** hash raw strings directly. The production path only ever hashes `[a-z0-9_]` keys, so these are
  what pin the UTF-16 iteration (surrogate pairs hash as two units) and `Int32` wrap.
- Lone surrogates are left out: Swift `String` cannot hold them.

Change the resolver in Kotlin, then run `python3 tools/gen_design_tokens.py --write` and both test suites.
