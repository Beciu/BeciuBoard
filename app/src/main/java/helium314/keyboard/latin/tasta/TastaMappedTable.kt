// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context
import android.os.SystemClock
import helium314.keyboard.latin.utils.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Tasta: a "key<TAB>value" text table shipped in the APK assets, sorted by the UTF-8 bytes of the keys.
 * It is copied out of the APK once per installed version and memory-mapped, so it takes no Java heap;
 * [get] is a binary search over line starts. Tables open in the background ([prepare]); until then [get] returns null.
 */
class TastaMappedTable(private val assetDir: String, private val indexLines: Boolean = false) {
    /** [starts]: where each line begins (only with [indexLines], for tables with long lines: 4 bytes per line of heap) */
    private class Table(val buffer: MappedByteBuffer, val size: Int, val starts: IntArray?)

    private val tables = ConcurrentHashMap<String, Table>()
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val loading = ConcurrentHashMap.newKeySet<String>()
    /** when opening a table last failed (storage locked or full): tried again after [RETRY_MS] */
    private val failedAt = ConcurrentHashMap<String, Long>()

    fun isReady(name: String) = tables.containsKey(name)

    /** start opening [assetDir]/[name].txt in the background, if not done */
    fun prepare(context: Context, name: String) {
        if (tables.containsKey(name) || missing.contains(name)) return
        failedAt[name]?.let { if (SystemClock.elapsedRealtime() - it < RETRY_MS) return }
        if (!loading.add(name)) return
        executor.execute {
            try {
                val table = open(context.applicationContext, name)
                if (table == null) missing.add(name) else tables[name] = table
            } catch (e: Throwable) {
                Log.w(TAG, "could not open $assetDir/$name", e)
                failedAt[name] = SystemClock.elapsedRealtime()
            } finally {
                loading.remove(name)
            }
        }
    }

    private fun open(context: Context, name: String): Table? {
        if (context.assets.list(assetDir)?.contains("$name.txt") != true) return null
        // one copy per installed APK (the table changes with app updates)
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val dir = File(context.noBackupFilesDir, assetDir).apply { mkdirs() }
        val file = File(dir, "${name}_$installed.txt")
        if (!file.isFile) {
            dir.listFiles { f -> f.name.startsWith("${name}_") }?.forEach { it.delete() }
            val tmp = File(dir, "$name.tmp")
            context.assets.open("$assetDir/$name.txt").use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (!tmp.renameTo(file)) throw java.io.IOException("could not rename $tmp")
        }
        RandomAccessFile(file, "r").use { raf ->
            val size = raf.length()
            if (size <= 0 || size > Int.MAX_VALUE) return null
            val buffer = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
            Log.i(TAG, "$assetDir/$name: ${size / 1024} KB")
            return Table(buffer, size.toInt(), if (indexLines) lineStarts(buffer, size.toInt()) else null)
        }
    }

    private fun lineStarts(buffer: MappedByteBuffer, size: Int): IntArray {
        var starts = IntArray(1 shl 16)
        var n = 1 // the first line starts at 0
        val b = buffer.duplicate()
        val chunk = ByteArray(1 shl 16)
        var pos = 0
        while (pos < size) {
            val length = minOf(chunk.size, size - pos)
            b.position(pos)
            b.get(chunk, 0, length)
            for (i in 0 until length) if (chunk[i] == '\n'.code.toByte() && pos + i + 1 < size) {
                if (n == starts.size) starts = starts.copyOf(n * 2)
                starts[n++] = pos + i + 1
            }
            pos += length
        }
        return starts.copyOf(n)
    }

    /** the value stored for [key] in table [name] as UTF-8 bytes, or null */
    fun getBytes(name: String, key: String): ByteArray? {
        val table = tables[name] ?: return null
        val r = range(name, key) ?: return null
        val b = table.buffer.duplicate()
        val bytes = ByteArray(r[1] - r[0])
        b.position(r[0])
        b.get(bytes)
        return bytes
    }

