package de.boraobd

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/** Writes one CSV file per drive (about one row per second) into [dir]; keeps the newest [keep] files. */
class Recorder(private val dir: File, private val keep: Int = 100, private val intervalMs: Long = 1000) {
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

    private fun cleanup() {
        list().filter { !it.name.contains("demo") }.drop(keep).forEach { it.delete() }
    }

    companion object {
        fun read(f: File): List<RecRow> =
            if (!f.exists()) emptyList() else f.readLines().mapNotNull { RecRow.fromCsv(it) }
    }
}
