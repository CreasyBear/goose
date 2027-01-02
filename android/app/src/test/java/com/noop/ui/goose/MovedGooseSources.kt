package com.noop.ui.goose

import java.io.File

/** Sources that left `ui/goose` for an area package in wave D: old file name to where its code lives now. */
internal val MOVED_GOOSE_SOURCES: Map<String, List<String>> = mapOf(
    "AcceptedDose.kt" to listOf("biohack/AcceptedDose.kt"),
    "DoseDetailSections.kt" to listOf("biohack/DoseDetailSections.kt"),
    "DoseWriteOwner.kt" to listOf("biohack/DoseWriteOwner.kt"),
    "FoodDayRemoval.kt" to listOf(":food/FoodCaptureSupport.kt", "capture/CaptureTimeAndFoodModels.kt"),
    "FoodEditRecovery.kt" to listOf("nutrition/FoodEditRecovery.kt", ":food/FoodCaptureSupport.kt"),
    "GooseBloodworkModels.kt" to listOf("biohack/BloodworkModels.kt"),
    "GooseBloodworkScreen.kt" to listOf("biohack/MarkerLibraryRoute.kt"),
    "GooseDoseLoggerScreen.kt" to listOf(
        "biohack/DoseLoggerController.kt",
        "biohack/DoseCaptureDeck.kt",
        "capture/GooseCaptureDeck.kt",
        "presenter/CapturePresenter.kt",
        "biohack/DoseCaptureModels.kt",
    ),
    "GooseFoodCaptureSheet.kt" to listOf(":ui/FoodCapturePage.kt", "capture/CaptureTimeAndFoodModels.kt"),
    "GooseFoodDay.kt" to listOf(":ui/FoodDayPage.kt", ":ui/MealDetailPage.kt"),
    "GooseFoodEnergyMajor.kt" to listOf(":ui/FoodEnergyPage.kt", ":ui/DietPlanPage.kt"),
    "GooseFoodEnergyModels.kt" to listOf(":core-bridge/FoodAdapter.kt", ":readmodel/FoodViews.kt"),
    "GooseFoodEnergyScreen.kt" to listOf(
        ":ui/FoodDayPage.kt",
        ":ui/FoodEnergyPage.kt",
        ":ui/MealDetailPage.kt",
        ":ui/MealEditPage.kt",
    ),
    "GooseFoodLoggerScreen.kt" to listOf(
        ":ui/FoodCapturePage.kt",
        "presenter/CapturePresenter.kt",
    ),
    "GooseFoodPlanTab.kt" to listOf(
        ":ui/DietPlanPage.kt",
        ":ui/DietQualityPage.kt",
    ),
    "GooseFoodPlateDock.kt" to listOf(":ui/MealEditPage.kt"),
    "GooseFoodSettingsSheet.kt" to listOf(":ui/FoodSettingsPage.kt"),
    "GooseFoodSubViews.kt" to listOf(":ui/FoodCapturePage.kt", ":ui/QuickNotePage.kt"),
    "GooseFoodWeek.kt" to listOf(":ui/FoodWeekPage.kt"),
    "GooseIntakeCaptureSheet.kt" to listOf("capture/GooseCaptureDeck.kt", "presenter/CapturePresenter.kt"),
    "GooseIntakeStagingState.kt" to listOf("biohack/IntakeStagingState.kt", "biohack/IntakeStagingModels.kt", "biohack/IntakeCommitExecutor.kt"),
    "GooseJournalCheckIn.kt" to listOf(
        ":ui/BehavioursPage.kt",
        ":data/ToolsAndMoreStore.kt",
        "biohack/JournalCoachRefinement.kt",
    ),
    "GooseJournalDose.kt" to listOf("strain/LogActivitySheet.kt"),
    "GooseJournalImpactDetailScreen.kt" to listOf(":ui/BehaviourImpactPage.kt"),
    "GooseJournalImpactInputs.kt" to listOf(":core-bridge/BehavioursAdapter.kt", ":data/ToolsAndMoreStore.kt"),
    "GooseLabScreen.kt" to listOf(
        ":ui/TrialsPage.kt",
        ":data/ToolsAndMoreStore.kt",
        "presenter/ToolsAndMorePresenter.kt",
    ),
    "GooseNutritionPanel.kt" to listOf(":ui/FoodDayPage.kt", ":core-bridge/FoodAdapter.kt"),
    "GoosePkActivityRow.kt" to listOf("biohack/DoseActivityModels.kt"),
    "GoosePkCalendarGrid.kt" to listOf("biohack/SubstancesCalendarScreen.kt"),
    "GoosePkDoseDetailScreen.kt" to listOf("biohack/DoseDetailScreen.kt"),
    "GoosePkDoseSheet.kt" to listOf("biohack/DoseSchedulePane.kt", "biohack/DoseCompoundPanes.kt"),
    "GoosePkLuminanceMath.kt" to listOf("biohack/OnBoardLanesMath.kt"),
    "GoosePkLuminanceStrip.kt" to listOf(
        "designsystem/GooseLiveWaveform.kt",
    ),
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
    "GoosePkReconstitutionSheet.kt" to listOf("biohack/DoseSupplyPane.kt"),
    "GoosePkScreen.kt" to listOf(
        "biohack/SubstancesUiState.kt",
        "biohack/SubstancesScreen.kt",
        "biohack/SubstancesDayScreen.kt",
        "biohack/SubstancesLibraryScreen.kt",
    ),
    "GoosePkSurfaceContextPanels.kt" to listOf("biohack/SubstanceSurfaceContext.kt"),
    "GoosePkSurfaceWiring.kt" to listOf("biohack/SubstanceSurfaceWiring.kt"),
    "GoosePkVerticalWaterfall.kt" to listOf("designsystem/GooseCore14Plot.kt"),
    "GoosePkVerticalWaterfallMath.kt" to listOf("designsystem/GooseCore14Models.kt"),
    "GooseComponents.kt" to listOf("designsystem/GooseCore14Controls.kt", "designsystem/GooseCore14ShellAndSheet.kt"),
    // The shared chart primitive is now the plot engine's entry and needle (GoosePlot draws every Cartesian chart
    // through them), with the chart helpers that stayed.
    "GooseChartPrimitives.kt" to listOf(
        "designsystem/GooseCartesianPlot.kt", "designsystem/GooseCartesianPlotNeedle.kt", "designsystem/GoosePlotMarkLane.kt",
        "designsystem/GooseLiveWaveform.kt",
    ),
    "GooseChartModels.kt" to listOf("designsystem/GooseCore14Models.kt"),
    "GooseTheme.kt" to listOf("designsystem/Tokens.kt", "designsystem/GooseTokenDefinitions.kt"),
    "GoosePlateActionCard.kt" to listOf(
        ":ui/QuickNotePage.kt",
        ":core-bridge/FoodAdapter.kt",
    ),
    "GooseSubstancesWeek.kt" to listOf("biohack/SubstancesScreen.kt"),
    "IntakeRecovery.kt" to listOf("biohack/IntakeRecovery.kt"),
    "StackDetailScreen.kt" to listOf("biohack/StackDetailScreen.kt"),
)

