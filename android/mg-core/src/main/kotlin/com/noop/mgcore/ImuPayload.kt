package com.noop.mgcore

import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater

data class ImuRecord(val ts: Long, val receivedAtMs: Long, val columns: ShortArray)

/** No prefix of a payload can be trusted once its file header fails. */
class ImuHeaderCorrupt : IOException("IMU payload header is unreadable")

/** NOOPIMU2: big-endian headers, zlib blocks, six column-major signed little-endian axes. */
class ImuPayload(file: File) : Closeable {
    private val stream = FileOutputStream(file, true)
    private val output = DataOutputStream(stream)
    private var sinceSync = 0

    fun append(second: Long, receivedMs: Long, columns: ShortArray) {
        writeRecords(output,listOf(ImuRecord(second,receivedMs,columns)))
        if (++sinceSync >= 5) { stream.fd.sync(); sinceSync = 0 }
    }

    override fun close() { stream.use { it.fd.sync() } }

    companion object {
        private val magic = "NOOPIMU2".toByteArray(Charsets.US_ASCII)
        fun create(file: File, second: Long) {
            FileOutputStream(file).use { stream ->
                header(DataOutputStream(stream), Math.floorDiv(second,1800L)*1800L)
                stream.fd.sync()
            }
        }

        private fun header(out: DataOutput, bucket: Long) {
            out.write(magic); out.writeLong(bucket); out.writeInt(100); out.writeInt(6)
        }

        private fun readHeader(input: DataInput) {
            require(ByteArray(8).also(input::readFully).contentEquals(magic))
            input.readLong()
            require(input.readInt() == 100 && input.readInt() == 6)
        }

        private fun writeRecords(out: DataOutput, records: List<ImuRecord>) {
            require(records.size in 1..30)
            val raw = ByteBuffer.allocate(1220*records.size)
            for (row in records) {
                require(row.columns.size == 600)
                raw.putLong(row.ts).putLong(row.receivedAtMs).putInt(1200)
                raw.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(row.columns)
                raw.position(raw.position()+1200)
            }
            val compressed = ByteArrayOutputStream()
            DeflaterOutputStream(compressed).use { it.write(raw.array()) }
            out.writeInt(records.size); out.writeInt(raw.capacity()); out.writeInt(compressed.size())
            out.write(compressed.toByteArray())
        }

        fun encode(bucket: Long, records: List<ImuRecord>): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                header(out,bucket)
                for (block in records.chunked(30)) writeRecords(out,block)
            }
            return bytes.toByteArray()
        }

        fun appendBlock(file: File, bucket: Long, rows: List<ImuRecord>) {
            val newFile = !file.exists()
            FileOutputStream(file,true).use { stream ->
                val out = DataOutputStream(stream)
                if (newFile) header(out,bucket)
                writeRecords(out,rows)
                stream.fd.sync()
            }
        }

        private fun readBlock(input: DataInput): ByteBuffer {
            val count = input.readInt()
            val size = input.readInt()
            val length = input.readInt()
            require(count in 1..30 && size == count * 1220 && length in 1..(size+128))
            val compressed = ByteArray(length).also(input::readFully)
            val inflater = Inflater()
            val raw = ByteArray(size+1)
            try {
                inflater.setInput(compressed)
                require(inflater.inflate(raw) == size && inflater.finished() && inflater.remaining == 0)
            } finally { inflater.end() }
            val block = ByteBuffer.wrap(raw,0,size)
            repeat(count) { require(block.getInt(it*1220+16) == 1200) }
            return block
        }

        /** When the phone got the first record. Null when there is none that can be read. */
        fun firstReceivedMs(file: File): Long? = try {
            DataInputStream(file.inputStream().buffered()).use { readHeader(it); readBlock(it).getLong(8) }
        } catch (_: IOException) { null }
        catch (_: java.util.zip.DataFormatException) { null }
        catch (_: IllegalArgumentException) { null }

        /** Legacy unsealed Test Centre segments expose intact blocks before a torn tail. */
        fun legacyRecords(file: File): List<ImuRecord> {
            if (!file.isFile) return emptyList()
            val rows = mutableListOf<ImuRecord>()
            DataInputStream(file.inputStream().buffered()).use { input ->
                try {
                    readHeader(input)
                    while (true) {
                        val block = readBlock(input)
                        while (block.hasRemaining()) {
                            val second = block.long
                            val received = block.long
                            block.int
                            val columns = ShortArray(600)
                            block.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(columns)
                            block.position(block.position()+1200)
                            rows.add(ImuRecord(second,received,columns))
                        }
                    }
                } catch (_: EOFException) { return rows }
                catch (_: java.util.zip.DataFormatException) { return rows }
                catch (_: IllegalArgumentException) { return rows }
            }
        }

        /**
         * Counts intact frames. With [recoverTail] an OPEN payload is cut back to its last verified block:
         * a short, malformed or uninflatable block there is what an interrupted writer leaves after its
         * last sync. Bytes cut for a reason other than plain truncation are first kept beside the payload.
         */
        fun scan(file: File, recoverTail: Boolean): Int =
            RandomAccessFile(file, if (recoverTail) "rw" else "r").use { input ->
                try { readHeader(input) }
                catch (e: EOFException) { throw ImuHeaderCorrupt() }
                catch (e: IllegalArgumentException) { throw ImuHeaderCorrupt() }
                var frames = 0
                while (input.filePointer < input.length()) {
                    val start = input.filePointer
                    try {
                        frames += readBlock(input).remaining()/1220
                    } catch (e: Exception) {
                        val malformed = e is IllegalArgumentException || e is java.util.zip.DataFormatException
                        if (!recoverTail || !(malformed || e is EOFException)) throw e
                        if (malformed) keepTail(file, input, start)
                        input.setLength(start); input.fd.sync()
                        break
                    }
                }
                frames
            }

        private fun keepTail(file: File, input: RandomAccessFile, start: Long) {
            FileOutputStream(File(file.path + ".tail")).use { out ->
                input.seek(start)
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    out.write(buffer, 0, n)
                }
                out.fd.sync()
            }
        }

        fun sha256(file: File): String = file.inputStream().use(::sha256)
        fun sha256(input: InputStream): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                md.update(buffer, 0, n)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
