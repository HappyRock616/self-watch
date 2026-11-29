/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.activity

import app.selfwatch.model.health.ActivityMinute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class StepCounterRepairTest {
    private val zone = ZoneId.of("America/Detroit")
    private val day = ZonedDateTime.of(2026, 11, 27, 0, 0, 0, 0, zone).toEpochSecond()

    private fun m(hour: Int, min: Int, steps: Int, cm: Int = 0, kcal: Int = 0, type: Int? = 6, dev: Long = 1) =
        ActivityMinute(dev, day + hour * 3600L + min * 60L, steps, kcal, cm, 1, type)

    /** The 2026-11-27 field day: 11,564 steps and 9.2 km in the 22:18 minute after 11,222 stored steps. */
    @Test
    fun aMinuteHoldingTheDaysRunningTotalBecomesItsRealDelta() {
        val walk = (0 until 56).map { m(10, it, 200, kcal = 135) } + // 11,200 steps that carried no distance
            listOf(m(12, 0, 22, kcal = 0), m(14, 0, 0, kcal = 30, type = 0))
        val bad = m(22, 18, 11_564, cm = 920_730, kcal = 9_450)
        val fixed = StepCounterRepair.fix(walk + bad, zone)
        assertEquals(1, fixed.size)
        val f = fixed.single()
        assertEquals(bad.tSec, f.tSec)
        assertEquals(342, f.steps)
        // The earlier minutes had no distance, so the full distance is the real day's distance.
        assertEquals(920_730, f.distanceCm)
        assertEquals(9_450 - 56 * 135, f.activeKcalX10)
    }

    @Test
    fun briskMinutesAtTheStartOfADayAreNotTotals() {
        val minutes = listOf(m(6, 0, 280), m(6, 1, 280), m(6, 2, 270), m(6, 3, 260))
        assertTrue(StepCounterRepair.fix(minutes, zone).isEmpty())
    }

    @Test
    fun ordinaryCatchUpMinutesAndTheDaysFirstSyncAreKept() {
        val minutes = listOf(
            m(8, 0, 1_381, cm = 109_957), // first sync of the day: everything since midnight is real
            m(9, 0, 120),
            m(10, 44, 1_220), // a long walk caught up after a gap: well under the running total
            m(11, 0, 90),
        )
        assertTrue(StepCounterRepair.fix(minutes, zone).isEmpty())
    }

    @Test
    fun aRepairedMinuteFeedsTheNextCheck() {
        // 2026-11-26: two totals in one day; the second is judged against the first one's repaired value.
        val minutes = (0 until 20).map { m(7, it, 42) } + // 840 steps
            listOf(m(8, 59, 902, cm = 71_822)) + // total since midnight: 62 new steps
            (0 until 25).map { m(12, it, 220) } + // 5,500 steps
            listOf(m(22, 0, 6_752, cm = 479_558)) // total: 6,752 - (840 + 62 + 5,500) = 350 new steps
        val fixed = StepCounterRepair.fix(minutes, zone).associateBy { it.tSec }
        assertEquals(62, fixed.getValue(m(8, 59, 0).tSec).steps)
        assertEquals(71_822, fixed.getValue(m(8, 59, 0).tSec).distanceCm)
        assertEquals(350, fixed.getValue(m(22, 0, 0).tSec).steps)
        assertEquals(479_558 - 71_822, fixed.getValue(m(22, 0, 0).tSec).distanceCm)
    }

    @Test
    fun devicesAndActivityTypesAreJudgedApart() {
        val minutes = (0 until 10).map { m(9, it, 100) } +
            listOf(m(11, 0, 950, type = 1), m(11, 5, 950, dev = 2))
        assertTrue(StepCounterRepair.fix(minutes, zone).isEmpty())
    }
}
