package com.noop.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug builds only: arms a one-shot fault for the next backup restore, for the gate's device check of the rollback that
 * follows the core's real swap. The core restores the archive (its file is really replaced), then the app is told the copy
 * failed (`failed:copyFailedKept`), so it rolls both stores back and the restart surface says the previous data was put back.
 *
 * Arm it, then restore a good backup from Settings:
 * `adb shell am broadcast -n io.github.creasybear.goose.debug/com.noop.core.RestoreFaultReceiver -a com.noop.debug.FAIL_NEXT_RESTORE_AFTER_SWAP`
 * The logcat tag `RestoreFault` says when it is armed and when it fired, each with the pid: the two must match. Launch the
 * app first (a force-stopped package gets no broadcast) and do not force-stop it between arming and the restore: the fault
 * lives only in that process. Only adb can send it (the receiver requires DUMP). An answer that is not `imported` (the core
 * refused the archive) passes through unchanged and disarms it.
 */
class RestoreFaultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        CoreBackup.afterCoreRestoreForTest = { answer ->
            CoreBackup.afterCoreRestoreForTest = null
            if (answer == "imported") {
                Log.w(TAG, "fired pid=${android.os.Process.myPid()}: the core swapped its store; the app is told the copy failed")
                "failed:copyFailedKept"
            } else {
                Log.w(TAG, "passed pid=${android.os.Process.myPid()}: the core answered $answer before any swap; disarmed")
                answer
            }
        }
        Log.w(TAG, "armed pid=${android.os.Process.myPid()}: for the next restore")
    }

    private companion object {
        const val ACTION = "com.noop.debug.FAIL_NEXT_RESTORE_AFTER_SWAP"
        const val TAG = "RestoreFault"
    }
}
