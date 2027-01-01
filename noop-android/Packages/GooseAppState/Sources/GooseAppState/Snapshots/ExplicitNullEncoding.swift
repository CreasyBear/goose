import Foundation

// Rule 2 of the golden contract (`GooseGoldenSnapshot`): a number that was not measured is an explicit JSON `null`
// with its key present, never an omitted key and never `0`.
//
// Swift's synthesized `encode(to:)` calls `encodeIfPresent` for every `Optional` stored property, so a `nil` silently
// drops its key. That is the defect Gate 1 recorded as P0-6: fixture 04's `today.metrics` lost `recoveryPct`, `hrvMs`,
// `restingHrBpm` and `spo2Pct` entirely, and a strict Kotlin reader then cannot tell "the engine abstained" from
// "the producer renamed the field".
//
// Writing `encode(_:forKey:)` by hand for every type works but drifts: the next optional anyone adds is omitted again
// and nothing fails. `ExplicitNullEncoding` instead derives the key set from the type's own stored properties, so a
// field added tomorrow is an explicit `null` tomorrow. `GoldenSnapshotNullContractTests` walks the encoded tree with
// the same reflection and fails if any optional anywhere lost its key, which is what keeps this honest.
//
// Conformance requires that the type's coding keys are its property names — true for every type in the golden tree.
// A type that renames or drops a key must write `encode(to:)` itself and must not conform here.

/// A coding key built from a stored-property name.
struct GooseDynamicCodingKey: CodingKey {
    var stringValue: String
    var intValue: Int? { nil }
    init(_ stringValue: String) { self.stringValue = stringValue }
    init?(stringValue: String) { self.init(stringValue) }
    init?(intValue: Int) { nil }
}

/// Erases an `Encodable` existential so it can be handed to a keyed container.
private struct GooseAnyEncodable: Encodable {
    let value: any Encodable
    func encode(to encoder: Encoder) throws { try value.encode(to: encoder) }
}

/// Encodes every stored property under its own name, writing `null` for a `nil` optional instead of dropping the key.
public protocol ExplicitNullEncoding: Encodable {}

extension ExplicitNullEncoding {
    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: GooseDynamicCodingKey.self)
        for child in Mirror(reflecting: self).children {
            guard let label = child.label else {
                throw EncodingError.invalidValue(self, EncodingError.Context(
                    codingPath: encoder.codingPath,
                    debugDescription: "ExplicitNullEncoding needs labelled stored properties; \(Self.self) has none."))
            }
            let key = GooseDynamicCodingKey(label)
            // A conditional cast looks through one level of `Optional`, so a non-nil optional arrives unwrapped and a
            // `nil` one fails the cast. That failure is exactly the case the synthesized encoder would have skipped.
            if let encodable = child.value as? any Encodable {
                try container.encode(GooseAnyEncodable(value: encodable), forKey: key)
            } else {
                try container.encodeNil(forKey: key)
            }
        }
    }
}
