package com.noop.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * W6.2 P11 — Deterministic SQLite WAL contention model & Tier 1 zero-DDL scope guard.
 *
 * Evidence scope: plain-JVM file-backed sqlite-jdbc WAL contention model (native GRDB/WorkManager
 * concurrency remains PENDING until live Android runtime verification).
 * Uses explicit [CountDownLatch] barriers (ZERO Thread.sleep race assumptions) to prove:
 *  - A held reader transaction causes `PRAGMA wal_checkpoint(TRUNCATE)` to report `busy = 1`
 *    (which must be inspected via result columns rather than assuming moveToFirst == success).
 *  - Releasing the reader allows the subsequent checkpoint to finish with `busy = 0`.
 *  - Zero Tier 2 DDL (`CREATE INDEX`, `DROP INDEX`, `ALTER TABLE`) exists in W6.2 Kotlin core/data seams.
 */
class WalContentionAndScopeGuardTest {

    @Test
    fun walCheckpointBusyIsObservedDeterministicallyUnderHeldReaderAndClearsOnRelease() {
        val dir = Files.createTempDirectory("w62_wal_p11_").toFile()
        val dbFile = File(dir, "wal_contention.sqlite")
        val url = "jdbc:sqlite:${dbFile.absolutePath}"
        val pool = Executors.newSingleThreadExecutor()

        try {
            DriverManager.getConnection(url).use { setup ->
                setup.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode = WAL")
                    st.execute("PRAGMA synchronous = NORMAL")
                    st.execute("CREATE TABLE dailyMetric(deviceId TEXT NOT NULL, day TEXT NOT NULL, recovery REAL, PRIMARY KEY(deviceId, day))")
                    st.execute("INSERT INTO dailyMetric VALUES('my-whoop', '2026-01-01', 72.0)")
                }
            }

            val readerHoldingSnapshot = CountDownLatch(1)
            val releaseReader = CountDownLatch(1)
            val readerErr = AtomicReference<Throwable?>(null)

            val readerFuture = pool.submit {
                try {
                    DriverManager.getConnection(url).use { reader ->
                        reader.autoCommit = false
                        reader.createStatement().use { st ->
                            st.executeQuery("SELECT COUNT(*) FROM dailyMetric").use { rs ->
                                assertTrue(rs.next())
                                assertEquals(1, rs.getInt(1))
                            }
                        }
                        readerHoldingSnapshot.countDown()
                        assertTrue("Reader latch timed out", releaseReader.await(10, TimeUnit.SECONDS))
                        reader.commit()
                    }
                } catch (t: Throwable) {
                    readerErr.set(t)
                    readerHoldingSnapshot.countDown()
                }
            }

            assertTrue(readerHoldingSnapshot.await(10, TimeUnit.SECONDS))

            // Concurrent writer commits new frames into the WAL while reader holds the older snapshot
            DriverManager.getConnection(url).use { writer ->
                writer.createStatement().use { st ->
                    st.execute("PRAGMA busy_timeout = 100")
                    st.execute("INSERT INTO dailyMetric VALUES('my-whoop', '2026-01-02', 81.0)")
                    // Attempt TRUNCATE checkpoint while reader still pins the pre-write WAL frame
                    st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { rs ->
                        assertTrue(rs.next())
                        val busy = rs.getInt(1)
                        val logFrames = rs.getInt(2)
                        val checkpointed = rs.getInt(3)
                        assertEquals(
                            "Checkpoint MUST report busy=1 while an active reader holds an older WAL snapshot (log=$logFrames, ckpt=$checkpointed)",
                            1,
                            busy,
                        )
                    }
                }
            }

            // Release the held reader; next TRUNCATE checkpoint must complete cleanly with busy == 0
            releaseReader.countDown()
            readerFuture.get(10, TimeUnit.SECONDS)
            readerErr.get()?.let { throw it }

            DriverManager.getConnection(url).use { maint ->
                maint.createStatement().use { st ->
                    st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { rs ->
                        assertTrue(rs.next())
                        val busy = rs.getInt(1)
                        assertEquals("Checkpoint must succeed with busy=0 once reader releases", 0, busy)
                    }
                }
            }
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun tier1ZeroDdlGuardInCoreReadCacheAndRepository() {
        val candidates = listOf(
            File("src/main/java/com/noop/core/CoreReadCache.kt"),
            File("src/main/java/com/noop/core/CoreDb.kt"),
            File("src/main/java/com/noop/data/WhoopRepository.kt"),
        )
        val ddlPattern = Regex("""\bCREATE\s+(?:UNIQUE\s+)?INDEX\b|\bDROP\s+INDEX\b|\bALTER\s+TABLE\b""", RegexOption.IGNORE_CASE)
        for (file in candidates) {
            if (!file.isFile) continue
            val content = file.readText()
            assertFalse(
                "Tier 1 violation: forbidden DDL found in ${file.path}",
                ddlPattern.containsMatchIn(content),
            )
        }
    }
}
