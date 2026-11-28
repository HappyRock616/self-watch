/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.activity

import android.app.Application
import app.selfwatch.activity.cards.ActivityGoalsCard
import app.selfwatch.activity.cards.LiveCard
import app.selfwatch.activity.cards.StepsTodayCard
import app.selfwatch.activity.cards.StreaksCard
import app.selfwatch.activity.cards.TodayRingsCard
import app.selfwatch.body.TestDb
import app.selfwatch.cards.CardEnv
import app.selfwatch.cards.GoalMetric
import app.selfwatch.db.SelfWatchDb
import app.selfwatch.model.fake.FakeClock
import app.selfwatch.model.health.DaySummary
import app.selfwatch.model.time.Day
import app.selfwatch.service.live.LiveReading
import app.selfwatch.ui.format.Units
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneId

/** Today's steps: every display takes max(synced, today's live count); past days keep their synced totals. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TodayStepsTest {
    private val ctx: Application = RuntimeEnvironment.getApplication()
    private val zone: ZoneId = ZoneId.of("America/Detroit")
    private val today = Day(20261125)
    private val start = today.startSec(zone)
    private val clock = FakeClock(start + 20 * 3_600, zone)

    private fun env(db: SelfWatchDb) = CardEnv(db, clock, today, Units.METRIC)

    private fun live(steps: Int?, tSec: Long = start + 19 * 3_600) = LiveReading(1, 70, null, steps, null, tSec)

    private fun summary(day: Day, steps: Int?) =
        DaySummary(day, -300, steps, null, null, null, null, null, null, null, null, null, null, null, null, null)

    @Before
    @After
    fun noLiveReading() = TodaySteps.onReading(null)

    @Test
    fun mergeTakesTheHigherOfSyncedAndTodaysLive() {
        assertEquals(10_400, TodaySteps.merge(9_100, live(10_400), start))
        // Never below the synced count; yesterday's live count is ignored.
        assertEquals(9_100, TodaySteps.merge(9_100, live(8_000), start))
        assertEquals(9_100, TodaySteps.merge(9_100, live(12_000, start - 60), start))
        assertEquals(500, TodaySteps.merge(null, live(500), start))
        assertNull(TodaySteps.merge(null, live(null), start))
        assertNull(TodaySteps.merge(null, null, start))
    }

    @Test
    fun onlyTodayUsesTheLiveCount() {
        TodaySteps.onReading(live(10_400))
        assertEquals(10_400, TodaySteps.of(9_100, today, clock))
        assertEquals(6_000, TodaySteps.of(6_000, today.plusDays(-1), clock))
        val rows = TodaySteps.patch(listOf(summary(today.plusDays(-1), 6_000), summary(today, 9_100)), clock)
        assertEquals(listOf(6_000, 10_400), rows.map { it.steps })
        assertEquals(mapOf(today.plusDays(-1) to 6_000, today to 10_400), TodaySteps.patch(mapOf(today.plusDays(-1) to 6_000), clock))
    }

    @Test
    fun everyStepDisplayShowsTheLiveCountForToday() = runBlocking {
        val db = TestDb.fresh(ctx)
        db.summaries.upsertDay(summary(today, 9_100), clock.nowSec())
        db.summaries.upsertDay(summary(today.plusDays(-1), 12_000), clock.nowSec())
        assertEquals(9_100, StepsTodayCard.load(env(db)).steps)

        TodaySteps.onReading(live(10_400))
        val steps = StepsTodayCard.load(env(db))
        assertEquals(10_400, steps.steps)
        assertEquals(12_000, steps.week[5])
        assertEquals(10_400, TodayRingsCard.load(env(db)).steps)
        assertEquals(10_400, ActivityGoalsCard.load(env(db)).lines.first { it.metric == GoalMetric.STEPS }.done)
        assertEquals(10_400, TodayLoader(db, clock).steps(today).today)
        assertEquals(10_400, LiveCard.load(env(db)).steps)
        assertEquals(10_400, BodyLoaderSteps.of(db, clock))
        // 10,400 beats the default 7,500 goal: today's dot is met.
        assertEquals(1.0, StreaksCard.load(env(db)).extras[StreaksCard.DOTS - 1]!!, 0.0)
        // The daily chart's today bar too; yesterday unchanged.
        val chart = DailyActivityOverlay.load(db, clock)
        assertEquals(10_400, chart.steps.last())
        assertEquals(12_000, chart.steps[chart.size - 2])
        // Nothing written to the database.
        assertEquals(9_100, db.summaries.day(today)?.steps)
    }

    @Test
    fun theStepsCardShowsLiveOnlyWhenItIsLive() {
        assertTrue(StepsTodayCard.liveSteps)
        // A fresh live reading below today's count does not lower the Live card.
        assertEquals(10_400, LiveCard.shown(LiveCard.Data(null, null, 10_400, emptyMap()), live(9_000, clock.nowSec() - 5), clock.nowSec()).steps)
    }

    /** BodyLoader.steps(), today's steps on the Body side. */
    private object BodyLoaderSteps {
        suspend fun of(db: SelfWatchDb, clock: FakeClock): Int? = app.selfwatch.body.BodyLoader(db, clock).steps().steps
    }
}
