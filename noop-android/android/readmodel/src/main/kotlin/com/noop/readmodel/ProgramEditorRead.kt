package com.noop.readmodel

/** The capture sheet owns scrolling and dismissal. Every visible value comes from one host draft. */
data class ProgramEditorRead(
    val scheduleId: String?,
    val rows: List<ProgramEditorRow>,
    val saving: Boolean,
)

sealed interface ProgramEditorRow {
    data class Heading(val text: String) : ProgramEditorRow
    data class Note(val text: String, val warning: Boolean = false) : ProgramEditorRow
    data class Field(val key: ProgramField, val title: String, val text: String) : ProgramEditorRow
    data class Choices(val options: List<ProgramOption>) : ProgramEditorRow
    data class Action(val title: String, val intent: ProgramEditIntent, val primary: Boolean = false) : ProgramEditorRow
    data class Reminder(val title: String, val enabled: Boolean) : ProgramEditorRow
}

data class ProgramOption(val label: String, val intent: ProgramEditIntent, val selected: Boolean)

sealed interface ProgramField {
    data object Search : ProgramField
    data object StartTime : ProgramField
    data object OnDays : ProgramField
    data object OffDays : ProgramField
    data object WashoutDays : ProgramField
    data object ActiveDays : ProgramField
    data class Amount(val step: Int) : ProgramField
    data class Duration(val step: Int) : ProgramField
}

sealed interface ProgramEditIntent {
    data class Type(val field: ProgramField, val text: String) : ProgramEditIntent
    data class Compound(val id: String) : ProgramEditIntent
    data class Kind(val code: String) : ProgramEditIntent
    data class Cadence(val code: String) : ProgramEditIntent
    data class Route(val code: String) : ProgramEditIntent
    data class Formulation(val code: String) : ProgramEditIntent
    data class UnitOfMeasure(val step: Int, val code: String) : ProgramEditIntent
    data class RemoveStep(val step: Int) : ProgramEditIntent
    data class Remind(val enabled: Boolean) : ProgramEditIntent
    data object ChooseRoute : ProgramEditIntent
    data object AddStep : ProgramEditIntent
    data object Review : ProgramEditIntent
    data object Edit : ProgramEditIntent
    data object Save : ProgramEditIntent
    data object Cancel : ProgramEditIntent
}
