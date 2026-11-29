/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.activity

import app.selfwatch.db.SelfWatchDb
import app.selfwatch.model.health.ActivityMinute
import app.selfwatch.model.time.Day
import java.time.Instant
import java.time.ZoneId

/**
 * One-time repair of days counted twice before 0.0.6.
 *
 * The watch's monitoring files hold running totals since local midnight per activity type. Until 0.0.6
 * those totals were forgotten on every reconnect, so the first message of the next file counted the whole
 * day so far into one minute (field data: 11,564 steps and 9.2 km in the 22:18 minute of 2026-11-27, on
 * top of the 11,222 steps already stored that day). Such a minute is found per device, local day and
 * activity type: more than [MAX_STEPS_PER_MIN] steps and at least [TOTAL_SHARE] of what that type had
 * already recorded that day. Each of its counts becomes what it adds to that running total (never below
 * zero). Distance and kcal follow the same rule: when the earlier minutes carried none, the full value is
 * the real delta and stays.
 */
object StepCounterRepair {
    /** Setting set to "1" once the repair ran. */
    const val DONE_KEY: String = "activity.counter_repair_v1"

    /** More steps than anyone takes in one minute (a catch-up after a short gap stays well under). */
    const val MAX_STEPS_PER_MIN: Int = 250

    /** The share of the day's running total (same type) a minute must reach to be a total itself. */
    const val TOTAL_SHARE: Double = 0.9

    /**
     * Steps the type must already have that day before a minute is judged (two brisk minutes at the start
     * of a day are not a total; past this a total needs at least 450 steps in one minute).
     */
    const val MIN_DAY_STEPS: Long = 500

    /** The repaired copies of the minutes in [minutes] (any order) that held a running total. */
    fun fix(minutes: List<ActivityMinute>, zone: ZoneId): List<ActivityMinute> {
        val out = ArrayList<ActivityMinute>()
        val groups = minutes.groupBy { Triple(it.deviceId, localDay(it.tSec, zone), it.activityType) }
        for (list in groups.values) {
            var steps = 0L
            var dist = 0L
            var kcal = 0L
            for (m in list.sortedBy { it.tSec }) {
                var cur = m
                if (steps >= MIN_DAY_STEPS && m.steps > MAX_STEPS_PER_MIN && m.steps >= TOTAL_SHARE * steps) {
                    cur = m.copy(
                        steps = (m.steps - steps).coerceAtLeast(0).toInt(),
                        distanceCm = (m.distanceCm - dist).coerceAtLeast(0).toInt(),
                        activeKcalX10 = (m.activeKcalX10 - kcal).coerceAtLeast(0).toInt(),
                    )
                    out += cur
                }
                steps += cur.steps
                dist += cur.distanceCm
                kcal += cur.activeKcalX10
            }
        }
        return out
    }

    /** Runs the repair unless it already ran; returns the local days whose minutes changed. */
    suspend fun run(db: SelfWatchDb, zone: ZoneId): Set<Day> {
        if (db.settings.get(DONE_KEY) != null) return emptySet()
        val span = db.activity.span()
        val fixed = if (span == null) emptyList() else fix(db.activity.minutes(span), zone)
        db.activity.setCounts(fixed)
        db.settings.set(DONE_KEY, "1")
        return fixed.map { Day.of(it.tSec, zone) }.toSet()
    }

    private fun localDay(tSec: Long, zone: ZoneId): Long =
        Instant.ofEpochSecond(tSec).atZone(zone).toLocalDate().toEpochDay()
}
