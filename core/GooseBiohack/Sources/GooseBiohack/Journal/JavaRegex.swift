import Foundation

/// A Kotlin/JVM `Regex` run through ICU (`NSRegularExpression`) with the JDK 19+ ASCII meanings of `\d`, `\s`, `\w` and
/// `\b` restored (ICU makes them Unicode), so inputs match as on the JVM that generates the goldens (JDK 21). All ranges
/// are UTF-16 offsets, as in Kotlin.
///
/// Known boundary on non-ASCII input only: Java `IGNORE_CASE` folds ASCII while ICU folds Unicode (so `ſ` can match `s`),
/// and Android ART (ICU-backed `java.util.regex`) and JDK 11-18 treat `\b` as Unicode. Every pattern here is ASCII.
struct JavaRegex: Sendable {
    private let re: NSRegularExpression

    init(_ pattern: String, ignoreCase: Bool = false, dotAll: Bool = false) {
        var options: NSRegularExpression.Options = []
        if ignoreCase { options.insert(.caseInsensitive) }
        if dotAll { options.insert(.dotMatchesLineSeparators) }
        do { re = try NSRegularExpression(pattern: Self.asciiClasses(pattern), options: options) } catch {
            fatalError("invalid regex literal \(pattern): \(error)")
        }
    }

    /// Rewrites `\d`, `\s`, `\w` (and their negations) to Java's ASCII sets, inside or outside a bracket class, and `\b`
    /// to an ASCII word boundary.
    static func asciiClasses(_ pattern: String) -> String {
        let sets: [Character: String] = ["d": "0-9", "s": " \\t\\n\\x{0B}\\f\\r", "w": "a-zA-Z0-9_"]
        let w = "[a-zA-Z0-9_]"
        var out = ""
        var inClass = false
        var it = pattern.makeIterator()
        while let c = it.next() {
            if c == "\\", let n = it.next() {
                if n == "b" && !inClass {
                    out += "(?:(?<=\(w))(?!\(w))|(?<!\(w))(?=\(w)))"
                } else if let set = sets[n] {
                    out += inClass ? set : "[\(set)]"
                } else if let set = sets[Character(n.lowercased())], n.isUppercase, !inClass {
                    out += "[^\(set)]"
                } else {
                    out += "\\\(n)"
                }
                continue
            }
            if c == "[" { inClass = true } else if c == "]" { inClass = false }
            out.append(c)
        }
        return out
    }

    private static func range(_ s: String) -> NSRange { NSRange(location: 0, length: (s as NSString).length) }

    func containsMatch(in s: String) -> Bool { re.firstMatch(in: s, range: Self.range(s)) != nil }

    /// Kotlin `find`: the first match as UTF-16 ranges, group 0 first; a non-participating group has location `NSNotFound`.
    func find(_ s: String) -> JavaMatch? { re.firstMatch(in: s, range: Self.range(s)).map { JavaMatch(source: s as NSString, result: $0) } }

    func findAll(_ s: String) -> [JavaMatch] { re.matches(in: s, range: Self.range(s)).map { JavaMatch(source: s as NSString, result: $0) } }

    /// Kotlin `replace(input) { transform(it) }`.
    func replace(_ s: String, _ transform: (JavaMatch) -> String) -> String {
        let ns = s as NSString
        var out = ""
        var last = 0
        for m in findAll(s) {
            out += ns.substring(with: NSRange(location: last, length: m.start - last))
            out += transform(m)
            last = m.end
        }
        return out + ns.substring(from: last)
    }

    func replace(_ s: String, with literal: String) -> String { replace(s) { _ in literal } }

    /// Kotlin `Regex.split(input)` (limit 0): keeps every piece, empty ones included.
    func split(_ s: String) -> [String] {
        let ns = s as NSString
        var out: [String] = []
        var last = 0
        for m in findAll(s) {
            out.append(ns.substring(with: NSRange(location: last, length: m.start - last)))
            last = m.end
        }
        out.append(ns.substring(from: last))
        return out
    }
}

struct JavaMatch {
    let source: NSString
    let result: NSTextCheckingResult

    var start: Int { result.range.location }
    var end: Int { NSMaxRange(result.range) }

    /// Kotlin `groupValues[i]`: `""` for a group that did not participate.
    func group(_ i: Int) -> String {
        guard i < result.numberOfRanges else { return "" }
        let r = result.range(at: i)
        return r.location == NSNotFound ? "" : source.substring(with: r)
    }

    /// Kotlin `groupValues.size`.
    var groupCount: Int { result.numberOfRanges }
}
