/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.model.health

/**
 * How stored sleep stages are read.
 *
 * The database keeps sleep stages as the watch sends them: Garmin's `sleep_level` samples are **end markers**.
 * Each one says which stage ended at its time; the stage began at the previous marker, or for the first one at
 * the night's start (the watch's sleep-start event). An 8 h night is often only a handful of markers. Reading a
 * marker as the start of its stage instead puts every stage on the wrong stretch of the night: a short wake-up
 * marker followed by a long light-sleep stretch then counts hours of light sleep as awake (a 7.5 h night showed
 * about 3.5 h, 2026-12-02).
 *
 * [toStarts] turns end markers into [SleepStageSample]s that start each stage (what the screens and sums use).
 * Imports store end markers too (Gadgetbridge's Garmin stage table already is; Health Connect stages are
 * converted when read in).
 *
 * Ref: Gadgetbridge 160beab41 devices/garmin/GarminSleepSessionProvider.kt ("GarminStageSamples are upper bound
 * of the stage": each stage runs from the previous sample, or the session start, to its own timestamp), its test
 * GarminSleepSessionProviderTest.seedNight (four markers for an 8 h night).
 */
public object SleepMarkers {
    /**
     * The stages of a night from [startSec] to [endSec], from its end [markers] (any order, any device id kept):
     * each marker's stage runs from the previous marker (or [startSec]) to the marker. Markers at or before
     * [startSec] or after [endSec] are left out. Time after the last marker is UNMEASURABLE (nothing says what it
     * was). With no markers inside, an empty list.
     */
    public fun toStarts(markers: List<SleepStageSample>, startSec: Long, endSec: Long): List<SleepStageSample> {
        val inside = markers.filter { it.tSec > startSec && it.tSec <= endSec }.sortedBy { it.tSec }
        if (inside.isEmpty()) return emptyList()
        val device = inside.first().deviceId
        val out = ArrayList<SleepStageSample>(inside.size + 1)
        var prev = startSec
        for (m in inside) {
            if (m.tSec > prev) out += SleepStageSample(device, prev, m.stage)
            prev = m.tSec
        }
        if (prev < endSec) out += SleepStageSample(device, prev, SleepStage.UNMEASURABLE)
        return out
    }

    /**
     * End markers for stages given as start samples ([starts], each lasting until the next, the last until
     * [endSec]): one marker per stage at its end. The inverse of [toStarts] for imports that know stage starts.
     */
    public fun fromStarts(starts: List<SleepStageSample>, endSec: Long): List<SleepStageSample> {
        val sorted = starts.sortedBy { it.tSec }
        return sorted.mapIndexedNotNull { i, s ->
            val end = if (i + 1 < sorted.size) sorted[i + 1].tSec else endSec
            if (end > s.tSec) SleepStageSample(s.deviceId, end, s.stage) else null
        }.distinctBy { it.tSec }
    }
}
