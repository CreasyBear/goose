package com.noop.data.mg

import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32

/** Single writer on Dispatchers.IO. Each complete record is independently replayable after process death. */
internal class ClaspEcgRawJournal(private val file: File) {
    companion object {
        const val MAX_BYTES = 256 * 1024L
        const val OVERHEAD = 16 // length, receipt time and CRC
    }

    data class Frame(val receivedMs: Long, val raw: ByteArray)

    fun append(receivedMs: Long, frame: ByteArray) {
        appendAt(file.length(), Frame(receivedMs, frame))
    }

    /** Retry the same record after a short write or an uncertain sync. Never create a purged file. */
    fun appendAt(offset: Long, frame: Frame) {
        val size = frame.raw.size + OVERHEAD
        if (frame.raw.size !in 1..65535 || offset !in 0..(MAX_BYTES - size))
            throw IOException("R17 journal limit reached")
        val record = ByteBuffer.allocate(size)
        record.putInt(size - 8).putLong(frame.receivedMs).put(frame.raw)
        record.putInt(CRC32().apply { update(record.array(), 4, size - 8) }.value.toInt())
        FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
            val existing = channel.size() - offset
            if (existing !in 0L..size.toLong()) throw IOException("Unexpected ECG journal length")
            channel.position(offset)
            if (existing > 0) {
                val tail = ByteBuffer.allocate(existing.toInt())
                while (tail.hasRemaining()) if (channel.read(tail) <= 0) throw EOFException()
                if (!tail.array().contentEquals(record.array().copyOf(existing.toInt())))
                    throw IOException("Unexpected ECG journal tail")
            }
            record.position(existing.toInt())
            while (record.hasRemaining()) if (channel.write(record) <= 0) throw IOException("ECG write stalled")
            channel.force(true)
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

/** Ingress only. Retries cannot extend the first Stop deadline. */
internal class CaptureJournalAdmission(private val now: () -> Long) {
    @Volatile private var until = Long.MAX_VALUE
    val accepts get() = now() < until
    fun stop() { until = minOf(until, now() + 5_000L) }
    fun seal() { until = Long.MIN_VALUE }
}
