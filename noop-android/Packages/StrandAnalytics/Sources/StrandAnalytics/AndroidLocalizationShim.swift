import Foundation

/// Resolves the active locale for number and date formatting across Apple and Android without depending on
/// app-layer preferences.
package enum CoreLocale {
    package static var active: Locale {
        let bundleLanguage = Bundle.main.preferredLocalizations.first ?? "en"
        let language = bundleLanguage.split(separator: "-").first.map(String.init) ?? bundleLanguage
        if let region = Locale.autoupdatingCurrent.region?.identifier {
            return Locale(identifier: "\(language)_\(region)")
        }
        return Locale(identifier: language)
    }
}

/// The wearer's language for text the shared code writes itself, read from the Apple String Catalog the Android
/// build ships per language (`core-l10n/<language>.json`, generated from `Localizable.xcstrings`). Empty, every
/// text stays the English source, as before.
package enum CoreLocalization {
    private final class TableBox: @unchecked Sendable {
        private let lock = NSLock()
        private var table: [String: String] = [:]

        func replace(_ next: [String: String]) {
            lock.withLock { table = next }
        }

        func lookup(_ key: String) -> String? {
            lock.withLock { table[key] }
        }
    }

    private static let box = TableBox()

    /// Loads one language's table (`{"source key": "translation"}`); nil or an unreadable file clears it.
    package static func load(_ url: URL?) {
        let decoded = url.flatMap { try? Data(contentsOf: $0) }
            .flatMap { try? JSONDecoder().decode([String: String].self, from: $0) } ?? [:]
        box.replace(decoded)
    }

    package static func lookup(_ key: String) -> String? {
        box.lookup(key)
    }

    /// Fills a catalog format the way `String(localized:)` does on Apple: `%lld`, `%llu`, `%lf`, `%f`, `%d` and
    /// `%@`, in order or by position (`%2$@`), and `%%`. Written out rather than handed to `String(format:)`,
    /// which on Android has no bridge for a Swift `String` behind `%@`.
    static func format(_ format: String, _ args: [AndroidLocalizedString.Argument]) -> String {
        var out = ""
        var next = 0
        var i = format.startIndex
        while i < format.endIndex {
            let c = format[i]
            guard c == "%" else { out.append(c); i = format.index(after: i); continue }
            var j = format.index(after: i)
            guard j < format.endIndex else { out.append(c); break }
            if format[j] == "%" { out.append("%"); i = format.index(after: j); continue }
            var position: Int?
            var digits = ""
            var k = j
            while k < format.endIndex, format[k].isNumber { digits.append(format[k]); k = format.index(after: k) }
            if !digits.isEmpty, k < format.endIndex, format[k] == "$" {
                position = Int(digits).map { $0 - 1 }
                j = format.index(after: k)
            }
            var spec = ""
            while j < format.endIndex {
                let ch = format[j]
                spec.append(ch)
                if "@dfiuxs".contains(ch) || spec.count > 8 { break }
                j = format.index(after: j)
            }
            guard j < format.endIndex else { out += String(format[i...]); break }
            let index = position ?? next
            if position == nil { next += 1 }
            out += index < args.count ? args[index].text(spec) : ""
            i = format.index(after: j)
        }
        return out
    }
}

/// A localizable text with its interpolated values, built by the compiler from `String(localized: "…\(x)…")` the
/// way Apple's `String.LocalizationValue` is: the catalog key carries `%lld` for an integer, `%lf` for a `Double`
/// and `%@` for everything else, so the same key finds the same translation on both platforms.
package struct AndroidLocalizedString: ExpressibleByStringInterpolation, Sendable {
    package enum Argument: Sendable {
        case int(Int64), uint(UInt64), double(Double), text(String)

        func text(_ spec: String) -> String {
            switch self {
            case .int(let v): return String(v)
            case .uint(let v): return String(v)
            case .double(let v):
                let precision = spec.split(separator: ".").dropFirst().first.flatMap { Int($0.filter(\.isNumber)) }
                return precision.map { String(format: "%.\($0)f", v) } ?? String(format: "%f", v)
            case .text(let s): return s
            }
        }
    }

    package struct StringInterpolation: StringInterpolationProtocol {
        var key = ""
        var plain = ""
        var args: [Argument] = []

        package init(literalCapacity: Int, interpolationCount: Int) {}

        package mutating func appendLiteral(_ literal: String) {
            key += literal.replacingOccurrences(of: "%", with: "%%")
            plain += literal
        }

        private mutating func add(_ spec: String, _ arg: Argument, _ shown: String) {
            key += spec; plain += shown; args.append(arg)
        }

        package mutating func appendInterpolation<T: BinaryInteger & SignedInteger>(_ value: T) {
            add("%lld", .int(Int64(value)), String(value))
        }
        package mutating func appendInterpolation<T: BinaryInteger & UnsignedInteger>(_ value: T) {
            add("%llu", .uint(UInt64(value)), String(value))
        }
        package mutating func appendInterpolation(_ value: Double) {
            add("%lf", .double(value), String(format: "%f", value))
        }
        package mutating func appendInterpolation(_ value: Float) {
            add("%f", .double(Double(value)), String(format: "%f", value))
        }
        package mutating func appendInterpolation(_ value: Double, specifier: String) {
            add(specifier, .double(value), String(format: specifier, value))
        }
        package mutating func appendInterpolation(_ value: String) {
            add("%@", .text(value), value)
        }
        package mutating func appendInterpolation(_ value: Substring) {
            add("%@", .text(String(value)), String(value))
        }
        package mutating func appendInterpolation<T>(_ value: T) {
            let shown = String(describing: value)
            add("%@", .text(shown), shown)
        }
    }

    package let key: String
    package let plain: String
    let args: [Argument]

    package init(stringLiteral value: String) {
        key = value; plain = value; args = []
    }

    package init(stringInterpolation: StringInterpolation) {
        key = stringInterpolation.args.isEmpty ? stringInterpolation.plain : stringInterpolation.key
        plain = stringInterpolation.plain
        args = stringInterpolation.args
    }

    package var resolved: String {
        guard let translation = CoreLocalization.lookup(key) else { return plain }
        return args.isEmpty ? translation : CoreLocalization.format(translation, args)
    }
}

#if os(Android)
extension String {
    package init(localized value: AndroidLocalizedString, comment: StaticString? = nil) { self = value.resolved }
    package init(localized value: AndroidLocalizedString, defaultValue: AndroidLocalizedString, comment: StaticString? = nil) {
        self = CoreLocalization.lookup(value.key) != nil ? value.resolved : defaultValue.resolved
    }
}
#endif
