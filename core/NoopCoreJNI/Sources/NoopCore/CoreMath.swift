import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Fork (DX23876), Android without Room (`docs/fork/android/CORE-ONLY-PLAN.md`, decision 6): the computations Android's
/// screens used to run as Kotlin copies, answered by the shared Swift code. Each `math.*` operation takes its inputs
/// as JSON and answers JSON; Kotlin keeps its own copy only for a build without the core (the JVM unit tests).
/// Heart-rate series cross as `[[ts, bpm], …]`.
enum CoreMath {
    static func run(_ op: String, _ args: [String: Any]) -> String? {
        switch op {
        case "math.strain":
            let hr = hrSeries(args["hr"])
            let lowIntensity: StrainScorer.LowIntensity
            if (args["counted"] as? Bool) == true {
                lowIntensity = .counted
            } else {
                let spans = (args["workoutSpans"] as? [[NSNumber]])?.compactMap { pair -> Range<Int>? in
                    guard pair.count == 2, pair[0].intValue < pair[1].intValue else { return nil }
                    return pair[0].intValue ..< pair[1].intValue
                } ?? []
                lowIntensity = .countedIn(spans)
            }
            let value = StrainScorer.strain(
                hr, maxHR: (args["maxHR"] as? NSNumber)?.doubleValue,
                restingHR: (args["restingHR"] as? NSNumber)?.doubleValue,
                lowIntensity: lowIntensity,
                strengthLoad: (args["strengthLoad"] as? NSNumber)?.doubleValue ?? 0)
            return CoreRead.json(["value": value])
        case "math.boutCalories":
            // `assumed` names the details that nobody entered and energy stood in for (`BodyDetails.forEnergy`).
            let body = energyBody(args["profile"])
            let hr = hrSeries(args["hr"]), hrmax = (args["hrmax"] as? NSNumber)?.doubleValue
            let kcal: Double
            if let resting = (args["restingHR"] as? NSNumber)?.doubleValue, resting > 0 {
                kcal = Calories.estimateBoutCalories(hr, profile: body.profile, hrmax: hrmax, restingHR: resting).0
            } else {
                // No measured resting rate: the session's table cost, never its heart rate against a made-up one.
                kcal = WorkoutEnergyEstimate.boutKcal(hr, sport: args["sport"] as? String ?? "", profile: body.profile,
                                                      hrMax: hrmax, restingHR: nil)
            }
            // `active` is the kilocalories and `total` the same in kilojoules, the names the Kotlin caller reads.
            struct Wire: Encodable { let active, total: Double; let assumed: [BodyDetail] }
            return CoreRead.json(Wire(active: kcal, total: kcal * 4.184, assumed: body.assumed))
        case "math.rest":
            guard let minutes = (args["sleepMinutes"] as? NSNumber)?.doubleValue, minutes > 0,
                  let efficiency = (args["efficiency"] as? NSNumber)?.doubleValue,
                  let needHours = (args["needHours"] as? NSNumber)?.doubleValue else {
                return #"{"value":null}"#
            }
            let deep = (args["deepMinutes"] as? NSNumber)?.doubleValue ?? 0
            let rem = (args["remMinutes"] as? NSNumber)?.doubleValue ?? 0
            let value = AnalyticsEngine.Rest.composite(
                tstSeconds: minutes * 60, inBedSeconds: 0, efficiency: efficiency,
                restorativeSeconds: (deep + rem) * 60, needHours: needHours,
                consistency: (args["consistency"] as? NSNumber)?.doubleValue, deepSeconds: deep * 60)
            return CoreRead.json(["value": value])
        case "math.readiness":
            let r = ReadinessEngine.evaluate(days: decode([DailyMetric].self, args["days"]) ?? [],
                                             today: args["today"] as? String)
            struct Sig: Encodable { let key, label, detail, flag: String; let evidence: String? }
            struct Wire: Encodable {
                let level, headline, summary: String; let signals: [Sig]; let monotony: Double?; let confidence: String
            }
            return CoreRead.json(Wire(
                level: r.level.rawValue, headline: r.headline, summary: r.summary,
                signals: r.signals.map { Sig(key: $0.key, label: $0.label, detail: $0.detail, flag: $0.flag.rawValue,
                                             evidence: $0.evidence) },
                monotony: r.monotony, confidence: String(describing: r.confidence)))
        default:
            return nil
        }
    }

    /// A JSON value from Android decoded through the Swift type's own `Codable` shape.
    static func decode<T: Decodable>(_ type: T.Type, _ any: Any?) -> T? {
        guard let any, JSONSerialization.isValidJSONObject(any),
              let data = try? JSONSerialization.data(withJSONObject: any) else { return nil }
        return try? JSONDecoder().decode(type, from: data)
    }

    /// The body in Android's `UserProfile`, made whole for the energy formulas. A detail it leaves out, or gives as
    /// 0 or "", is missing and is named in `assumed`.
    static func energyBody(_ any: Any?) -> EnergyBody {
        let p = any as? [String: Any] ?? [:]
        func number(_ key: String) -> NSNumber? { p[key] as? NSNumber }
        return BodyDetails(weightKg: number("weightKg")?.doubleValue, heightCm: number("heightCm")?.doubleValue,
                           ageYears: number("age")?.intValue, sex: p["sex"] as? String)
            .forEnergy(basalFormula: .revisedHarrisBenedict, maxHR: number("maxHR")?.doubleValue)
    }

    static func hrSeries(_ any: Any?) -> [HRSample] {
        (any as? [[NSNumber]])?.compactMap { pair in
            pair.count >= 2 ? HRSample(ts: pair[0].intValue, bpm: pair[1].intValue) : nil
        } ?? []
    }
}
