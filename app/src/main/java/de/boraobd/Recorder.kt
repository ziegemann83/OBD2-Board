package de.boraobd

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/** Writes one CSV file per drive (about one row per second) into [dir]; keeps the newest [keep] files. */
class Recorder(val dir: File, private val keep: Int = 100, private val intervalMs: Long = 1000) {
    private var writer: BufferedWriter? = null
    var file: File? = null
        private set
    private var lastMs = 0L
    private var rowsSinceFlush = 0

    val active get() = writer != null

    fun start(name: String) {
        stop()
        dir.mkdirs()
        val f = File(dir, name)
        val isNew = !f.exists()
        writer = BufferedWriter(FileWriter(f, true))
        if (isNew) writer!!.write(RecRow.HEADER + "\n")
        file = f
        lastMs = 0L
        cleanup()
    }

    fun add(row: RecRow) {
        val w = writer ?: return
        if (row.tMs - lastMs < intervalMs) return
        lastMs = row.tMs
        w.write(row.toCsv())
        w.write("\n")
        if (++rowsSinceFlush >= 30) {
            w.flush()
            rowsSinceFlush = 0
        }
    }

    fun stop() {
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        writer = null
    }

    fun flush() {
        try {
            writer?.flush()
        } catch (_: Exception) {
        }
    }

    /** Newest first. */
    fun list(): List<File> =
        dir.listFiles { f -> f.name.endsWith(".csv") }?.sortedByDescending { it.name }.orEmpty()

    /** Keeps the newest [keep] recordings and at most [maxBytes] in total. */
    fun cleanup(keepCount: Int = keep, maxBytes: Long = MAX_BYTES) {
        var total = 0L
        list().filter { !it.name.contains("demo") }.forEachIndexed { i, f ->
            total += f.length()
            // never delete the file being written
            if (f != file && (i >= keepCount || total > maxBytes)) f.delete()
        }
    }

    fun totalBytes(): Long = list().sumOf { it.length() }

    companion object {
        const val MAX_BYTES = 40L * 1024 * 1024

        /** Deletes the oldest files in [dir] until it holds at most [maxBytes]. */
        fun trimFolder(dir: File, maxBytes: Long) {
            val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
            var total = 0L
            files.forEach { f ->
                total += f.length()
                if (total > maxBytes) f.delete()
            }
        }

        fun folderBytes(dir: File): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

        fun read(f: File): List<RecRow> =
            if (!f.exists()) emptyList() else f.readLines().mapNotNull { RecRow.fromCsv(it) }
    }
}
