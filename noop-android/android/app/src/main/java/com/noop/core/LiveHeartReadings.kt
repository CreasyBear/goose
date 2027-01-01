package com.noop.core

/** What came from the strap in the last two minutes. It only holds: whether a value is still live is asked of the core. */
internal class LiveHeartReadings {
    private val readings = ArrayDeque<LiveReading>()
    private val beats = ArrayDeque<Pair<Long, Int>>()

    /** Keeps [arrival] with [bpm], the heart rate to show for it: the pages smooth it first. */
    @Synchronized fun add(arrival: HeartArrival, bpm: Int?) {
        if (bpm != null) readings.addLast(LiveReading(bpm, arrival.atMs, arrival.worn, arrival.contact))
        for (ms in arrival.rr) beats.addLast(arrival.atMs to ms)
        val from = arrival.atMs - KEPT_MS
        while (readings.isNotEmpty() && readings.first().atMs < from) readings.removeFirst()
        while (beats.isNotEmpty() && beats.first().first < from) beats.removeFirst()
    }

    @Synchronized fun clear() { readings.clear(); beats.clear() }
    @Synchronized fun last(): LiveReading? = readings.lastOrNull()

    /**
     * Blocking, as [CoreLive.read] is. The beats and the HRV are those of the stretch that is running: since the readings
     * last stopped, or the strap came back to the skin. The core gets beats without a word about skin, so those from before
     * are left out here by the stretches it answered. With nothing live there are none.
     */
    fun read(): LiveHeart {
        val (kept, rr) = synchronized(this) { readings.toList() to beats.toList() }
        fun ask(of: List<Pair<Long, Int>>) = CoreLive.read(kept, of.map { (at, ms) -> at / 1000L to ms })
        val heart = ask(rr)
        val since = heart.stretches.lastOrNull()?.firstOrNull()?.atMs
        if (heart.bpm == null || since == null) return heart.copy(hrvMs = null, hrvMissing = null)
        val running = rr.filter { (at, _) -> at >= since }
        return (if (running.size == rr.size) heart else ask(running)).copy(beats = running.map { (_, ms) -> ms })
    }

    private companion object { const val KEPT_MS = 120_000L }
}
