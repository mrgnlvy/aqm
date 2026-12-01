package com.aqm.app.logic

import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

object Format {
    fun int(v: Int, locale: Locale = Locale.getDefault()): String = NumberFormat.getIntegerInstance(locale).format(v)

    fun oneDecimal(v: Double, locale: Locale = Locale.getDefault()): String = String.format(locale, "%.1f", v)

    /** "just now", "12 s ago", "4 min ago", "3 h ago", "2 d ago". */
    fun ago(seconds: Long): String = when {
        seconds < 5 -> "just now"
        seconds < 60 -> "$seconds s ago"
        seconds < 3600 -> "${seconds / 60} min ago"
        seconds < 86_400 -> "${seconds / 3600} h ago"
        else -> "${seconds / 86_400} d ago"
    }

    /** Countdown: "9 s", "1:40", "3 min". */
    fun left(seconds: Int): String = when {
        seconds < 60 -> "$seconds s"
        seconds < 600 -> String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
        else -> "${(seconds + 59) / 60} min"
    }

    /** "in 40 s", "in 3 min", "any moment". */
    fun inTime(seconds: Long): String = when {
        seconds <= 0 -> "any moment"
        seconds < 60 -> "in $seconds s"
        else -> "in ${(seconds + 59) / 60} min"
    }

    /** Interval as a phrase: 1 -> "every second", 300 -> "every 5 min", 0 -> "off". */
    fun every(seconds: Int): String = when {
        seconds <= 0 -> "off"
        seconds == 1 -> "every second"
        seconds < 60 -> "every $seconds s"
        seconds == 60 -> "every minute"
        seconds % 60 == 0 && seconds < 3600 -> "every ${seconds / 60} min"
        seconds == 3600 -> "every hour"
        else -> "every ${(seconds / 60.0).roundToInt()} min"
    }

    /** "about 20 minutes", "about an hour", "about 11 hours", "about 2 days". */
    fun duration(ms: Long): String {
        val min = (ms / 60_000.0).roundToInt()
        return when {
            min < 1 -> "under a minute"
            min == 1 -> "about a minute"
            min < 55 -> "about $min minutes"
            min < 90 -> "about an hour"
            min < 36 * 60 -> "about ${(min / 60.0).roundToInt()} hours"
            else -> "about ${(min / 1440.0).roundToInt()} days"
        }
    }

    fun signed(v: Double, locale: Locale = Locale.getDefault()): String =
        (if (v > 0) "+" else if (v < 0) "−" else "±") + String.format(locale, "%.1f", kotlin.math.abs(v))
}
