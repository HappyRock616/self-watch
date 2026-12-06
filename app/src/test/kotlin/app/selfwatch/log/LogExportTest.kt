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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LogExportTest {
    private val ctx = RuntimeEnvironment.getApplication()

    private fun write(dir: File, name: String, text: String) {
        dir.mkdirs()
        File(dir, name).writeText(text)
    }

    @Test
    fun nothingToExport_returnsNull() {
        LogSinks.dir(ctx).deleteRecursively()
        BleLog.forContext(ctx).dir.deleteRecursively()
        assertNull(LogExport.buildZip(ctx, withCapture = true))
    }

    @Test
    fun zipHoldsLogsInfoAndCapture() {
        write(LogSinks.dir(ctx), "app.log", "hello")
        write(BleLog.forContext(ctx).dir, "2026-11-27.bin", "bytes")
        val zip = LogExport.buildZip(ctx, withCapture = true)!!
        assertTrue(zip.name.startsWith("selfwatch-logs-") && zip.name.endsWith(".zip"))
        val names = ZipFile(zip).use { z -> z.entries().toList().map { it.name }.toSet() }
        assertEquals(setOf("info.txt", "logs/app.log", "bluetooth/2026-11-27.bin"), names)
    }

    @Test
    fun withoutCapture_leavesBluetoothOut() {
        write(LogSinks.dir(ctx), "app.log", "hello")
        write(BleLog.forContext(ctx).dir, "2026-11-27.bin", "bytes")
        val zip = LogExport.buildZip(ctx, withCapture = false)!!
        val names = ZipFile(zip).use { z -> z.entries().toList().map { it.name }.toSet() }
        assertEquals(setOf("info.txt", "logs/app.log"), names)
    }

    @Test
    fun noNetworkListAndNothingToZipWithoutLogs() {
        // 0.0.7: Network activity is gone, so a zip holds only logs (and the capture in test builds).
        LogSinks.dir(ctx).deleteRecursively()
        BleLog.forContext(ctx).dir.deleteRecursively()
        assertEquals(null, LogExport.buildZip(ctx, withCapture = false))
    }
}
