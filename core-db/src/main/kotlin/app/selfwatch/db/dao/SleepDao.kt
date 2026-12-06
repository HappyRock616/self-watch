/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.db.dao

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import app.selfwatch.db.SelfWatchDb
import app.selfwatch.db.Table
import app.selfwatch.db.args
import app.selfwatch.db.bindIntOrNull
import app.selfwatch.db.bindLongOrNull
import app.selfwatch.db.intOrNull
import app.selfwatch.db.queryList
import app.selfwatch.db.queryOne
import app.selfwatch.db.read
import app.selfwatch.db.toTimeRange
import app.selfwatch.db.withStatement
import app.selfwatch.db.write
import app.selfwatch.model.health.SleepMarkers
import app.selfwatch.model.health.SleepSession
import app.selfwatch.model.health.SleepStage
import app.selfwatch.model.health.SleepStageSample
import app.selfwatch.model.time.Day
import app.selfwatch.model.time.DayRange
import app.selfwatch.model.time.TimeRange
import java.time.ZoneId

/** One night: the [session] (with its row [id]) and its [stages] as start samples ([SleepMarkers.toStarts]), oldest first. */
public data class SleepNight(val id: Long, val session: SleepSession, val stages: List<SleepStageSample>)

/**
 * Sleep sessions and stages (tables `sleep_session`, `sleep_stage`). A night belongs to the local day
 * it ends on (the wake-up day).
 */
public class SleepDao internal constructor(private val db: SelfWatchDb) {

    /**
     * Stores [session]; a session with the same device and start is updated in place (its id kept).
     * [importId] tags the row from an import batch (null for watch syncs). Returns the row id.
     */
    public suspend fun insertSession(session: SleepSession, importId: Long? = null): Long =
        db.write(setOf(Table.SLEEP_SESSION)) { insertSessionIn(it, session, importId) }

    /** Stores [stages] in one transaction (same device and time replaces), tagged with [importId] if given. Returns the count. */
    public suspend fun insertStages(stages: List<SleepStageSample>, importId: Long? = null): Int {
        if (stages.isEmpty()) return 0
        return db.write(setOf(Table.SLEEP_STAGE)) { insertStagesIn(it, stages, importId) }
    }

    /**
     * The main sleep that ended on [day] in [zone], or null: the longest **joined** night ending that day.
     *
     * A night can reach the phone in pieces: when the watch syncs at midnight, the part before
     * midnight comes in that sync's monitoring file and the rest in the morning's sleep file (Pixel 8
     * field test, 2026-11-26). Pieces of one device less than [JOIN_GAP_SEC] apart are joined (see
     * [join]), so the night starts when you fell asleep, not at midnight, and belongs to the day it ends.
     * The returned [SleepNight.id] is the longest piece's row (used to delete).
     */
    public suspend fun night(day: Day, zone: ZoneId): SleepNight? = db.read { d ->
        val r = day.toTimeRange(zone)
        val best = joinedIn(d, TimeRange(r.startSec, r.endSec))
            .filter { it.session.endSec >= r.startSec && it.session.endSec < r.endSec }
            .maxByOrNull { it.session.endSec - it.session.startSec } ?: return@read null
        val s = best.session
        SleepNight(best.id, s, startsIn(d, s))
    }

    /**
     * The stages of [session] as start samples: the stored end markers inside it (the one at its very end included)
     * read as Gadgetbridge reads them, each stage running from the previous marker or the session start
     * ([SleepMarkers.toStarts]).
     */
    public suspend fun stagesOf(session: SleepSession): List<SleepStageSample> = db.read { startsIn(it, session) }

    /** Joined sessions (naps included) that ended within [days] in [zone], oldest first (see [night]). */
    public suspend fun sessions(days: DayRange, zone: ZoneId): List<SleepSession> = db.read { d ->
        val r = days.toTimeRange(zone)
        joinedIn(d, r).map { it.session }.filter { it.endSec >= r.startSec && it.endSec < r.endSec }.sortedBy { it.endSec }
    }

