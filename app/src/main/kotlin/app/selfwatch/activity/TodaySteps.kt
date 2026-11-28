/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.activity

import app.selfwatch.model.health.DaySummary
import app.selfwatch.model.time.Clock
import app.selfwatch.model.time.Day
import app.selfwatch.service.live.LiveReading
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The one source of today's step count for every display (rings, goal lines, step cards, trends): the
 * synced total, or the watch's live count when that is from today and higher (the watch counts ahead of
 * the last sync). Past days keep their synced totals. Live counts are never written to the database.
 *
 * The live count is the newest reading this process heard ([LiveVitals][app.selfwatch.watch.LiveVitals]
 * feeds [onReading]); asking the watch for live readings stays with the cards that show them, so this adds
 * no watch battery cost.
 */
object TodaySteps {
    private val latest = MutableStateFlow<LiveReading?>(null)

    /** The newest live reading (null until one arrives). */
    val reading: StateFlow<LiveReading?> = latest.asStateFlow()

    /** Emits whenever the live step count changes (displays of today's steps reload on it). */
    val changes: Flow<Int?> = latest.map { it?.steps }.distinctUntilChanged()

    /** A new live reading from the watch. */
    fun onReading(r: LiveReading?) {
        latest.value = r
    }

    /**
     * Today's steps to show: the live count in [live] when it is from today ([todayStartSec] on), never
     * lower than [stored] (that can be newer right after a sync); else [stored].
     */
    fun merge(stored: Int?, live: LiveReading?, todayStartSec: Long): Int? {
        val l = live?.steps?.takeIf { live.tSec >= todayStartSec } ?: return stored
        return maxOf(l, stored ?: 0)
    }

    /** The steps to show for [day]: [stored] merged with the newest live count when [day] is today. */
    fun of(stored: Int?, day: Day, clock: Clock): Int? {
        val today = clock.today()
        return if (day != today) stored else merge(stored, latest.value, today.startSec(clock.zone()))
    }

    /** [rows] with today's steps (when today has a row) merged with the newest live count. */
    fun patch(rows: List<DaySummary>, clock: Clock): List<DaySummary> {
        val today = clock.today()
        return rows.map { s -> if (s.day != today) s else of(s.steps, today, clock).let { if (it == s.steps) s else s.copy(steps = it) } }
    }

    /** [byDay] with today's entry merged with the newest live count (added when only live steps exist). */
    fun patch(byDay: Map<Day, Int>, clock: Clock): Map<Day, Int> {
        val today = clock.today()
        val v = of(byDay[today], today, clock) ?: return byDay
        return if (byDay[today] == v) byDay else byDay + (today to v)
    }
}