    /** the value stored for [key] in table [name], or null */
    fun get(name: String, key: String): String? {
        val table = tables[name] ?: return null
        val r = range(name, key) ?: return null
        val b = table.buffer.duplicate()
        val bytes = ByteArray(r[1] - r[0])
        b.position(r[0])
        b.get(bytes) // one bulk copy: values can be long (130 KB)
        return String(bytes, Charsets.UTF_8)
    }

    /** the number at the start of the value stored for [key] in table [name], or null */
    fun leadingNumber(name: String, key: String): Long? {
        val table = tables[name] ?: return null
        val r = range(name, key) ?: return null
        return number(table.buffer, r[0], r[1])
    }

    /**
     * In a value of "number word number word number ..." stored for [key] in table [name], the number after [word];
     * 0 if the word is not there, null if the key is not. Searched in place: values can be long.
     */
    fun numberAfter(name: String, key: String, word: String): Long? {
        val table = tables[name] ?: return null
        val r = range(name, key) ?: return null
        val w = " $word ".toByteArray(Charsets.UTF_8)
        val b = table.buffer
        var i = r[0]
        val last = r[1] - w.size
        outer@ while (i <= last) {
            for (j in w.indices) if (b.get(i + j) != w[j]) { i++; continue@outer }
            return number(b, i + w.size, r[1]) ?: 0
        }
        return 0
    }

    private fun number(b: MappedByteBuffer, start: Int, end: Int): Long? {
        var i = start
        var n = 0L
        while (i < end) {
            val c = b.get(i).toInt()
            if (c < '0'.code || c > '9'.code) break
            n = n * 10 + (c - '0'.code)
            i++
        }
        return if (i == start) null else n
    }

    /** where the value stored for [key] in table [name] is, as [start, end) byte offsets; null if not there */
    private fun range(name: String, key: String): IntArray? {
        val table = tables[name] ?: return null
        val k = key.toByteArray(Charsets.UTF_8)
        val b = table.buffer.duplicate()
        val nl = '\n'.code.toByte()
        fun lineStart(pos: Int): Int {
            var p = pos
            while (p > 0 && b.get(p - 1) != nl) p--
            return p
        }
        fun nextLine(pos: Int): Int {
            var p = pos
            while (p < table.size && b.get(p) != nl) p++
            return p + 1
        }
        /** compares the key of the line at [pos] with [k], as unsigned bytes */
        fun compare(pos: Int): Int {
            var i = 0
            while (true) {
                val c = if (pos + i < table.size) b.get(pos + i).toInt() and 0xff else '\n'.code
                val lineEnded = c == '\t'.code || c == '\n'.code
                if (i == k.size) return if (lineEnded) 0 else 1
                if (lineEnded) return -1
                val x = k[i].toInt() and 0xff
                if (c != x) return c - x
                i++
            }
        }
        table.starts?.let { starts ->
            var low = 0
            var high = starts.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (compare(starts[mid]) < 0) low = mid + 1 else high = mid
            }
            if (low >= starts.size || compare(starts[low]) != 0) return null
            val from = starts[low] + k.size + 1
            val to = if (low + 1 < starts.size) starts[low + 1] - 1
                else if (b.get(table.size - 1) == nl) table.size - 1 else table.size
            return if (from > to) intArrayOf(to, to) else intArrayOf(from, to)
        }
        var lo = 0
        var hi = table.size
        while (lo < hi) {
            val s = lineStart((lo + hi) ushr 1)
            if (compare(s) < 0) lo = nextLine(s) else hi = s
        }
        if (lo >= table.size || compare(lo) != 0) return null
        val start = lo + k.size + 1
        val end = minOf(nextLine(lo) - 1, table.size)
        return if (start > end) intArrayOf(end, end) else intArrayOf(start, end)
    }

    companion object {
        private const val TAG = "TastaMappedTable"
        private const val RETRY_MS = 10_000L
        private val executor = Executors.newSingleThreadExecutor()
    }
}
