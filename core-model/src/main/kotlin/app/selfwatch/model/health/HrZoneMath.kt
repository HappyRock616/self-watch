/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.model.health

import kotlin.math.roundToInt

/** How the heart-rate zones are worked out (as on Garmin watches). */
public enum class HrZoneMethod(public val code: String) {
    /** Percent of maximum heart rate (Garmin's default; kept for users who pick it). */
    MAX_HR("max"),

    /** Percent of heart-rate reserve (Karvonen): resting HR + percent × (max HR − resting HR). The default. */
    HRR("hrr"),
    ;

    /** Lookup. */
    public companion object {
        /** The method stored as [code], else [HRR] (nothing stored: the user never picked one). */
        public fun of(code: String?): HrZoneMethod = entries.firstOrNull { it.code == code } ?: HRR
    }
}

/** Where the maximum heart rate came from. */
public enum class MaxHrOrigin {
    /** Typed in by the user. */
    MANUAL,

    /** 220 − age. */
    AGE,

    /** No birth year: 180 (220 − 40). */
    DEFAULT,

    /** The highest heart rate of a workout in the last year, being higher than 220 − age (or 180). */
    WORKOUT,
}

/** Where the resting heart rate came from. */
public enum class RestingHrOrigin {
    /** Typed in by the user. */
    MANUAL,

    /** The watch's average resting heart rate of the last 7 days. */
    MEASURED,

    /** No reading: 60. */
    DEFAULT,
}

/**
 * The heart-rate zones in use.
 *
 * @property bounds the lowest bpm of zones 1..5 (5 values, strictly increasing). Under `bounds[0]` is
 *   zone 0 (no zone).
 * @property manual true when the user set the bounds by hand ("auto" otherwise: they follow the method,
 *   maximum and resting heart rate).
 */
public data class HrZoneSet(
    val method: HrZoneMethod,
    val maxHr: Int,
    val maxOrigin: MaxHrOrigin,
    val restingHr: Int,
    val restingOrigin: RestingHrOrigin,
    val bounds: List<Int>,
    val manual: Boolean,
) {
    /** The zone (0..5) of [bpm]. */
    public fun zoneOf(bpm: Int): Int = HrZoneMath.zoneOf(bpm, bounds)

    /**
     * The lowest bpm of moderate and of vigorous activity (ACSM 40% and 60% of heart-rate reserve for
     * [maxHr] and [restingHr]); independent of [bounds] and [method].
     */
    public val activeBounds: List<Int> get() = HrZoneMath.activeBounds(maxHr, restingHr)
}

/**
 * Heart-rate zone arithmetic, as Garmin does it, with ACSM active minutes.
 *
 * - Five zones; each starts at a percent of heart-rate reserve (default method; Karvonen: resting HR +
 *   percent × (max HR − resting HR)) or of maximum heart rate: 50, 60, 70, 80 and 90%. Ref: Garmin owner's
 *   manuals, "About Heart Rate Zones" (Forerunner 245/945/55, vívoactive 5), and the %HRR option in
 *   "Setting Your Heart Rate Zones". With nothing stored the method is %HRR, so zone 1 sits well above
 *   the resting heart rate; a user who picked % of max keeps it.
 * - Auto maximum: 220 − age, raised to the highest workout heart rate of the last year when that is
 *   higher and plausible ([MAX_RANGE]); without a birth year 180. The resting heart rate is the watch's
 *   7-day average.
 * - Manual override: the user may type the maximum and resting heart rate and set each zone's lowest
 *   bpm; "back to auto" clears it.
 * - A heart rate on a border counts in the higher zone.
 *
 * **Active (intensity) minutes** follow the ACSM intensity thresholds, independent of the zone bounds:
 * a minute from 40% of heart-rate reserve is moderate (counts 1), from 60% vigorous (counts 2), using
 * the maximum and resting heart rate in use. Below 40% nothing counts, so a raised heart rate at rest
 * (stress, anxiety) is not exercise. Ref: ACSM's Guidelines for Exercise Testing and Prescription
 * (moderate 40–59% HRR, vigorous 60–89% HRR).
 */
public object HrZoneMath {
    /** Lower edge of zones 1..5 in percent. */
    public val PERCENTS: List<Int> = listOf(50, 60, 70, 80, 90)

    /** Zones 0..5. */
    public const val ZONES: Int = 6

    /** Moderate activity starts at this percent of heart-rate reserve (ACSM). */
    public const val MODERATE_HRR_PCT: Int = 40

    /** Vigorous activity starts at this percent of heart-rate reserve (ACSM). */
    public const val VIGOROUS_HRR_PCT: Int = 60

    /**
     * Version of the rules that mark stored minutes (zones and active-minute thresholds). Bump it when
     * they change so stored history is re-marked once.
     */
    public const val RULES_VERSION: String = "acsm1"

