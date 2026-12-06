/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.model.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Garmin's sleep stage samples are end markers; read as Gadgetbridge reads them. */
class SleepMarkersTest {
    private val dev = 1L
    private fun m(t: Long, s: SleepStage) = SleepStageSample(dev, t, s)

    /** Minutes per stage of start samples, each lasting until the next, the last until [end]. */
    private fun minutes(starts: List<SleepStageSample>, end: Long): Map<SleepStage, Long> {
        val out = HashMap<SleepStage, Long>()
        for (i in starts.indices) {
            val e = if (i + 1 < starts.size) starts[i + 1].tSec else end
            out[starts[i].stage] = (out[starts[i].stage] ?: 0) + (e - starts[i].tSec) / 60
        }
        return out
    }

    @Test
    fun gadgetbridgesReferenceNight() {
        // Gadgetbridge 160beab41 GarminSleepSessionProviderTest.seedNight: an 8 h night, four markers.
        val t0 = 1_700_000_000L
        val t1 = t0 + 8 * 3600
        val markers = listOf(m(t0 + 3600, SleepStage.DEEP), m(t0 + 7200, SleepStage.REM), m(t0 + 14400, SleepStage.LIGHT), m(t1, SleepStage.AWAKE))
        val starts = SleepMarkers.toStarts(markers, t0, t1)
        assertEquals(listOf(t0, t0 + 3600, t0 + 7200, t0 + 14400), starts.map { it.tSec })
        assertEquals(listOf(SleepStage.DEEP, SleepStage.REM, SleepStage.LIGHT, SleepStage.AWAKE), starts.map { it.stage })
    }

    @Test
    fun aNormalNightIsSevenAndAHalfHoursNotThreeAndAHalf() {
        // Fell asleep 23:00, woke 06:30; awake 01:50–01:55 and 06:00–06:05. Each marker ends its stage.
        val t0 = 1_764_630_000L // 23:00
        val h = 3600L
        val markers = listOf(
            m(t0 + 40 * 60, SleepStage.LIGHT), // 23:00–23:40 light
            m(t0 + 90 * 60, SleepStage.DEEP), // –00:30 deep
            m(t0 + 170 * 60, SleepStage.LIGHT), // –01:50 light
            m(t0 + 175 * 60, SleepStage.AWAKE), // –01:55 awake (5 min)
            m(t0 + 330 * 60, SleepStage.LIGHT), // –04:30 light (2 h 35 min)
            m(t0 + 380 * 60, SleepStage.REM), // –05:20 REM
            m(t0 + 420 * 60, SleepStage.LIGHT), // –06:00 light
            m(t0 + 425 * 60, SleepStage.AWAKE), // –06:05 awake (5 min)
            m(t0 + 450 * 60, SleepStage.REM), // –06:30 REM
        )
        val end = t0 + 7 * h + 30 * 60
        val mins = minutes(SleepMarkers.toStarts(markers, t0, end), end)
        val asleep = (mins[SleepStage.LIGHT] ?: 0) + (mins[SleepStage.DEEP] ?: 0) + (mins[SleepStage.REM] ?: 0)
        assertEquals(10L, mins[SleepStage.AWAKE])
        assertEquals(440L, asleep) // 7 h 20 min asleep of a 7 h 30 min night
        assertEquals(450L, mins.values.sum())

        // The old reading (each marker starts its stage) put the long 01:55–04:30 stretch under "awake".
        val wrong = minutes(markers, end)
        assertTrue("old reading loses hours", (wrong[SleepStage.AWAKE] ?: 0) >= 155)
    }

    @Test
    fun timeAfterTheLastMarkerIsUnmeasurableAndOutsideMarkersAreIgnored() {
        val t0 = 1_000_000L
        val starts = SleepMarkers.toStarts(listOf(m(t0 - 60, SleepStage.DEEP), m(t0 + 600, SleepStage.LIGHT), m(t0 + 5000, SleepStage.REM)), t0, t0 + 1200)
        assertEquals(listOf(SleepStage.LIGHT, SleepStage.UNMEASURABLE), starts.map { it.stage })
        assertEquals(listOf(t0, t0 + 600), starts.map { it.tSec })
        assertTrue(SleepMarkers.toStarts(emptyList(), t0, t0 + 10).isEmpty())
    }

    @Test
    fun fromStartsIsTheInverse() {
        val t0 = 2_000_000L
        val starts = listOf(m(t0, SleepStage.LIGHT), m(t0 + 600, SleepStage.DEEP), m(t0 + 1800, SleepStage.AWAKE))
        val end = t0 + 2400
        val markers = SleepMarkers.fromStarts(starts, end)
        assertEquals(listOf(t0 + 600, t0 + 1800, end), markers.map { it.tSec })
        assertEquals(starts, SleepMarkers.toStarts(markers, t0, end))
    }
}
