package com.noop.location

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * One accepted GPS fix of a recorded workout: position, the fix's own time and, when the phone has a
 * barometer, its height. The twin of iOS `WorkoutRoutePoint`. The stored polyline on the workout row keeps
 * only latitude and longitude; these points are what lets an export or Health Connect carry real pace and
 * height instead of times spread evenly across the session.
 */
data class RoutePoint(
    val lat: Double,
    val lon: Double,
    val tMs: Long,
    val altitudeM: Double? = null,
    /** The first fix after a pause: the stretch from the previous fix to this one was not active time. */
    val resumed: Boolean = false,
)

/**
 * The measured points of each recorded route, one small file per workout under `filesDir/route-points`,
 * keyed like iOS `RouteStore` by the row's natural key (start second and sport). A side store rather than a
 * column: the points are written once when a workout ends and only read by an export or a Health Connect
 * write, never by a list or a chart. A missing file is an older workout or one without GPS, and readers fall
 * back to the polyline.
 */
object RoutePointStore {

    private const val DIR = "route-points"

    fun save(context: Context, startTs: Long, sport: String, points: List<RoutePoint>) {
        if (points.size < 2) return
        runCatching {
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            File(dir, fileName(startTs, sport)).writeText(encode(points))
        }
    }

    /** The directory every route file lives in. */
    fun dir(context: Context): File = File(context.filesDir, DIR)

    fun load(context: Context, startTs: Long, sport: String): List<RoutePoint>? = runCatching {
        val file = File(File(context.filesDir, DIR), fileName(startTs, sport))
        if (file.exists()) decode(file.readText()).takeIf { it.size >= 2 } else null
    }.getOrNull()

    /**
     * Follows an edit of a recorded workout: the route keyed by the old start and sport moves to the new key, so the
     * edited workout keeps its timed route (splits, Health Connect export) instead of reading as an untimed import.
     * [com.noop.data.WhoopRepository.saveManualWorkout] calls it for every edit, in [dir]. The move is atomic and
     * replaces a file already at the new key: that key now names this edited row, so a file there is a stale leftover.
     * No route at the old key, or an unchanged key, is a no-op. True when a route moved.
     */
    fun moveIn(dir: File, fromStartTs: Long, fromSport: String, toStartTs: Long, toSport: String): Boolean {
        val from = File(dir, fileName(fromStartTs, fromSport))
        val to = File(dir, fileName(toStartTs, toSport))
        if (from == to || !from.isFile) return false
        return runCatching {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.isSuccess
    }

    /** The file for one workout. The sport is reduced to letters and digits so any name is a safe path. */
    fun fileName(startTs: Long, sport: String): String =
        "$startTs-${sport.filter { it.isLetterOrDigit() }.lowercase()}.csv"

    /** One line per point: `tMs,lat,lon,altitude` with an empty altitude when none was measured, plus a fifth
     *  `r` column on the first fix after a pause, so splits can leave the paused stretch out. */
    fun encode(points: List<RoutePoint>): String = buildString {
        for (p in points) {
            append(p.tMs).append(',').append(p.lat).append(',').append(p.lon).append(',')
            p.altitudeM?.let { append(it) }
            if (p.resumed) append(",r")
            append('\n')
        }
    }

    /** The inverse of [encode]. A malformed line is skipped rather than failing the whole route. */
    fun decode(text: String): List<RoutePoint> = text.lineSequence().mapNotNull { line ->
        val parts = line.split(',')
        if (parts.size != 4 && parts.size != 5) return@mapNotNull null
        val tMs = parts[0].toLongOrNull() ?: return@mapNotNull null
        val lat = parts[1].toDoubleOrNull() ?: return@mapNotNull null
        val lon = parts[2].toDoubleOrNull() ?: return@mapNotNull null
        RoutePoint(lat, lon, tMs, parts[3].toDoubleOrNull(), resumed = parts.getOrNull(4) == "r")
    }.toList()
}
