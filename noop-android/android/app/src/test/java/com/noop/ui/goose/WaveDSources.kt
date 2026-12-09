package com.noop.ui.goose

import java.io.File

/** Sources that left `ui/goose` for an area package in wave D: old file name to where its code lives now. */
internal val WAVE_D_MOVED_SOURCES: Map<String, List<String>> = mapOf(
    "AcceptedDose.kt" to listOf("biohack/AcceptedDose.kt"),
    "DoseDetailContent.kt" to listOf("biohack/DoseDetailContent.kt"),
    "DoseDetailSections.kt" to listOf("biohack/DoseDetailSections.kt", "biohack/DoseNightAndHistoryBlocks.kt"),
    "DoseWriteOwner.kt" to listOf("biohack/DoseWriteOwner.kt"),
    "FoodDayRemoval.kt" to listOf("nutrition/FoodDayRemoval.kt"),
    "FoodEditRecovery.kt" to listOf("nutrition/FoodEditRecovery.kt"),
    "FoodRemoval.kt" to listOf("nutrition/FoodRemoval.kt"),
    "GooseBloodworkModels.kt" to listOf("biohack/BloodworkModels.kt"),
    "GooseBloodworkScreen.kt" to listOf("biohack/BloodworkScreen.kt"),
    "GooseDoseLoggerScreen.kt" to listOf(
        "biohack/DoseLoggerController.kt",
        "biohack/DoseLoggerScreen.kt",
        "biohack/DoseStackAndCabinetBody.kt",
        "biohack/DoseLoggerComponents.kt",
    ),
    "GooseFoodCaptureSheet.kt" to listOf("nutrition/FoodCaptureSheet.kt"),
    "GooseFoodDay.kt" to listOf("nutrition/FoodDayModels.kt", "nutrition/FoodDayScreen.kt"),
    "GooseFoodEnergyMajor.kt" to listOf("nutrition/FoodEnergyMajors.kt"),
    "GooseFoodEnergyModels.kt" to listOf("nutrition/FoodEnergyModels.kt"),
    "GooseFoodEnergyScreen.kt" to listOf(
        "nutrition/FoodUiState.kt",
        "nutrition/EnergyBalanceScreen.kt",
        "nutrition/EnergyBalanceOverlays.kt",
    ),
    "GooseFoodLoggerScreen.kt" to listOf(
        "nutrition/FoodLoggerController.kt",
        "nutrition/FoodLoggerScreen.kt",
        "nutrition/FoodLoggerCatalogList.kt",
    ),
    "GooseFoodPlanTab.kt" to listOf(
        "nutrition/DietPlanModels.kt",
        "nutrition/DietPlanLoader.kt",
        "nutrition/DietPlanScreen.kt",
        "nutrition/DietPlanSetupSheet.kt",
        "nutrition/NutrientsScreen.kt",
    ),
    "GooseFoodPlateDock.kt" to listOf("nutrition/FoodPortionEditor.kt", "nutrition/FoodPlateSummary.kt"),
    "GooseFoodSettingsSheet.kt" to listOf("nutrition/FoodSettingsSheet.kt"),
    "GooseFoodSubViews.kt" to listOf("nutrition/FoodSubViews.kt"),
    "GooseFoodWeek.kt" to listOf("nutrition/FoodWeekScreen.kt"),
    "GooseIntakeCaptureSheet.kt" to listOf("biohack/IntakeCaptureSheet.kt"),
    "GooseIntakeStagingState.kt" to listOf("biohack/IntakeStagingState.kt", "biohack/IntakeStagingModels.kt", "biohack/IntakeCommitExecutor.kt"),
    "GooseJournalCheckIn.kt" to listOf(
        "biohack/JournalCheckIn.kt",
        "biohack/JournalCheckInModels.kt",
        "biohack/JournalConfirmSheet.kt",
        "biohack/JournalCaffeineRead.kt",
        "biohack/JournalCoachRefinement.kt",
    ),
    "GooseJournalDose.kt" to listOf("biohack/JournalDoseFields.kt"),
    "GooseJournalImpactDetailScreen.kt" to listOf("biohack/JournalImpactDetailScreen.kt", "biohack/JournalImpactModels.kt"),
    "GooseJournalImpactInputs.kt" to listOf("biohack/JournalImpactInputs.kt"),
    "GooseLabScreen.kt" to listOf(
        "biohack/ExperimentsScreen.kt",
        "biohack/ExperimentsModels.kt",
        "biohack/ExperimentsProtocol.kt",
        "biohack/ExperimentsDayStack.kt",
        "biohack/ExperimentsLoaders.kt",
    ),
    "GooseNutritionPanel.kt" to listOf("nutrition/NutritionDaySummary.kt"),
    "GoosePkActivityRow.kt" to listOf("biohack/DoseActivityModels.kt"),
    "GoosePkCalendarGrid.kt" to listOf("biohack/SubstancesCalendarScreen.kt"),
    "GoosePkDoseDetailScreen.kt" to listOf("biohack/DoseDetailScreen.kt", "biohack/DoseNightAndHistoryBlocks.kt"),
    "GoosePkDoseSheet.kt" to listOf("biohack/DoseScheduleBuilder.kt", "biohack/DoseCustomAndOverride.kt"),
    "GoosePkLuminanceMath.kt" to listOf("biohack/OnBoardLanesMath.kt"),
    "GoosePkLuminanceStrip.kt" to listOf("designsystem/WaterfallTelemetry.kt"),
    "GoosePkModels.kt" to listOf(
        "biohack/SubstanceModels.kt",
        "biohack/SubstancePicker.kt",
        "biohack/SubstancePresets.kt",
        "biohack/SubstanceDayChartModel.kt",
        "biohack/SubstanceDayScrub.kt",
        "biohack/SubstanceOverlayModel.kt",
        "biohack/SubstanceNotes.kt",
        "biohack/SubstanceFormat.kt",
    ),
    "GoosePkReconstitutionSheet.kt" to listOf("biohack/DoseSupplyAndVial.kt"),
    "GoosePkScreen.kt" to listOf(
        "biohack/SubstancesUiState.kt",
        "biohack/SubstancesScreen.kt",
        "biohack/SubstancesDayScreen.kt",
        "biohack/SubstancesOverlayScreen.kt",
        "biohack/SubstancesLibraryScreen.kt",
    ),
    "GoosePkSurfaceContextPanels.kt" to listOf("biohack/SubstanceSurfaceContext.kt"),
    "GoosePkSurfaceWiring.kt" to listOf("biohack/SubstanceSurfaceWiring.kt"),
    "GoosePkVerticalWaterfall.kt" to listOf("designsystem/WaterfallTelemetry.kt"),
    "GoosePkVerticalWaterfallMath.kt" to listOf("biohack/WaterfallMath.kt", "designsystem/WaterfallModels.kt"),
    "GoosePlateActionCard.kt" to listOf(
        "nutrition/PlatePromptsAndModels.kt",
        "nutrition/PlateActionEditor.kt",
        "nutrition/ConciergeActionReviewSheet.kt",
    ),
    "GooseSubstancesWeek.kt" to listOf("biohack/SubstancesWeekScreen.kt"),
    "IntakeRecovery.kt" to listOf("biohack/IntakeRecovery.kt"),
    "StackDetailScreen.kt" to listOf("biohack/StackDetailScreen.kt"),
)

/** The text of a `ui/goose` source, read from its area files when wave D moved it. [gooseDir] may be `com/noop/ui/goose` or `com/noop/ui`. */
internal fun waveDSource(gooseDir: File, name: String): String {
    val uiDir = if (gooseDir.name == "goose") gooseDir.parentFile else gooseDir
    val bare = name.removePrefix("goose/")
    val moved = WAVE_D_MOVED_SOURCES[bare]
    if (moved != null) {
        return moved.joinToString("\n") { File(uiDir, it).readText(Charsets.UTF_8) }
    }
    if ('/' in name) {
        return File(uiDir, name).readText(Charsets.UTF_8)
    }
    return File(if (gooseDir.name == "goose") gooseDir else File(uiDir, "goose"), name).readText(Charsets.UTF_8)
}
