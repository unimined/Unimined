package xyz.wagyourtail.unimined.api.util

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Minimal zip writer with per-entry deflate-level control — the
 * capability `java.util.zip.ZipOutputStream` structurally lacks (its
 * deflater is constructor-fixed at the default level).
 *
 * Scope is deliberately narrow: buffered entries only (content bytes
 * are always in memory), no zip64, no encryption, no extra fields —
 * mod artifacts are megabytes at most and the merge machinery already
 * writes fixed timestamps for reproducibility. Entry names are written
 * UTF-8 with the EFS flag set.
 *
 * Output is plain spec-compliant zip: `java.util.zip.ZipFile` reads it,
 * and loader nested-filesystem code sees exactly the entry layout the
 * compression cascade asked for.
 */
class DeflateZipWriter private constructor(
    private val out: OutputStream
) : AutoCloseable {

    private data class CentralRecord(
        val name: ByteArray,
        val method: Int,
        val crc: Long,
        val compressedSize: Long,
        val size: Long,
        val localOffset: Long
    )

    private val records = mutableListOf<CentralRecord>()
    private var offset = 0L
    private var closed = false

    /** Write one entry. [method] is STORED or DEFLATED; [level] is the
     *  deflate level for DEFLATED entries (ignored for STORED). */
    fun writeEntry(path: String, data: ByteArray, method: Int, level: Int) {
        check(!closed) { "zip writer already closed" }
        val localOffset = offset
        val nameBytes = path.toByteArray(Charsets.UTF_8)
        val crc = CRC32().also { it.update(data) }.value
        val payload: ByteArray
        if (method == DEFLATED) {
            val deflater = Deflater(level, true)
            try {
                deflater.setInput(data)
                deflater.finish()
                val buffer = java.io.ByteArrayOutputStream(data.size / 2 + 64)
                val chunk = ByteArray(8192)
                while (!deflater.finished()) {
                    val count = deflater.deflate(chunk)
                    buffer.write(chunk, 0, count)
                }
                payload = buffer.toByteArray()
            } finally {
                deflater.end()
            }
        } else {
            payload = data
        }

        writeInt(LOCAL_HEADER_SIG)
        writeShort(VERSION_NEEDED)
        writeShort(EFS_FLAG)
        writeShort(method)
        writeShort(DOS_TIME)
        writeShort(DOS_DATE)
        writeInt(crc)
        writeInt(payload.size.toLong())
        writeInt(data.size.toLong())
        writeShort(nameBytes.size)
        writeShort(0) // extra length
        writeBytes(nameBytes)
        writeBytes(payload)

        records += CentralRecord(
            nameBytes, method, crc,
            payload.size.toLong(), data.size.toLong(), localOffset
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        val cdStart = offset
        for (record in records) {
            writeInt(CENTRAL_SIG)
            writeShort(VERSION_MADE_BY)
            writeShort(VERSION_NEEDED)
            writeShort(EFS_FLAG)
            writeShort(record.method)
            writeShort(DOS_TIME)
            writeShort(DOS_DATE)
            writeInt(record.crc)
            writeInt(record.compressedSize)
            writeInt(record.size)
            writeShort(record.name.size)
            writeShort(0) // extra
            writeShort(0) // comment
            writeShort(0) // disk number
            writeShort(0) // internal attrs
            writeInt(0) // external attrs
            writeInt(record.localOffset)
            writeBytes(record.name)
        }
        val cdSize = offset - cdStart
        writeInt(EOCD_SIG)
        writeShort(0) // disk
        writeShort(0) // cd disk
        writeShort(records.size)
        writeShort(records.size)
        writeInt(cdSize)
        writeInt(cdStart.toLong())
        writeShort(0) // comment length
        out.flush()
        out.close()
    }

    private fun writeBytes(bytes: ByteArray) {
        out.write(bytes)
        offset += bytes.size
    }

    private fun writeInt(value: Long) {
        out.write((value and 0xff).toInt())
        out.write(((value shr 8) and 0xff).toInt())
        out.write(((value shr 16) and 0xff).toInt())
        out.write(((value shr 24) and 0xff).toInt())
        offset += 4
    }

    private fun writeShort(value: Int) {
        out.write(value and 0xff)
        out.write((value shr 8) and 0xff)
        offset += 2
    }

    companion object {
        const val STORED = 0
        const val DEFLATED = 8

        private const val LOCAL_HEADER_SIG = 0x04034b50L
        private const val CENTRAL_SIG = 0x02014b50L
        private const val EOCD_SIG = 0x06054b50L
        private const val VERSION_NEEDED = 20
        private const val VERSION_MADE_BY = 20
        private const val EFS_FLAG = 0x800 // UTF-8 entry names

        /** 1980-01-01 00:00 in DOS time/date fields — deterministic output,
         *  matching the merge task's pre-existing fixed zip time. */
        private const val DOS_TIME = 0
        private const val DOS_DATE = (1 shl 5) or 1 // month 1, day 1, year 1980

        fun open(file: File): DeflateZipWriter {
            file.parentFile?.mkdirs()
            if (file.exists()) file.delete()
            return DeflateZipWriter(BufferedOutputStream(FileOutputStream(file)))
        }
    }

}
