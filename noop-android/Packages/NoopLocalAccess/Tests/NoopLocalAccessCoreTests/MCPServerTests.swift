import XCTest
@testable import NoopLocalAccessCore

final class MCPServerTests: XCTestCase {
    func testInitializeIncludesReadOnlyInstructionsForCodex() throws {
        let server = NoopMCPServer(configuration: LocalAccessConfiguration(databasePath: "/unused"))
        let response = try XCTUnwrap(try server.handle(RPCRequest(id: .int(1), method: "initialize", params: nil)))
        let result = try XCTUnwrap(response.objectValue?["result"]?.objectValue)

        XCTAssertEqual(result["protocolVersion"], .string(noopLocalAccessProtocolVersion))
        XCTAssertTrue(result["instructions"]?.stringValue?.contains("read-only") == true)
        XCTAssertTrue(result["instructions"]?.stringValue?.contains("do not diagnose") == true)
    }

    func testToolsAreAnnotatedReadOnly() throws {
        let tools = try XCTUnwrap(toolsList().objectValue?["tools"])
        guard case .array(let values) = tools else {
            return XCTFail("Expected tools array")
        }

        XCTAssertFalse(values.isEmpty)
        for tool in values {
            let annotations = try XCTUnwrap(tool.objectValue?["annotations"]?.objectValue)
            XCTAssertEqual(annotations["readOnlyHint"], .bool(true))
            XCTAssertEqual(annotations["openWorldHint"], .bool(false))
        }
    }

    func testMetricSeriesUsesComputedFallbackForMissingImportedDay() throws {
        let url = try TemporaryDatabase.seeded()
        let server = NoopMCPServer(configuration: LocalAccessConfiguration(databasePath: url.path))
        let response = try XCTUnwrap(try server.handle(RPCRequest(
            id: .int(2),
            method: "tools/call",
            params: .object([
                "name": .string("metric_series"),
                "arguments": .object([
                    "key": .string("hrv"),
                    "from_day": .string("2026-06-10"),
                    "to_day": .string("2026-06-11"),
                ]),
            ])
        )))

        let structured = try XCTUnwrap(response.objectValue?["result"]?.objectValue?["structuredContent"]?.objectValue)
        XCTAssertEqual(structured["returned"], .int(2))
        guard case .array(let points) = structured["points"] else {
            return XCTFail("Expected points array")
        }
        XCTAssertEqual(points.compactMap { $0.objectValue?["source"]?.stringValue }, ["my-whoop", "my-whoop-noop"])
    }

    func testToolsListExposesAllNineReadOnlyTools() throws {
        let tools = try XCTUnwrap(toolsList().objectValue?["tools"])
        guard case .array(let values) = tools else {
            return XCTFail("Expected tools array")
        }
        let names = values.compactMap { $0.objectValue?["name"]?.stringValue }
        XCTAssertEqual(names, NoopToolDispatcher.toolNames)
        XCTAssertEqual(names.count, 9)
    }

    func testSourcesAndCatalogIncludeAndroidAndProvenanceKeys() throws {
        let sources = try XCTUnwrap(NoopDataAccess.sources().objectValue)
        XCTAssertEqual(sources["healthConnect"], .string("health-connect"))
        XCTAssertEqual(sources["foodLog"], .string("food-log"))
        XCTAssertEqual(sources["labBook"], .string("lab-book"))

        let catalog = try XCTUnwrap(NoopDataAccess.metricCatalog().objectValue)
        guard case .array(let keyValues) = catalog["keys"] else {
            return XCTFail("Expected keys array")
        }
        let keys = Set(keyValues.compactMap(\.stringValue))
        XCTAssertTrue(keys.contains("hrv_lt_rmssd"))
        XCTAssertTrue(keys.contains("rhr_lt_low5"))
        XCTAssertTrue(keys.contains("charge_score_raw"))
        XCTAssertTrue(keys.contains("challenger_mad_dz_z"))
        XCTAssertTrue(keys.contains("slp_ep_scored"))
    }