private fun resolveMovedPath(uiDir: File, spec: String): File {
    if (!spec.startsWith(":")) return File(uiDir, spec)
    val androidRoot = generateSequence(uiDir.canonicalFile) { it.parentFile }.first { it.name == "android" }
    return when {
        spec.startsWith(":ui/") -> File(androidRoot, "ui/src/main/kotlin/com/noop/ui/${spec.removePrefix(":ui/")}")
        spec.startsWith(":core-bridge/") -> File(androidRoot, "core-bridge/src/main/kotlin/com/noop/corebridge/${spec.removePrefix(":core-bridge/")}")
        spec.startsWith(":readmodel/") -> File(androidRoot, "readmodel/src/main/kotlin/com/noop/readmodel/${spec.removePrefix(":readmodel/")}")
        spec.startsWith(":data/") -> File(androidRoot, "app/src/main/java/com/noop/data/${spec.removePrefix(":data/")}")
        spec.startsWith(":food/") -> File(androidRoot, "app/src/main/java/com/noop/food/${spec.removePrefix(":food/")}")
        else -> File(uiDir, spec)
    }
}

/** The text of a `ui/goose` source, read from its area files when wave D moved it. [gooseDir] may be `com/noop/ui/goose` or `com/noop/ui`. */
internal fun movedGooseSource(gooseDir: File, name: String): String {
    val uiDir = if (gooseDir.name == "goose") gooseDir.parentFile else gooseDir
    val bare = name.removePrefix("goose/")
    val moved = MOVED_GOOSE_SOURCES[bare]
    if (moved != null) {
        val files = moved.map { resolveMovedPath(uiDir, it) }.toMutableList()
        if (bare == "GoosePkDoseSheet.kt") {
            val android = generateSequence(uiDir.canonicalFile) { it.parentFile }.first { it.name == "android" }
            files += File(android, "ui/src/main/kotlin/com/noop/ui/biohack/ProgramEditorPage.kt")
        }
        return files.joinToString("\n") { it.readText(Charsets.UTF_8) }
    }
    if ('/' in name) {
        return File(uiDir, name).readText(Charsets.UTF_8)
    }
    val gooseChild = File(uiDir, "goose/$bare")
    if (gooseChild.isFile) return gooseChild.readText(Charsets.UTF_8)
    return File(uiDir, name).readText(Charsets.UTF_8)
}
