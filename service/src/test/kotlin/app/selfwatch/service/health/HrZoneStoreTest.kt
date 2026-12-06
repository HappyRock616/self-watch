/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.health

import app.selfwatch.db.SettingKeys
import app.selfwatch.model.health.ActivityMinute
import app.selfwatch.model.health.DataSource
import app.selfwatch.model.health.HrZoneMath
import app.selfwatch.model.health.HrZoneMethod
import app.selfwatch.model.health.MaxHrOrigin
import app.selfwatch.model.health.MetricKind
import app.selfwatch.model.health.MetricSample
import app.selfwatch.model.health.Workout
import app.selfwatch.model.time.Day
import app.selfwatch.model.time.TimeRange
import app.selfwatch.service.ServiceDbTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HrZoneStoreTest : ServiceDbTest() {
    private val day = Day(20261122)

    private fun workout(dev: Long, start: Long, maxHr: Int) = Workout(
        id = 0, deviceId = dev, sport = 1, subSport = null, startSec = start, endSec = start + 1800, durationSec = 1800,
        distanceM = 5000, kcal = 300, avgHr = 140, maxHr = maxHr, ascentM = null, descentM = null, hasTrack = false,
        fitPath = null, trackPath = null, routePreview = null, source = DataSource.WATCH,
    )

    @Test
    fun nothingStoredMeansHeartRateReserveAndAPickedMaxIsKept() = runBlocking {
        val store = HrZoneStore(db, clock)
        assertEquals(HrZoneMethod.HRR, store.current().method)
        db.settings.set(HrZoneStore.METHOD_KEY, "max")
        assertEquals(HrZoneMethod.MAX_HR, store.current().method)
    }

    @Test
    fun aHigherWorkoutRaisesTheAutoMaximumButNotATypedOne() = runBlocking {
        val dev = addDevice()
        db.settings.set(SettingKeys.PROFILE_BIRTH_YEAR, "1983") // 220 − 43 = 177
        val store = HrZoneStore(db, clock)
        assertEquals(177 to MaxHrOrigin.AGE, store.current().let { it.maxHr to it.maxOrigin })
        db.workouts.insert(workout(dev, at(day, 7), maxHr = 186))
        // Older than a year: ignored.
        db.workouts.insert(workout(dev, at(day.plusDays(-400), 7), maxHr = 199))
        assertEquals(186 to MaxHrOrigin.WORKOUT, store.current().let { it.maxHr to it.maxOrigin })
        db.settings.set(HrZoneStore.MAX_HR_KEY, "175")
        assertEquals(175 to MaxHrOrigin.MANUAL, store.current().let { it.maxHr to it.maxOrigin })
    }

    @Test
    fun zonesNeverReMarkStoredMinutes() = runBlocking {
        val dev = addDevice()
        // Heart rate alone is never intensity: a raised heart rate while sitting must not count (Garmin counts the
        // watch's own credited minutes only).
        val t = at(day, 9)
        db.activity.insert(listOf(ActivityMinute(dev, t, 0, 0, 0, 0, null), ActivityMinute(dev, t + 60, 0, 0, 0, 0, null)))
        db.metrics.insert(listOf(MetricSample(dev, MetricKind.HEART_RATE, t, 110), MetricSample(dev, MetricKind.HEART_RATE, t + 60, 140)))
        val store = HrZoneStore(db, clock)
        // Applied by an older version (no rules tag): pending.
        db.settings.set(HrZoneStore.APPLIED_KEY, "max|90,108,126,144,162")
        assertTrue(store.historyPending())
        store.applyToHistory(SummaryBuilder(db, clock))
        assertFalse(store.historyPending())
        assertTrue(db.settings.get(HrZoneStore.APPLIED_KEY)!!.startsWith(HrZoneMath.RULES_VERSION + "|"))
        val levels = db.activity.minutes(TimeRange(t, t + 120)).map { it.intensity }
        assertEquals(listOf(0, 0), levels)
        // Drift of the auto values alone does not make it pending again.
        db.metrics.insert(listOf(MetricSample(dev, MetricKind.RESTING_HR, clock.nowSec() - 3600, 50)))
        assertFalse(store.historyPending())
    }

    @Test
    fun anOldMaxDefaultBecomesHeartRateReserveOnceOnTheUpdate() = runBlocking {
        val store = HrZoneStore(db, clock)
        // Saved under 0.0.4 (max was the default), applied without the rules tag.
        db.settings.set(HrZoneStore.METHOD_KEY, "max")
        db.settings.set(HrZoneStore.APPLIED_KEY, "max|90,108,126,144,162")
        assertTrue(store.upgradeOldDefault())
        assertEquals(HrZoneMethod.HRR, store.current().method)
        store.applyToHistory(SummaryBuilder(db, clock))
        // A max picked after the update stays.
        db.settings.set(HrZoneStore.METHOD_KEY, "max")
        assertFalse(store.upgradeOldDefault())
        assertEquals(HrZoneMethod.MAX_HR, store.current().method)
    }

    @Test
    fun zonesSetByHandKeepTheirMethodOnTheUpdate() = runBlocking {
        val store = HrZoneStore(db, clock)
        db.settings.set(HrZoneStore.METHOD_KEY, "max")
        db.settings.set(HrZoneStore.BOUNDS_KEY, "100,120,140,160,175")
        db.settings.set(HrZoneStore.APPLIED_KEY, "max|100,120,140,160,175")
        assertFalse(store.upgradeOldDefault())
    }

    @Test
    fun neverAppliedIsPending() = runBlocking {
        assertTrue(HrZoneStore(db, clock).historyPending())
    }
}