    func testTwinToolsAndHealthConnectMergeAndOptionalBiohackGracefulFallback() throws {
        let (coreURL, biohackURL) = try TemporaryDatabase.seededTwin(deviceId: "whoop-android-1")

        // 1. Without biohack DB path (or nonexistent path): never fails, reads core labMarker only.
        let coreOnlyConfig = LocalAccessConfiguration(
            databasePath: coreURL.path,
            biohackDatabasePath: "/definitely/not/present/goose_biohack.sqlite",
            deviceID: "whoop-android-1"
        )
        let coreOnly = try NoopDataAccess.open(configuration: coreOnlyConfig)
        let coreOnlyBio = try XCTUnwrap(coreOnly.biomarkerReadings(days: 365, limit: 500).objectValue)
        XCTAssertEqual(coreOnlyBio["biohackDbAttached"], .bool(false))
        XCTAssertEqual(coreOnlyBio["coreCount"], .int(1))
        XCTAssertEqual(coreOnlyBio["biohackCount"], .int(0))

        // 2. With biohack DB attached: merges labMarker + biomarker_panels.
        let fullConfig = LocalAccessConfiguration(
            databasePath: coreURL.path,
            biohackDatabasePath: biohackURL.path,
            deviceID: "whoop-android-1"
        )
        let access = try NoopDataAccess.open(configuration: fullConfig)

        let mergedBio = try XCTUnwrap(access.biomarkerReadings(days: 365, limit: 500).objectValue)
        XCTAssertEqual(mergedBio["biohackDbAttached"], .bool(true))
        XCTAssertEqual(mergedBio["coreCount"], .int(1))
        XCTAssertEqual(mergedBio["biohackCount"], .int(1))
        XCTAssertEqual(mergedBio["totalCount"], .int(2))

        // 3. Journal entries enforce noop-journal priority merge.
        let journal = try XCTUnwrap(access.journalEntries(days: 30, limit: 500).objectValue)
        XCTAssertEqual(journal["totalCount"], .int(2))
        guard case .array(let jEntries) = journal["entries"] else {
            return XCTFail("Expected journal entries")
        }
        let caffeine = jEntries.first { $0.objectValue?["question"] == .string("Caffeine late?") }?.objectValue
        XCTAssertEqual(caffeine?["source"], .string("noop-journal"))
        XCTAssertEqual(caffeine?["answeredYes"], .bool(true))
        XCTAssertEqual(caffeine?["numericValue"], .double(120.0))

        // 4. Nutrition summary combines foodLogEntry + food-log + nutrition-csv rollups.
        let nutrition = try XCTUnwrap(access.nutritionSummary(days: 30).objectValue)
        XCTAssertEqual(nutrition["dayCount"], .int(2))
        XCTAssertEqual(nutrition["entryCount"], .int(1))

        // 5. Provenance summary surfaces coreHostState (excluding sleep.epochs.*), hrSample ts_source, and v18AuxSample.
        let prov = try XCTUnwrap(access.provenanceSummary().objectValue)
        let activeVersions = try XCTUnwrap(prov["coreHostState"]?.objectValue?["activeVersions"]?.objectValue)
        XCTAssertEqual(activeVersions["charge.model.active"], .string("recovery-v1"))
        XCTAssertEqual(activeVersions["sleep.engine.active"], .string("v3"))
        XCTAssertNil(activeVersions["sleep.epochs.v1:blob"])
        let hrObj = try XCTUnwrap(prov["hrSample"]?.objectValue)
        XCTAssertEqual(hrObj["hasTsSourceColumn"], .bool(true))
        XCTAssertEqual(hrObj["deviceTotalRows"], .int(2))
        let v18Obj = try XCTUnwrap(prov["v18AuxSample"]?.objectValue)
        XCTAssertEqual(v18Obj["present"], .bool(true))
        XCTAssertEqual(v18Obj["rowCount"], .int(2))

        // 6. Health Connect fill-in for metric_series and workout_summary.
        let hrvSeries = try XCTUnwrap(access.metricSeries(key: "hrv", source: "my-whoop", days: 14, fromDay: nil, toDay: nil, limit: 100).objectValue)
        guard case .array(let hrvPts) = hrvSeries["points"] else {
            return XCTFail("Expected hrv points")
        }
        XCTAssertTrue(hrvPts.contains { $0.objectValue?["source"] == .string("health-connect") })
        let workouts = try XCTUnwrap(access.workoutSummary(days: 14).objectValue)
        XCTAssertEqual(workouts["count"], .int(2))
    }
}
