import Foundation

// MARK: - Unit system preference

/// A Metric/Imperial display choice. Body measurements and exercise distance persist separate values.
public enum UnitSystem: String, CaseIterable, Identifiable, Sendable {
    case metric
    case imperial
    public var id: String { rawValue }

    var temperatureMatching: TemperatureUnit { self == .imperial ? .fahrenheit : .celsius }
}

/// Temperature display unit. Kept separate from `UnitSystem` so it can be overridden on its own.
public enum TemperatureUnit: String, CaseIterable, Identifiable, Sendable {
    case celsius
    case fahrenheit
    public var id: String { rawValue }
}

/// How the Effort score is displayed (#268).
public enum EffortScale: String, CaseIterable, Identifiable, Sendable {
    case hundred
    case whoop
    public var id: String { rawValue }
}

/// How the trend charts (Trends tab) are drawn.
enum TrendChartStyle: String, CaseIterable, Identifiable, Sendable {
    case line
    case bar
    var id: String { rawValue }
    var label: String { self == .bar ? "Bars" : "Line" }
}

/// Which sleep window the nightly HRV is measured over (#141).
enum HrvWindow: String, CaseIterable, Identifiable, Sendable {
    case whole
    case deep
    var id: String { rawValue }
    var label: String { self == .deep ? "Deep sleep" : "Whole night" }
}

/// UserDefaults keys and backwards-compatible preference resolution.
public enum UnitPrefs: Sendable {
    public static let systemKey = "units.system"
    static let distanceSystemKey = "units.distance"
    public static let temperatureKey = "units.temperature"
    static let skinTempDisplayKey = "units.skinTempDisplay"
    public static let effortScaleKey = "effort.scale"
    static let trendChartStyleKey = "trend.chart.style"
    static let hrvWindowKey = "hrv.window"

    static func currentEffortDisplayFactor() -> Double {
        let raw = UserDefaults.standard.string(forKey: effortScaleKey) ?? ""
        return raw == EffortScale.whoop.rawValue ? 0.21 : 1.0
    }

    static func currentEffortScale() -> EffortScale {
        resolveEffortScale(UserDefaults.standard.string(forKey: effortScaleKey) ?? "")
    }

    static let liveActivityKey = "liveActivity.enabled"
    static func liveActivityEnabled() -> Bool {
        UserDefaults.standard.object(forKey: liveActivityKey) == nil
            ? true : UserDefaults.standard.bool(forKey: liveActivityKey)
    }

    static let workoutLiveActivityKey = "liveActivity.workout.enabled"
    static func workoutLiveActivityEnabled() -> Bool {
        UserDefaults.standard.object(forKey: workoutLiveActivityKey) == nil
            ? liveActivityEnabled() : UserDefaults.standard.bool(forKey: workoutLiveActivityKey)
    }

    static let syncLiveActivityKey = "liveActivity.sync.enabled"
    static func syncLiveActivityEnabled() -> Bool {
        UserDefaults.standard.object(forKey: syncLiveActivityKey) == nil
            ? true : UserDefaults.standard.bool(forKey: syncLiveActivityKey)
    }

    static let liftLiveActivityKey = "liveActivity.lift.enabled"
    static func liftLiveActivityEnabled() -> Bool {
        UserDefaults.standard.object(forKey: liftLiveActivityKey) == nil
            ? true : UserDefaults.standard.bool(forKey: liftLiveActivityKey)
    }

    public static func resolveTemperature(system: UnitSystem, override raw: String) -> TemperatureUnit {
        if let explicit = TemperatureUnit(rawValue: raw) { return explicit }
        return system.temperatureMatching
    }

    static func resolveDistance(system: UnitSystem, override raw: String) -> UnitSystem {
        UnitSystem(rawValue: raw) ?? system
    }

    static func resolveEffortScale(_ raw: String) -> EffortScale {
        EffortScale(rawValue: raw) ?? .hundred
    }
}

// MARK: - Pure conversion + formatting

public enum UnitFormatter: Sendable {
    static let milesPerKilometer = 0.621371
    package static let poundsPerKilogram = 2.20462
    static let centimetersPerInch = 2.54

    static func kmToMiles(_ km: Double) -> Double { km * milesPerKilometer }

    static func distanceFromMeters(_ meters: Double, system: UnitSystem) -> String {
        switch system {
        case .metric:
            let km = meters / 1000.0
            return km >= 1 ? oneDecimal(km) + " km" : "\(Int(meters.rounded())) m"
        case .imperial:
            let miles = kmToMiles(meters / 1000.0)
            if miles >= 0.1 { return oneDecimal(miles) + " mi" }
            let yards = meters * 1.09361
            return "\(Int(yards.rounded())) yd"
        }
    }

    static func paceFromSecPerKm(_ secPerKm: Double?, system: UnitSystem) -> String {
        guard let secPerKm, secPerKm > 0 else { return "—" }
        let (secs, label): (Double, String) = system == .imperial
            ? (secPerKm / milesPerKilometer, "/mi")
            : (secPerKm, "/km")
        let s = Int(secs.rounded())
        return "\(s / 60):\(String(format: "%02d", s % 60)) \(label)"
    }

    static func distanceFromKilometers(_ km: Double, system: UnitSystem) -> String {
        switch system {
        case .metric:   return oneDecimal(km) + " km"
        case .imperial: return oneDecimal(kmToMiles(km)) + " mi"
        }
    }

