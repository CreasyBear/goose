import Foundation

extension SleepStager {
    /// How a night is found and staged. Both give the stages of `SleepStagerV2`. V3 also settles when sleep began before it
    /// lets the continuity bridge take up the rest that came before.
    public enum Method: String, Codable, CaseIterable, Sendable {
        case v2, v3

        /// The method for a stored choice, which can come from an older build, the settings, a backup or a phone. V3 is the
        /// standard, and the answer for a choice that is gone: the first method, "v1", filled what was not measured.
        public static func stored(_ raw: String?) -> Method { raw.flatMap(Method.init(rawValue:)) ?? .v3 }

        /// Settings that name a method that is gone still decode.
        public init(from decoder: Decoder) throws {
            self = .stored(try decoder.singleValueContainer().decode(String.self))
        }
    }
}
