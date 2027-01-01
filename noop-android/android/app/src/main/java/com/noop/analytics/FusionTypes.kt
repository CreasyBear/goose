package com.noop.analytics

/*
 * Fusion value types (v5 — Local Multi-Device Fusion).
 *
 * Value-for-value Kotlin twin of Packages/StrandAnalytics/.../FusionTypes.swift. The plain
 * inputs/outputs for the pure fusion engine in
 * docs/superpowers/specs/2026-06-19-v5-local-multi-device-fusion-design.md. No I/O, no model, no
 * network — the repository feeds these rows it already loads, the engine returns a resolved point.
 * Mirrors the existing DailyMetricSource / SourcedDailyMetric provenance vocabulary, generalised so a
 * future Polar/Garmin/Oura is a table entry, not a type change.
 */

/**
 * Where a fused number came from — a superset of the legacy macOS DailyMetricSource, extended to every
 * source the importers already write. [id] is the canonical source id ("my-whoop" etc.) so a
 * FusionSource round-trips to/from the stored deviceId / source string without a lookup table.
 */
enum class FusionSource(val id: String, val displayName: String) {
    /** Imported WHOOP record (CSV/zip export under the strap's deviceId, e.g. "my-whoop"). */
    WHOOP_IMPORT("my-whoop", "WHOOP"),

    /** NOOP-computed score derived on-device from raw strap streams (the "$deviceId-noop" sibling). */
    NOOP_COMPUTED("my-whoop-noop", "NOOP"),

    /** Apple Health aggregate of a declared-compatible quantity. */
    APPLE_HEALTH("apple-health", "Apple Health"),

    /** Health Connect aggregate (Android's Apple-equivalent body-metric source). */
    HEALTH_CONNECT("health-connect", "Health Connect"),

    /** Mi Band / Xiaomi import — a dedicated wrist band (counts steps directly). */
    XIAOMI_BAND("xiaomi-band", "Mi Band"),

    /** Nutrition CSV import (single-source passthrough — calories/macros). */
    NUTRITION_CSV("nutrition-csv", "Nutrition"),

    /** Locally-cached fallback row with no richer provenance. */
    LOCAL_CACHE("local-cache", "Cached"),
}
