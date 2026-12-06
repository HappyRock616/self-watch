/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.fit.decode

import app.selfwatch.fit.F
import app.selfwatch.fit.Synth
import app.selfwatch.fit.fit
import app.selfwatch.fit.ft
import app.selfwatch.fit.io.FieldDef
import app.selfwatch.fit.io.FitBaseType.BYTE
import app.selfwatch.fit.io.FitBaseType.ENUM
import app.selfwatch.fit.io.FitBaseType.FLOAT32
import app.selfwatch.fit.io.FitBaseType.SINT16
import app.selfwatch.fit.io.FitBaseType.SINT8
import app.selfwatch.fit.io.FitBaseType.UINT16
import app.selfwatch.fit.io.FitBaseType.UINT32
import app.selfwatch.fit.io.FitBaseType.UINT8
import app.selfwatch.fit.io.FitWriter
import app.selfwatch.fit.msg
import app.selfwatch.model.health.ActivityMinute
import app.selfwatch.model.health.MetricKind
import app.selfwatch.model.health.MetricSample
import app.selfwatch.model.health.SleepSession
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.result.valueOrNull
import app.selfwatch.model.time.Day
import app.selfwatch.model.watch.IngestBatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.ZoneId
import java.time.ZoneOffset

class MonitoringDecoderTest {
    private val t0 = Synth.T0
    private val dev = 7L

    /** Counter record: time, steps, activity type, active kcal, distance cm, packed type/intensity. */
    private fun FitWriter.counters() = define(
        2, FitMsg.MONITORING,
        listOf(FieldDef(253, 4, UINT32), FieldDef(3, 4, UINT32), FieldDef(5, 1, ENUM), FieldDef(19, 2, UINT16),
            FieldDef(2, 4, UINT32), FieldDef(24, 1, BYTE)),
    )

    private fun FitWriter.c(t: Long, steps: Long?, type: Int?, kcal: Int? = null, distCm: Long? = null, intensity: Int? = null) =
        data(2, listOf(ft(t), steps, type, kcal, distCm, intensity?.let { (it shl 5) or ((type ?: 0) and 0x1F) }))

    private fun decode(b: ByteArray, zone: ZoneId? = null, carry: MonitoringCarry? = null): IngestBatch =
        (MonitoringDecoder.decode(ByteArrayInputStream(b), dev, zone, carry) as Outcome.Ok).value

    private fun List<ActivityMinute>.at(t: Long) = single { it.tSec == t }

    /**
     * A night started before a midnight sync: the monitoring file carries the watch's sleep-start event, which
     * becomes a zero-length piece that sets the night's start when the pieces are joined. Its `sleep_level`
     * markers are not kept, as Gadgetbridge keeps sleep stages from sleep files only.
     */
    @Test
    fun aMonitoringFileGivesTheSleepStartEventNotStages() {
        val t0 = Synth.T0
        val b = fit {
            define(1, FitMsg.SLEEP_LEVEL, listOf(FieldDef(253, 4, UINT32), FieldDef(0, 1, ENUM)))
            listOf(2, 3, 2).forEachIndexed { i, v -> data(1, listOf(ft(t0 + i * 60L), v)) }
            msg(2, FitMsg.EVENT, F(253, UINT32, ft(t0 - 600)), F(0, ENUM, 74), F(1, ENUM, 0))
        }
        val batch = decode(b)
        assertTrue(batch.sleepStages.isEmpty())
        assertEquals(listOf(SleepSession(dev, t0 - 600, t0 - 600, null)), batch.sleepSessions)
    }

    @Test
    fun cumulativeCountersBecomeMinuteDeltasPerActivityType() {
        val b = fit {
            counters()
            c(t0 + 60, 100, 6, kcal = 4, distCm = 7000, intensity = 1)
            c(t0 + 90, 150, 6, kcal = 6, distCm = 10_500)
            c(t0 + 120, 180, 6, kcal = 7, distCm = 12_600, intensity = 2)
            c(t0 + 180, 50, 1, kcal = 5, distCm = 9000, intensity = 3)
            c(t0 + 240, 200, 6, kcal = 8, distCm = 14_000)
        }
        val a = decode(b, ZoneOffset.UTC).activity
        assertEquals(listOf(t0, t0 + 60, t0 + 120, t0 + 180), a.map { it.tSec })
        assertEquals(ActivityMinute(dev, t0, 100, 40, 7000, 1, 6), a.at(t0))
        // Two records end in the minute starting at t0+60: (150-100) + (180-150).
        // The raw movement level is only still/moving: 2 is not a moderate minute.
        assertEquals(ActivityMinute(dev, t0 + 60, 80, 30, 5600, 1, 6), a.at(t0 + 60))
        // Running has its own counter.
        assertEquals(ActivityMinute(dev, t0 + 120, 50, 50, 9000, 1, 1), a.at(t0 + 120))
        assertEquals(20, a.at(t0 + 180).steps)
        assertEquals(10, a.at(t0 + 180).activeKcalX10)
        assertEquals(250, a.sumOf { it.steps })
    }

