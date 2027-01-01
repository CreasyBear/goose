package com.noop

/**
 * The application JVM unit tests run on (`src/test/resources/robolectric.properties`, and [TestBleApplication]): the
 * real [NoopApplication] start-up, without a real WorkManager.
 *
 * Gate 1 R3 P0-2 moved WorkManager from `androidx.startup` to on-demand start through
 * [androidx.work.Configuration.Provider]. Robolectric gives every test a fresh application, but WorkManager keeps one
 * process-wide instance: the first test whose start-up scheduled a worker built a real `WorkManagerImpl`, and its
 * greedy scheduler went on running those workers (store reads included) on its own threads under later tests. Three
 * Compose tests that pass on their own then timed out waiting for idle in the full suite. Here a request for WorkManager
 * fails the way an uninitialised one always did, and every scheduler already treats that as "not scheduled".
 * `GoldenFixtureProcessTest` checks the production configuration on a plain [NoopApplication].
 *
 * The core's store state is quiet here for the same reason: see the `init` block.
 */
open class JvmUnitTestNoopApplication : NoopApplication() {
    init {
        // Before this application's start-up: with no core every open fails at once, and the process's store state must
        // not count those failures and turn the shell later tests draw into the unavailable screen (`CoreStoreAvailability`).
        com.noop.core.CoreStoreAvailability.process.quietForTest()
    }

    override val workManagerConfiguration: androidx.work.Configuration
        get() = throw IllegalStateException("WorkManager does not run in JVM unit tests")
}
