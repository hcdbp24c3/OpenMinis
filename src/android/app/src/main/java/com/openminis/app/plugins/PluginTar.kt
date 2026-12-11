package com.openminis.app.plugins

import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * [T-coding-m15-plugins] Unpacks a `.tgz` (gzip + tar), which is how npm
 * packages are shipped. A small reader written for this app: classic and
 * `ustar` headers, the `ustar` name prefix, pax (`x`) path/size records and
 * GNU long names (`L`).
 *
 * Same rules as [PluginArchive.extractZip]: it only ever WRITES regular
 * files; every name is checked before a byte is written; sizes are counted
 * as they are read; the same limits apply. Unlike a zip read through
 * java.util.zip, a tar says what kind each entry is, so links, devices and
 * pipes are refused outright — no link is ever created.
 *
 * Pure JVM: no Android types.
 */
object PluginTar {
    private const val BLOCK = 512
    private const val MAX_META_BYTES = 1024 * 1024

    /** Everything read from the stream, used or skipped: a gzip bomb stops here. */
    const val MAX_STREAM_BYTES = 4L * PluginArchive.MAX_TOTAL_BYTES

    /** Unpack a gzip-compressed tar from [input] into the empty folder [dest]. */
    fun extractTarGz(input: InputStream, dest: File): PluginArchive.Summary {
        val gzip = try {
            GZIPInputStream(input, 16 * 1024)
        } catch (_: Exception) {
            throw PluginException("The download is not a gzip-compressed package (.tgz).")
        }
        return try {
            extractTar(gzip, dest)
        } catch (e: PluginException) {
            throw e
        } catch (_: EOFException) {
            throw PluginException("The package archive is cut short.")
        } catch (_: java.util.zip.ZipException) {
            throw PluginException("The package archive is damaged.")
        }
    }

    private fun shown(path: String): String = PluginRules.cleanLine(path, 80)

    /** Counts what was consumed so far and stops at [MAX_STREAM_BYTES]. */
    private class Counter {
        var consumed = 0L
        fun add(n: Int) {
            consumed += n
            if (consumed > MAX_STREAM_BYTES) throw PluginException("The package archive is too big.")
        }
    }

    /** Fill [buffer] completely. False when the stream ended before the first byte; an [EOFException] mid-way. */
    private fun readBlock(input: InputStream, buffer: ByteArray, counter: Counter): Boolean {
        var off = 0
        while (off < buffer.size) {
            val n = input.read(buffer, off, buffer.size - off)
            if (n < 0) {
                if (off == 0) return false
                throw EOFException()
            }
            off += n
            counter.add(n)
        }
        return true
    }

    private fun skipFully(input: InputStream, count: Long, scratch: ByteArray, counter: Counter) {
        var left = count
        while (left > 0) {
            val n = input.read(scratch, 0, if (left < scratch.size) left.toInt() else scratch.size)
            if (n < 0) throw EOFException()
            left -= n
            counter.add(n)
        }
    }