    /**
     * Intensity minutes are the watch's own (fields 33/34), not the movement level: a walk at level 4
     * with nothing credited counts nothing; a message crediting 2 moderate and 1 vigorous marks the three
     * minutes before it (vigorous last).
     */
    @Test
    fun intensityMinutesAreTheOnesTheWatchCredited() {
        val b = fit {
            define(
                3, FitMsg.MONITORING,
                listOf(FieldDef(253, 4, UINT32), FieldDef(3, 4, UINT32), FieldDef(24, 1, BYTE), FieldDef(33, 2, UINT16), FieldDef(34, 2, UINT16)),
            )
            data(3, listOf(ft(t0 + 60), 100L, 4 shl 5, null, null))
            data(3, listOf(ft(t0 + 600), 900L, 5 shl 5, 2, 1))
        }
        val a = decode(b, ZoneOffset.UTC).activity
        assertEquals(1, a.at(t0).intensity)
        assertEquals(IntensityLevel.VIGOROUS, a.at(t0 + 540).intensity)
        assertEquals(IntensityLevel.MODERATE, a.at(t0 + 480).intensity)
        assertEquals(IntensityLevel.MODERATE, a.at(t0 + 420).intensity)
        assertEquals(800, a.at(t0 + 540).steps)
        assertEquals(0, a.at(t0 + 420).steps)
        assertEquals(3, a.count { it.intensity >= IntensityLevel.MODERATE })
    }

    /** Monitoring record with heart rate and the watch's credited minutes: time, steps, hr, moderate, vigorous. */
    private fun FitWriter.creditDef() = define(
        4, FitMsg.MONITORING,
        listOf(FieldDef(253, 4, UINT32), FieldDef(3, 4, UINT32), FieldDef(27, 1, UINT8), FieldDef(33, 2, UINT16), FieldDef(34, 2, UINT16)),
    )

    /** Intensity minutes as Garmin Connect counts them: moderate 1, vigorous 2. */
    private fun List<ActivityMinute>.weighted() =
        sumOf { if (it.intensity >= IntensityLevel.VIGOROUS) 2L else if (it.intensity == IntensityLevel.MODERATE) 1L else 0L }

    /** An office day: a raised heart rate (up to 125 bpm) at the desk and some steps, nothing credited: zero. */
    @Test
    fun anOfficeDayWithARaisedHeartRateHasNoIntensityMinutes() {
        val b = fit {
            creditDef()
            var steps = 0L
            for (m in 1..480) {
                steps += if (m % 30 == 0) 40 else 0
                data(4, listOf(ft(t0 + m * 60L), steps, 85 + (m % 41), null, null))
            }
        }
        assertEquals(0L, decode(b, ZoneOffset.UTC).activity.weighted())
    }

    /** A 30-minute brisk walk credited as 30 moderate minutes counts 30; a 20-minute run credited vigorous counts 40. */
    @Test
    fun walksAndRunsCountWhatTheWatchCredited() {
        val walk = fit {
            creditDef()
            data(4, listOf(ft(t0 + 60), 10L, 80, null, null))
            // The watch reports in steps: 10 minutes credited at each of three messages.
            data(4, listOf(ft(t0 + 660), 1200L, 112, 10, null))
            data(4, listOf(ft(t0 + 1260), 2400L, 115, 10, null))
            data(4, listOf(ft(t0 + 1860), 3600L, 114, 10, null))
        }
        assertEquals(30L, decode(walk, ZoneOffset.UTC).activity.weighted())
        val run = fit {
            creditDef()
            data(4, listOf(ft(t0 + 60), 10L, 90, null, null))
            data(4, listOf(ft(t0 + 1260), 3000L, 160, null, 20))
        }
        val a = decode(run, ZoneOffset.UTC).activity
        assertEquals(20, a.count { it.intensity == IntensityLevel.VIGOROUS })
        assertEquals(40L, a.weighted())
    }

