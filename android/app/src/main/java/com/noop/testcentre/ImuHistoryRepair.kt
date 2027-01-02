package com.noop.testcentre

import android.content.Context
import com.noop.ble.GroundTruthImuStatus
import com.noop.protocol.Whoop5RawImu
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.Semaphore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Preserve Test Centre's historical-window repair off the BLE callback. */
internal class ImuHistoryRepair(context: Context, private val scope: CoroutineScope,
    private val status: MutableStateFlow<GroundTruthImuStatus>) {
    private val store by lazy { ImuSessionFileStore(context) }
    private val slots = Semaphore(32)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val writer = Dispatchers.IO.limitedParallelism(1)

    fun packet(device: String, raw: ByteArray, received: Long) {
        if (!Whoop5RawImu.hasShape(raw)) return
        if (!slots.tryAcquire()) {
            status.update { it.copy(note="History repair queue full") }
            return
        }
        scope.launch(writer) {
            try {
                if (store.append(device,raw,received) > 0) status.update {
                    it.copy(packets=it.packets+1,bytes=it.bytes+raw.size,lastPacketAtMs=received,
                        note="Receiving IMU packet type ${raw[8].toInt() and 255}")
                }
            } catch (e: IOException) {
                status.update { it.copy(note="Write failed: ${e.javaClass.simpleName}") }
            } finally { slots.release() }
        }
    }
    fun checkPriority(device: String, onRepair: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            if (store.needsHighThroughput(device)) withContext(Dispatchers.Main) { onRepair() }
        }
    }
}
