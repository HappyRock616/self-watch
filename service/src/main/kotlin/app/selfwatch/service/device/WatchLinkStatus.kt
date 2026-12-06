/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.device

import app.selfwatch.db.SettingsStore
import app.selfwatch.model.log.SwLog
import app.selfwatch.model.net.NetFeature
import app.selfwatch.model.result.SwError
import app.selfwatch.model.watch.WatchAsk
import app.selfwatch.service.relay.ListenerCheck
import kotlinx.coroutines.CancellationException

/**
 * The signals behind the watch status lights (0.0.7), kept in the settings table so the `:watch` process
 * can write them and the screens (app process) can read them, like [WatchStatus]. One row per signal,
 * each `<epochSec>|<value>[|<detail>]`; nothing personal is stored (no URLs, no payloads, no positions).
 *
 * Writers (all in the service process):
 * - [syncFinished]: DeviceManager after every sync attempt.
 * - [weatherReceived]: WeatherReceiver, when a weather app sends a forecast.
 * - [watchAsked]: DeviceManager, from [app.selfwatch.model.watch.WatchEvent.WatchAsked] (weather and location
 *   requests the watch makes; the garmin module emits it).
 * - [locationRequested] / [locationAnswered]: for a location provider that wants to record what it answered
 *   (same row as [watchAsked] for [WatchAsk.LOCATION] / [WatchAsk.LIVE_LOCATION]).
 * - [webResult]: WebRequestRouter, per network feature (GPS help, watch app requests).
 * - [notificationCheck]: ListenerHealth on each check.
 *
 * Every writer swallows storage errors (a status row must never break the watch link).
 */
public object WatchLinkStatus {
    /** Row: last sync attempt, `sec|ok` or `sec|fail|<SyncFailure>`. */
    public const val SYNC: String = "watchlink.sync"

    /** Row: when a weather app last sent a forecast, `sec`. */
    public const val WEATHER_RECEIVED: String = "watchlink.weather.received"

    /** Row: the last notification-access check, `sec|<ListenerCheck>`. */
    public const val NOTIFY: String = "watchlink.notify"

    /** Row for what the watch last asked for: `sec|1` (answered) or `sec|0`, then `|source` when known. */
    public fun askedKey(what: WatchAsk): String = "watchlink.asked." + what.name.lowercase()

    /** Row for the last result of [feature]'s web requests: `sec|ok` or `sec|fail`. */
    public fun webKey(feature: NetFeature): String = "watchlink.web." + feature.name.lowercase()

    /** Every row, for observers. */
    public val KEYS: List<String> = listOf(SYNC, WEATHER_RECEIVED, NOTIFY) +
        WatchAsk.entries.map { askedKey(it) } + listOf(webKey(NetFeature.GPS_ASSIST), webKey(NetFeature.WATCH_APP_WEB))

    /** Why a sync failed, in words a screen can turn into a plain message (no error details). */
    public enum class SyncFailure { NOT_CONNECTED, TIMEOUT, OTHER }

    /** One stored signal: when, and its value. */
    public data class Signal(val atSec: Long, val value: String, val detail: String? = null)

    /** Everything the lights need from the service. */
    public data class Snapshot(
        val sync: Signal?,
        val weatherReceived: Signal?,
        val notify: Signal?,
        val asked: Map<WatchAsk, Signal>,
        val web: Map<NetFeature, Signal>,
    )

    /** Records the end of a sync attempt: success when [error] is null. */
    public suspend fun syncFinished(settings: SettingsStore, error: SwError?, nowSec: Long) {
        val v = if (error == null) "ok" else "fail|" + failureOf(error).name
        put(settings, SYNC, "$nowSec|$v")
    }

    /** Records that a weather app sent a forecast. */
    public suspend fun weatherReceived(settings: SettingsStore, nowSec: Long) {
        put(settings, WEATHER_RECEIVED, nowSec.toString())
    }

    /** Records that the watch asked for [what], and whether it got real data (from [source]). */
    public suspend fun watchAsked(settings: SettingsStore, what: WatchAsk, answered: Boolean, source: String?, nowSec: Long) {
        val src = source?.filter { it.isLetterOrDigit() || it == '_' }?.take(SOURCE_MAX)?.takeIf { it.isNotEmpty() }
        put(settings, askedKey(what), "$nowSec|${if (answered) 1 else 0}" + (src?.let { "|$it" } ?: ""))
    }

    /** Records a location request the phone could not answer (yet). */
    public suspend fun locationRequested(settings: SettingsStore, live: Boolean, nowSec: Long): Unit =
        watchAsked(settings, if (live) WatchAsk.LIVE_LOCATION else WatchAsk.LOCATION, false, null, nowSec)

    /** Records a location answer sent to the watch, from [source] ("gps", "last_known", "forecast"). */
    public suspend fun locationAnswered(settings: SettingsStore, source: String, live: Boolean, nowSec: Long): Unit =
        watchAsked(settings, if (live) WatchAsk.LIVE_LOCATION else WatchAsk.LOCATION, true, source, nowSec)

    /** Records whether a web request of [feature] worked. */
    public suspend fun webResult(settings: SettingsStore, feature: NetFeature, ok: Boolean, nowSec: Long) {
        put(settings, webKey(feature), "$nowSec|${if (ok) "ok" else "fail"}")
    }

    /** Records the result of a notification-access check. */
    public suspend fun notificationCheck(settings: SettingsStore, result: ListenerCheck, nowSec: Long) {
        put(settings, NOTIFY, "$nowSec|${result.name}")
    }

    /** Reads every signal. */
    public suspend fun load(settings: SettingsStore): Snapshot = Snapshot(
        sync = decode(settings.get(SYNC)),
        weatherReceived = decode(settings.get(WEATHER_RECEIVED)),
        notify = decode(settings.get(NOTIFY)),
        asked = WatchAsk.entries.mapNotNull { a -> decode(settings.get(askedKey(a)))?.let { a to it } }.toMap(),
        web = listOf(NetFeature.GPS_ASSIST, NetFeature.WATCH_APP_WEB)
            .mapNotNull { f -> decode(settings.get(webKey(f)))?.let { f to it } }.toMap(),
    )

    /** The failure kind of [error]. */
    public fun failureOf(error: SwError): SyncFailure = when (error) {
        is SwError.NotConnected -> SyncFailure.NOT_CONNECTED
        is SwError.Timeout -> SyncFailure.TIMEOUT
        else -> SyncFailure.OTHER
    }

    /** A stored row; null when missing or unreadable. */
    public fun decode(text: String?): Signal? {
        if (text.isNullOrEmpty()) return null
        val parts = text.split('|')
        val sec = parts[0].toLongOrNull() ?: return null
        return Signal(sec, parts.getOrNull(1) ?: "", parts.getOrNull(2))
    }

    private suspend fun put(settings: SettingsStore, key: String, value: String) {
        try {
            settings.set(key, value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SwLog.w(TAG, "could not store $key", e)
        }
    }

    private const val TAG = "WatchLinkStatus"
    private const val SOURCE_MAX = 24
}
