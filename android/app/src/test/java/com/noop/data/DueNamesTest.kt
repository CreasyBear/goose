package com.noop.data

import com.noop.biohack.pk.ClinicalCatalog
import com.noop.core.CoreBiohack
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneOffset

/** The name of a due dose, which the due list, the reminder and the widget all take from [DueReads.day]. */
class DueNamesTest {
    @Test fun aCompoundTheCoreCannotNameIsNamedFromTheAppsLibrary() {
        val slot = "sched:s:2026-12-01"
        val item = DueGroupItemDto(
            "s", "kava", "Unknown compound", 100.0, DoseUnitCode.MG, RouteCode.ORAL, FormulationCode.IMMEDIATE_RELEASE, "", slot, null,
        )
        val answer = CoreBiohack.DueGroupsResponse(
            dayIso = "2026-12-01",
            dueGroups = listOf(DueGroupDto("g", "", "2026-12-01", 0, null, null, listOf(item))),
            dueCount = 1,
            overdueCount = 0,
            comingUpCount = 0,
            slots = listOf(CoreBiohack.DueSlotWire(slot, "s", 0, CoreBiohack.DueSlotPhase.DUE, stepIndex = 0, usableLots = emptyList())),
            scheduleStates = emptyList(),
        )
        val library = ClinicalCatalog.CAFFEINE.copy(id = "kava", name = "Kava")
        fun name(specs: List<com.noop.biohack.pk.PkCompoundSpec>) = DueReads.day(answer, specs).items.single().compoundName
        assertEquals("Kava", name(listOf(library)))
        assertEquals("Unknown compound", name(emptyList()))
    }
}
