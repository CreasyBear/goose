package com.noop.domain

/**
 * How a custom background image is scaled to the screen. [storageValue] is byte-identical to the
 * iOS `BackgroundFillMode` rawValue so the pref reads the same on both platforms.
 */
enum class BackgroundFillMode(val storageValue: String) {
    FILL("fill"),
    FIT("fit"),
    STRETCH("stretch"),
    TILE("tile");

    companion object {
        /** Tolerant parse — an unknown/legacy rawValue falls back to [FILL] (the default). */
        fun fromStorage(raw: String?): BackgroundFillMode =
            entries.firstOrNull { it.storageValue == raw } ?: FILL
    }
}
