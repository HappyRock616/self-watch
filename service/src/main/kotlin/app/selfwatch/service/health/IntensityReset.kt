/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.health

import app.selfwatch.db.SelfWatchDb
import app.selfwatch.model.log.SwLog
import app.selfwatch.model.time.Day
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId

/**
 * Once, on the update to 0.0.7: clears the moderate and vigorous marks older versions stored.
 *
 * Before 0.0.7 every stored minute was re-marked from heart rate alone (any minute at 40% of heart-rate reserve
 * counted, sitting or not), which replaced the watch's own intensity minutes and could fill a week's goal in an
 * office day. Since 0.0.7 the marks are the watch's credited minutes only, as Garmin Connect counts them. The old
 * marks can't be told apart from the watch's, and the original monitoring files are gone, so all of them are
 * cleared: past days show 0 intensity minutes rather than invented ones. It runs in the watch process before the
 * first batch it writes ([HealthIngest]), so new watch minutes are never cleared.
 */
public object IntensityReset {
    /** Setting set to "1" once the reset ran. */
    public const val DONE_KEY: String = "activity.intensity_reset_v1"

    private val lock = Mutex()

    /** Clears the old marks unless that already happened; returns the local days in [zone] whose minutes changed. */
    public suspend fun runOnce(db: SelfWatchDb, zone: ZoneId): Set<Day> = lock.withLock {
        if (db.settings.get(DONE_KEY) == "1") return@withLock emptySet()
        val times = db.activity.clearIntensityMarks()
        db.settings.set(DONE_KEY, "1")
        if (times.isNotEmpty()) SwLog.i(TAG, "cleared ${times.size} heart-rate intensity marks from before 0.0.7")
        times.mapTo(HashSet()) { Day.of(it, zone) }
    }

    private const val TAG = "IntensityReset"
}