    /**
     * Credits close together used to land on the same minutes and get lost (5 + 5 counted 6); every credited
     * minute now gets its own minute, and none goes before the file's first message (that minute belongs to the
     * previous file, whose row would be replaced).
     */
    @Test
    fun creditsCloseTogetherAreAllKeptAndStayInsideTheFile() {
        val b = fit {
            creditDef()
            data(4, listOf(ft(t0 + 120), 100L, 120, 5, null))
            data(4, listOf(ft(t0 + 180), 200L, 125, 5, null))
        }
        val a = decode(b, ZoneOffset.UTC).activity
        assertEquals(10L, a.weighted())
        assertTrue(a.filter { it.intensity >= IntensityLevel.MODERATE }.all { it.tSec >= t0 + 60 })
    }

    @Test
    fun countersResetAtLocalMidnightAndTheMidnightRecordBelongsToTheDayBefore() {
        val zone = ZoneOffset.ofHours(-6)
        val midnight = t0 + 6 * 3600 // local midnight
        val b = fit {
            counters()
            c(midnight - 600, 5000, 6)
            c(midnight, 5100, 6)
            c(midnight + 900, 30, 6)
            c(midnight + 1800, 80, 6)
        }
        val a = decode(b, zone).activity
        assertEquals(100, a.at(midnight - 60).steps) // the 23:59 minute
        assertEquals(30, a.at(midnight + 840).steps)
        assertEquals(50, a.at(midnight + 1740).steps)
        val day1 = Day.of(midnight - 1, zone)
        assertEquals(5100, a.filter { Day.of(it.tSec, zone) == day1 }.sumOf { it.steps })
        assertEquals(80, a.filter { Day.of(it.tSec, zone) != day1 }.sumOf { it.steps })
    }

    @Test
    fun timeZoneComesFromMonitoringInfoWhenNoZoneIsGiven() {
        val midnight = t0 + 6 * 3600
        val b = fit {
            msg(1, FitMsg.MONITORING_INFO, F(253, UINT32, ft(midnight - 3600)), F(0, UINT32, ft(midnight - 3600) - 6 * 3600))
            counters()
            c(midnight - 600, 5000, 6)
            c(midnight + 900, 30, 6)
        }
        assertEquals(30, decode(b).activity.at(midnight + 840).steps) // reset seen at local (not UTC) midnight
        // With UTC forced, the same data looks like a decrease within one day: no steps.
        assertEquals(0, decode(b, ZoneOffset.UTC).activity.at(midnight + 840).steps)
    }

    @Test
    fun counterGoingDownWithinADayAddsNothingAndRebases() {
        val b = fit {
            counters()
            c(t0 + 3600, 500, 6)
            c(t0 + 3660, 400, 6)
            c(t0 + 3720, 450, 6)
        }
        val a = decode(b, ZoneOffset.UTC).activity
        assertEquals(listOf(500, 0, 50), a.map { it.steps })
    }

    @Test
    fun carryAvoidsDoubleCountingAcrossFiles() {
        val first = fit { counters(); c(t0 + 3600, 900, 6) }
        val second = fit { counters(); c(t0 + 7200, 1000, 6) }
        val carry = MonitoringCarry()
        decode(first, ZoneOffset.UTC, carry)
        assertEquals(100, decode(second, ZoneOffset.UTC, carry).activity.single().steps)
        assertEquals(1000, decode(second, ZoneOffset.UTC).activity.single().steps)
    }

    /**
     * Field data 2026-11-27: a reconnect started a fresh carry, and the next file's first message (11,564
     * steps since midnight) landed in one minute on top of the 11,222 already stored. A carry saved as text
     * and restored into a new instance (new driver or app restart) keeps counting from where it was.
     */
    @Test
    fun carrySavedAsTextSurvivesAReconnect() {
        val first = fit { counters(); c(t0 + 3600, 11_222, 6, kcal = 756, distCm = 900_000); c(t0 + 3660, 40, 8) }
        val second = fit { counters(); c(t0 + 7200, 11_564, 6, kcal = 945, distCm = 920_730) }
        val before = MonitoringCarry()
        decode(first, ZoneOffset.UTC, before)
        val restored = MonitoringCarry().apply { restore(before.encode()) }
        val m = decode(second, ZoneOffset.UTC, restored).activity.single()
        assertEquals(342, m.steps)
        assertEquals(1890, m.activeKcalX10)
        assertEquals(20_730, m.distanceCm)
        assertEquals(before.encode(), MonitoringCarry().apply { restore(before.encode()) }.encode())
    }

    @Test
    fun malformedSavedCarryIsIgnoredPartByPart() {
        val carry = MonitoringCarry()
        carry.restore("6:1:2:3:4;junk;7:1:x:3:4;8:1:-5:0:0")
        assertEquals("6:1:2:3:4", carry.encode())
        carry.restore(null)
        assertEquals("", carry.encode())
    }

