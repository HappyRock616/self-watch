/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import app.selfwatch.garmin.pb.PbHandler
import app.selfwatch.garmin.pb.PbResult
import app.selfwatch.garmin.pb.proto.CalendarProto
import app.selfwatch.garmin.pb.proto.SmartProto.Smart
import app.selfwatch.model.log.SwLog

/**
 * Calendar events on the watch: answers the watch's calendar events request with the phone's events in the
 * requested range. With calendar on the watch off the answer is an empty list with status OK, as the reference
 * answers when its calendar sync is off.
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/ProtocolBufferHandler.java processProtobufCalendarRequest
 * (range filter, all-day filter, up to twice max_events, text cut to the max lengths, organizer written into
 * the description field as the reference does, unknown request → UNKNOWN_RESPONSE_STATUS)
 */
public class CalendarHandler(private val extras: PhoneExtras) {

    /** Takes the calendar service. */
    public val pb: PbHandler = PbHandler { smart, isResponse, _ ->
        if (isResponse || !smart.hasCalendarEventsService()) return@PbHandler null
        PbResult.Reply(answer(smart.calendarEventsService))
    }

    /** The answer to [service]. */
    public suspend fun answer(service: CalendarProto.CalendarService): Smart {
        if (!service.hasCalendarEventsRequest()) {
            SwLog.w(TAG, "unknown calendar request")
            return wrap(CalendarProto.CalendarEventsResponse.newBuilder().setStatus(CalendarProto.CalendarEventsResponse.ResponseStatus.UNKNOWN_RESPONSE_STATUS))
        }
        val req = service.calendarEventsRequest
        val ok = CalendarProto.CalendarEventsResponse.newBuilder().setStatus(CalendarProto.CalendarEventsResponse.ResponseStatus.OK)
        val events = extras.calendarEvents(req.startDate, req.endDate)
        if (events == null) {
            SwLog.i(TAG, "watch asked for calendar events; calendar on the watch is off")
            return wrap(ok)
        }
        // The reference sends up to twice the watch's max_events ("tested with values higher than double of the
        // reported max without issues").
        val limit = req.maxEvents.toLong() * 2
        var sent = 0
        for (e in events.sortedBy { it.startSec }) {
            if (e.endSec < req.startDate || e.startSec > req.endDate) continue
            if (!req.includeAllDay && e.allDay) continue
            if (sent >= limit) break
            val b = CalendarProto.CalendarEvent.newBuilder()
                .setTitle(cut(e.title, req.maxTitleLength))
                .setAllDay(e.allDay)
                .setStartDate(e.startSec)
                .setEndDate(e.endSec)
            if (req.includeLocation && e.location != null) b.location = cut(e.location, req.maxLocationLength)
            if (req.includeDescription && e.description != null) b.description = cut(e.description, req.maxDescriptionLength)
            // The reference writes the organizer into the description field (ProtocolBufferHandler.java:405-407).
            if (req.includeOrganizer && e.organizer != null) b.description = cut(e.organizer, req.maxOrganizerLength)
            ok.addEvents(b)
            sent++
        }
        SwLog.i(TAG, "calendar: sent $sent events")
        return wrap(ok)
    }

    private fun wrap(r: CalendarProto.CalendarEventsResponse.Builder): Smart =
        Smart.newBuilder().setCalendarEventsService(CalendarProto.CalendarService.newBuilder().setCalendarEventsResponse(r)).build()

    private companion object {
        const val TAG = "garmin.calendar"

        /** [s] cut to [max] characters, as the reference's substring(0, min(length, max)). */
        fun cut(s: String, max: Int): String = s.substring(0, minOf(s.length, max.coerceAtLeast(0)))
    }
}
