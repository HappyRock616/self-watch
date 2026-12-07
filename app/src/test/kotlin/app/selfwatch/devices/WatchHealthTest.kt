/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.devices

import app.selfwatch.devices.WatchHealth.Action
import app.selfwatch.devices.WatchHealth.Level
import app.selfwatch.devices.WatchHealth.Msg
import app.selfwatch.model.device.ConnectionState
import app.selfwatch.model.net.NetFeature
import app.selfwatch.model.result.SwError
import app.selfwatch.model.watch.WatchAsk
import app.selfwatch.service.device.WatchLinkStatus
import app.selfwatch.service.device.WatchLinkStatus.Signal
import app.selfwatch.service.relay.ListenerCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The watch status lights show connectivity only: green working, yellow catching up, red not working. Anything the
 * user turned off or didn't allow is gray ("Off"), never red.
 */
class WatchHealthTest {
    private val now = 1_800_000_000L
    private val empty = WatchLinkStatus.Snapshot(null, null, null, emptyMap(), emptyMap())

    private fun inputs(
        state: ConnectionState? = ConnectionState.Ready,
        lastSync: Long? = now - 600,
        link: WatchLinkStatus.Snapshot = empty,
        bt: Boolean = true,
        btPerm: Boolean = true,
        weatherOn: Boolean = true,
        notifyOn: Boolean = true,
        access: Boolean = true,
        gps: Boolean = true,
        web: Boolean = true,
        location: Boolean = true,
        sharing: Boolean = true,
    ) = WatchHealth.Inputs(now, state, lastSync, bt, btPerm, link, weatherOn, notifyOn, access, gps, web, location, sharing)

    @Test
    fun allSixLightsInOrder() {
        assertEquals(WatchHealth.Kind.entries.toList(), WatchHealth.lights(inputs()).map { it.kind })
    }

    @Test
    fun turnedOffOrNotAllowedIsNeverRed() {
        // Every switch off and every permission missing: nothing is red.
        val offs = listOf(
            inputs(bt = false), inputs(btPerm = false), inputs(state = null), inputs(weatherOn = false),
            inputs(notifyOn = false), inputs(access = false), inputs(web = false), inputs(location = false), inputs(sharing = false),
            // Watch asked for its location without the permission: still Off, not red.
            inputs(location = false, link = empty.copy(asked = mapOf(WatchAsk.LOCATION to Signal(now - 60, "0")))),
        )
        for (i in offs) for (l in WatchHealth.lights(i)) assertNotEquals("$l", Level.RED, l.level)
        assertEquals(Level.OFF, WatchHealth.location(inputs(location = false)).level)
        assertEquals(Level.OFF, WatchHealth.notifications(inputs(access = false)).level)
        assertEquals(Level.OFF, WatchHealth.sync(inputs(state = null)).level)
    }

    @Test
    fun bluetooth() {
        assertEquals(Level.GREEN, WatchHealth.bluetooth(inputs()).level)
        WatchHealth.bluetooth(inputs(bt = false)).let {
            assertEquals(Level.OFF, it.level)
            assertEquals(Msg.BT_OFF, it.msg)
            assertEquals(Action.BLUETOOTH_SETTINGS, it.action)
        }
        assertEquals(Action.APP_SETTINGS, WatchHealth.bluetooth(inputs(btPerm = false)).action)
        assertEquals(Level.YELLOW, WatchHealth.bluetooth(inputs(state = ConnectionState.Connecting)).level)
        assertEquals(Level.YELLOW, WatchHealth.bluetooth(inputs(state = ConnectionState.Failed(SwError.Timeout("connect"), 10))).level)
        assertEquals(Level.RED, WatchHealth.bluetooth(inputs(state = ConnectionState.Failed(SwError.Io("x"), null))).level)
        assertEquals(Action.CONNECT, WatchHealth.bluetooth(inputs(state = null)).action)
    }

    @Test
    fun sync() {
        assertEquals(Msg.SYNC_OK, WatchHealth.sync(inputs()).msg)
        assertEquals(Msg.SYNC_RUNNING, WatchHealth.sync(inputs(state = ConnectionState.Syncing(1, 3, "files"))).msg)
        assertEquals(Level.YELLOW, WatchHealth.sync(inputs(lastSync = now - 7 * 3600)).level)
        assertEquals(Level.RED, WatchHealth.sync(inputs(lastSync = now - 25 * 3600)).level)
        assertEquals(Msg.SYNC_NEVER, WatchHealth.sync(inputs(lastSync = null)).msg)
        // A failure after the last good sync is red; an older failure doesn't count.
        WatchHealth.sync(inputs(link = empty.copy(sync = Signal(now - 60, "fail", "TIMEOUT")))).let {
            assertEquals(Level.RED, it.level)
            assertEquals(Msg.SYNC_FAILED, it.msg)
            assertEquals(Action.SYNC_NOW, it.action)
        }
        assertEquals(Msg.SYNC_OK, WatchHealth.sync(inputs(link = empty.copy(sync = Signal(now - 3600, "fail", "OTHER")))).msg)
    }

