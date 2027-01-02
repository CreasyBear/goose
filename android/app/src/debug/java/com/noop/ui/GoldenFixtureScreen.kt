package com.noop.ui

/*
 * Shared wording for the golden-fixture shell ([GoldenFixtureAppHost], Gate 1 P0-2). The fixture's Today door is the
 * product's own Door 1 (`TodayFixtureScreen`) over the file, so this file keeps only what the fixture-only More
 * door prints: no view model, no repository, no Bluetooth, no clock, and every number written by the Swift Core.
 *
 * A number the engines withheld prints [EM_DASH], never `0`, `0 %` or `—` dressed up as a value. That is what makes a
 * screenshot of the fixture shell evidence about the Zero-Fiction law rather than about this file.
 */

/** What an unmeasured number looks like. Never `0`, never blank. */
const val EM_DASH = "—"
