/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.devices

import app.selfwatch.model.device.ConnectionState
import app.selfwatch.model.net.NetFeature
import app.selfwatch.model.watch.WatchAsk
import app.selfwatch.service.device.WatchLinkStatus
import app.selfwatch.service.relay.ListenerCheck

/**
 * The watch status lights on the Devices page: one per link, showing only whether that link works right now.
 * Green = working, yellow = connecting or catching up, red = not working. A feature the user turned off or a
 * permission not granted is [Level.OFF] (gray), never red. The card shows a short state; tapping a row shows one
 * sentence and, where it helps, a fix button. Pure: [WatchHealth.lights] maps [Inputs] to [Light]s. No error codes.
 */
object WatchHealth {
    /** The links, in display order. */
    enum class Kind { BLUETOOTH, SYNC, WEATHER, NOTIFICATIONS, INTERNET, LOCATION }

    /** The light's color. */
    enum class Level { GREEN, YELLOW, RED, OFF }

    /** What the fix button does. */
    enum class Action {
        BLUETOOTH_SETTINGS, APP_SETTINGS, SYNC_NOW, WEATHER_PAGE, NOTIFICATION_ACCESS, NOTIFICATION_PAGE,
        PRIVACY, LOCATION_PERMISSION, CONNECT,
    }

    /** Which state to show; the card turns it into a short state and a one-sentence detail. */
    enum class Msg {
        BT_OFF, BT_PERMISSION, BT_TURNED_OFF, BT_CONNECTED, BT_CONNECTING, BT_RETRYING, BT_WAITING, BT_FAILED,
        SYNC_OFF, SYNC_RUNNING, SYNC_OK, SYNC_OLD, SYNC_STALE, SYNC_NEVER, SYNC_FAILED,
        WX_OFF, WX_NO_APP, WX_FRESH, WX_AGING, WX_STOPPED, WX_ASKED_NO_DATA,
        NOTIFY_OFF, NOTIFY_NO_ACCESS, NOTIFY_UNBOUND, NOTIFY_OK,
        NET_OFF, NET_FAILED, NET_OK,
        LOC_OFF, LOC_SHARING_OFF, LOC_SHARED, LOC_NO_FIX, LOC_READY,
    }

    /** One light. [sec] is a time for states that show one (epoch seconds). */
    data class Light(val kind: Kind, val level: Level, val msg: Msg, val action: Action? = null, val sec: Long? = null)

    /** What the lights are worked out from. */
    data class Inputs(
        /** Seconds now. */
        val nowSec: Long,
        /** The watch's connection state; null when Self Watch is not managing it (turned off). */
        val state: ConnectionState?,
        /** End of the last successful sync, or null. */
        val lastSyncSec: Long?,
        /** Bluetooth is on. */
        val bluetoothOn: Boolean,
        /** The Bluetooth (Nearby devices) permission is granted. */
        val bluetoothPermission: Boolean,
        /** The service's signals. */
        val link: WatchLinkStatus.Snapshot,
        /** Weather is on (Devices > Weather). */
        val weatherOn: Boolean,
        /** Notifications to the watch are on. */
        val notifyOn: Boolean,
        /** Notification access is granted now. */
        val notifyAccess: Boolean,
        /** The GPS help switch (Privacy center). GPS help is served from the phone, so it is not part of the internet light. */
        val gpsHelpOn: Boolean,
        /** The watch app internet switch (Privacy center). */
        val watchWebOn: Boolean,
        /** Location permission is granted. */
        val locationPermission: Boolean,
        /** The watch's "Share the phone's location with the watch" switch (Devices > Watch settings; on by default). */
        val locationSharing: Boolean = true,
    )

    /** Forecast age that turns the weather light yellow. */
    const val WEATHER_AGING_SEC: Long = 3 * 3600

    /** Forecast age that turns it red (the service stops pushing a forecast this old). */
    const val WEATHER_STALE_SEC: Long = 6 * 3600

    /** Sync age that turns the sync light yellow. */
    const val SYNC_OLD_SEC: Long = 6 * 3600

    /** Sync age that turns it red. */
    const val SYNC_STALE_SEC: Long = 24 * 3600

    /** How long a watch request (weather, location) stays relevant. */
    const val RECENT_SEC: Long = 24 * 3600

    /** How long a failed watch app internet request keeps the light red (a newer success clears it at once). */
    const val NET_FAIL_SEC: Long = 3600

    /** Every light, in display order. */
    fun lights(i: Inputs): List<Light> = listOf(bluetooth(i), sync(i), weather(i), notifications(i), internet(i), location(i))

    /** Bluetooth link. */
    fun bluetooth(i: Inputs): Light {
        val k = Kind.BLUETOOTH
        if (!i.bluetoothOn) return Light(k, Level.OFF, Msg.BT_OFF, Action.BLUETOOTH_SETTINGS)
        if (!i.bluetoothPermission) return Light(k, Level.OFF, Msg.BT_PERMISSION, Action.APP_SETTINGS)
        return when (val s = i.state) {
            null -> Light(k, Level.OFF, Msg.BT_TURNED_OFF, Action.CONNECT)
            ConnectionState.Ready, is ConnectionState.Syncing -> Light(k, Level.GREEN, Msg.BT_CONNECTED)
            ConnectionState.Connecting, ConnectionState.Handshaking -> Light(k, Level.YELLOW, Msg.BT_CONNECTING)
            ConnectionState.Disconnected -> Light(k, Level.YELLOW, Msg.BT_WAITING)
            is ConnectionState.Failed -> if (s.retryInSec != null) {
                Light(k, Level.YELLOW, Msg.BT_RETRYING)
            } else {
                Light(k, Level.RED, Msg.BT_FAILED, Action.SYNC_NOW)
            }
        }
    }

