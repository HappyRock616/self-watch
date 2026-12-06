/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.log

import android.app.Application
import app.selfwatch.ble.log.BleLog
import app.selfwatch.db.SelfWatchDb
import app.selfwatch.db.SettingKeys
import app.selfwatch.db.dao.NetLogEntry
import app.selfwatch.model.net.NetFeature
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** 0.0.7: logs, captures, the GPS file and log zips are deleted after a set time; retired data goes. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LogJanitorTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun file(dir: File, name: String, ageDays: Double): File {
        dir.mkdirs()
        return File(dir, name).apply {
            writeText("x")
            setLastModified(now - (ageDays * day).toLong())
        }
    }

    @Test
    fun purgeDeletesOnlyFilesOlderThanTheCutoff() {
        val dir = kotlin.io.path.createTempDirectory("janitor").toFile()
        try {
            val old = file(dir, "old.log", 8.0)
            val fresh = file(dir, "fresh.log", 1.0)
            File(dir, "sub").mkdirs()
            assertEquals(1, LogJanitor.purgeFiles(dir, now - 7 * day))
            assertFalse(old.exists())
            assertTrue(fresh.exists())
            assertTrue("folders are left alone", File(dir, "sub").isDirectory)
            // A missing folder is nothing to do, not an error.
            assertEquals(0, LogJanitor.purgeFiles(File(dir, "missing"), now))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun onlySelfWatchLogZipsCount() {
        assertTrue(LogJanitor.isOurZip("selfwatch-logs-20261201-2021.zip"))
        assertFalse(LogJanitor.isOurZip("selfwatch-logs-20261201-2021.zip.txt"))
        assertFalse(LogJanitor.isOurZip("my-backup.zip"))
        assertFalse(LogJanitor.isOurZip("selfwatch-backup-2026.zip"))
    }

    @Test
    fun runKeepsEachKindForItsOwnTimeAndRemovesRetiredData() = runBlocking {
        val logs = LogSinks.dir(ctx)
        val capture = BleLog.forContext(ctx).dir
        val gps = File(ctx.cacheDir, "gps-assist")
        listOf(logs, capture, gps).forEach { it.deleteRecursively() }
        val oldLog = file(logs, "app.log.1", LogJanitor.LOG_DAYS + 0.5)
        val newLog = file(logs, "app.log", LogJanitor.LOG_DAYS - 0.5)
        val oldCapture = file(capture, "ble-1.log", LogJanitor.CAPTURE_DAYS + 0.5)
        val newCapture = file(capture, "ble-2.log", LogJanitor.CAPTURE_DAYS - 0.5)
        val oldGps = file(gps, "a.bin", LogJanitor.GPS_DAYS + 0.5)
        val newGps = file(gps, "b.bin", LogJanitor.GPS_DAYS - 0.5)
        val db = SelfWatchDb.get(ctx)
        db.netLog.insert(NetLogEntry(0, now / 1000, NetFeature.GPS_ASSIST, "example.org", "GET", 0, 0, 200))
        @Suppress("DEPRECATION")
        db.settings.setBool(SettingKeys.FOOD_ENABLED, false)

        assertEquals(3, LogJanitor.run(ctx, now))
        assertFalse(oldLog.exists())
        assertTrue(newLog.exists())
        assertFalse(oldCapture.exists())
        assertTrue(newCapture.exists())
        assertFalse(oldGps.exists())
        assertTrue(newGps.exists())
        assertEquals("the network activity list is no longer kept", 0, db.netLog.recent(10).size)
        @Suppress("DEPRECATION")
        assertNull("the food switch is retired", db.settings.get(SettingKeys.FOOD_ENABLED))
    }
}
