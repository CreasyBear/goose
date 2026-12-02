package com.noop.data.mg

import java.io.*
import java.util.zip.CRC32

/** Single writer on Dispatchers.IO. Each complete record is independently replayable after process death. */
internal class ClaspEcgRawJournal(private val file: File) {
    companion object { const val MAX_BYTES = 256 * 1024L }

    data class Frame(val receivedMs: Long, val raw: ByteArray)

    fun append(receivedMs: Long, frame: ByteArray) {
        require(frame.size in 1..65535)
        if (file.length() + frame.size + 16 > MAX_BYTES) throw IOException("R17 journal limit reached")
        FileOutputStream(file, true).use { stream ->
            val out = DataOutputStream(stream)
            val payload = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply { writeLong(receivedMs); write(frame) }
            }.toByteArray()
            out.writeInt(payload.size)
            out.write(payload)
            out.writeInt(CRC32().apply { update(payload) }.value.toInt())
            out.flush()
            stream.fd.sync()
        }
    }

    fun replay(): List<Frame> = RandomAccessFile(file,"r").use { input ->
        if (input.length() > MAX_BYTES) throw IOException("R17 journal exceeds replay limit")
        buildList {
            while (input.length()-input.filePointer >= 4) {
                val size = input.readInt()
                if (size !in 9..65543) throw IOException("Invalid R17 journal record size")
                if (input.length()-input.filePointer < size+4) break
                val payload = ByteArray(size).also(input::readFully)
                if (input.readInt() != CRC32().apply { update(payload) }.value.toInt()) throw IOException("R17 journal checksum mismatch")
                val record = DataInputStream(payload.inputStream())
                add(Frame(record.readLong(),record.readBytes()))
            }
        }
    }
}

/** Shared by the main-looper producer and IO consumer. Retries cannot extend the first Stop deadline. */
internal class CaptureJournalAdmission(private val now: () -> Long) {
    @Volatile private var until = Long.MAX_VALUE
    val accepts get() = now() < until
    fun stop() { until = minOf(until, now() + 5_000L) }
    fun seal() { until = Long.MIN_VALUE }
}
