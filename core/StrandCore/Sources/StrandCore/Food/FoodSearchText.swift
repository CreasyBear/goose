import Foundation

/// The one text normalisation the food search uses, for the index and for the query alike, so a word typed
/// matches the word stored on both platforms. Deliberately not `folding(options:)`: Foundation on Android is
/// not guaranteed to fold the same way, and a fold table written out here is.
package enum FoodSearchText {
    /// Shortest token kept. One letter matches too much to be a useful search.
    package static let minTokenLength = 2
    /// Shortest compound tail indexed ("brot" in "vollkornbrot").
    package static let minSuffixLength = 4

    /// Common English connector/article stopwords stripped from queries when at least one content word remains.
    package static let englishStopwords: Set<String> = [
        "on", "with", "and", "in", "of", "a", "an", "the", "for", "to", "at", "by", "from", "my", "some", "over",
    ]

    /// Lower case, accents removed, ß as ss, everything that is not a letter or digit a separator.
    package static func normalised(_ text: String) -> String {
        var out = ""
        out.reserveCapacity(text.utf8.count)
        for scalar in text.lowercased().unicodeScalars {
            if let folded = fold[scalar] {
                out += folded
            } else if CharacterSet.alphanumerics.contains(scalar) {
                out.unicodeScalars.append(scalar)
            } else {
                out += " "
            }
        }
        return out
    }

    /// The words of a text, in order, duplicates removed.
    package static func tokens(_ text: String) -> [String] {
        var seen = Set<String>()
        return normalised(text).split(separator: " ").map(String.init).filter {
            $0.count >= minTokenLength && seen.insert($0).inserted
        }
    }

    /// Search query tokens with English stopword stripping and singularisation when `language != "de"`.
    package static func searchTokens(_ text: String, language: String = "en") -> [String] {
        let raw = tokens(text)
        guard !raw.isEmpty else { return [] }
        guard language != "de" else { return raw }
        let filtered = raw.filter { !englishStopwords.contains($0) }
        let base = filtered.isEmpty ? raw : filtered
        var seen = Set<String>()
        return base.map(singularize).filter { $0.count >= minTokenLength && seen.insert($0).inserted }
    }

    /// Lightweight deterministic English singulariser (zero external dependencies, identical on iOS & Android).
    package static func singularize(_ token: String) -> String {
        if let mapped = irregularSingulars[token] { return mapped }
        if preserveFinalS.contains(token) { return token }
        if token.count > 4, token.hasSuffix("ies") {
            return String(token.dropLast(3)) + "y"
        }
        if token.count > 4,
           token.hasSuffix("oes") || token.hasSuffix("ches") || token.hasSuffix("shes")
            || token.hasSuffix("xes") || token.hasSuffix("zes") {
            return String(token.dropLast(2))
        }
        if token.count > 3, token.hasSuffix("s"),
           !token.hasSuffix("ss"), !token.hasSuffix("us"), !token.hasSuffix("is"), !token.hasSuffix("os") {
            return String(token.dropLast())
        }
        return token
    }

    /// Weighted expansion terms for a single already-singularised English query token.
    /// Weight 1.0 = exact/dialect equivalent; lower weight = broader culinary synonym.
    package static func expandEnglishToken(_ token: String) -> [(term: String, weight: Double)] {
        var out: [(String, Double)] = [(token, 1.0)]
        var seen: Set<String> = [token]
        if let synonyms = englishTokenSynonyms[token] {
            for (term, weight) in synonyms where seen.insert(term).inserted {
                out.append((term, weight))
            }
        }
        return out
    }

    /// Splits a multi-food English phrase (e.g. `"eggs on toast"`, `"salmon with broccoli"`, `"yogurt and berries"`)
    /// into 2–3 sub-queries for combo logging. Returns `nil` when no meal separator is present or parts are invalid.
    package static func splitComboQuery(_ query: String) -> [String]? {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        // First split on explicit punctuation separators (`&`, `+`, `,`), then on word separators.
        let normalizedSeparators = trimmed
            .replacingOccurrences(of: "&", with: " | ")
            .replacingOccurrences(of: "+", with: " | ")
            .replacingOccurrences(of: ",", with: " | ")
        var pieces: [String] = []
        for chunk in normalizedSeparators.components(separatedBy: "|") {
            let words = chunk.split(whereSeparator: \.isWhitespace).map(String.init)
            var current: [String] = []
            for word in words {
                let lower = word.lowercased()
                if comboConnectorWords.contains(lower), !current.isEmpty {
                    pieces.append(current.joined(separator: " "))
                    current.removeAll()
                } else {
                    current.append(word)
                }
            }
            if !current.isEmpty { pieces.append(current.joined(separator: " ")) }
        }
        let cleaned = pieces
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !searchTokens($0, language: "en").isEmpty }
        guard (2...3).contains(cleaned.count) else { return nil }
        return cleaned
    }

    /// Neighbouring words written together ("hafer flocken" also as "haferflocken"), because a catalogue may
    /// spell a compound apart that the wearer types as one word, or the other way round.
    package static func joinedPairs(_ text: String) -> [String] {
        let words = normalised(text).split(separator: " ").map(String.init).filter { $0.count >= minTokenLength }
        guard words.count > 1 else { return [] }
        return (0..<(words.count - 1)).map { words[$0] + words[$0 + 1] }
    }

    /// The tails of a word worth indexing for compounds, longest first, the word itself excluded.
    package static func suffixes(_ token: String) -> [String] {
        let chars = Array(token)
        guard chars.count > minSuffixLength else { return [] }
        return (1...(chars.count - minSuffixLength)).map { String(chars[$0...]) }
    }

    private static let comboConnectorWords: Set<String> = ["on", "with", "and", "over", "plus"]

    private static let preserveFinalS: Set<String> = [
        "hummus", "couscous", "asparagus", "swiss", "bass", "citrus", "hibiscus", "octopus",
        "cress", "watercress", "molasses", "tapas", "gyros", "nachos", "tacos", "chips", "fries",
        "quinoa", "ricotta", "mascarpone", "passata",
    ]

    private static let irregularSingulars: [String: String] = [
        "eggs": "egg",
        "oats": "oat",
        "berries": "berry",
        "blueberries": "blueberry",
        "strawberries": "strawberry",
        "raspberries": "raspberry",
        "blackberries": "blackberry",
        "cranberries": "cranberry",
        "cherries": "cherry",
        "tomatoes": "tomato",
        "potatoes": "potato",
        "avocados": "avocado",
        "mangoes": "mango",
        "peaches": "peach",
        "radishes": "radish",
        "sandwiches": "sandwich",
        "loaves": "loaf",
        "halves": "half",
        "leaves": "leaf",
        "apples": "apple",
        "bananas": "banana",
        "oranges": "orange",
        "grapes": "grape",
        "almonds": "almond",
        "walnuts": "walnut",
        "cashews": "cashew",
        "peanuts": "peanut",
        "pancakes": "pancake",
        "waffles": "waffle",
        "muffins": "muffin",
        "bagels": "bagel",
        "slices": "slice",
        "noodles": "noodle",
        "beans": "bean",
        "lentils": "lentil",
        "chickpeas": "chickpea",
        "peas": "pea",
        "carrots": "carrot",
        "onions": "onion",
        "mushrooms": "mushroom",
        "peppers": "pepper",
        "olives": "olive",
        "pickles": "pickle",
        "crackers": "cracker",
        "cookies": "cookie",
        "wings": "wing",
        "thighs": "thigh",
        "breasts": "breast",
        "steaks": "steak",
        "burgers": "burger",
        "burritos": "burrito",
        "dumplings": "dumpling",
        "sausages": "sausage",
        "prawns": "prawn",
        "shrimps": "shrimp",
        "scallops": "scallop",
        "oysters": "oyster",
        "mussels": "mussel",
        "sardines": "sardine",
        "anchovies": "anchovy",
        "dates": "date",
        "figs": "fig",
        "plums": "plum",
        "pears": "pear",
        "kiwis": "kiwi",
        "lemons": "lemon",
        "limes": "lime",
        "cucumbers": "cucumber",
        "zucchinis": "zucchini",
        "beets": "beet",
        "nuts": "nut",
        "seeds": "seed",
        "greens": "green",
        "sprouts": "sprout",
    ]

    private static let englishTokenSynonyms: [String: [(String, Double)]] = [
        "yoghurt": [("yogurt", 1.0)],
        "yogurt": [("yoghurt", 1.0)],
        "oatmeal": [("porridge", 0.95), ("oat", 0.80)],
        "porridge": [("oatmeal", 0.95), ("oat", 0.80)],
        "oat": [("oatmeal", 0.85), ("porridge", 0.80)],
        "toast": [("bread", 0.55)],
        "wholemeal": [("wholewheat", 0.95)],
        "wholewheat": [("wholemeal", 0.95)],
        "mince": [("ground", 0.95)],
        "ground": [("mince", 0.95)],
        "cilantro": [("coriander", 1.0)],
        "coriander": [("cilantro", 1.0)],
        "eggplant": [("aubergine", 1.0)],
        "aubergine": [("eggplant", 1.0)],
        "arugula": [("rocket", 1.0)],
        "rocket": [("arugula", 1.0)],
        "zucchini": [("courgette", 1.0)],
        "courgette": [("zucchini", 1.0)],
        "shrimp": [("prawn", 1.0)],
        "prawn": [("shrimp", 1.0)],
        "capsicum": [("pepper", 0.85)],
        "chickpea": [("garbanzo", 1.0)],
        "garbanzo": [("chickpea", 1.0)],
        "cookie": [("biscuit", 0.85)],
        "biscuit": [("cookie", 0.85)],
        "scallion": [("spring", 0.75)],
        "latte": [("macchiato", 0.75), ("coffee", 0.50)],
        "americano": [("longblack", 0.95), ("coffee", 0.70)],
        "cappuccino": [("coffee", 0.55)],
        "espresso": [("coffee", 0.60)],
        "skyr": [("yogurt", 0.75)],
        "shake": [("smoothie", 0.70)],
        "smoothie": [("shake", 0.70)],
        "whey": [("protein", 0.80)],
        "steak": [("beef", 0.65)],
        "salmon": [("fish", 0.50)],
        "tuna": [("fish", 0.50)],
    ]

    /// Latin letters with marks, to their base letters. Covers the languages Open Food Facts has most
    /// products in; any other letter is kept as it is.
    static let fold: [Unicode.Scalar: String] = {
        let pairs: [(String, String)] = [
            ("àáâãäåāăą", "a"), ("æ", "ae"), ("çćĉċč", "c"), ("ďđ", "d"), ("èéêëēĕėęě", "e"),
            ("ĝğġģ", "g"), ("ĥħ", "h"), ("ìíîïĩīĭįı", "i"), ("ĵ", "j"), ("ķ", "k"), ("ĺļľŀł", "l"),
            ("ñńņňŉ", "n"), ("òóôõöøōŏő", "o"), ("œ", "oe"), ("ŕŗř", "r"), ("śŝşšș", "s"), ("ß", "ss"),
            ("ţťŧț", "t"), ("ùúûüũūŭůűų", "u"), ("ŵ", "w"), ("ýÿŷ", "y"), ("źżž", "z"), ("þ", "th"), ("ð", "d"),
        ]
        var table: [Unicode.Scalar: String] = [:]
        for (letters, base) in pairs {
            for scalar in letters.unicodeScalars { table[scalar] = base }
        }
        return table
    }()
}
