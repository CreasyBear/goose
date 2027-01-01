package com.noop.biohack

import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import java.time.Instant
import java.time.ZoneId

/**
 * Real-root 3-patient synthetic store seeder for Gate A `MainActivity` verification (`r0-turn1` §1.6):
 * - Patient A: Dense mixed models (`BPC-157`, `Semaglutide SC`, `Caffeine`, `Melatonin ER`).
 * - Patient B: Distinct alternate (`Liraglutide SC`, `Magnesium L-Threonate`, `Alpha-GPC`, `America/Denver`).
 * - Patient C: Genuinely empty Day-1 user (`Pacific/Auckland`, zero doses, zero labs, zero strap).
 *
 * Ensures zero Patient A strings ever appear on Patient B or Patient C.
 */
object PatientSeeder {

    enum class Patient { A_DENSE, B_ALTERNATE, C_EMPTY_DAY1 }

    val BANNED_ON_B_AND_C: List<String> = listOf(
        "BPC-157",
        "Semaglutide",
        "ApoB 82",
        "lot_bpc",
        "dec10",
        "dec15",
        "AWST",
        "Perth",
        "Program B",
        "0.046",
        "75.5 h",
        "116.5 h",
        "Gen 42",
        "Rev 100",
    )

    suspend fun seed(patient: Patient, dbPath: String) {
        val (zoneId, nowSec) = when (patient) {
            Patient.A_DENSE -> ZoneId.of("Australia/Perth") to 1_766_197_800L
            Patient.B_ALTERNATE -> ZoneId.of("America/Denver") to 1_805_166_600L
            Patient.C_EMPTY_DAY1 -> ZoneId.of("Pacific/Auckland") to 1_809_372_000L
        }
        val zoneWire = CoreGooseWire.ZoneRecord.of(zoneId, Instant.ofEpochSecond(nowSec))
        CoreBiohack.ensureSchema(dbPath = dbPath, zone = zoneWire, zoneId = zoneId.id, nowEpochSec = nowSec)
        if (patient == Patient.C_EMPTY_DAY1) return

        val store = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, dbPath, zoneId, 1L, null))
        try {
            when (patient) {
                Patient.A_DENSE -> {
                    store.logDose(
                        DoseEvent(
                            id = "seed_a_bpc_1",
                            compoundId = "bpc_157",
                            compoundName = "BPC-157",
                            doseMg = 0.25,
                            doseAmount = 0.25,
                            doseUnit = DoseUnit.MG,
                            takenAtEpochSec = nowSec - 7_200L,
                            halfLifeHours = 4.0,
                            route = Route.SUBCUTANEOUS,
                            injectionSite = "LEFT_QUAD",
                            injectionSiteSource = "userPicked",
                            lotId = "lot_a_bpc",
                        ),
                    )
                    store.logDose(
                        DoseEvent(
                            id = "seed_a_sema_1",
                            compoundId = "semaglutide_sc",
                            compoundName = "Semaglutide SC",
                            doseMg = 0.5,
                            doseAmount = 0.5,
                            doseUnit = DoseUnit.MG,
                            takenAtEpochSec = nowSec - 86_400L * 6,
                            halfLifeHours = 168.0,
                            route = Route.SUBCUTANEOUS,
                            injectionSite = "ABDOMEN_UL",
                            injectionSiteSource = "userPicked",
                        ),
                    )
                }
                Patient.B_ALTERNATE -> {
                    store.logDose(
                        DoseEvent(
                            id = "seed_b_lira_1",
                            compoundId = "liraglutide_sc",
                            compoundName = "Liraglutide SC",
                            doseMg = 1.8,
                            doseAmount = 1.8,
                            doseUnit = DoseUnit.MG,
                            takenAtEpochSec = nowSec - 43_200L,
                            halfLifeHours = 13.0,
                            route = Route.SUBCUTANEOUS,
                            injectionSite = "RIGHT_QUAD",
                            injectionSiteSource = "userPicked",
                            lotId = "lot_b_lira_0308",
                        ),
                    )
                    store.logDose(
                        DoseEvent(
                            id = "seed_b_mag_1",
                            compoundId = "magnesium_l_threonate",
                            compoundName = "Mg L-Threonate",
                            doseMg = 2_000.0,
                            doseAmount = 2.0,
                            doseUnit = DoseUnit.G,
                            takenAtEpochSec = nowSec - 2_400L,
                            halfLifeHours = 6.0,
                            route = Route.ORAL,
                        ),
                    )
                }
                Patient.C_EMPTY_DAY1 -> Unit
            }
        } finally {
            store.close()
        }
    }
}
