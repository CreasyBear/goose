import XCTest
@testable import NoopLocalAccessCore

final class CLIQueryTests: XCTestCase {
    func testAllFiveQueriesDispatchThroughTheSamePayloadAsMCP() throws {
        let url = try TemporaryDatabase.seeded()
        let configuration = LocalAccessConfiguration(databasePath: url.path)
        let queries: [(String, [String])] = [
            ("health_snapshot", ["--days", "14"]),
            ("metric_series", ["--key", "hrv", "--from-day", "2026-06-10", "--to-day", "2026-06-11"]),
            ("data_freshness", []),
            ("sleep_summary", ["--days", "30"]),
            ("workout_summary", ["--days", "90"]),
            ("journal_entries", ["--days", "30", "--limit", "100"]),
            ("biomarker_readings", ["--days", "365", "--limit", "100"]),
            ("nutrition_summary", ["--days", "30"]),
            ("provenance_summary", []),
        ]

        for (tool, flags) in queries {
            let parsed = try NoopCLIQuery.parse(arguments: [tool] + flags)
            let request = NoopCLIQueryRequest(
                toolName: parsed.toolName,
                arguments: parsed.arguments,
                configuration: configuration
            )
            let cliPayload = try NoopCLIQuery.dispatch(request)
            let response = try XCTUnwrap(try NoopMCPServer(configuration: configuration).handle(RPCRequest(
                id: .int(1),
                method: "tools/call",
                params: .object([
                    "name": .string(tool),
                    "arguments": .object(parsed.arguments),
                ])
            )))
            let mcpPayload = try XCTUnwrap(response.objectValue?["result"]?.objectValue?["structuredContent"])

            XCTAssertEqual(
                withoutVolatileFields(mcpPayload),
                withoutVolatileFields(cliPayload),
                "CLI/MCP payload mismatch for \(tool)"
            )
        }
    }

    func testMetricSeriesRequiresKeyAndRejectsUnknownOrMissingFlags() {
        assertUsageError([])
        assertUsageError(["metric_series"])
        assertUsageError(["metric_series", "--unknown", "x"])
        assertUsageError(["metric_series", "--key=hrv"])
        assertUsageError(["metric_series", "--key"])
        assertUsageError(["metric_series", "--key", "hrv", "--limit"])
        assertUsageError(["metric_series", "--key", "hrv", "--key", "rhr"])
        assertUsageError(["metric_series", "--key", "hrv", "extra"])
        assertUsageError(["health_snapshot", "--db-path"])
        assertUsageError(["health_snapshot", "--biohack-db-path"])
        assertUsageError(["health_snapshot", "--device-id"])
        assertUsageError(["data_freshness", "--days", "7"])
        assertUsageError(["provenance_summary", "--days", "7"])
        assertUsageError(["nutrition_summary", "--limit", "10"])
        assertUsageError(["health_snapshot", "--days", "not-an-integer"])
    }

    func testDeviceIdAndBiohackDbPathFallbackChain() throws {
        // Default fallback when env is empty -> "my-whoop", biohack nil.
        let defaultParsed = try NoopCLIQuery.parse(arguments: ["provenance_summary"], environment: [:])
        XCTAssertEqual(defaultParsed.configuration.deviceID, "my-whoop")
        XCTAssertNil(defaultParsed.configuration.biohackDatabasePath)

        // Environment fallback -> NOOP_DEVICE_ID & NOOP_BIOHACK_DB_PATH.
        let envParsed = try NoopCLIQuery.parse(
            arguments: ["biomarker_readings"],
            environment: [
                "NOOP_DEVICE_ID": "whoop-env-123",
                "NOOP_BIOHACK_DB_PATH": "/tmp/env-biohack.sqlite",
            ]
        )
        XCTAssertEqual(envParsed.configuration.deviceID, "whoop-env-123")
        XCTAssertEqual(envParsed.configuration.biohackDatabasePath, "/tmp/env-biohack.sqlite")

        // Explicit CLI flags override env.
        let cliParsed = try NoopCLIQuery.parse(
            arguments: [
                "biomarker_readings",
                "--device-id", "whoop-cli-999",
                "--biohack-db-path", "/tmp/cli-biohack.sqlite",
                "--days", "180",
                "--limit", "50",
            ],
            environment: [
                "NOOP_DEVICE_ID": "whoop-env-123",
                "NOOP_BIOHACK_DB_PATH": "/tmp/env-biohack.sqlite",
            ]
        )
        XCTAssertEqual(cliParsed.configuration.deviceID, "whoop-cli-999")
        XCTAssertEqual(cliParsed.configuration.biohackDatabasePath, "/tmp/cli-biohack.sqlite")
        XCTAssertEqual(cliParsed.arguments, ["days": .int(180), "limit": .int(50)])
    }

    func testMetricSeriesParsesTheCompleteFlagContract() throws {
        let parsed = try NoopCLIQuery.parse(arguments: [
            "metric_series",
            "--key", "hrv",
            "--source", "apple-health",
            "--days", "30",
            "--from-day", "2026-06-01",
            "--to-day", "2026-06-30",
            "--limit", "42",
            "--db-path", "/tmp/noop.sqlite",
        ])

        XCTAssertEqual(parsed.toolName, "metric_series")
        XCTAssertEqual(parsed.arguments, [
            "key": .string("hrv"),
            "source": .string("apple-health"),
            "days": .int(30),
            "from_day": .string("2026-06-01"),
            "to_day": .string("2026-06-30"),
            "limit": .int(42),
        ])
        XCTAssertEqual(parsed.configuration.databasePath, "/tmp/noop.sqlite")
    }

    func testCLIValuesArePassedToTheExistingBounds() throws {
        let parsed = try NoopCLIQuery.parse(arguments: ["sleep_summary", "--days", "0"])
        XCTAssertEqual(parsed.arguments["days"], .int(0))

        let request = NoopCLIQueryRequest(
            toolName: parsed.toolName,
            arguments: parsed.arguments,
            configuration: LocalAccessConfiguration(databasePath: try TemporaryDatabase.seeded().path)
        )
        let payload = try NoopCLIQuery.dispatch(request)
        XCTAssertEqual(payload.objectValue?["range"]?.objectValue?["days"], .int(1))
    }

    func testSuccessfulOutputIsOneJSONValueAndEncodingFailuresPropagate() throws {
        let value: JSONValue = .object(["ok": .bool(true)])
        let line = try NoopCLIQuery.encodeLine(value)

        XCTAssertEqual(line.last, 0x0A)
        XCTAssertEqual(try JSONDecoder().decode(JSONValue.self, from: Data(line.dropLast())), value)
        XCTAssertThrowsError(try NoopCLIQuery.encodeLine(.double(.infinity)))
    }

    private func assertUsageError(_ arguments: [String], file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertThrowsError(try NoopCLIQuery.parse(arguments: arguments), file: file, line: line) { error in
            guard let error = error as? NoopCLIQueryError else {
                return XCTFail("Expected usage error, got \(error)", file: file, line: line)
            }
            XCTAssertEqual(error.exitCode, 64, file: file, line: line)
        }
    }

    private func withoutVolatileFields(_ value: JSONValue) -> JSONValue {
        switch value {
        case .array(let values):
            return .array(values.map(withoutVolatileFields))
        case .object(let object):
            let volatile = Set(["generatedAt", "ageSeconds", "fromTs", "toTs"])
            var normalized: [String: JSONValue] = [:]
            for (key, value) in object where !volatile.contains(key) {
                normalized[key] = withoutVolatileFields(value)
            }
            return .object(normalized)
        default:
            return value
        }
    }
}
