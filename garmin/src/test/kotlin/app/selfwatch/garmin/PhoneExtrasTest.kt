/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.selfwatch.garmin

import app.selfwatch.garmin.FeatureRig.Companion.settle
import app.selfwatch.garmin.FeatureRig.Companion.withRig
import app.selfwatch.garmin.features.CalendarHandler
import app.selfwatch.garmin.features.CannedReplies
import app.selfwatch.garmin.features.ContactsWeb
import app.selfwatch.garmin.features.PhoneCalendarEvent
import app.selfwatch.garmin.features.PhoneExtras
import app.selfwatch.garmin.features.QuickRepliesHandler
import app.selfwatch.garmin.features.WatchContact
import app.selfwatch.garmin.gfdi.GfdiId
import app.selfwatch.garmin.pb.proto.CalendarProto
import app.selfwatch.garmin.pb.proto.ContactsProto
import app.selfwatch.garmin.pb.proto.HttpProto
import app.selfwatch.garmin.pb.proto.SmartProto.Smart
import app.selfwatch.garmin.pb.proto.SmsNotificationProto
import app.selfwatch.garmin.session.GarminCapability
import app.selfwatch.model.watch.WatchEvent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Calendar events, quick replies and contacts the watch asks the phone for (answered on the phone). */
class PhoneExtrasTest {

    private class Extras(
        var events: List<PhoneCalendarEvent>? = emptyList(),
        val messages: List<String> = emptyList(),
        val calls: List<String> = emptyList(),
        val people: List<WatchContact> = emptyList(),
        val owner: String? = null,
    ) : PhoneExtras {
        var asked: Pair<Long, Long>? = null
        override suspend fun calendarEvents(fromSec: Long, toSec: Long): List<PhoneCalendarEvent>? {
            asked = fromSec to toSec
            return events
        }
        override suspend fun cannedReplies(list: CannedReplies): List<String> = if (list == CannedReplies.MESSAGES) messages else calls
        override suspend fun contacts(): List<WatchContact> = people
        override suspend fun ownerName(): String? = owner
    }

    private fun calendarRequest(
        start: Long = 1_000,
        end: Long = 9_000,
        allDay: Boolean = false,
        maxEvents: Int = 100,
        maxTitle: Int = 100,
        location: Boolean = true,
        description: Boolean = false,
        organizer: Boolean = false,
    ) = CalendarProto.CalendarService.newBuilder().setCalendarEventsRequest(
        CalendarProto.CalendarEventsRequest.newBuilder()
            .setStartDate(start).setEndDate(end).setIncludeAllDay(allDay).setMaxEvents(maxEvents)
            .setMaxTitleLength(maxTitle).setIncludeLocation(location).setMaxLocationLength(20)
            .setIncludeDescription(description).setMaxDescriptionLength(10)
            .setIncludeOrganizer(organizer).setMaxOrganizerLength(5),
    ).build()

    @Test
    fun calendarSendsEventsInRangeCutToTheWatchLimits() = runBlocking {
        val x = Extras(
            events = listOf(
                PhoneCalendarEvent("Late", 8_000, 8_500, false, location = "Dock 4"),
                PhoneCalendarEvent("Regatta briefing at the club", 2_000, 3_000, false, location = "Clubhouse", description = "Bring charts please"),
                PhoneCalendarEvent("Before", 100, 900, false),
                PhoneCalendarEvent("Holiday", 0, 86_400, true),
                PhoneCalendarEvent("After", 9_500, 9_900, false),
            ),
        )
        val r = CalendarHandler(x).answer(calendarRequest(maxTitle = 8, description = true)).calendarEventsService.calendarEventsResponse
        assertEquals(CalendarProto.CalendarEventsResponse.ResponseStatus.OK, r.status)
        assertEquals(1_000L to 9_000L, x.asked)
        assertEquals(listOf("Regatta ", "Late"), r.eventsList.map { it.title })
        assertEquals("Clubhouse", r.eventsList[0].location)
        assertEquals("Bring char", r.eventsList[0].description)
        assertEquals(2_000L, r.eventsList[0].startDate)
        assertEquals(3_000L, r.eventsList[0].endDate)
        assertFalse(r.eventsList[1].hasDescription())
    }