    /** Stored stage markers (end markers, see [SleepMarkers]) of [deviceId] in [range], oldest first. */
    public suspend fun stages(range: TimeRange, deviceId: Long): List<SleepStageSample> = db.read { stagesIn(it, range, deviceId) }

    /**
     * Deletes the night of session [id]: every piece joined with it (see [night]) and the stages of its device across
     * the joined span, so a night that came in pieces leaves nothing behind. Returns true if it existed.
     */
    public suspend fun deleteSession(id: Long): Boolean = db.write(setOf(Table.SLEEP_SESSION, Table.SLEEP_STAGE)) { d ->
        val s = d.queryOne("$SELECT_SESSION WHERE id = ?", args(id), ::mapSession) ?: return@write false
        val rows = d.queryList(
            "$SELECT_SESSION WHERE device_id = ? AND end_sec >= ? AND start_sec < ? ORDER BY start_sec",
            args(s.deviceId, s.startSec - JOIN_LOOKAROUND_SEC, s.endSec + JOIN_LOOKAROUND_SEC),
        ) { c -> c.getLong(0) to mapSession(c) }
        val pieces = groups(rows).first { g -> g.any { it.first == id } }
        val start = pieces.minOf { it.second.startSec }
        val end = pieces.maxOf { it.second.endSec }
        // Stored stages are end markers (SleepMarkers): the night's are in (start, end].
        d.delete("sleep_stage", "device_id = ? AND t_sec > ? AND t_sec <= ?", args(s.deviceId, start, end))
        for ((pieceId, _) in pieces) d.delete("sleep_session", "id = ?", args(pieceId))
        true
    }