    @Test
    fun carryIsNotUpdatedOnFailure() {
        val carry = MonitoringCarry()
        decode(fit { counters(); c(t0 + 3600, 900, 6) }, ZoneOffset.UTC, carry)
        val broken = fit { counters(); c(t0 + 7200, 5000, 6) }
        assertTrue(MonitoringDecoder.decode(ByteArrayInputStream(broken.copyOf(broken.size - 5)), dev, ZoneOffset.UTC, carry) is Outcome.Fail)
        val next = fit { counters(); c(t0 + 7300, 1000, 6) }
        assertEquals(100, decode(next, ZoneOffset.UTC, carry).activity.single().steps)
    }

    @Test
    fun cycles16IsUsedWhenFullCyclesAreMissing() {
        val b = fit {
            counters()
            c(t0 + 60, 65_530, 6)
            define(3, FitMsg.MONITORING, listOf(FieldDef(253, 4, UINT32), FieldDef(9, 2, UINT16), FieldDef(5, 1, ENUM)))
            data(3, listOf(ft(t0 + 120), (65_540L and 0xFFFF), 6)) // wrapped past 0xFFFF
        }
        val a = decode(b, ZoneOffset.UTC).activity
        assertEquals(10, a.at(t0 + 60).steps)
    }

    @Test
    fun heartRateFromTimestamp16IsTheLastValuePerMinute() {
        val base = (ft(t0) and 0xFFFF.toLong().inv()) + 0xFFC0 // close to a 16-bit rollover
        val baseEpoch = app.selfwatch.fit.io.FitTime.toEpoch(base)
        val b = fit {
            msg(1, FitMsg.MONITORING, F(253, UINT32, base), F(27, UINT8, 58))
            define(3, FitMsg.MONITORING, listOf(FieldDef(26, 2, UINT16), FieldDef(27, 1, UINT8)))
            data(3, listOf((base + 30) and 0xFFFF, 60))
            data(3, listOf((base + 50) and 0xFFFF, 62))
            data(3, listOf((base + 70) and 0xFFFF, 65)) // past the rollover
            data(3, listOf((base + 80) and 0xFFFF, 0)) // 0 = no reading
        }
        val batch = decode(b, ZoneOffset.UTC)
        assertTrue(batch.activity.isEmpty())
        val hr = batch.metrics.filter { it.kind == MetricKind.HEART_RATE }
        val m0 = Math.floorDiv(baseEpoch, 60L) * 60
        val expected = mutableMapOf<Long, Int>()
        for ((dt, v) in listOf(0L to 58, 30L to 60, 50L to 62, 70L to 65)) expected[Math.floorDiv(baseEpoch + dt, 60L) * 60] = v
        assertEquals(expected.toSortedMap().toList(), hr.map { it.tSec to it.value })
        assertTrue(hr.first().tSec == m0)
    }

    @Test
    fun otherMetricsAreExtracted() {
        val b = fit {
            msg(1, FitMsg.STRESS_LEVEL, F(0, SINT16, 35), F(1, UINT32, ft(t0 + 180)))
            msg(1, FitMsg.STRESS_LEVEL, F(0, SINT16, -1), F(1, UINT32, ft(t0 + 360)))
            msg(2, FitMsg.RESPIRATION_RATE, F(253, UINT32, ft(t0 + 600)), F(0, SINT16, 1550))
            msg(2, FitMsg.RESPIRATION_RATE, F(253, UINT32, ft(t0 + 660)), F(0, SINT16, -200))
            msg(3, FitMsg.SPO2_DATA, F(253, UINT32, ft(t0 + 900)), F(0, UINT8, 95), F(1, UINT8, 3))
            msg(4, FitMsg.MONITORING_HR_DATA, F(253, UINT32, ft(t0 + 1200)), F(0, UINT8, 52), F(1, UINT8, 50))
            msg(5, FitMsg.SKIN_TEMP_OVERNIGHT, F(253, UINT32, ft(t0 + 1500)), F(1, FLOAT32, -0.35))
            msg(6, FitMsg.HRV_VALUE, F(253, UINT32, ft(t0 + 1800)), F(0, UINT16, 45 * 128 + 10))
        }
        val m = decode(b, ZoneOffset.UTC).metrics.map { Triple(it.kind, it.tSec - t0, it.value) }
        assertEquals(
            listOf(
                Triple(MetricKind.STRESS, 180L, 35),
                Triple(MetricKind.RESPIRATION, 600L, 155),
                Triple(MetricKind.SPO2, 900L, 95),
                Triple(MetricKind.RESTING_HR, 1200L, 50),
                Triple(MetricKind.SKIN_TEMP_DELTA, 1500L, -35),
                Triple(MetricKind.HRV_RMSSD, 1800L, 45),
            ),
            m,
        )
    }