    /** Health data sync. */
    fun sync(i: Inputs): Light {
        val k = Kind.SYNC
        if (i.state is ConnectionState.Syncing) return Light(k, Level.YELLOW, Msg.SYNC_RUNNING)
        val last = i.lastSyncSec
        // The link is off on purpose (Bluetooth off, no permission, or the watch turned off): sync is off too.
        if (!i.bluetoothOn || !i.bluetoothPermission || i.state == null) return Light(k, Level.OFF, Msg.SYNC_OFF, sec = last)
        val fail = i.link.sync?.takeIf { it.value == "fail" }
        if (fail != null && (last == null || fail.atSec > last)) return Light(k, Level.RED, Msg.SYNC_FAILED, Action.SYNC_NOW, sec = last)
        if (last == null) return Light(k, Level.YELLOW, Msg.SYNC_NEVER, Action.SYNC_NOW)
        val age = i.nowSec - last
        return when {
            age >= SYNC_STALE_SEC -> Light(k, Level.RED, Msg.SYNC_STALE, Action.SYNC_NOW, sec = last)
            age >= SYNC_OLD_SEC -> Light(k, Level.YELLOW, Msg.SYNC_OLD, Action.SYNC_NOW, sec = last)
            else -> Light(k, Level.GREEN, Msg.SYNC_OK, sec = last)
        }
    }

    /** Weather from the weather app. */
    fun weather(i: Inputs): Light {
        val k = Kind.WEATHER
        if (!i.weatherOn) return Light(k, Level.OFF, Msg.WX_OFF, Action.WEATHER_PAGE)
        // No forecast ever: no weather app set up yet. That is setup, not a broken link.
        val received = i.link.weatherReceived?.atSec ?: return Light(k, Level.OFF, Msg.WX_NO_APP, Action.WEATHER_PAGE)
        val age = i.nowSec - received
        if (age >= WEATHER_STALE_SEC) return Light(k, Level.RED, Msg.WX_STOPPED, Action.WEATHER_PAGE, sec = received)
        val asked = i.link.asked[WatchAsk.WEATHER]?.takeIf { i.nowSec - it.atSec in 0..RECENT_SEC && it.atSec >= received }
        if (asked != null && asked.value == "0") return Light(k, Level.YELLOW, Msg.WX_ASKED_NO_DATA, sec = received)
        if (age >= WEATHER_AGING_SEC) return Light(k, Level.YELLOW, Msg.WX_AGING, Action.WEATHER_PAGE, sec = received)
        return Light(k, Level.GREEN, Msg.WX_FRESH, sec = received)
    }

    /** Phone notifications on the watch. */
    fun notifications(i: Inputs): Light {
        val k = Kind.NOTIFICATIONS
        if (!i.notifyOn) return Light(k, Level.OFF, Msg.NOTIFY_OFF, Action.NOTIFICATION_PAGE)
        if (!i.notifyAccess) return Light(k, Level.OFF, Msg.NOTIFY_NO_ACCESS, Action.NOTIFICATION_ACCESS)
        if (i.link.notify?.value == ListenerCheck.NOT_BOUND.name) return Light(k, Level.RED, Msg.NOTIFY_UNBOUND, Action.NOTIFICATION_ACCESS)
        return Light(k, Level.GREEN, Msg.NOTIFY_OK)
    }

    /**
     * The watch's internet through the phone: watch app web requests. GPS help is answered from the file stored on the
     * phone and never goes online, so its results don't count here (a missing file is not a broken connection).
     */
    fun internet(i: Inputs): Light {
        val k = Kind.INTERNET
        if (!i.watchWebOn) return Light(k, Level.OFF, Msg.NET_OFF, Action.PRIVACY)
        val last = i.link.web[NetFeature.WATCH_APP_WEB]
        if (last != null && last.value == "fail" && i.nowSec - last.atSec in 0..NET_FAIL_SEC) {
            return Light(k, Level.RED, Msg.NET_FAILED, Action.PRIVACY, sec = last.atSec)
        }
        return Light(k, Level.GREEN, Msg.NET_OK)
    }

    /** Sharing the phone's location with the watch. */
    fun location(i: Inputs): Light {
        val k = Kind.LOCATION
        if (!i.locationSharing) return Light(k, Level.OFF, Msg.LOC_SHARING_OFF)
        if (!i.locationPermission) return Light(k, Level.OFF, Msg.LOC_OFF, Action.LOCATION_PERMISSION)
        val asked = listOfNotNull(i.link.asked[WatchAsk.LOCATION], i.link.asked[WatchAsk.LIVE_LOCATION])
            .filter { i.nowSec - it.atSec in 0..RECENT_SEC }
            .maxByOrNull { it.atSec }
        if (asked == null) return Light(k, Level.GREEN, Msg.LOC_READY)
        return if (asked.value == "1") {
            Light(k, Level.GREEN, Msg.LOC_SHARED, sec = asked.atSec)
        } else {
            Light(k, Level.YELLOW, Msg.LOC_NO_FIX, sec = asked.atSec)
        }
    }
}
