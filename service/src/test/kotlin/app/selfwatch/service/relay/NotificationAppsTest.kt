/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which apps reach the watch: texts, chat, email and the phone app by default; everything else only when turned on. */
class NotificationAppsTest {
    private val comm = NotificationApps.KNOWN_COMMUNICATION + "com.vendor.sms" // + the phone's own default SMS app

    @Test
    fun defaultsAreTextsEmailAndCallsOnly() {
        for (p in listOf("com.google.android.apps.messaging", "com.google.android.gm", "org.thoughtcrime.securesms", "com.whatsapp", "com.google.android.dialer", "com.vendor.sms")) {
            assertTrue(p, NotificationApps.sends(p, emptyList(), emptyList(), comm))
        }
        for (p in listOf("com.instagram.android", "com.amazon.mShop.android.shopping", "com.spotify.music", "com.example.game")) {
            assertFalse(p, NotificationApps.sends(p, emptyList(), emptyList(), comm))
        }
    }

    @Test
    fun explicitChoicesWinOverTheDefault() {
        assertTrue(NotificationApps.sends("com.spotify.music", listOf("com.spotify.music"), emptyList(), comm))
        assertFalse(NotificationApps.sends("com.whatsapp", emptyList(), listOf("com.whatsapp"), comm))
        // Denied wins if an app somehow sits in both lists.
        assertFalse(NotificationApps.sends("com.whatsapp", listOf("com.whatsapp"), listOf("com.whatsapp"), comm))
    }

    @Test
    fun choosingMovesTheAppBetweenTheLists() {
        val (a1, d1) = NotificationApps.choose("x", true, emptyList(), listOf("x", "y"))
        assertEquals(listOf("x"), a1)
        assertEquals(listOf("y"), d1)
        val (a2, d2) = NotificationApps.choose("x", false, a1, d1)
        assertEquals(emptyList<String>(), a2)
        assertEquals(listOf("x", "y"), d2)
    }

    @Test
    fun existingUserKeepsExplicitChoicesAndGetsTheNewDefaultForTheRest() {
        // 0.0.6 sent every app except those turned off (notify.apps_denied); there was no "on" list.
        val denied = listOf("com.whatsapp", "com.example.news")
        val allowed = emptyList<String>()
        assertFalse("turned off stays off", NotificationApps.sends("com.whatsapp", allowed, denied, comm))
        assertTrue("email stays on", NotificationApps.sends("com.google.android.gm", allowed, denied, comm))
        assertFalse("other apps follow the new default", NotificationApps.sends("com.instagram.android", allowed, denied, comm))
    }

    @Test
    fun filterSkipsAppsThatDoNotSend() {
        val f = NotificationFilter("app.selfwatch", { 0L })
        val n = NotificationInput("k", "com.instagram.android", ongoing = false, groupSummary = false, title = "Hi", text = "Liked your post")
        assertEquals(SkipReason.DENIED_APP, f.check(n, true, emptyList(), appSends = false))
        assertNull(f.check(n, true, emptyList(), appSends = true))
    }
}
