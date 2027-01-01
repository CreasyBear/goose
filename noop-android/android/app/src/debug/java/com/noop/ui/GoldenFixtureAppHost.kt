package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.data.GoldenSnapshot
import com.noop.ui.biohack.JournalFixtureScreen
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.today.TodayFixtureScreen
import com.noop.ui.trends.TrendsFixtureScreen
import java.util.Locale

/**
 * The product shell a golden-fixture launch mounts (Gate 1 P0-2): the Core-14 four-door dock, `Today | Journal |
 * Trends | More`, the same `GooseBar(BarMode.Dock)` and `GooseDoor`s the live shell uses, switching between four doors
 * that render one [GoldenSnapshot] and nothing else. Today is Door 1 (`TodayFixtureScreen`: masthead, polar dial,
 * Due now, vitals), Journal is Door 2 (`JournalFixtureScreen`: Now and Programs), Trends is Door 3
 * (`TrendsFixtureScreen`: Exposure × Physiology, Aligned Nights, Rollups, Bloodwork), and More is the fixture summary. It is the Android counterpart of iOS mounting `RootTabView` over a
 * fixture: no view model, no repository, no Bluetooth, no scheduler, no clock — every number on it was written by the
 * Swift Core into the file, and a number the engines withheld prints [EM_DASH], never `0`.
 */
const val GOLDEN_FIXTURE_HOST_TAG = "golden_fixture_host"

/** The tag on the body of each door, so a test can tell which door is mounted. */
fun goldenFixtureDoorTag(door: GooseDoor): String = "golden_fixture_door_${door.name.lowercase(Locale.US)}"

/** The More door's rows, in the order the oracle lists Door 4's contents. Nothing else belongs behind it. */
internal val GOLDEN_FIXTURE_MORE_ROWS: List<String> = listOf(
    "Strap",
    "Live HR, ECG and IMU",
    "Data sources",
    ".noopbak backup and restore",
    "Diagnostics",
    "Settings",
)

@Composable
fun GoldenFixtureAppHost(snapshot: GoldenSnapshot, modifier: Modifier = Modifier, initialDoor: GooseDoor = GooseDoor.Today) {
    var door by rememberSaveable(snapshot.fixtureId) { mutableStateOf(initialDoor) }
    val doors = GooseDoor.entries.map { BarMode.Door(BarMode.Destination.valueOf(it.name), Action(it.name, it.label)) }
    GooseSurface(tier = Tier.Void, wash = Wash.None, cornerMark = false, modifier = modifier.testTag(GOLDEN_FIXTURE_HOST_TAG)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().testTag(goldenFixtureDoorTag(door))) {
                when (door) {
                    // Doors 1-3 are the product screens themselves over the file; More is the fixture's own summary.
                    GooseDoor.Today -> TodayFixtureScreen(snapshot)
                    GooseDoor.Journal -> JournalFixtureScreen(snapshot)
                    GooseDoor.Trends -> TrendsFixtureScreen(snapshot)
                    GooseDoor.More -> GoldenFixtureMoreDoor(snapshot)
                }
            }
            GooseBar(
                mode = BarMode.Dock(doors, door.name),
                title = null,
                leading = {},
                trailing = {},
                modifier = Modifier.padding(vertical = GooseSpacing.S8),
            ) { event ->
                val command = event.command
                if (command is Event.Command.Select) GooseDoor.entries.firstOrNull { it.name == command.optionId }?.let { door = it }
            }
        }
    }
}

/** A scrolling door page with its title; the doors below differ only in what they read out of the snapshot. */
@Composable
private fun GoldenFixtureDoorPage(title: String, subtitle: String, content: @Composable () -> Unit) {
    val colors = GooseTheme.colors
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = GooseSpacing.Section),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            CoreText(title, size = 22, color = colors.contentPrimary)
            CoreText(subtitle, size = 13, color = colors.contentSecondary)
        }
        content()
    }
}

@Composable
private fun GoldenFixtureHeading(title: String) {
    CoreText(title, size = 15, color = GooseTheme.colors.contentPrimary,
        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8))
}

@Composable
private fun GoldenFixtureLine(title: String, subtitle: String?, value: String) {
    GooseRow(
        model = RowSpec(mode = RowSpec.Mode.Compact, title = title, subtitle = subtitle, accessory = RowSpec.Accessory.Value(value)),
        leading = {},
        trailing = {},
        send = {},
    )
}

/** More holds the six things Door 4 may hold. In a fixture process each is inert: there is no strap and no store. */
@Composable
private fun GoldenFixtureMoreDoor(snapshot: GoldenSnapshot) {
    GoldenFixtureDoorPage("More", "Fixture ${snapshot.fixtureId}") {
        for (row in GOLDEN_FIXTURE_MORE_ROWS) GoldenFixtureLine(row, "Fixture boot · no hardware, no store", EM_DASH)
        GoldenFixtureHeading("Snapshot")
        GoldenFixtureLine("Biological day", snapshot.timeZoneId, snapshot.biologicalDay)
        GoldenFixtureLine("Calibration", snapshot.calibration.progressDescriptor,
            "${snapshot.calibration.currentNights}/${snapshot.calibration.requiredNights}")
        GoldenFixtureLine("Captured", snapshot.timeZoneId, snapshot.capturedAtUtcIso)
        GoldenFixtureLine("Schema", null, snapshot.schemaVersion.toString())
    }
}
