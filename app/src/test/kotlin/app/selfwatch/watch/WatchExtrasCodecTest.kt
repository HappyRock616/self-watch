/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.watch

import app.selfwatch.db.SettingKeys
import app.selfwatch.garmin.features.WatchContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** How quick replies and watch contacts are stored, and all-day event times for the watch. */
class WatchExtrasCodecTest {
    @Test
    fun repliesDropBlanksTrimCapLengthAndCount() {
        val long = "x".repeat(80)
        val text = " OK \n\nYes\n$long\n" + (1..20).joinToString("\n") { "R$it" }
        val r = WatchExtrasCodec.replies(text)
        assertEquals(WatchExtrasCodec.MAX_ENTRIES, r.size)
        assertEquals(listOf("OK", "Yes"), r.take(2))
        assertEquals(WatchExtrasCodec.MAX_REPLY_CHARS, r[2].length)
        assertEquals(r, WatchExtrasCodec.replies(WatchExtrasCodec.repliesText(r)))
    }

    @Test
    fun defaultRepliesExist() {
        assertTrue(WatchExtrasCodec.replies(SettingKeys.defaultOf(SettingKeys.WATCH_REPLIES_MESSAGES)).isNotEmpty())
        assertTrue(WatchExtrasCodec.replies(SettingKeys.defaultOf(SettingKeys.WATCH_REPLIES_CALLS)).isNotEmpty())
        assertEquals("false", SettingKeys.defaultOf(SettingKeys.WATCH_CALENDAR))
    }

    @Test
    fun contactsRoundTripWithoutTabsOrDuplicates() {
        val list = listOf(WatchContact("Pat\tSmith", "+1 555"), WatchContact("Pat again", "+1 555"), WatchContact(" ", "9"), WatchContact("Lee", "777"))
        val text = WatchExtrasCodec.contactsText(list)
        assertEquals(listOf(WatchContact("Pat Smith", "+1 555"), WatchContact("Lee", "777")), WatchExtrasCodec.contacts(text))
        assertEquals(emptyList<WatchContact>(), WatchExtrasCodec.contacts("no tab here\n\tmissing name"))
    }

    @Test
    fun allDayEventsMoveFromUtcMidnightToLocalMidnight() {
        val detroit = ZoneId.of("America/Detroit")
        val utcMidnight = LocalDate.of(2026, 12, 25).atStartOfDay().toEpochSecond(ZoneOffset.UTC) * 1000
        assertEquals(LocalDate.of(2026, 12, 25).atStartOfDay(detroit).toEpochSecond(), WatchExtrasCodec.allDayLocalSec(utcMidnight, detroit))
    }
}
