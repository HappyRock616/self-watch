/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.log

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import app.selfwatch.ble.log.BleLog
import app.selfwatch.db.SelfWatchDb
import app.selfwatch.db.SettingKeys
import app.selfwatch.model.log.SwLog
import java.io.File

/**
 * Deletes what Self Watch leaves behind, so it never fills the phone. Runs at app start in each process and once a
 * day in the watch process; every step is cheap (a directory listing, one query) and none throws.
 *
 * Kept for:
 * - app and watch logs (`files/logs/`): [LOG_DAYS] days (each process's log is also capped at about 1 MB, rotated);
 * - Bluetooth capture (`files/blelog/`, test builds only): [CAPTURE_DAYS] days;
 * - the GPS help satellite file (`cache/gps-assist/`): [GPS_DAYS] days (satellite data is good for about a week);
 * - log zips Self Watch saved (`selfwatch-logs-*.zip` in Download/Self Watch and the backup folder, and the
 *   `cache/export/` copy): [EXPORT_DAYS] days. Only files Self Watch named are touched.
 *
 * Also removes what 0.0.7 retired: the network activity list (no longer kept) and the food tracking switch (food
 * tracking is always on).
 */
object LogJanitor {
    private const val TAG = "LogJanitor"
    private const val DAY_MS = 86_400_000L

    /** Days app and watch logs are kept. */
    const val LOG_DAYS: Int = 7

    /** Days a Bluetooth capture is kept. */
    const val CAPTURE_DAYS: Int = 3

    /** Days the GPS help file is kept. */
    const val GPS_DAYS: Int = 14

    /** Days a saved log zip is kept. */
    const val EXPORT_DAYS: Int = 14

    /** Prefix of every log zip Self Watch writes ([LogExport]). */
    const val ZIP_PREFIX: String = "selfwatch-logs-"

    /** Runs every step; returns how many files went. */
    suspend fun run(ctx: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val app = ctx.applicationContext ?: ctx
        var n = 0
        n += purgeFiles(LogSinks.dir(app), nowMs - LOG_DAYS * DAY_MS)
        n += purgeFiles(BleLog.forContext(app).dir, nowMs - CAPTURE_DAYS * DAY_MS)
        n += purgeFiles(File(app.cacheDir, "gps-assist"), nowMs - GPS_DAYS * DAY_MS)
        n += purgeFiles(File(app.cacheDir, "export"), nowMs - EXPORT_DAYS * DAY_MS)
        n += purgeDownloads(app, nowMs - EXPORT_DAYS * DAY_MS)
        n += purgeBackupFolder(app, nowMs - EXPORT_DAYS * DAY_MS)
        retired(app)
        if (n > 0) SwLog.i(TAG, "deleted $n old log and cache files")
        return n
    }

    /** Deletes the files in [dir] (not subfolders) last changed before [cutoffMs] that [select] accepts; returns how many. */
    fun purgeFiles(dir: File, cutoffMs: Long, select: (File) -> Boolean = { true }): Int {
        val files = try {
            dir.listFiles()
        } catch (e: SecurityException) {
            null
        } ?: return 0
        var n = 0
        for (f in files) {
            if (f.isFile && f.lastModified() in 1 until cutoffMs && select(f) && f.delete()) n++
        }
        return n
    }

    /** True for a log zip Self Watch named. */
    fun isOurZip(name: String): Boolean = name.startsWith(ZIP_PREFIX) && name.endsWith(".zip")

    /** Log zips Self Watch saved to Download/Self Watch (Android 10+: through MediaStore, which only lists our own). */
    private fun purgeDownloads(ctx: Context, cutoffMs: Long): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return try {
            val resolver = ctx.contentResolver
            val coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val sel = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND " +
                "${MediaStore.MediaColumns.DATE_ADDED} < ?"
            val args = arrayOf("$ZIP_PREFIX%.zip", Environment.DIRECTORY_DOWNLOADS + "/Self Watch%", (cutoffMs / 1000).toString())
            val ids = ArrayList<Long>()
            resolver.query(coll, arrayOf(MediaStore.MediaColumns._ID), sel, args, null)?.use { c ->
                while (c.moveToNext()) ids += c.getLong(0)
            }
            ids.count { id -> resolver.delete(ContentUris.withAppendedId(coll, id), null, null) > 0 }
        } catch (e: Exception) {
            SwLog.w(TAG, "could not tidy Download/Self Watch", e)
            0
        }
    }

    /** Log zips saved next to the backups ("Include logs with backups"), in the folder the user picked. */
    private suspend fun purgeBackupFolder(ctx: Context, cutoffMs: Long): Int {
        val tree = SelfWatchDb.get(ctx).settings.get(SettingKeys.BACKUP_FOLDER_URI)?.takeIf { it.isNotEmpty() }?.let(Uri::parse) ?: return 0
        val resolver = ctx.contentResolver
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isWritePermission }) return 0
        return try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            val old = ArrayList<String>()
            resolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (isOurZip(name) && c.getLong(2) in 1 until cutoffMs) old += c.getString(0)
                }
            }
            old.count { id -> DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, id)) }
        } catch (e: Exception) {
            SwLog.w(TAG, "could not tidy the backup folder", e)
            0
        }
    }

    /** What 0.0.7 retired: the network activity rows and the food tracking switch. */
    private suspend fun retired(ctx: Context) {
        try {
            val db = SelfWatchDb.get(ctx)
            db.netLog.prune(Long.MAX_VALUE)
            @Suppress("DEPRECATION")
            db.settings.set(SettingKeys.FOOD_ENABLED, null)
        } catch (e: Exception) {
            SwLog.w(TAG, "could not remove retired data", e)
        }
    }
}
