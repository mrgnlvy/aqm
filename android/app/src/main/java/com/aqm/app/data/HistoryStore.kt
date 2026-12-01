package com.aqm.app.data

import com.aqm.app.logic.HistoryRow
import java.io.File
import java.util.Locale

/**
 * History as a small CSV in the app's files dir: one line per minute while
 * connected, `t_ms,co2,voc,pm25,temp_c,rh` with empty fields for no value.
 * Keeps [keepMs] (8 days, enough for the Week view). Not thread-safe: call
 * from one thread (the app uses a single IO coroutine).
 */
class HistoryStore(private val file: File, private val keepMs: Long = 8 * 24 * 3_600_000L) {
    private val rows = ArrayList<HistoryRow>()
    private var appendedSinceCompact = 0

    /** Reads the file (dropping old or malformed lines). Returns the rows. */
    fun load(nowMs: Long): List<HistoryRow> {
        rows.clear()
        if (file.exists()) {
            file.forEachLine { line -> parse(line)?.let { rows.add(it) } }
        }
        rows.sortBy { it.tMs }
        val before = rows.size
        rows.removeAll { it.tMs < nowMs - keepMs || it.tMs > nowMs + 3_600_000L }
        if (rows.size != before) rewrite()
        return rows.toList()
    }

    fun rows(): List<HistoryRow> = rows.toList()

    fun append(row: HistoryRow, nowMs: Long): List<HistoryRow> {
        val last = rows.lastOrNull()
        if (last != null && row.tMs == last.tMs) {
            // Same minute again (reconnected within it): merge, keeping what each part saw.
            rows[rows.size - 1] = HistoryRow(
                tMs = row.tMs,
                co2 = row.co2 ?: last.co2,
                voc = row.voc ?: last.voc,
                pm25 = row.pm25 ?: last.pm25,
                tempC = row.tempC ?: last.tempC,
                rh = row.rh ?: last.rh,
            )
            rewrite()
            return rows.toList()
        }
        if (last != null && row.tMs < last.tMs) {
            // Clock went backwards or a duplicate minute: replace rather than reorder.
            rows.removeAll { it.tMs >= row.tMs }
            rows.add(row)
            rewrite()
            return rows.toList()
        }
        rows.add(row)
        file.parentFile?.mkdirs()
        file.appendText(format(row) + "\n")
        if (++appendedSinceCompact >= 720) { // twice a day at one row per minute
            appendedSinceCompact = 0
            rows.removeAll { it.tMs < nowMs - keepMs }
            rewrite()
        }
        return rows.toList()
    }

    fun clear() {
        rows.clear()
        file.delete()
    }

    private fun rewrite() {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.bufferedWriter().use { w -> rows.forEach { w.write(format(it)); w.write("\n") } }
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        private fun d(v: Double?) = v?.let { String.format(Locale.ROOT, "%.2f", it) } ?: ""

        fun format(r: HistoryRow): String =
            listOf(r.tMs.toString(), r.co2?.toString() ?: "", r.voc?.toString() ?: "", d(r.pm25), d(r.tempC), d(r.rh)).joinToString(",")

        fun parse(line: String): HistoryRow? {
            val f = line.trim().split(',')
            if (f.size < 6) return null
            val t = f[0].toLongOrNull() ?: return null
            return HistoryRow(
                tMs = t,
                co2 = f[1].toIntOrNull(),
                voc = f[2].toIntOrNull(),
                pm25 = f[3].toDoubleOrNull(),
                tempC = f[4].toDoubleOrNull(),
                rh = f[5].toDoubleOrNull(),
            )
        }
    }
}