    @Test
    fun weather() {
        assertEquals(Msg.WX_OFF, WatchHealth.weather(inputs(weatherOn = false)).msg)
        // No forecast ever: no weather app yet, which is setup (gray), not a broken link.
        WatchHealth.weather(inputs()).let {
            assertEquals(Msg.WX_NO_APP, it.msg)
            assertEquals(Level.OFF, it.level)
        }
        val fresh = empty.copy(weatherReceived = Signal(now - 600, ""))
        assertEquals(Level.GREEN, WatchHealth.weather(inputs(link = fresh)).level)
        val unanswered = fresh.copy(asked = mapOf(WatchAsk.WEATHER to Signal(now - 60, "0")))
        assertEquals(Msg.WX_ASKED_NO_DATA, WatchHealth.weather(inputs(link = unanswered)).msg)
        assertEquals(Msg.WX_AGING, WatchHealth.weather(inputs(link = empty.copy(weatherReceived = Signal(now - 4 * 3600, "")))).msg)
        WatchHealth.weather(inputs(link = empty.copy(weatherReceived = Signal(now - 7 * 3600, "")))).let {
            assertEquals(Level.RED, it.level)
            assertEquals(Msg.WX_STOPPED, it.msg)
            assertEquals(Action.WEATHER_PAGE, it.action)
        }
    }

    @Test
    fun notifications() {
        assertEquals(Level.GREEN, WatchHealth.notifications(inputs()).level)
        assertEquals(Msg.NOTIFY_OFF, WatchHealth.notifications(inputs(notifyOn = false)).msg)
        assertEquals(Action.NOTIFICATION_ACCESS, WatchHealth.notifications(inputs(access = false)).action)
        val unbound = empty.copy(notify = Signal(now, ListenerCheck.NOT_BOUND.name))
        WatchHealth.notifications(inputs(link = unbound)).let {
            assertEquals(Msg.NOTIFY_UNBOUND, it.msg)
            assertEquals(Level.RED, it.level)
        }
    }

    @Test
    fun internetIsWatchAppRequestsOnlyNotGpsHelp() {
        assertEquals(Level.GREEN, WatchHealth.internet(inputs()).level)
        assertEquals(Level.OFF, WatchHealth.internet(inputs(web = false)).level)
        // GPS help is answered from the phone's stored file (no internet); a missing file was the light stuck red.
        val gpsFails = empty.copy(web = mapOf(NetFeature.GPS_ASSIST to Signal(now - 60, "fail")))
        assertEquals(Level.GREEN, WatchHealth.internet(inputs(link = gpsFails)).level)
        val failing = empty.copy(web = mapOf(NetFeature.WATCH_APP_WEB to Signal(now - 60, "fail")))
        assertEquals(Level.RED, WatchHealth.internet(inputs(link = failing)).level)
        // An hour later, or after a success, it's no longer red.
        val old = empty.copy(web = mapOf(NetFeature.WATCH_APP_WEB to Signal(now - 2 * 3600, "fail")))
        assertEquals(Level.GREEN, WatchHealth.internet(inputs(link = old)).level)
        val ok = empty.copy(web = mapOf(NetFeature.WATCH_APP_WEB to Signal(now - 10, "ok")))
        assertEquals(Level.GREEN, WatchHealth.internet(inputs(link = ok)).level)
    }

    @Test
    fun location() {
        assertEquals(Msg.LOC_READY, WatchHealth.location(inputs()).msg)
        WatchHealth.location(inputs(location = false)).let {
            assertEquals(Level.OFF, it.level)
            assertEquals(Msg.LOC_OFF, it.msg)
            assertEquals(Action.LOCATION_PERMISSION, it.action)
        }
        // The share switch off wins: gray Off even with the permission and a recent share, and no permission button.
        val recent = empty.copy(asked = mapOf(WatchAsk.LIVE_LOCATION to Signal(now - 60, "1", "gps")))
        for (perm in listOf(true, false)) {
            WatchHealth.location(inputs(location = perm, sharing = false, link = recent)).let {
                assertEquals(Level.OFF, it.level)
                assertEquals(Msg.LOC_SHARING_OFF, it.msg)
                assertNull(it.action)
            }
        }
        val asked = empty.copy(asked = mapOf(WatchAsk.LOCATION to Signal(now - 60, "0")))
        assertEquals(Msg.LOC_NO_FIX, WatchHealth.location(inputs(link = asked)).msg)
        val shared = empty.copy(asked = mapOf(WatchAsk.LIVE_LOCATION to Signal(now - 60, "1", "gps")))
        WatchHealth.location(inputs(link = shared)).let {
            assertEquals(Level.GREEN, it.level)
            assertEquals(Msg.LOC_SHARED, it.msg)
            assertNull(it.action)
        }
    }
}
