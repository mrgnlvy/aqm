package com.aqm.app.logic

import java.text.NumberFormat
import java.util.Locale

/** Colour family of a reading. NEUTRAL = nothing to act on, but not "good" either. */
enum class Level { GOOD, NEUTRAL, MODERATE, POOR }

data class Rating(val level: Level, val word: String)

/** How temperatures are shown. Everything is stored and received in °C. */
enum class TempUnit(val symbol: String) {
    CELSIUS("°C"),
    FAHRENHEIT("°F");

    fun fromC(c: Double): Double = if (this == FAHRENHEIT) c * 9 / 5 + 32 else c
}

enum class Metric(val title: String, val unit: String) {
    CO2("CO₂", "ppm"),
    PM25("Particles", "µg/m³"),
    VOC("VOCs", "index"),
    TEMP("Temperature", "°C"),
    HUMIDITY("Humidity", "%");

    /** The unit to show next to a value of this metric. */
    fun unitIn(temp: TempUnit): String = if (this == TEMP) temp.symbol else unit
}

/** Thresholds shared by tiles, the verdict card, chart bands and alerts. */
object Thresholds {
    const val CO2_FRESH_BELOW = 800
    const val CO2_HIGH_FROM = 1200

    const val PM25_CLEAN_MAX = 9.0     // US EPA 2024 annual standard / AQI "good" breakpoint
    const val PM25_MODERATE_MAX = 35.0 // US EPA 24-h standard

    const val VOC_FRESHER_BELOW = 70
    const val VOC_USUAL_MAX = 150
    const val VOC_ELEVATED_MAX = 250

    const val RH_COMFY_MIN = 30.0
    const val RH_COMFY_MAX = 60.0
}

object Ratings {
    fun co2(ppm: Int): Rating = when {
        ppm < Thresholds.CO2_FRESH_BELOW -> Rating(Level.GOOD, "Fresh")
        ppm < Thresholds.CO2_HIGH_FROM -> Rating(Level.MODERATE, "Stuffy")
        else -> Rating(Level.POOR, "High")
    }

    fun pm25(ugm3: Double): Rating = when {
        ugm3 <= Thresholds.PM25_CLEAN_MAX -> Rating(Level.GOOD, "Clean")
        ugm3 <= Thresholds.PM25_MODERATE_MAX -> Rating(Level.MODERATE, "Moderate")
        else -> Rating(Level.POOR, "High")
    }

    fun voc(index: Int): Rating = when {
        index < Thresholds.VOC_FRESHER_BELOW -> Rating(Level.GOOD, "Fresher")
        index <= Thresholds.VOC_USUAL_MAX -> Rating(Level.NEUTRAL, "Usual")
        index <= Thresholds.VOC_ELEVATED_MAX -> Rating(Level.MODERATE, "Elevated")
        else -> Rating(Level.POOR, "High")
    }

    fun humidity(rh: Double): Rating = when {
        rh < Thresholds.RH_COMFY_MIN -> Rating(Level.MODERATE, "Dry")
        rh <= Thresholds.RH_COMFY_MAX -> Rating(Level.GOOD, "Comfy")
        else -> Rating(Level.MODERATE, "Humid")
    }
}

/** What the big card on the Now screen says. */
data class Verdict(val level: Level, val eyebrow: String, val title: String, val body: String)

/**
 * Inputs for the verdict. Null = not available (sensor missing, warming up,
 * or switched off). [co2MinutesAboveStuffy] / [co2MinutesAboveHigh] come from
 * history: how long CO2 has been continuously above 800 / 1200 ppm.
 */
data class VerdictInput(
    val co2: Int?,
    val pm25: Double?,
    val voc: Int?,
    val warmingUp: Boolean,
    val particlesFitted: Boolean,
    val co2MinutesAboveStuffy: Int? = null,
    val co2MinutesAboveHigh: Int? = null,
    val live: Boolean = true,
)

object Verdicts {
    private fun n(v: Int, locale: Locale): String = NumberFormat.getIntegerInstance(locale).format(v)