    static let feetPerMeter = 3.28084

    static func elevationFromMeters(_ meters: Double, system: UnitSystem) -> String {
        system == .imperial ? "\(Int((meters * feetPerMeter).rounded())) ft" : "\(Int(meters.rounded())) m"
    }

    static func gradePercent(_ fraction: Double) -> String {
        let percent = Int((fraction * 100).rounded())
        return percent < 0 ? "−\(-percent) %" : "\(percent) %"
    }

    static func distanceUnit(_ system: UnitSystem) -> String {
        system == .imperial ? "mi" : "km"
    }

    static func speedFromKilometersPerHour(_ kmh: Double?, system: UnitSystem) -> String? {
        guard let kmh, kmh.isFinite, kmh >= 0 else { return nil }
        switch system {
        case .metric:   return oneDecimal(kmh) + " km/h"
        case .imperial: return oneDecimal(kmToMiles(kmh)) + " mph"
        }
    }

    public static func kgToPounds(_ kg: Double) -> Double { kg * poundsPerKilogram }

    static func massFromKilograms(_ kg: Double, system: UnitSystem) -> String {
        switch system {
        case .metric:   return oneDecimal(kg) + " kg"
        case .imperial: return oneDecimal(kgToPounds(kg)) + " lb"
        }
    }

    static func massUnit(_ system: UnitSystem) -> String {
        system == .imperial ? "lb" : "kg"
    }

    static func cmToInches(_ cm: Double) -> Double { cm / centimetersPerInch }

    static func cmToFeetInches(_ cm: Double) -> (feet: Int, inches: Int) {
        let totalInches = Int(cmToInches(cm).rounded())
        var feet = totalInches / 12
        var inches = totalInches % 12
        if inches == 12 { feet += 1; inches = 0 }
        return (feet, inches)
    }

    static func heightFromCentimeters(_ cm: Double, system: UnitSystem) -> String {
        switch system {
        case .metric:
            return "\(Int(cm.rounded())) cm"
        case .imperial:
            let (ft, inch) = cmToFeetInches(cm)
            return "\(ft)′ \(inch)″"
        }
    }

    public static func celsiusToFahrenheit(_ c: Double) -> Double { c * 9.0 / 5.0 + 32.0 }

    static func temperatureFromCelsius(_ c: Double, unit: TemperatureUnit, decimals: Int = 1) -> String {
        switch unit {
        case .celsius:    return decimalString(c, decimals) + " °C"
        case .fahrenheit: return decimalString(celsiusToFahrenheit(c), decimals) + " °F"
        }
    }

    public static func celsiusDeltaToFahrenheit(_ dc: Double) -> Double { dc * 9.0 / 5.0 }

    static func temperatureDeltaFromCelsius(_ dc: Double, unit: TemperatureUnit, decimals: Int = 1) -> String {
        switch unit {
        case .celsius:    return decimalString(dc, decimals) + " °C"
        case .fahrenheit: return decimalString(celsiusDeltaToFahrenheit(dc), decimals) + " °F"
        }
    }

    static func skinTempSignalPhrase(_ value: Double, fahrenheit: Bool, locale: Locale?) -> String {
        let kind = SkinTempDisplay.kind(of: value)
        let shown: Double
        if fahrenheit {
            shown = kind == .absolute ? celsiusToFahrenheit(value) : celsiusDeltaToFahrenheit(value)
        } else {
            shown = value
        }
        let number = String(format: kind == .absolute ? "%.1f" : "%+.1f", locale: locale, shown)
        return number + " " + SkinTempDisplay.unitSymbol(kind: kind, fahrenheit: fahrenheit)
    }

    static func temperatureUnit(_ unit: TemperatureUnit) -> String {
        unit == .fahrenheit ? "°F" : "°C"
    }

    package static let effortScaleFactor = 21.0 / 100.0

    public static func effortValue(_ value: Double, scale: EffortScale) -> Double {
        scale == .whoop ? value * effortScaleFactor : value
    }

    public static func effortDisplay(_ value: Double, scale: EffortScale) -> String {
        oneDecimal(effortValue(value, scale: scale))
    }

    static func effortWithScale(_ value: Double, scale: EffortScale) -> String {
        let shown = effortValue(value, scale: scale)
        let number = scale == .whoop ? String(format: "%.1f", locale: CoreLocale.active, shown)
                                     : "\(Int(shown.rounded()))"
        return "\(number)/\(effortScaleMax(scale))"
    }

    static func effortScaleMax(_ scale: EffortScale) -> String {
        scale == .whoop ? "21" : "100"
    }

    static func effectSize(_ d: Double) -> String { String(format: "d = %.2f", d) }
    package static func correlation(_ r: Double) -> String { String(format: "r = %+.2f", r) }
    static func signedPercent(_ percent: Double) -> String { String(format: "%+.0f%%", percent) }

    private static func oneDecimal(_ v: Double) -> String { localizedMark(String(format: "%.1f", v)) }

    static func localizedMark(_ number: String) -> String {
        let mark = CoreLocale.active.decimalSeparator ?? "."
        return mark == "." ? number : number.replacingOccurrences(of: ".", with: mark)
    }

    static func decimalString(_ v: Double, _ decimals: Int) -> String {
        decimals == 0 ? "\(Int(v.rounded()))" : localizedMark(String(format: "%.\(decimals)f", v))
    }
}