    /** Plausible maximum heart rates. */
    public val MAX_RANGE: IntRange = 100..230

    /** Plausible resting heart rates. */
    public val RESTING_RANGE: IntRange = 30..110

    /** Without a birth year: 220 − 40. */
    public const val DEFAULT_MAX_HR: Int = 180

    /** Without a resting reading. */
    public const val DEFAULT_RESTING_HR: Int = 60

    /** The zone bounds of [method] for [maxHr] and [restingHr]. */
    public fun bounds(method: HrZoneMethod, maxHr: Int, restingHr: Int): List<Int> {
        val raw = PERCENTS.map { p ->
            when (method) {
                HrZoneMethod.MAX_HR -> (maxHr * p / 100.0).roundToInt()
                HrZoneMethod.HRR -> restingHr + ((maxHr - restingHr).coerceAtLeast(0) * p / 100.0).roundToInt()
            }
        }
        return increasing(raw)
    }

    /** [b] made strictly increasing (each at least one above the one before). */
    private fun increasing(b: List<Int>): List<Int> {
        val out = ArrayList<Int>(b.size)
        for (v in b) out += if (out.isEmpty()) v else maxOf(v, out.last() + 1)
        return out
    }

    /** True when [b] is five strictly increasing plausible bpm values. */
    public fun valid(b: List<Int>?): Boolean =
        b != null && b.size == 5 && b.all { it in 30..250 } && (1 until 5).all { b[it] > b[it - 1] }

    /** The zone (0..5) of [bpm] for [bounds]. */
    public fun zoneOf(bpm: Int, bounds: List<Int>): Int {
        var z = 0
        for (i in bounds.indices) if (bpm >= bounds[i]) z = i + 1
        return z
    }

    /** The stored form of [bounds] ("z1,z2,z3,z4,z5"). */
    public fun format(bounds: List<Int>): String = bounds.joinToString(",")

    /** Stored bounds, or null when absent or invalid. */
    public fun parse(text: String?): List<Int>? =
        text?.split(',')?.map { it.trim().toIntOrNull() ?: return null }?.takeIf { valid(it) }

    /**
     * The maximum heart rate: [manual] when plausible; else 220 − age from [birthYear] in [year] (180
     * without one), raised to [highestWorkout] (the highest workout heart rate of the last year) when
     * that is higher and in [MAX_RANGE].
     */
    public fun maxHr(manual: Int?, birthYear: Int?, year: Int, highestWorkout: Int? = null): Pair<Int, MaxHrOrigin> {
        if (manual != null && manual in MAX_RANGE) return manual to MaxHrOrigin.MANUAL
        val age = birthYear?.let { year - it }?.takeIf { it in 10..100 }
        val base = if (age != null) (220 - age) to MaxHrOrigin.AGE else DEFAULT_MAX_HR to MaxHrOrigin.DEFAULT
        val seen = suggestedMax(highestWorkout, base.first) ?: return base
        return seen to MaxHrOrigin.WORKOUT
    }

    /** A higher maximum: the highest workout heart rate [highestSeen] when plausible and above [maxHr]. */
    public fun suggestedMax(highestSeen: Int?, maxHr: Int): Int? =
        highestSeen?.takeIf { it in MAX_RANGE && it > maxHr }

    /** The resting heart rate: [manual] when plausible, else the [measured] average, else 60. */
    public fun restingHr(manual: Int?, measured: Int?): Pair<Int, RestingHrOrigin> = when {
        manual != null && manual in RESTING_RANGE -> manual to RestingHrOrigin.MANUAL
        measured != null && measured in RESTING_RANGE -> measured to RestingHrOrigin.MEASURED
        else -> DEFAULT_RESTING_HR to RestingHrOrigin.DEFAULT
    }

    /**
     * The lowest bpm of moderate and of vigorous activity: resting + 40% and 60% × (max − resting), ACSM
     * (two values, the second at least one above the first).
     */
    public fun activeBounds(maxHr: Int, restingHr: Int): List<Int> {
        val reserve = (maxHr - restingHr).coerceAtLeast(0)
        val moderate = restingHr + (reserve * MODERATE_HRR_PCT / 100.0).roundToInt()
        val vigorous = restingHr + (reserve * VIGOROUS_HRR_PCT / 100.0).roundToInt()
        return listOf(moderate, maxOf(vigorous, moderate + 1))
    }

    /**
     * [ActivityMinute.intensity] for a minute whose highest reading is [bpm] (0: none), with
     * [activeBounds] (moderate, vigorous): 3 (vigorous) from the second, 2 (moderate) from the first,
     * otherwise 0 or 1 ([moving]).
     */
    public fun intensityOf(bpm: Int, activeBounds: List<Int>, moving: Boolean): Int = when {
        bpm > 0 && bpm >= activeBounds[1] -> 3
        bpm > 0 && bpm >= activeBounds[0] -> 2
        moving -> 1
        else -> 0
    }
}
