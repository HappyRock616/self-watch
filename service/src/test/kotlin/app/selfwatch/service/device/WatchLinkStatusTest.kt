/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.device

import app.selfwatch.model.net.NetFeature
import app.selfwatch.model.result.SwError
import app.selfwatch.model.watch.WatchAsk
import app.selfwatch.service.ServiceDbTest
import app.selfwatch.service.relay.ListenerCheck
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The status-light signals: written by the service, read back by the screens, nothing personal kept. */
class WatchLinkStatusTest : ServiceDbTest() {
    @Test
    fun signalsRoundTrip() = runBlocking {
        val s = db.settings
        assertEquals(WatchLinkStatus.Snapshot(null, null, null, emptyMap(), emptyMap()), WatchLinkStatus.load(s))
        WatchLinkStatus.syncFinished(s, SwError.NotConnected(1), 100)
        WatchLinkStatus.weatherReceived(s, 200)
        WatchLinkStatus.watchAsked(s, WatchAsk.WEATHER, true, "forecast", 300)
        WatchLinkStatus.locationRequested(s, live = false, nowSec = 400)
        WatchLinkStatus.locationAnswered(s, "gps", live = true, nowSec = 450)
        WatchLinkStatus.webResult(s, NetFeature.GPS_ASSIST, false, 500)
        WatchLinkStatus.notificationCheck(s, ListenerCheck.NOT_BOUND, 600)
        val snap = WatchLinkStatus.load(s)
        assertEquals(WatchLinkStatus.Signal(100, "fail", "NOT_CONNECTED"), snap.sync)
        assertEquals(200L, snap.weatherReceived?.atSec)
        assertEquals(WatchLinkStatus.Signal(300, "1", "forecast"), snap.asked[WatchAsk.WEATHER])
        assertEquals(WatchLinkStatus.Signal(400, "0", null), snap.asked[WatchAsk.LOCATION])
        assertEquals(WatchLinkStatus.Signal(450, "1", "gps"), snap.asked[WatchAsk.LIVE_LOCATION])
        assertEquals(WatchLinkStatus.Signal(500, "fail", null), snap.web[NetFeature.GPS_ASSIST])
        assertEquals("NOT_BOUND", snap.notify?.value)
        WatchLinkStatus.syncFinished(s, null, 700)
        assertEquals(WatchLinkStatus.Signal(700, "ok", null), WatchLinkStatus.load(s).sync)
    }

    @Test
    fun sourceIsSanitizedAndRowsAreSmall() = runBlocking {
        val s = db.settings
        WatchLinkStatus.watchAsked(s, WatchAsk.LOCATION, true, "last_known|42.7,-84.5 https://x", 10)
        val row = s.get(WatchLinkStatus.askedKey(WatchAsk.LOCATION))!!
        assertTrue(row, !row.contains(",") && !row.contains("/") && row.split('|').size == 3)
    }

    @Test
    fun unreadableRowsAreIgnored() {
        assertNull(WatchLinkStatus.decode(null))
        assertNull(WatchLinkStatus.decode(""))
        assertNull(WatchLinkStatus.decode("soon|ok"))
        assertEquals(WatchLinkStatus.SyncFailure.TIMEOUT, WatchLinkStatus.failureOf(SwError.Timeout("x")))
        assertEquals(WatchLinkStatus.SyncFailure.OTHER, WatchLinkStatus.failureOf(SwError.Io("x")))
    }
}
