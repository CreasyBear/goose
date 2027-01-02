package com.noop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fork (DX23876), Android without Room: the classic backup screens go through the core (`CoreBackup`), and these are
 * the sentences they show for the core's result codes. The archive checks themselves are the Swift `BackupArchive`'s
 * and are tested there (`BackupArchiveTests`).
 */
class DataBackupFacadeTest {
    @Test
    fun theRestoreCeilingIsTheCoresFiveGibibytes() {
        assertEquals(5L * 1024 * 1024 * 1024, DataBackup.MAX_BACKUP_SQLITE_BYTES)
    }

    @Test
    fun aRoomBackupIsNoLongerForeignButOtherFilesStillAre() {
        // The core converts a Room backup, so "foreignBackup" now only reaches here for another app's database.
        assertTrue(DataBackup.importFailure("foreignBackup").startsWith("That file is not a NOOP backup"))
        assertTrue(DataBackup.importFailure("damaged").startsWith("This backup file is damaged"))
        assertEquals("The backup archive doesn't contain a database file.", DataBackup.importFailure("noDatabaseEntry"))
    }

    @Test
    fun aFailedExportPrintsASentenceAndNeverWhatThePhoneSaid() {
        for (code in listOf("write:database disk image is malformed (code 11)", "unverified", "inputMigration", "{\"error\":1}")) {
            assertEquals(code, com.noop.core.CoreBackup.EXPORT_FAILURE, DataBackup.exportFailure(code))
        }
        val own = "Food changed during export. Try again."
        assertEquals(own, DataBackup.exportFailure(own))
        assertTrue(DataBackup.exportFailure("integrity:row 7 missing from index").contains("failed its integrity check"))
    }
}
