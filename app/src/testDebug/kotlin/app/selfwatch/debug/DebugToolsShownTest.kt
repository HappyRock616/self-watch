/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.debug

import app.selfwatch.SelfWatchApp
import app.selfwatch.me.MeTestSupport
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Debug variant: the developer tools are where testers expect them (the release test checks they are gone). */
@RunWith(RobolectricTestRunner::class)
class DebugToolsShownTest {
    private lateinit var app: SelfWatchApp

    @Before
    fun setUp() {
        app = MeTestSupport.freshApp()
    }

    @After
    fun tearDown() = MeTestSupport.resetDb()

    @Test
    fun debugBuildsShowTheTools() {
        assertTrue(DebugTools.ENABLED)
        val s = DebugUiProbe.screens(app)
        assertTrue(s.getValue("Body").containsAll(listOf("Load demo data", "Clear demo data")))
        // Each setting in one place: Bluetooth capture only in Watch settings (no Devices Debug card, no
        // Preferences Advanced card); Export logs lives in Data and backups.
        assertFalse(s.getValue("Devices").any { it == "Debug" || it == "Bluetooth capture" || it == "Export logs and capture" })
        assertTrue(s.getValue("Watch settings").contains("Bluetooth capture"))
        assertTrue(s.getValue("Watch app settings").contains("Show raw keys"))
        assertFalse(s.getValue("Settings").any { it == "Advanced" || it == "Bluetooth capture" })
        // Watch connection is set in Watch settings, not in Preferences.
        assertTrue(s.getValue("Watch settings").contains("Connection mode"))
        assertFalse(s.getValue("Settings").contains("Always connected"))
        // The Garmin sign-in answer is a normal per-watch setting, off by default.
        assertTrue(s.getValue("Watch settings").contains(DebugUiProbe.FAKE_AUTH_TITLE))
        assertFalse(s.getValue(DebugUiProbe.WATCH_SETTINGS_ON).contains(DebugUiProbe.FAKE_AUTH_TITLE))
    }
}