    private fun minutes(m: Int): String = when {
        m < 90 -> "$m minutes"
        else -> {
            val h = (m + 30) / 60
            if (h == 1) "an hour" else "$h hours"
        }
    }

    fun of(i: VerdictInput, locale: Locale = Locale.getDefault()): Verdict {
        val eyebrow = if (i.live) "Right now" else "Last reading"
        if (i.warmingUp) {
            return Verdict(
                Level.NEUTRAL, "Just turned on", "Warming up",
                "Readings settle over the first two minutes. Leave the AQM where it is until then.",
            )
        }
        val co2 = i.co2?.let { Ratings.co2(it) }
        val pm = i.pm25?.let { Ratings.pm25(it) }
        val voc = i.voc?.let { Ratings.voc(it) }
        val worst = listOfNotNull(co2?.level, pm?.level, voc?.level)
            .maxByOrNull { it.ordinal }
            ?: return Verdict(Level.NEUTRAL, eyebrow, "Waiting for readings", "The first readings arrive within a few seconds of connecting.")

        if (worst == Level.GOOD || worst == Level.NEUTRAL) {
            val parts = buildList {
                if (co2 != null) add("CO₂")
                if (pm != null) add("particles")
                if (voc != null) add("VOCs")
            }
            val list = when (parts.size) {
                1 -> parts[0].replaceFirstChar { it.uppercase() } + " is"
                2 -> "${parts[0]} and ${parts[1]} are both".replaceFirstChar { it.uppercase() }
                else -> "${parts[0]}, ${parts[1]} and ${parts[2]} are all".replaceFirstChar { it.uppercase() }
            }
            val range = if (parts.size == 1) "in its good range." else "in their good range."
            return Verdict(Level.GOOD, eyebrow, "Air is fresh", "$list $range")
        }

        // Something needs attention: CO2 first, then particles, then VOCs.
        if (co2 != null && co2.level == worst) {
            val ppm = i.co2!!
            return if (worst == Level.POOR) {
                val m = i.co2MinutesAboveHigh
                val body = if (m != null && m >= 5) {
                    "CO₂ has been above ${n(Thresholds.CO2_HIGH_FROM, locale)} ppm for ${minutes(m)}. Let some fresh air in."
                } else {
                    "CO₂ is ${n(ppm, locale)} ppm. Let some fresh air in."
                }
                Verdict(Level.POOR, eyebrow, "Open a window", body)
            } else {
                val m = i.co2MinutesAboveStuffy
                val lead = if (m != null && m >= 10) {
                    "CO₂ has been above ${n(Thresholds.CO2_FRESH_BELOW, locale)} ppm for ${minutes(m)}."
                } else {
                    "CO₂ is ${n(ppm, locale)} ppm."
                }
                Verdict(
                    Level.MODERATE, eyebrow, "Getting stuffy",
                    "$lead Opening a door or window for a few minutes will bring it down.",
                )
            }
        }
        if (pm != null && pm.level == worst) {
            val v = formatPm(i.pm25!!, locale)
            return if (worst == Level.POOR) {
                Verdict(Level.POOR, eyebrow, "Lots of particles", "PM2.5 is $v µg/m³. Air the room, or run an air purifier if you have one.")
            } else {
                Verdict(Level.MODERATE, eyebrow, "Some particles", "PM2.5 is $v µg/m³. Cooking, candles and traffic are common causes.")
            }
        }
        val idx = i.voc!!
        return if (worst == Level.POOR) {
            Verdict(Level.POOR, eyebrow, "Lots of VOCs", "The VOC index is $idx, far above this room's normal. Air the room.")
        } else {
            Verdict(Level.MODERATE, eyebrow, "More VOCs than usual", "Cooking, cleaning products or paint can do this. Airing the room helps.")
        }
    }

    fun formatPm(v: Double, locale: Locale = Locale.getDefault()): String =
        if (v < 10) String.format(locale, "%.1f", v) else n(Math.round(v).toInt(), locale)
}
