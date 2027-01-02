import Foundation
import NoopLocalAccessCore

@main
enum NoopLocalAccessMain {
    static func main() {
        var args = Array(CommandLine.arguments.dropFirst())
        let command = args.first ?? "mcp"
        if !args.isEmpty { args.removeFirst() }

        switch command {
        case "mcp":
            runMCP(configuration: .environment())
        case "query":
            runQuery(arguments: args)
        case "codex-config":
            print(codexConfig(arguments: args))
        case "--help", "-h", "help":
            print(helpText)
        default:
            fputs("Unknown command: \(command)\n\n\(helpText)\n", stderr)
            Foundation.exit(64)
        }
    }

    private static func runQuery(arguments: [String]) {
        if arguments == ["--help"] || arguments == ["-h"] {
            print(helpText)
            return
        }
        do {
            let request = try NoopCLIQuery.parse(arguments: arguments)
            let payload = try NoopCLIQuery.dispatch(request)
            FileHandle.standardOutput.write(try NoopCLIQuery.encodeLine(payload))
        } catch let error as NoopCLIQueryError {
            fputs("[noop-local-access] \(error)\n", stderr)
            Foundation.exit(error.exitCode)
        } catch let error as LocalAccessError {
            let message: String
            if case .databaseUnavailable = error {
                message = "NOOP database is unavailable"
            } else {
                message = error.description
            }
            fputs("[noop-local-access] \(message)\n", stderr)
            Foundation.exit(1)
        } catch {
            fputs("[noop-local-access] runtime error\n", stderr)
            Foundation.exit(1)
        }
    }

    private static func runMCP(configuration: LocalAccessConfiguration) {
        let server = NoopMCPServer(configuration: configuration)
        while let line = readLine(strippingNewline: true) {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { continue }
            let response = server.handleLine(trimmed)
            guard response != .null else { continue }
            write(response)
        }
    }

    private static func write(_ value: JSONValue) {
        do {
            let data = try JSONEncoder().encode(value)
            FileHandle.standardOutput.write(data)
            FileHandle.standardOutput.write(Data("\n".utf8))
        } catch {
            fputs("[noop-local-access] failed to encode response: \(error)\n", stderr)
        }
    }

    private static func codexConfig(arguments: [String]) -> String {
        let executable = URL(fileURLWithPath: CommandLine.arguments[0]).standardizedFileURL.path
        var dbPath: String?
        var biohackDbPath: String?
        var deviceId: String?
        var iterator = arguments.makeIterator()
        while let arg = iterator.next() {
            switch arg {
            case "--db-path":
                dbPath = iterator.next()
            case "--biohack-db-path":
                biohackDbPath = iterator.next()
            case "--device-id":
                deviceId = iterator.next()
            default:
                break
            }
        }

        var lines = [
            "[mcp_servers.noop]",
            "command = \"\(toml(executable))\"",
            "args = [\"mcp\"]",
            "startup_timeout_sec = 10",
            "tool_timeout_sec = 60",
            "default_tools_approval_mode = \"prompt\"",
        ]
        var envLines: [String] = []
        if let dbPath, !dbPath.isEmpty {
            envLines.append("NOOP_DB_PATH = \"\(toml(dbPath))\"")
        }
        if let biohackDbPath, !biohackDbPath.isEmpty {
            envLines.append("NOOP_BIOHACK_DB_PATH = \"\(toml(biohackDbPath))\"")
        }
        if let deviceId, !deviceId.isEmpty, deviceId != "my-whoop" {
            envLines.append("NOOP_DEVICE_ID = \"\(toml(deviceId))\"")
        }
        if !envLines.isEmpty {
            lines.append("")
            lines.append("[mcp_servers.noop.env]")
            lines.append(contentsOf: envLines)
        }
        return lines.joined(separator: "\n")
    }

    private static func toml(_ value: String) -> String {
        value
            .replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "\"", with: "\\\"")
    }

    private static let helpText = """
    Usage:
      noop-local-access mcp
      noop-local-access query <tool> [flags]
      noop-local-access codex-config [--db-path /absolute/path/to/whoop.sqlite] [--biohack-db-path PATH] [--device-id ID]

    Query tools:
      health_snapshot [--days N]
      metric_series --key KEY [--source SOURCE] [--days N] [--from-day YYYY-MM-DD] [--to-day YYYY-MM-DD] [--limit N]
      data_freshness
      sleep_summary [--days N]
      workout_summary [--days N]
      journal_entries [--days N] [--limit N]
      biomarker_readings [--days N] [--limit N]
      nutrition_summary [--days N]
      provenance_summary

    Query options:
      --db-path PATH          Explicit NOOP SQLite path. Otherwise NOOP_DB_PATH or the official app container is used.
      --biohack-db-path PATH  Optional read-only goose_biohack.sqlite path. Otherwise NOOP_BIOHACK_DB_PATH is used.
      --device-id ID          Explicit source device id. Otherwise NOOP_DEVICE_ID or my-whoop is used.

    Environment:
      NOOP_DB_PATH            Explicit NOOP SQLite path. Optional; otherwise the official macOS app container is used.
      NOOP_BIOHACK_DB_PATH    Optional read-only goose_biohack.sqlite path for merged biomarker panels.
      NOOP_BUNDLE_ID          Optional non-default bundle id. Not needed for the official app.
      NOOP_DEVICE_ID          Optional source id. Defaults to my-whoop.

    The MCP server is read-only, stdio-based, and exposes bounded local NOOP data tools.
    """
}
