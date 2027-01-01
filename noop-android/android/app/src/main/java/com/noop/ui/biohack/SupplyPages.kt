package com.noop.ui.biohack

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import java.time.LocalDate

/** The pages of programs, vials, compounds, recipes and the calendar. They lead to one another, so one holder keeps the way back. */
internal enum class SupplyPage {
    Programs, Program, Vials, Recipes, Compounds, Calendar, ProgramCalendar, ScheduleCalendar;

    /** Its place in the trail. [id] is the one program that it is about. */
    fun of(id: String? = null): String = if (id == null) name else "$name|$id"
}

/** Where they lead outside of themselves. The page that holds them opens the sheets and the pages of a dose. */
internal class SupplyLinks(
    val log: (compoundId: String?, missed: com.noop.ui.presenter.MissedDose?) -> Unit,
    /** The Log sheet with a recipe in it. Null until the sheet can be opened so. */
    val logRecipe: ((recipeId: String) -> Unit)?,
    /** The form of a program, new without a schedule. */
    val program: (scheduleId: String?, compoundId: String?) -> Unit,
    val openDay: (LocalDate) -> Unit,
    val openDose: (doseId: String, day: LocalDate) -> Unit,
    val openCompound: (compoundId: String) -> Unit,
)

/**
 * [trail] is the way to the page that shows, the first of them opened by a row of the Doses page. Whoever holds it keeps it, so a dose that
 * is opened from here leads back here. Empty is none of them.
 */
@Composable
internal fun SupplyPages(trail: List<String>, go: (List<String>) -> Unit, links: SupplyLinks) {
    val pages = rememberSaveableStateHolder()
    fun open(page: SupplyPage, id: String? = null) = go(trail + page.of(id))
    val here = "${trail.size}|${trail.last()}"
    val page = SupplyPage.valueOf(trail.last().substringBefore('|'))
    fun back() {
        // A new tap from detail starts with that program again. A child page keeps the calendar's own choices.
        if (page == SupplyPage.ProgramCalendar || page == SupplyPage.ScheduleCalendar) pages.removeState(here)
        go(trail.dropLast(1))
    }
    BackHandler { back() }
    key(here) {
        pages.SaveableStateProvider(here) {
            val programs = ProgramLinks(
                back = ::back, add = { links.program(null, null) }, edit = links.program, openProgram = { open(SupplyPage.Program, it) }, openCompound = links.openCompound,
                openCalendar = { program ->
                    when {
                        program == null -> open(SupplyPage.Calendar)
                        program.isProgram -> open(SupplyPage.ProgramCalendar, program.id)
                        else -> open(SupplyPage.ScheduleCalendar, program.id)
                    }
                },
                openVials = { open(SupplyPage.Vials) }, openRecipes = { open(SupplyPage.Recipes) },
            )
            when (page) {
                SupplyPage.Programs -> ProgramsPage(programs)
                SupplyPage.Program -> ProgramPage(trail.last().substringAfter('|'), programs)
                SupplyPage.Vials -> VialsPage(
                    back = ::back, openRecipes = { open(SupplyPage.Recipes) }, openCompounds = { open(SupplyPage.Compounds) },
                )
                SupplyPage.Recipes -> RecipesPage(
                    back = ::back, logDose = { links.log(null, null) }, logRecipe = links.logRecipe, openCompound = links.openCompound,
                    openCompounds = { open(SupplyPage.Compounds) }, openPrograms = { open(SupplyPage.Programs) },
                )
                SupplyPage.Compounds -> CompoundsPage(back = ::back, log = { links.log(it, null) }, openDoses = links.openCompound)
                SupplyPage.Calendar, SupplyPage.ProgramCalendar, SupplyPage.ScheduleCalendar -> CalendarPage(
                    initialProgramId = if (page == SupplyPage.Calendar) null else trail.last().substringAfter('|', ""),
                    initialIsProgram = page == SupplyPage.ProgramCalendar,
                    links = CalendarLinks(
                        back = ::back, openDay = links.openDay, openDose = links.openDose, openCompound = links.openCompound,
                        logMissed = { links.log(it.slot.compoundId, it) },
                    ),
                )
            }
        }
    }
}