    internal companion object {
        /** Pieces of one device's sleep less than this apart are one night (a midnight sync splits a night with no gap). */
        internal const val JOIN_GAP_SEC: Long = 60 * 60

        /** A joined piece shorter than this is no night on its own (a lone sleep-start or sleep-stop event). */
        internal const val MIN_NIGHT_SEC: Long = 60

        /** How far around a range to look for pieces that join into a night ending inside it. */
        private const val JOIN_LOOKAROUND_SEC: Long = 24 * 3600

        /** A joined night: the longest piece's row [id] and the joined [session]. */
        internal data class Joined(val id: Long, val session: SleepSession)

        private fun joinedIn(d: SQLiteDatabase, range: TimeRange): List<Joined> {
            val rows = d.queryList(
                "$SELECT_SESSION WHERE end_sec >= ? AND start_sec < ? ORDER BY device_id, start_sec",
                args(range.startSec - JOIN_LOOKAROUND_SEC, range.endSec + JOIN_LOOKAROUND_SEC),
            ) { c -> c.getLong(0) to mapSession(c) }
            return join(rows)
        }

        /**
         * Joins [rows] (row id to session) of the same device whose gap is at most [JOIN_GAP_SEC]
         * (overlaps included) into one session from the earliest start to the latest end. The score
         * and id come from the longest piece (the sleep file's piece carries the watch's score).
         */
        internal fun join(rows: List<Pair<Long, SleepSession>>): List<Joined> = groups(rows).mapNotNull { g ->
            val start = g.minOf { it.second.startSec }
            val end = g.maxOf { it.second.endSec }
            // A lone sleep-start or sleep-stop event is a zero-length piece: it only extends a night it joins.
            if (end - start < MIN_NIGHT_SEC) return@mapNotNull null
            // The first longest piece, as before: ties keep the earlier one.
            val best = g.reduce { a, b -> if (b.second.endSec - b.second.startSec > a.second.endSec - a.second.startSec) b else a }
            Joined(best.first, SleepSession(best.second.deviceId, start, end, best.second.score))
        }

        /** [rows] split into the pieces of each night: per device, by start, a gap over [JOIN_GAP_SEC] starts a new night. */
        private fun groups(rows: List<Pair<Long, SleepSession>>): List<List<Pair<Long, SleepSession>>> {
            val out = ArrayList<List<Pair<Long, SleepSession>>>()
            for ((_, group) in rows.groupBy { it.second.deviceId }) {
                var cur = ArrayList<Pair<Long, SleepSession>>()
                var end = 0L
                for (row in group.sortedBy { it.second.startSec }) {
                    if (cur.isNotEmpty() && row.second.startSec - end > JOIN_GAP_SEC) {
                        out += cur
                        cur = ArrayList()
                    }
                    end = if (cur.isEmpty()) row.second.endSec else maxOf(end, row.second.endSec)
                    cur += row
                }
                if (cur.isNotEmpty()) out += cur
            }
            return out
        }

        private const val SELECT_SESSION = "SELECT id, device_id, start_sec, end_sec, score FROM sleep_session"

        private fun mapSession(c: Cursor): SleepSession = SleepSession(c.getLong(1), c.getLong(2), c.getLong(3), c.intOrNull(4))

        private fun startsIn(d: SQLiteDatabase, s: SleepSession): List<SleepStageSample> {
            // Markers in (start, end]: the marker at the session end closes the last stage.
            val markers = d.queryList(
                "SELECT t_sec, stage FROM sleep_stage WHERE device_id = ? AND t_sec > ? AND t_sec <= ? ORDER BY t_sec",
                args(s.deviceId, s.startSec, s.endSec),
            ) { c -> SleepStageSample(s.deviceId, c.getLong(0), SleepStage.fromCode(c.getInt(1)) ?: SleepStage.UNMEASURABLE) }
            return SleepMarkers.toStarts(markers, s.startSec, s.endSec)
        }

        private fun stagesIn(d: SQLiteDatabase, range: TimeRange, deviceId: Long): List<SleepStageSample> = d.queryList(
            "SELECT t_sec, stage FROM sleep_stage WHERE device_id = ? AND t_sec >= ? AND t_sec < ? ORDER BY t_sec",
            args(deviceId, range.startSec, range.endSec),
        ) { c -> SleepStageSample(deviceId, c.getLong(0), SleepStage.fromCode(c.getInt(1)) ?: SleepStage.UNMEASURABLE) }

        internal fun insertSessionIn(d: SQLiteDatabase, s: SleepSession, importId: Long? = null): Long {
            val inserted = d.withStatement(
                "INSERT OR IGNORE INTO sleep_session (device_id, start_sec, end_sec, score, import_id) VALUES (?, ?, ?, ?, ?)",
            ) { st ->
                st.bindLong(1, s.deviceId)
                st.bindLong(2, s.startSec)
                st.bindLong(3, s.endSec)
                st.bindIntOrNull(4, s.score)
                st.bindLongOrNull(5, importId)
                st.executeInsert()
            }
            if (inserted != -1L) return inserted
            // Never shorter and never losing a score: a zero-length piece from a lone sleep-start event (or a file read
            // again) must not undo the night stored with the same start.
            d.withStatement("UPDATE sleep_session SET end_sec = MAX(end_sec, ?), score = COALESCE(?, score) WHERE device_id = ? AND start_sec = ?") { st ->
                st.bindLong(1, s.endSec)
                st.bindIntOrNull(2, s.score)
                st.bindLong(3, s.deviceId)
                st.bindLong(4, s.startSec)
                st.executeUpdateDelete()
            }
            return d.queryOne("SELECT id FROM sleep_session WHERE device_id = ? AND start_sec = ?", args(s.deviceId, s.startSec)) {
                it.getLong(0)
            } ?: error("sleep session vanished")
        }

        internal fun insertStagesIn(d: SQLiteDatabase, stages: List<SleepStageSample>, importId: Long? = null): Int {
            d.withStatement("INSERT OR REPLACE INTO sleep_stage (device_id, t_sec, stage, import_id) VALUES (?, ?, ?, ?)") { st ->
                for (s in stages) {
                    st.bindLong(1, s.deviceId)
                    st.bindLong(2, s.tSec)
                    st.bindLong(3, s.stage.code.toLong())
                    st.bindLongOrNull(4, importId)
                    st.executeInsert()
                }
            }
            return stages.size
        }
    }
}