    @Test
    fun energyLevelComesFromTheStressMessage() {
        // The vivoactive 5 sends stress_level with fields 0 to 4; field 3 is the energy level.
        val b = fit {
            msg(1, FitMsg.STRESS_LEVEL, F(0, SINT16, 30), F(1, UINT32, ft(t0 + 180)), F(2, SINT8, 25), F(3, SINT8, 72))
            msg(1, FitMsg.STRESS_LEVEL, F(0, SINT16, -2), F(1, UINT32, ft(t0 + 360)), F(2, SINT8, 25), F(3, SINT8, 70))
            msg(1, FitMsg.STRESS_LEVEL, F(0, SINT16, 31), F(1, UINT32, ft(t0 + 540)), F(2, SINT8, 25), F(3, SINT8, -1))
        }
        val m = decode(b, ZoneOffset.UTC).metrics.map { Triple(it.kind, it.tSec - t0, it.value) }
        assertEquals(
            listOf(
                Triple(MetricKind.STRESS, 180L, 30),
                Triple(MetricKind.ENERGY_LEVEL, 180L, 72),
                Triple(MetricKind.ENERGY_LEVEL, 360L, 70),
                Triple(MetricKind.STRESS, 540L, 31),
            ),
            m,
        )
    }

    @Test
    fun syntheticDayTotalsMatch() {
        val (bytes, stepsDay) = Synth.monitoringDay()
        val batch = MonitoringDecoder.decode(ByteArrayInputStream(bytes), dev).valueOrNull()!!
        val zone = ZoneOffset.ofTotalSeconds(Synth.TZ_SEC)
        val day = Day.of(Synth.T0 - Synth.TZ_SEC + 1, zone)
        assertEquals(stepsDay, batch.activity.filter { Day.of(it.tSec, zone) == day }.sumOf { it.steps })
        assertTrue(batch.activity.any { Day.of(it.tSec, zone) != day && it.steps > 0 })
        assertEquals(1500 * 5, batch.activity.filter { it.activityType == 1 }.sumOf { it.steps })
        assertTrue(batch.metrics.count { it.kind == MetricKind.HEART_RATE } > 700)
        assertTrue(batch.metrics.any { it.kind == MetricKind.STRESS })
        assertTrue(batch.metrics.any { it.kind == MetricKind.SPO2 })
        assertEquals(50, batch.metrics.single { it.kind == MetricKind.RESTING_HR }.value)
        assertNull(batch.key)
    }

    @Test
    fun restingMetabolicRateBecomesOneSamplePerLocalDay() {
        val (bytes, _) = Synth.monitoringDay()
        val localMidnight = Synth.T0 - Synth.TZ_SEC
        // The file's own offset (monitoring_info.local_timestamp − timestamp) finds the local day.
        val own = MonitoringDecoder.decode(ByteArrayInputStream(bytes), dev).valueOrNull()!!
        assertEquals(
            listOf(MetricSample(dev, MetricKind.RESTING_KCAL, localMidnight, 1650)),
            own.metrics.filter { it.kind == MetricKind.RESTING_KCAL },
        )
        // A zone given by the caller wins; UTC puts the 06:00Z message on the UTC day.
        val utc = MonitoringDecoder.decode(ByteArrayInputStream(bytes), dev, ZoneOffset.UTC, null).valueOrNull()!!
        assertEquals(listOf(Synth.T0), utc.metrics.filter { it.kind == MetricKind.RESTING_KCAL }.map { it.tSec })
    }

    @Test
    fun missingOrInvalidRestingMetabolicRateIsSkipped() {
        val b = fit {
            msg(1, FitMsg.MONITORING_INFO, F(253, UINT32, ft(t0)), F(5, UINT16, 0))
            counters()
            c(t0 + 60, 100, 6)
        }
        assertTrue(decode(b, ZoneOffset.UTC).metrics.none { it.kind == MetricKind.RESTING_KCAL })
    }

    @Test
    fun truncatedFileFails() {
        val (bytes, _) = Synth.monitoringDay()
        assertTrue(MonitoringDecoder.decode(ByteArrayInputStream(bytes.copyOf(bytes.size / 2)), dev) is Outcome.Fail)
    }
}
