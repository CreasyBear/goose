package com.noop.ble

import com.noop.prefs.NoopPrefs
import org.junit.rules.ExternalResource

/** Ensures [NoopPrefs.historyAckOffered] is open for a test and restores its prior value afterwards. */
class HistoryAckOffered : ExternalResource() {
    private var was = true
    override fun before() {
        was = NoopPrefs.historyAckOffered
        NoopPrefs.historyAckOffered = true
    }
    override fun after() { NoopPrefs.historyAckOffered = was }
}
