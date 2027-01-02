import Foundation
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// The way from the body keys of this phone's pages (`profile.*`) to the core's one record (`BodyDetails`). Every score and
/// page reads that record. Nothing here stands in for a detail nobody entered.
enum GooseBody {
    /// What was entered on this phone. The app group's values come from a restored backup; the pages write the standard ones.
    static func entered(_ stores: [UserDefaults] = [.standard, WidgetSnapshot.sharedDefaults()], now: Date? = nil,
                        sample: GooseClock.Snapshot? = nil) -> BodyDetails {
        func first(_ key: String) -> Double? { stores.lazy.map { $0.double(forKey: key) }.first { $0.isFinite && $0 > 0 } }
        let sex = stores.lazy.compactMap { $0.string(forKey: "profile.sex") }
            .first { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        let today: PkLocalDate
        if let now {
            today = PkLocalDate(epochSec: Int64(now.timeIntervalSince1970), zone: .timeZone(sample?.zone ?? .current))
        } else {
            today = (sample ?? GooseClock.live().snapshot()).calendarDate
        }
        let birth = stores.lazy.compactMap { GooseBirth(text: $0.string(forKey: GooseBirth.key)) }.first
            ?? GooseBirth(year: first(GooseBirth.olderYearKey).map { Int($0) }, age: first(GooseBirth.olderAgeKey).map { Int($0) })
        return BodyDetails(weightKg: first("profile.weightKg"), heightCm: first("profile.heightCm"),
                           ageYears: birth.years(on: today), sex: sex, maxHeartRate: first("profile.maxHrBpm").map { Int($0) })
    }

    /// Without a day. The age was given once and the birth year goes on, so an age that the year no longer allows is worked out again.
    static func age(_ typed: Int?, born: Int?, now: Date) -> Int? {
        age(typed, born: born, in: Calendar(identifier: .gregorian).component(.year, from: now))
    }

    fileprivate static func age(_ typed: Int?, born: Int?, in year: Int) -> Int? {
        guard let born else { return typed }
        let turning = max(1, min(120, year - born))
        return typed == turning - 1 ? typed : turning
    }

    /// Under a figure that stands on the body the app assumes: which details, and the button that sets them. Nil when every
    /// detail was given.
    static func assumes(_ details: [BodyDetail]) -> (words: String, button: String)? {
        let kilograms = details.contains(.weight) ? Int(BodyDetails.assumedWeightKg) : nil
        let centimetres = details.contains(.height) ? Int(BodyDetails.assumedHeightCm) : nil
        let years = details.contains(.birthDate) ? BodyDetails.assumedAgeYears : nil
        guard let words = GooseFormatter.assumes(kilograms: kilograms, centimetres: centimetres, years: years),
              let button = GooseFormatter.assumesButton(kilograms: kilograms, centimetres: centimetres, years: years) else { return nil }
        return (words, button)
    }

    /// The record to save when this phone knows something the core does not, else nil. A detail this phone has none of keeps
    /// what the core has, for example from a restored archive.
    static func unsaved(in whoop: WhoopStore, entered: BodyDetails) throws -> BodyDetails? {
        guard entered != BodyDetails() else { return nil }
        let known = try CoreAnalysis.bodyDetailsChecked(from: whoop)
        let details = BodyDetails(weightKg: entered.weightKg ?? known.weightKg, heightCm: entered.heightCm ?? known.heightCm,
                                  ageYears: entered.ageYears ?? known.ageYears, sex: entered.sex ?? known.sex,
                                  maxHeartRate: entered.maxHeartRate ?? known.maxHeartRate)
        return details == known ? nil : details
    }
}

// MARK: - When somebody was born

/// When the user was born, as this phone was told: a day on Profile, or an age on Healthspan. Profile, Healthspan and the scores all
/// ask this.
///
/// **The newest answer counts.** The day stands until an age is given that is not the one the day gives at that moment. From then on
/// that age counts, with the year it gives, until a day is given again, or an age that the day gives at that moment. Time alone
/// never changes which of the two counts.
///
/// Both are one text under one key, `1990-12-31`, or `1990-12-31 36 1990` once an age counts in place of the day. So whoever gives an
/// answer makes one edit, and nobody has to work out later which one is the newer.
struct GooseBirth: Equatable {
    static let key = "profile.dateOfBirth"
    /// What a build before kept, each on its own: read while nothing stands under `key`, and never written.
    static let olderYearKey = "profile.birthYear"
    static let olderAgeKey = "profile.ageYears"

