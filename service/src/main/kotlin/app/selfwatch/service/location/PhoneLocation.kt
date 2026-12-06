/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import app.selfwatch.db.SettingKeys
import app.selfwatch.db.SettingsStore
import app.selfwatch.model.location.GeoFix
import app.selfwatch.model.location.WatchLocationSource
import app.selfwatch.model.log.SwLog

/**
 * The phone's location for one watch, from Android's own location service (no Google Play Services), as
 * Gadgetbridge does: the last known position when the watch asks where it is, and the GPS while the watch asks for
 * live location. Nothing leaves the phone except to the watch.
 *
 * Needs the location permission; with it missing, [lastKnown] falls back to [fallback] (the latest forecast's place)
 * and live location is unavailable. The per-watch switch [SettingKeys.deviceShareLocation] (on by default) turns both
 * off.
 *
 * Ref: Gadgetbridge 160beab41 externalevents/gps/GBLocationService + CurrentPosition.getLastKnownLocation
 */
public class PhoneLocation(
    ctx: Context,
    private val settings: SettingsStore,
    private val deviceId: Long,
    private val fallback: suspend () -> GeoFix? = { null },
) : WatchLocationSource {
    private val app: Context = ctx.applicationContext ?: ctx
    private val lm: LocationManager? = ContextCompat.getSystemService(app, LocationManager::class.java)

    private suspend fun shared(): Boolean = settings.getBool(SettingKeys.deviceShareLocation(deviceId), fallback = true)

    override suspend fun lastKnown(): GeoFix? {
        if (!shared()) return null
        val best = if (granted(app)) newest() else null
        return best?.toFix() ?: fallback()
    }

    override suspend fun liveAllowed(): Boolean = shared() && granted(app) && lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true

    @SuppressLint("MissingPermission") // checked by granted()
    override fun startLive(intervalMs: Long, onFix: (GeoFix) -> Unit): AutoCloseable? {
        val m = lm ?: return null
        if (!granted(app)) return null
        val listener = LocationListener { loc -> onFix(loc.toFix()) }
        return try {
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, intervalMs, 0f, listener, Looper.getMainLooper())
            SwLog.i(TAG, "phone GPS on for the watch")
            AutoCloseable {
                runCatching { m.removeUpdates(listener) }
                SwLog.i(TAG, "phone GPS off for the watch")
            }
        } catch (e: SecurityException) {
            SwLog.w(TAG, "phone GPS refused", e)
            null
        } catch (e: IllegalArgumentException) {
            SwLog.w(TAG, "no GPS provider", e)
            null
        }
    }

    @SuppressLint("MissingPermission") // checked by the caller
    private fun newest(): Location? {
        val m = lm ?: return null
        val providers = buildList {
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        return providers.mapNotNull { p ->
            try {
                m.getLastKnownLocation(p)
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }.maxByOrNull { it.time }
    }

    /** Conversions and the permission check. */
    public companion object {
        private const val TAG = "PhoneLocation"

        /** True when the app may read the phone's location (fine or coarse). */
        public fun granted(ctx: Context): Boolean =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

        internal fun Location.toFix(): GeoFix = GeoFix(
            latDeg = latitude,
            lonDeg = longitude,
            timeMs = time,
            altitudeM = if (hasAltitude()) altitude else null,
            horizontalAccuracyM = if (hasAccuracy()) accuracy else null,
            verticalAccuracyM = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasVerticalAccuracy()) verticalAccuracyMeters else null,
            courseDeg = if (hasBearing()) bearing else null,
            speedMps = if (hasSpeed()) speed else null,
        )
    }
}
