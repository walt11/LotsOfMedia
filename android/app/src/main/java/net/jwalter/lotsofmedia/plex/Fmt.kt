package net.jwalter.lotsofmedia.plex

import java.text.DecimalFormat
import java.text.NumberFormat
import kotlin.math.max

/** Display formatting shared by every screen. */
object Fmt {
    /** "1h 42m", "48m". */
    fun duration(ms: Int?): String? {
        if (ms == null || ms <= 0) return null
        val minutes = (ms / 60000.0).let { kotlin.math.round(it).toInt() }.coerceAtLeast(1)
        val h = minutes / 60
        val m = minutes % 60
        return if (h > 0) (if (m > 0) "${h}h ${m}m" else "${h}h") else "${m}m"
    }

    /** "38m left" for something part-watched. */
    fun remaining(ms: Int?, offset: Int?): String? {
        if (ms == null || offset == null || offset <= 0 || ms <= offset) return null
        return duration(max(60000, ms - offset))?.let { "$it left" }
    }

    /** Media clock: "1:02:03", "4:05". */
    fun clock(ms: Long): String {
        val total = max(0, ms / 1000)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    fun bytes(n: Long): String {
        if (n < 1000) return "$n bytes"
        val units = listOf("KB", "MB", "GB", "TB")
        var value = n.toDouble()
        var unit = -1
        while (value >= 1000 && unit < units.size - 1) { value /= 1000; unit++ }
        return DecimalFormat(if (value < 10) "0.#" else "0").format(value) + " " + units[unit]
    }

    fun count(n: Int): String = NumberFormat.getIntegerInstance().format(n)
}
