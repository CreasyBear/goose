import Foundation
import GooseCore
import StrandCore
import WhoopStore

/// Value-only synthetic meal fixture specification for host and UI test harnesses.
/// Keeps `WhoopStore` and `GRDB` out of UI test targets while executing real SQLite-backed
/// `GooseCore` save, reopen, delete, and derived `metricSeries` (`food-log`) re-banking operations.
public struct SyntheticMealFixture: Equatable, Sendable {
    public let id: String
    public let name: String
    public let loggedAtSec: Int64
    public let dayIso: String
    public let energyKcal: Double
    public let proteinGrams: Double
    public let carbsGrams: Double
    public let fatGrams: Double

    private init(
        id: String,
        name: String,
        loggedAtSec: Int64,
        dayIso: String,
        energyKcal: Double,
        proteinGrams: Double,
        carbsGrams: Double,
        fatGrams: Double
    ) {
        self.id = id
        self.name = name
        self.loggedAtSec = loggedAtSec
        self.dayIso = dayIso
        self.energyKcal = energyKcal
        self.proteinGrams = proteinGrams
        self.carbsGrams = carbsGrams
        self.fatGrams = fatGrams
    }

    /// Constructs a quick synthetic meal with explicit energy and macro totals.
    public static func quick(
        id: String,
        name: String,
        loggedAtSec: Int64,
        dayIso: String,
        energyKcal: Double,
        proteinGrams: Double,
        carbsGrams: Double,
        fatGrams: Double
    ) -> SyntheticMealFixture {
        SyntheticMealFixture(
            id: id,
            name: name,
            loggedAtSec: loggedAtSec,
            dayIso: dayIso,
            energyKcal: energyKcal,
            proteinGrams: proteinGrams,
            carbsGrams: carbsGrams,
            fatGrams: fatGrams
        )
    }

    fileprivate var foodLogEntry: FoodLogEntry {
        FoodLogEntry(
            id: id,
            loggedAt: Int(loggedAtSec),
            day: dayIso,
            foodId: nil,
            name: name,
            grams: nil,
            per100g: nil,
            totals: [
                "energy_kcal": energyKcal,
                "protein_g": proteinGrams,
                "carbs_g": carbsGrams,
                "fat_g": fatGrams,
            ],
            origin: .quick,
            createdAt: Int(loggedAtSec),
            updatedAt: Int(loggedAtSec)
        )
    }
}

/// Scoped test client executing synthetic meal save/reopen/delete commands through `GooseCore.CoreUndo`
/// against a real SQLite database file, closing the underlying pool before returning so no writer handle
/// outlives test teardown.
public struct SyntheticMealStoreClient: Sendable {
    /// Canonical `metricSeries.deviceId` under which `FoodLogStore` banks derived daily totals.
    public static let foodLogSourceId: String = WhoopStore.foodLogSourceId

    public let databasePath: String

    public init(databasePath: String) {
        self.databasePath = databasePath
    }

    /// Asynchronously saves `meals` through a scoped `CoreSession` and `GooseCore.CoreUndo.apply`, closing the session before returning.
    @discardableResult
    public func saveAsync(
        _ meals: [SyntheticMealFixture],
        actionId: String = "fixture-meal-save-\(UUID().uuidString.lowercased())",
        strapNowMs: Int64? = nil
    ) async throws -> WriteReceipt {
        let clockMs = strapNowMs
        let session = try await CoreSession(
            strapStorePath: databasePath,
            strapClockNowMs: { clockMs ?? UndoTap.nowMs }
        )
        do {
            let command = await session.prepareMealSave(
                actionId: actionId,
                entries: meals.map(\.foodLogEntry),
                strapNowMs: strapNowMs
            )
            let receipt = try await GooseCore.CoreUndo.apply(command)
            try await session.close()
            return receipt
        } catch {
            try? await session.close()
            throw error
        }
    }

    /// Asynchronously deletes `ids` through a scoped `CoreSession` and `GooseCore.CoreUndo.apply`, closing the session before returning.
    @discardableResult
    public func deleteAsync(
        _ ids: Set<String>,
        actionId: String = "fixture-meal-delete-\(UUID().uuidString.lowercased())",
        strapNowMs: Int64? = nil
    ) async throws -> WriteReceipt {
        let clockMs = strapNowMs
        let session = try await CoreSession(
            strapStorePath: databasePath,
            strapClockNowMs: { clockMs ?? UndoTap.nowMs }
        )
        do {
            let command = await session.prepareMealDelete(
                actionId: actionId,
                mealIds: ids.sorted(),
                strapNowMs: strapNowMs
            )
            let receipt = try await GooseCore.CoreUndo.apply(command)
            try await session.close()
            return receipt
        } catch {
            try? await session.close()
            throw error
        }
    }

    /// Reopens the SQLite store in a fresh `CoreSession` and reads back persisted synthetic meals for `dayIso` (`YYYY-MM-DD`).
    public func reopenAndReadMealsAsync(
        dayIso: String,
        strapIdentifier: String = "synthetic-strap",
        nowEpochSec: Int64 = 1_798_000_000
    ) async throws -> [SyntheticMealFixture] {
        guard let civil = CivilDate(iso: dayIso),
              let strap = StrapId.parse(strapIdentifier),
              let instant = GooseInstant.fromEpochSeconds(nowEpochSec),
              let context = ReadContext.make(
                  day: LogicalDay(civilDate: civil),
                  strap: strap,
                  capturedAt: instant
              ) else {
            throw CoreUndoError.writeRejected(reason: "Invalid day or strap identifier for synthetic meal read-back")
        }
        let session = try await CoreSession(strapStorePath: databasePath)
        do {
            let projection = try await session.day(context)
            try await session.close()
            return projection.meals.map { entry in
                SyntheticMealFixture.quick(
                    id: entry.id,
                    name: entry.name,
                    loggedAtSec: Int64(entry.loggedAt),
                    dayIso: entry.day,
                    energyKcal: entry.totals["energy_kcal"] ?? 0,
                    proteinGrams: entry.totals["protein_g"] ?? 0,
                    carbsGrams: entry.totals["carbs_g"] ?? 0,
                    fatGrams: entry.totals["fat_g"] ?? 0
                )
            }
        } catch {
            try? await session.close()
            throw error
        }
    }

    /// Synchronous wrapper for XCUITest setup/teardown (`@MainActor` test cases running off-main actor work via detached Task).
    public func save(_ meals: [SyntheticMealFixture]) throws {
        guard !meals.isEmpty else { return }
        _ = try Self.runBlocking {
            try await self.saveAsync(meals)
        }
    }

    /// Synchronous wrapper for XCUITest setup/teardown removing `ids` and re-banking derived day totals.
    public func delete(_ ids: Set<String>) throws {
        guard !ids.isEmpty else { return }
        _ = try Self.runBlocking {
            try await self.deleteAsync(ids)
        }
    }

    private static func runBlocking<T: Sendable>(_ work: @escaping @Sendable () async throws -> T) throws -> T {
        let box = BlockingResultBox<T>()
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            do {
                box.result = .success(try await work())
            } catch {
                box.result = .failure(error)
            }
            done.signal()
        }
        guard done.wait(timeout: .now() + 30) == .success, let result = box.result else {
            throw NSError(
                domain: "GooseFixtureSupport",
                code: 2,
                userInfo: [NSLocalizedDescriptionKey: "SyntheticMealStoreClient timed out after 30 s"]
            )
        }
        return try result.get()
    }
}

private final class BlockingResultBox<T>: @unchecked Sendable {
    var result: Result<T, any Error>?
}
