/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.model.location

/**
 * One position for the watch: degrees, metres, metres per second, Unix milliseconds. Null fields are left out of
 * what the watch gets.
 */
public data class GeoFix(
    val latDeg: Double,
    val lonDeg: Double,
    val timeMs: Long,
    val altitudeM: Double? = null,
    val horizontalAccuracyM: Float? = null,
    val verticalAccuracyM: Float? = null,
    val courseDeg: Float? = null,
    val speedMps: Float? = null,
)

/**
 * Where the watch's location requests are answered from, as Gadgetbridge answers them: the phone's last known
 * position when the watch asks where it is, and the phone's GPS while the watch asks for live location.
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/ProtocolBufferHandler.java (getLocationRequest: last known
 * location; locationUpdatedSetEnabledRequest: GPS stream when "send GPS to watch" is on), GarminSupport.onSetGpsLocation
 */
public interface WatchLocationSource {
    /** The phone's last known position (or a fallback such as the forecast's place); null when there is none. */
    public suspend fun lastKnown(): GeoFix?

    /** True when live GPS may be sent to the watch (permission granted and the user's switch on). */
    public suspend fun liveAllowed(): Boolean

    /** Starts live fixes about every [intervalMs]; each goes to [onFix]. Returns a handle that stops them, or null. */
    public fun startLive(intervalMs: Long, onFix: (GeoFix) -> Unit): AutoCloseable?

    /** No location at all (the watch hears "no valid location", as before). */
    public object None : WatchLocationSource {
        override suspend fun lastKnown(): GeoFix? = null

        override suspend fun liveAllowed(): Boolean = false

        override fun startLive(intervalMs: Long, onFix: (GeoFix) -> Unit): AutoCloseable? = null
    }
}