    /// From Profile. It is kept while an age counts, so an age tapped too far on Healthspan and taken back does not cost it.
    private let given: PkLocalDate?
    /// The age that counts in place of the day, and the year it gave when it was given. An older build can have kept one of the two.
    let age: Int?
    let year: Int?

    /// The day, while it stands.
    var day: PkLocalDate? { age == nil && year == nil ? given : nil }

    init(day: PkLocalDate) { self.init(given: day, age: nil, year: nil) }

    init(year: Int?, age: Int?) { self.init(given: nil, age: age, year: year) }

    private init(given: PkLocalDate?, age: Int?, year: Int?) {
        self.given = given
        self.age = age
        self.year = year
    }

    /// Nil when there is no answer in `text`.
    init?(text: String?) {
        let parts = (text ?? "").split(separator: " ").map(String.init)
        let day = parts.first.flatMap { PkLocalDate(iso: $0) }
        if parts.count == 3, let age = Int(parts[1]), let year = Int(parts[2]) {
            self.init(given: day, age: age, year: year)
        } else if parts.count == 1, let day {
            self.init(day: day)
        } else {
            return nil
        }
    }

    /// What is kept under `key`.
    var text: String {
        let first = given?.description ?? "-"
        guard let age, let year else { return first }
        return "\(first) \(age) \(year)"
    }

    func years(on today: PkLocalDate) -> Int? {
        day.map { GooseAge.years(from: $0, to: today) } ?? GooseBody.age(age, born: year, in: today.components.year)
    }

    /// The answer once `age` was given on Healthspan.
    func giving(age: Int, on today: PkLocalDate) -> GooseBirth {
        if let given, GooseAge.years(from: given, to: today) == age { return GooseBirth(day: given) }
        return GooseBirth(given: given, age: age, year: today.components.year - age)
    }
}

/// `GooseBirth` as a page reads and gives it, in the store that the page stands on.
@propertyWrapper
struct GooseKeptBirth: DynamicProperty {
    @AppStorage(GooseBirth.key) private var text = ""
    @AppStorage(GooseBirth.olderYearKey) private var olderYear = 0
    @AppStorage(GooseBirth.olderAgeKey) private var olderAge = 0

    var wrappedValue: GooseBirth {
        get { GooseBirth(text: text) ?? GooseBirth(year: olderYear > 0 ? olderYear : nil, age: olderAge > 0 ? olderAge : nil) }
        nonmutating set { text = newValue.text }
    }
}

// MARK: - A weight and a height

/// A weight or a height that this phone keeps: the number for the core, and what the user typed for it, `127.89 lb`. Nil when it has
/// none of its own.
///
/// Settings have no edit of two keys, so **the number alone is the change**. A new text is put beside the one that counts now, and a
/// text counts only while it gives exactly the number (`GooseBodyNumber.kept`). Until the number changes a reader has the old pair
/// whole, and from then on the new one, also when Goose ends in between.
@propertyWrapper
struct GooseKeptMeasure: DynamicProperty {
    private let number: GooseBodyNumber
    @AppStorage private var value: Double
    @AppStorage private var texts: String

    init(_ number: GooseBodyNumber, _ key: String, typed: String) {
        self.number = number
        _value = AppStorage(wrappedValue: 0, key)
        _texts = AppStorage(wrappedValue: "", typed)
    }

    var wrappedValue: GooseBodyValue? {
        get { Self.read(number, value: value, texts: texts) }
        nonmutating set {
            texts = Self.texts(with: newValue, beside: wrappedValue)
            value = newValue?.value ?? 0
        }
    }

    static func read(_ number: GooseBodyNumber, value: Double, texts: String) -> GooseBodyValue? {
        guard value.isFinite, value > 0 else { return nil }
        let typed = texts.split(separator: "\n").lazy.compactMap { number.kept(typed: String($0), value: value) }
        return typed.first { $0.typedText != nil } ?? GooseBodyValue(number, value: value)
    }

    /// The new text first: it is the one that counts when both give the same number, `177.8 cm` and `5 ft 10 in`.
    static func texts(with new: GooseBodyValue?, beside old: GooseBodyValue?) -> String {
        [new?.typedText, old?.typedText].compactMap { $0 }.joined(separator: "\n")
    }
}
