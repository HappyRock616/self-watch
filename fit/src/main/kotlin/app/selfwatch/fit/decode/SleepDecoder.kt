/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.fit.decode

import app.selfwatch.fit.io.FitReader
import app.selfwatch.model.health.SleepSession
import app.selfwatch.model.health.SleepStage
import app.selfwatch.model.health.SleepStageSample
import app.selfwatch.model.log.SwLog
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.watch.IngestBatch
import java.io.InputStream

/**
 * Decodes sleep files (`GARMIN/Sleep`, file type 49) into stage samples, one sleep session with its
 * score, and the metrics recorded overnight (SpO2, respiration, stress, HRV, skin temperature).
 *
 * **Rules**
 * - `sleep_level` values map 0 unmeasurable, 1 awake, 2 light, 3 deep, 4 REM to [SleepStage]. They are stored as
 *   the watch sends them: **end markers**, each the stage that ended at its time (see
 *   [app.selfwatch.model.health.SleepMarkers]); they are read as stages only once the night's span is known.
 * - Session start and end: the watch's sleep events (`event` 21, event 74, type 0 start / 1 stop) when the file
 *   has both, as Gadgetbridge builds sleep sessions; otherwise `sleep_summary` (411) or `daily_sleep` (384)
 *   (community-documented messages); otherwise from the first to the last marker. A lone start or stop event
 *   becomes a zero-length piece that only extends the night it joins (`SleepDao.night`).
 * - Score: `sleep_assessment.overall_sleep_score`, else the summary score.
 *
 * Ref: Gadgetbridge 160beab41 devices/garmin/GarminSleepSessionProvider.kt (sessions from event 74 start/stop,
 * stage samples are upper bounds), service/devices/garmin/fit/FitImporter.java (events from every file; sleep
 * stage samples kept from sleep files only)
 */
object SleepDecoder {
    private const val TAG = "SleepDecoder"

    /** Decodes [file] for the watch [deviceId]. */
    fun decode(file: InputStream, deviceId: Long): Outcome<IngestBatch> {
        val metrics = MetricExtractor(deviceId)
        val stages = LinkedHashMap<Long, SleepStageSample>()
        var score: Int? = null
        var summaryScore: Int? = null
        var start: Long? = null
        var end: Long? = null
        val events = ArrayList<Pair<Long, Boolean>>()
        val result = FitReader(file).read { rec ->
            if (metrics.accept(rec)) return@read
            when (rec.global) {
                FitMsg.SLEEP_LEVEL -> stageOf(rec, deviceId)?.let { stages[it.tSec] = it }
                FitMsg.EVENT -> sleepEvent(rec)?.let { events += it }
                FitMsg.SLEEP_ASSESSMENT -> rec.int(6)?.takeIf { it in 0..100 }?.let { score = it }
                FitMsg.SLEEP_SUMMARY -> {
                    rec.int(0)?.takeIf { it in 0..100 }?.let { summaryScore = it }
                    val s = rec.time(10)
                    val e = rec.time(8)
                    if (s != null && e != null && e > s) { start = s; end = e }
                }
                FitMsg.DAILY_SLEEP -> {
                    if (summaryScore == null) rec.int(2)?.takeIf { it in 0..100 }?.let { summaryScore = it }
                    val s = rec.time(9)
                    val e = rec.time(11)
                    if (start == null && s != null && e != null && e > s) { start = s; end = e }
                }
            }
        }
        return when (result) {
            is Outcome.Fail -> result
            is Outcome.Ok -> {
                if (!result.value.crcOk) SwLog.w(TAG, "sleep file CRC mismatch; using its data anyway")
                val samples = stages.values.sortedBy { it.tSec }
                val s0 = start
                val e0 = end
                val sc = score ?: summaryScore
                val fromEvents = piecesFromEvents(events, deviceId, sc)
                val sessions = when {
                    fromEvents.any { it.endSec > it.startSec } -> fromEvents
                    s0 != null && e0 != null -> listOf(SleepSession(deviceId, s0, e0, sc)) + fromEvents
                    else -> sessionFor(samples, deviceId, sc) + fromEvents
                }
                Outcome.Ok(IngestBatch(key = null, metrics = metrics.result(), sleepStages = samples, sleepSessions = sessions))
            }
        }
    }

    /**
     * The stage marker in a `sleep_level` record (the stage that ended at its time), or null. Only sleep files'
     * markers are kept, as Gadgetbridge keeps them (FitImporter persists sleep stage samples for sleep files only).
     * A sleep file whose first marker is just after midnight still covers the night from its start: that marker
     * ends the first stage, which began at the sleep-start event.
     */
    internal fun stageOf(rec: app.selfwatch.fit.io.FitRecord, deviceId: Long): SleepStageSample? {
        // Ref: Gadgetbridge 160beab41 FitCodeGenerator/src/main/resources/fit_profile.json (SleepLevel enum: 0 UNMEASURABLE, 1 AWAKE, 2 LIGHT, 3 DEEP, 4 REM)
        val t = rec.tSec ?: return null
        val stage = when (rec.int(0)) {
            0 -> SleepStage.UNMEASURABLE
            1 -> SleepStage.AWAKE
            2 -> SleepStage.LIGHT
            3 -> SleepStage.DEEP
            4 -> SleepStage.REM
            else -> return null
        }
        return SleepStageSample(deviceId, t, stage)
    }

    /**
     * One session from the first marker to the last, or none: the fallback when a sleep file has neither sleep
     * events nor a summary. The last marker ends the night; what came before the first marker is unknown (the
     * pieces of a night are joined when read, `SleepDao.night`, so a sleep-start event in another file still sets
     * the start).
     */
    internal fun sessionFor(samples: List<SleepStageSample>, deviceId: Long, score: Int?): List<SleepSession> {
        if (samples.isEmpty()) return emptyList()
        val sorted = samples.sortedBy { it.tSec }
        return listOf(SleepSession(deviceId, sorted.first().tSec, sorted.last().tSec, score))
    }

    /** A sleep event in an `event` record: (time, true for start / false for stop), or null for other events. */
    internal fun sleepEvent(rec: app.selfwatch.fit.io.FitRecord): Pair<Long, Boolean>? {
        // FIT event 74 = sleep; event_type 0 = start, 1 = stop (Ref: Gadgetbridge GarminEventSampleProvider.getSleepEvents,
        // GarminSleepSessionProvider eventType 0 / 1).
        if (rec.int(F_EVENT) != EVENT_SLEEP) return null
        val t = rec.tSec ?: return null
        return when (rec.int(F_EVENT_TYPE)) {
            0 -> t to true
            1 -> t to false
            else -> null
        }
    }

    /**
     * Sleep sessions from sleep events in file order: each start with the next stop is a session; a start or stop
     * with no partner is a zero-length piece at its time, which only extends the night it joins.
     */
    internal fun piecesFromEvents(events: List<Pair<Long, Boolean>>, deviceId: Long, score: Int?): List<SleepSession> {
        val out = ArrayList<SleepSession>()
        var open: Long? = null
        for ((t, isStart) in events.sortedBy { it.first }) {
            if (isStart) {
                open?.let { out += SleepSession(deviceId, it, it, null) }
                open = t
            } else {
                val s = open
                out += if (s != null && t > s) SleepSession(deviceId, s, t, score) else SleepSession(deviceId, t, t, null)
                open = null
            }
        }
        open?.let { out += SleepSession(deviceId, it, it, null) }
        return out
    }

    private const val F_EVENT = 0
    private const val F_EVENT_TYPE = 1
    private const val EVENT_SLEEP = 74
}