    private fun readBytes(input: InputStream, count: Int, counter: Counter): ByteArray {
        val out = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(out, off, count - off)
            if (n < 0) throw EOFException()
            off += n
            counter.add(n)
        }
        return out
    }

    private fun padding(size: Long): Long = (BLOCK - (size % BLOCK)) % BLOCK

    /** The text of a header field: up to the first NUL. */
    private fun field(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && header[end].toInt() != 0) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    /** A number field: octal text, or (first bit set) a big-endian binary number. -1 when unreadable. */
    private fun number(header: ByteArray, offset: Int, length: Int): Long {
        if ((header[offset].toInt() and 0x80) != 0) {
            var value = 0L
            for (i in 1 until length) {
                if (value > (Long.MAX_VALUE shr 8)) return -1
                value = (value shl 8) or (header[offset + i].toInt() and 0xff).toLong()
            }
            return value
        }
        var value = 0L
        var seen = false
        for (i in offset until offset + length) {
            val b = header[i].toInt()
            if (b == 0 || b == ' '.code) {
                if (seen) break else continue
            }
            if (b < '0'.code || b > '7'.code) return -1
            if (value > (Long.MAX_VALUE shr 3)) return -1
            value = (value shl 3) or (b - '0'.code).toLong()
            seen = true
        }
        return value
    }

    private fun isZeroBlock(header: ByteArray): Boolean {
        for (b in header) if (b.toInt() != 0) return false
        return true
    }

    /** The header's own checksum: all bytes summed, with the checksum field read as spaces. */
    private fun checksumOk(header: ByteArray): Boolean {
        val stored = number(header, 148, 8)
        if (stored < 0) return false
        var unsigned = 0L
        var signed = 0L
        for (i in 0 until BLOCK) {
            val b = if (i in 148..155) ' '.code else header[i].toInt()
            unsigned += (b and 0xff)
            signed += b
        }
        return stored == unsigned || stored == signed
    }

    /** `path` and `size` from a pax extended header (`<len> <key>=<value>\n` records). */
    private fun paxRecords(data: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        var pos = 0
        while (pos < data.size) {
            var sp = pos
            while (sp < data.size && data[sp].toInt() != ' '.code) sp++
            if (sp >= data.size || sp == pos || sp - pos > 9) break
            val length = String(data, pos, sp - pos, Charsets.US_ASCII).toIntOrNull() ?: break
            if (length <= sp - pos + 1 || pos + length > data.size) break
            val record = String(data, sp + 1, length - (sp - pos + 1), Charsets.UTF_8).trimEnd('\n')
            val eq = record.indexOf('=')
            if (eq > 0) out[record.substring(0, eq)] = record.substring(eq + 1)
            pos += length
        }
        return out
    }

    /**
     * Unpack an (uncompressed) tar from [input] into the empty folder [dest].
     * Throws [PluginException] on an unsafe entry or a limit; the caller
     * deletes [dest] then.
     */
    fun extractTar(input: InputStream, dest: File): PluginArchive.Summary {
        if (!dest.isDirectory && !dest.mkdirs()) throw PluginException("Could not create a folder to unpack into.")
        val counter = Counter()
        val header = ByteArray(BLOCK)
        val buffer = ByteArray(16 * 1024)
        var entries = 0
        var files = 0
        var skipped = 0
        var total = 0L
        var longName: String? = null
        var paxPath: String? = null
        var paxSize: Long? = null

        while (true) {
            if (!readBlock(input, header, counter)) break
            if (isZeroBlock(header)) break
            if (!checksumOk(header)) {
                throw PluginException(if (entries == 0) "The download is not a package archive (.tgz)." else "The package archive is damaged.")
            }
            entries++
            if (entries > PluginArchive.MAX_ENTRIES) throw PluginException("The archive has more than ${PluginArchive.MAX_ENTRIES} entries.")
            val type = header[156].toInt().toChar()
            var size = number(header, 124, 12)
            if (size < 0) throw PluginException("The package archive is damaged.")

            // Entries that only describe the next one.
            if (type == 'x' || type == 'L' || type == 'K' || type == 'g') {
                if (size > MAX_META_BYTES) throw PluginException("The package archive has an oversized header.")
                val data = readBytes(input, size.toInt(), counter)
                skipFully(input, padding(size), buffer, counter)
                if (type == 'x') {
                    val records = paxRecords(data)
                    val p = records["path"]
                    if (p != null) paxPath = p
                    val s = records["size"]
                    if (s != null) paxSize = s.toLongOrNull() ?: throw PluginException("The package archive is damaged.")
                    if (records.containsKey("linkpath")) throw PluginException("Refused the package: it contains a link.")
                } else if (type == 'L') {
                    var end = data.size
                    while (end > 0 && data[end - 1].toInt() == 0) end--
                    longName = String(data, 0, end, Charsets.UTF_8)
                }
                continue
            }

            var name = field(header, 0, 100)
            val magic = String(header, 257, 6, Charsets.ISO_8859_1)
            if (magic == "ustar\u0000") {
                val prefix = field(header, 345, 155)
                if (prefix.isNotEmpty()) name = "$prefix/$name"
            }
            val overrideName = paxPath ?: longName
            if (overrideName != null) name = overrideName
            val overrideSize = paxSize
            if (overrideSize != null) size = overrideSize
            longName = null
            paxPath = null
            paxSize = null
            if (size < 0) throw PluginException("The package archive is damaged.")

            while (name.startsWith("./")) name = name.substring(2)
            val isDirectory = type == '5' || ((type == '0' || type == '\u0000') && name.endsWith("/"))
            if (name.isEmpty() || name == ".") {
                // The archive's own top folder ("./").
                skipFully(input, size + padding(size), buffer, counter)
                continue
            }
            when (type) {
                '0', '\u0000', '7', '5' -> Unit
                '1', '2' -> throw PluginException("Refused the package: \"${shown(name)}\" is a link.")
                '3', '4', '6' -> throw PluginException("Refused the package: \"${shown(name)}\" is a device or a pipe.")
                else -> throw PluginException("Refused the package: \"${shown(name)}\" is an entry of an unsupported kind.")
            }
            val error = PluginArchive.entryPathError(name)
            if (error != null) throw PluginException("Refused the package: entry \"${shown(name)}\" has an unsafe path ($error).")
            if (PluginArchive.isSkipped(name)) {
                skipped++
                skipFully(input, size + padding(size), buffer, counter)
                continue
            }
            val target = PluginArchive.resolveInside(dest, name.trimEnd('/'))
            if (isDirectory) {
                target.mkdirs()
                skipFully(input, size + padding(size), buffer, counter)
                continue
            }
            files++
            if (files > PluginArchive.MAX_FILES) throw PluginException("The archive has more than ${PluginArchive.MAX_FILES} files.")
            if (size > PluginArchive.MAX_FILE_BYTES) {
                throw PluginException("\"${shown(name)}\" is larger than ${PluginArchive.MAX_FILE_BYTES / (1024 * 1024)} MB.")
            }
            if (total + size > PluginArchive.MAX_TOTAL_BYTES) {
                throw PluginException("The archive unpacks to more than ${PluginArchive.MAX_TOTAL_BYTES / (1024 * 1024)} MB.")
            }
            val parent = target.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                throw PluginException("Could not create a folder while unpacking.")
            }
            if (target.exists()) throw PluginException("Refused the package: \"${shown(name)}\" appears twice.")
            var left = size
            FileOutputStream(target).use { out ->
                while (left > 0) {
                    val n = input.read(buffer, 0, if (left < buffer.size) left.toInt() else buffer.size)
                    if (n < 0) throw EOFException()
                    counter.add(n)
                    out.write(buffer, 0, n)
                    left -= n
                }
            }
            total += size
            skipFully(input, padding(size), buffer, counter)
        }
        if (files == 0) throw PluginException("The package archive is empty.")
        return PluginArchive.Summary(files, total, skipped)
    }
}
