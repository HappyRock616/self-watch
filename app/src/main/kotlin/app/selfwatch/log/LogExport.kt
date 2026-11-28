/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.log

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.selfwatch.AppInfo
import app.selfwatch.R
import app.selfwatch.SelfWatchApp
import app.selfwatch.ble.log.BleLog
import app.selfwatch.devices.DevicesUi
import app.selfwatch.devices.FileShare
import app.selfwatch.model.log.SwLog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Export logs as ONE zip file (Android's share sheet often fails with several attachments). The zip holds
 * the app's log files (`files/logs/`), a short `info.txt` (app and Android version, phone model) and, when
 * [withCapture] is true, the Bluetooth capture (`files/blelog/`). It is saved to the phone's
 * Download/Self Watch folder (Android 10 and later, no permission needed) and can then be shared.
 */
object LogExport {
    private const val TAG = "LogExport"
    private const val FOLDER = "Self Watch"

    /** Builds the zip, saves it to Downloads and shows where, with a Share button. */
    fun run(activity: Activity, owner: LifecycleOwner, withCapture: Boolean) {
        (activity.applicationContext as? SelfWatchApp)?.logFile?.flush()
        owner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val zip = buildZip(activity, withCapture) ?: return@withContext null
                zip to saveToDownloads(activity, zip)
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (result == null) {
                DevicesUi.toast(activity, activity.getString(R.string.devices_share_none))
                return@launch
            }
            val (zip, saved) = result
            val msg = if (saved != null) activity.getString(R.string.log_export_saved, saved) else activity.getString(R.string.log_export_not_saved)
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.log_export_title)
                .setMessage(msg)
                .setPositiveButton(R.string.log_export_share) { _, _ ->
                    if (!FileShare.start(activity, shareIntent(activity, zip))) DevicesUi.toast(activity, activity.getString(R.string.devices_share_none))
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
        }
    }

    /** The zip in `cache/export/`, or null when there is nothing to put in it. */
    fun buildZip(ctx: Context, withCapture: Boolean): File? {
        val logs = FileShare.filesIn(LogSinks.dir(ctx))
        val capture = if (withCapture) FileShare.filesIn(BleLog.forContext(ctx).dir) else emptyList()
        if (logs.isEmpty() && capture.isEmpty()) return null
        val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val out = File(dir, "selfwatch-logs-$stamp.zip")
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            z.putNextEntry(ZipEntry("info.txt"))
            z.write(info(ctx, logs.size, capture.size).toByteArray())
            z.closeEntry()
            for (f in logs) add(z, "logs/${f.name}", f)
            for (f in capture) add(z, "bluetooth/${f.name}", f)
        }
        return out
    }

    private fun add(z: ZipOutputStream, name: String, f: File) {
        z.putNextEntry(ZipEntry(name))
        FileInputStream(f).use { it.copyTo(z) }
        z.closeEntry()
    }

    private fun info(ctx: Context, logs: Int, capture: Int): String = buildString {
        appendLine("Self Watch ${AppInfo.versionName(ctx)} (${AppInfo.versionCode(ctx)}) ${ctx.packageName}")
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Exported ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())}")
        appendLine("Log files: $logs, Bluetooth capture files: $capture")
    }

    /** Copies [zip] to Download/Self Watch; returns the folder and name shown to the user, or null. */
    private fun saveToDownloads(ctx: Context, zip: File): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, zip.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { o: OutputStream -> zip.inputStream().use { it.copyTo(o) } } ?: return null
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Download/$FOLDER/${zip.name}"
        } catch (e: Exception) {
            SwLog.w(TAG, "could not save to Downloads", e)
            null
        }
    }

    /** A share sheet for the one zip file. */
    fun shareIntent(ctx: Context, zip: File): Intent {
        val uri = FileProvider.getUriForFile(ctx, FileShare.authority(ctx), zip)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_SUBJECT, "Self Watch logs")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, ctx.getString(R.string.devices_share_title))
    }
}
