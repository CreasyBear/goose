package com.noop.analytics

/**
 * How a day's steps, energy and strain were once cut. Nothing reads it any more: a day is from 04:00 to 04:00, and the core says so
 * (`GooseDay`). The passes still send it, and a backup still carries it.
 */
enum class DayCycleMode(val persistedValue: String) {
    SLEEP_ONSET("sleep_onset"),
    MIDNIGHT("midnight");

    companion object {
        fun fromPersisted(value: String?): DayCycleMode = entries.firstOrNull {
            it.persistedValue == value
        } ?: SLEEP_ONSET
    }
}