    @Test
    fun calendarAllDayOnlyWhenAskedAndAtMostTwiceMaxEvents() = runBlocking {
        val x = Extras(events = (1..9).map { PhoneCalendarEvent("E$it", 1_000L + it, 2_000L + it, it == 1) })
        val r = CalendarHandler(x).answer(calendarRequest(allDay = true, maxEvents = 2)).calendarEventsService.calendarEventsResponse
        assertEquals(4, r.eventsCount)
        assertTrue(r.eventsList[0].allDay)
        val noAllDay = CalendarHandler(x).answer(calendarRequest(maxEvents = 50)).calendarEventsService.calendarEventsResponse
        assertEquals(8, noAllDay.eventsCount)
    }

    @Test
    fun calendarOrganizerGoesIntoTheDescriptionAsInTheReference() = runBlocking {
        val x = Extras(events = listOf(PhoneCalendarEvent("Race", 2_000, 3_000, false, description = "Notes", organizer = "Commodore")))
        val r = CalendarHandler(x).answer(calendarRequest(description = true, organizer = true)).calendarEventsService.calendarEventsResponse
        assertEquals("Commo", r.eventsList[0].description)
    }

    @Test
    fun calendarOffAnswersAnEmptyOkListAndUnknownRequestsAnUnknownStatus() = runBlocking {
        val off = CalendarHandler(Extras(events = null)).answer(calendarRequest()).calendarEventsService.calendarEventsResponse
        assertEquals(CalendarProto.CalendarEventsResponse.ResponseStatus.OK, off.status)
        assertEquals(0, off.eventsCount)
        val unknown = CalendarHandler(Extras()).answer(CalendarProto.CalendarService.getDefaultInstance()).calendarEventsService.calendarEventsResponse
        assertEquals(CalendarProto.CalendarEventsResponse.ResponseStatus.UNKNOWN_RESPONSE_STATUS, unknown.status)
    }

    private fun cannedRequest(vararg types: SmsNotificationProto.CannedListType) =
        SmsNotificationProto.SmsCannedListRequest.newBuilder().addAllRequestedTypes(types.toList()).build()

    @Test
    fun quickRepliesSendBothListsTrimmedAndCapped() = runBlocking {
        val x = Extras(messages = listOf(" OK ", "", "Yes") + (1..20).map { "R$it" }, calls = listOf("Can't talk now"))
        val r = QuickRepliesHandler(x).answer(
            cannedRequest(
                SmsNotificationProto.CannedListType.SMS_MESSAGE_RESPONSE,
                SmsNotificationProto.CannedListType.PHONE_CALL_RESPONSE,
                SmsNotificationProto.CannedListType.GROUP_TRACK_RESPONSE,
            ),
        ).smsNotificationService.smsCannedListResponse
        assertEquals(SmsNotificationProto.SmsCannedListResponse.ResponseStatus.SUCCESS, r.status)
        assertEquals(2, r.listsCount)
        val msg = r.listsList.first { it.type == SmsNotificationProto.CannedListType.SMS_MESSAGE_RESPONSE }.responsesList
        assertEquals(QuickRepliesHandler.MAX_REPLIES, msg.size)
        assertEquals(listOf("OK", "Yes"), msg.take(2))
        assertEquals(listOf("Can't talk now"), r.listsList.first { it.type == SmsNotificationProto.CannedListType.PHONE_CALL_RESPONSE }.responsesList)
    }

    @Test
    fun quickRepliesWithNothingToSendAreAGenericError() = runBlocking {
        val r = QuickRepliesHandler(Extras()).answer(cannedRequest(SmsNotificationProto.CannedListType.SMS_MESSAGE_RESPONSE))
            .smsNotificationService.smsCannedListResponse
        assertEquals(SmsNotificationProto.SmsCannedListResponse.ResponseStatus.GENERIC_ERROR, r.status)
        assertEquals(0, r.listsCount)
    }

