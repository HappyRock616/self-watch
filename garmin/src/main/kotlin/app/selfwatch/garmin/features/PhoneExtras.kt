/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

/** One phone calendar event, as [PhoneExtras.calendarEvents] returns it. */
public data class PhoneCalendarEvent(
    /** Title. */
    val title: String,
    /** Start, epoch seconds. For an all-day event: local midnight of its first day. */
    val startSec: Long,
    /** End, epoch seconds. For an all-day event: local midnight after its last day. */
    val endSec: Long,
    /** True for an all-day event. */
    val allDay: Boolean,
    /** Where, or null. */
    val location: String? = null,
    /** Notes, or null. */
    val description: String? = null,
    /** Organizer, or null. */
    val organizer: String? = null,
)

/** A contact the user chose to have on the watch. */
public data class WatchContact(
    /** Name shown on the watch. */
    val name: String,
    /** Phone number. */
    val number: String,
)

/** Which canned reply list the watch asks for. */
public enum class CannedReplies {
    /** Replies to messages. */
    MESSAGES,

    /** Texts sent when declining a call. */
    CALLS,
}

/**
 * What the phone side supplies to the watch on request: calendar events, quick replies and contacts. All of it
 * stays between the phone and the watch; none of it is sent anywhere else.
 */
public interface PhoneExtras {
    /**
     * Calendar events overlapping [fromSec]..[toSec] (epoch seconds), or null when calendar on the watch is off
     * (or the calendar permission is missing).
     */
    public suspend fun calendarEvents(fromSec: Long, toSec: Long): List<PhoneCalendarEvent>?

    /** The user's [list] of quick replies (may be empty). */
    public suspend fun cannedReplies(list: CannedReplies): List<String>

    /** The contacts the user picked for the watch (may be empty). */
    public suspend fun contacts(): List<WatchContact>

    /** The user's own name for the watch's "self" contact, or null. */
    public suspend fun ownerName(): String?

    /** Defaults. */
    public companion object {
        /** No calendar, no replies, no contacts. */
        public val NONE: PhoneExtras = object : PhoneExtras {
            override suspend fun calendarEvents(fromSec: Long, toSec: Long): List<PhoneCalendarEvent>? = null
            override suspend fun cannedReplies(list: CannedReplies): List<String> = emptyList()
            override suspend fun contacts(): List<WatchContact> = emptyList()
            override suspend fun ownerName(): String? = null
        }
    }
}
