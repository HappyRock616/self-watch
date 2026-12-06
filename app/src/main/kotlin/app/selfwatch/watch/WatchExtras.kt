/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.watch

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import app.selfwatch.db.SettingKeys
import app.selfwatch.db.SettingsStore
import app.selfwatch.garmin.features.CannedReplies
import app.selfwatch.garmin.features.PhoneCalendarEvent
import app.selfwatch.garmin.features.PhoneExtras
import app.selfwatch.garmin.features.WatchContact
import app.selfwatch.model.log.SwLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** How quick replies and watch contacts are stored in settings (one per line; contacts as name TAB number). */
object WatchExtrasCodec {
    /** Most entries kept per list. */
    const val MAX_ENTRIES: Int = 16

    /** Longest reply kept (the reference's settings allow 64). */
    const val MAX_REPLY_CHARS: Int = 64

    /** The replies stored in [text]. */
    fun replies(text: String?): List<String> =
        text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.map { it.take(MAX_REPLY_CHARS) }.take(MAX_ENTRIES)

    /** [replies] as stored text. */
    fun repliesText(replies: List<String>): String = replies(replies.joinToString("\n")).joinToString("\n")

    /** The contacts stored in [text]. */
    fun contacts(text: String?): List<WatchContact> = text.orEmpty().lines().mapNotNull { line ->
        val tab = line.indexOf('\t')
        if (tab <= 0) return@mapNotNull null
        val name = line.substring(0, tab).trim()
        val number = line.substring(tab + 1).trim()
        if (name.isEmpty() || number.isEmpty()) null else WatchContact(name, number)
    }

    /** [contacts] as stored text (duplicates by number dropped, tabs and line breaks removed). */
    fun contactsText(contacts: List<WatchContact>): String = contacts
        .map { WatchContact(clean(it.name), clean(it.number)) }
        .filter { it.name.isNotEmpty() && it.number.isNotEmpty() }
        .distinctBy { it.number }
        .joinToString("\n") { "${it.name}\t${it.number}" }

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

    /**
     * Local-midnight epoch seconds for an all-day event time [utcMs]: Android stores all-day events at UTC
     * midnight; the watch wants the user's own midnight.
     * Ref: Gadgetbridge 160beab41 ProtocolBufferHandler.java:380-386 (DateTimeUtils.utcDateTimeToLocal)
     */
    fun allDayLocalSec(utcMs: Long, zone: ZoneId): Long =
        LocalDateTime.ofEpochSecond(Math.floorDiv(utcMs, 1000L), 0, ZoneOffset.UTC).atZone(zone).toEpochSecond()
}

/**
 * The phone's answers to the watch's calendar, quick reply and contacts requests: the phone's calendar (only with
 * calendar on the watch switched on and the calendar permission granted), and the replies and contacts kept in
 * settings. Nothing here is sent anywhere but the watch.
 */
class AndroidPhoneExtras(
    ctx: Context,
    private val settings: SettingsStore,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) : PhoneExtras {
    private val app: Context = ctx.applicationContext ?: ctx

    override suspend fun calendarEvents(fromSec: Long, toSec: Long): List<PhoneCalendarEvent>? {
        if (!settings.getBool(SettingKeys.WATCH_CALENDAR)) return null
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            SwLog.w(TAG, "calendar on the watch is on but the calendar permission is missing")
            return null
        }
        if (toSec < fromSec) return emptyList()
        return withContext(Dispatchers.IO) { query(fromSec, toSec) }
    }

    private fun query(fromSec: Long, toSec: Long): List<PhoneCalendarEvent> {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath((fromSec * 1000).toString())
            .appendPath((toSec * 1000).toString())
            .build()
        val cols = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.ORGANIZER,
        )
        val out = ArrayList<PhoneCalendarEvent>()
        try {
            app.contentResolver.query(uri, cols, "${CalendarContract.Instances.VISIBLE} = 1", null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                val z = zone()
                while (c.moveToNext() && out.size < MAX_EVENTS) {
                    val allDay = c.getInt(3) != 0
                    val beginMs = c.getLong(1)
                    val endMs = if (c.isNull(2)) beginMs else c.getLong(2)
                    out.add(
                        PhoneCalendarEvent(
                            title = c.getString(0).orEmpty(),
                            startSec = if (allDay) WatchExtrasCodec.allDayLocalSec(beginMs, z) else beginMs / 1000,
                            endSec = if (allDay) WatchExtrasCodec.allDayLocalSec(endMs, z) else endMs / 1000,
                            allDay = allDay,
                            location = c.getString(4)?.takeIf { it.isNotBlank() },
                            description = c.getString(5)?.takeIf { it.isNotBlank() },
                            organizer = c.getString(6)?.takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
        } catch (e: RuntimeException) {
            SwLog.w(TAG, "calendar read failed", e)
        }
        return out
    }

    override suspend fun cannedReplies(list: CannedReplies): List<String> = WatchExtrasCodec.replies(
        settings.get(if (list == CannedReplies.MESSAGES) SettingKeys.WATCH_REPLIES_MESSAGES else SettingKeys.WATCH_REPLIES_CALLS),
    )

    override suspend fun contacts(): List<WatchContact> = WatchExtrasCodec.contacts(settings.get(SettingKeys.WATCH_CONTACTS))

    override suspend fun ownerName(): String? = null

    private companion object {
        const val TAG = "PhoneExtras"

        /** Events read per request at most (the handler sends up to twice the watch's own limit). */
        const val MAX_EVENTS = 500
    }
}