    @Test
    fun contactsWebAnswersOnlyTheContactsPathWithProtobuf() = runBlocking {
        val x = Extras(people = listOf(WatchContact("Pat", "+15551234567"), WatchContact(" ", "1")), owner = "Sam")
        val cw = ContactsWeb(x, nowMs = { 42L })
        val url = "https://connectapi.garmin.com/device-gateway/usercontact/contacts"
        assertTrue(cw.supports(url))
        assertTrue(cw.supports("https://connectapi.garmin.cn/device-gateway/usercontact/other"))
        assertFalse(cw.supports("https://api.gcs.garmin.com/device-gateway/usercontact/contacts"))
        assertNull(cw.answer("https://connectapi.garmin.com/device-gateway/usercontact/other", ContactsWeb.CONTENT_TYPE))
        assertNull(cw.answer(url, "application/json"))
        val resp = ContactsProto.Response.parseFrom(cw.answer(url, ContactsWeb.CONTENT_TYPE))
        assertEquals(1, resp.contactCount)
        val c = resp.getContact(0)
        assertEquals("Pat", c.fullName)
        assertEquals("Pat", c.firstName)
        assertEquals("", c.lastName)
        assertEquals(32, c.id.length)
        assertEquals("+15551234567", c.getPhone(0).number)
        assertEquals(2, c.getPhone(0).unk12Count)
        assertEquals(42L, c.updateTime)
        assertEquals("SELF", resp.self.id)
        assertEquals("Sam", resp.self.fullName)
    }

    // ---- Over the protobuf service --------------------------------------------------------------------------

    @Test
    fun watchAsksForCalendarAndQuickRepliesOverProtobuf() = runTest {
        val x = Extras(events = listOf(PhoneCalendarEvent("Race", 2_000, 3_000, false)), messages = listOf("On my way"))
        withRig(emptySet(), extras = x) { r ->
            val cal = Smart.newBuilder().setCalendarEventsService(calendarRequest()).build()
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 501, cal.toByteArray())
            val sms = Smart.newBuilder().setSmsNotificationService(
                SmsNotificationProto.SmsNotificationService.newBuilder().setSmsCannedListRequest(cannedRequest(SmsNotificationProto.CannedListType.SMS_MESSAGE_RESPONSE)),
            ).build()
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 502, sms.toByteArray())
            settle()
            val calAnswer = r.pbResponses().last { it.first == 501 }.second.calendarEventsService.calendarEventsResponse
            assertEquals(listOf("Race"), calAnswer.eventsList.map { it.title })
            val smsAnswer = r.pbResponses().last { it.first == 502 }.second.smsNotificationService.smsCannedListResponse
            assertEquals(listOf("On my way"), smsAnswer.getLists(0).responsesList)
        }
    }

    @Test
    fun contactsRequestIsAnsweredOnThePhoneAndNeverGoesOut() = runTest {
        val x = Extras(people = listOf(WatchContact("Pat", "555")))
        withRig(setOf(GarminCapability.CONNECTIQ_HTTP), extras = x) { r ->
            val raw = HttpProto.RawResourceRequest.newBuilder()
                .setUrl("https://connectapi.garmin.com/device-gateway/usercontact/contacts")
                .setMethod(HttpProto.HttpMethod.GET)
                .addHeaders(HttpProto.HttpHeader.newBuilder().setKey("Accept").setValue(ContactsWeb.CONTENT_TYPE))
            val smart = Smart.newBuilder().setConnectIqHttpService(HttpProto.HttpService.newBuilder().setRawResourceRequest(raw)).build()
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 601, smart.toByteArray())
            settle()
            assertTrue("never handed to the app's network", r.events.none { it is WatchEvent.WebRequest })
            val resp = r.pbResponses().last { it.first == 601 }.second.connectIqHttpService.rawResourceResponse
            assertEquals(HttpProto.RawResourceResponse.Status.OK, resp.status)
            assertEquals(200, resp.httpStatusCode)
            assertEquals(ContactsWeb.CONTENT_TYPE, resp.headersList.first { it.key == "Content-Type" }.value)
            assertEquals("Pat", ContactsProto.Response.parseFrom(resp.resourceData).getContact(0).fullName)
        }
    }
}
