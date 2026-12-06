/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.pb

import app.selfwatch.garmin.pb.proto.CoreProto
import app.selfwatch.garmin.pb.proto.CredentialsProto
import app.selfwatch.garmin.pb.proto.DeviceStatusProto
import app.selfwatch.garmin.pb.proto.SmartProto.Smart
import app.selfwatch.garmin.session.GarminSessionContext
import app.selfwatch.garmin.session.GarminTime
import app.selfwatch.model.location.GeoFix
import app.selfwatch.model.location.WatchLocationSource
import app.selfwatch.model.result.Outcome
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import app.selfwatch.model.log.SwLog
import app.selfwatch.model.watch.WatchEvent
import java.security.SecureRandom
import java.util.UUID

/**
 * The always-on protobuf services: core (connection ready, sync status, location), device status
 * (battery over protobuf) and Garmin Connect sign-in requests (COMPATIBILITY R1).
 *
 * - Connection-ready notification and sync response: noted, no answer (the reference found that some
 *   firmware misbehaves when this gets a response).
 * - Location request: answered with [location]'s last known position (GENERAL_LOCATION), or "no valid
 *   location" when it has none, as the reference does.
 * - Live location (location-updated-set-enabled): OK for REALTIME_TRACKING when [location] allows live GPS, then the
 *   phone's fixes go to the watch as location-updated notifications ([send]) until the watch turns it off or the
 *   connection ends; every other kind is NOT_AVAILABLE, as in the reference.
 * - Battery status response: becomes [WatchEvent.Battery].
 * - Sign-in (OAuth) request: answered with fake credentials only when the session's auth policy allows it
 *   (the per-watch setting `devices.<id>.fake_auth`); otherwise left unhandled, which the service reports
 *   as "unknown request", exactly as the reference does with fake OAuth off. Either way the request
 *   becomes [WatchEvent.GarminSignInRequested], so the app can point the user to the setting.
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/ProtocolBufferHandler.java (processProtobufCoreRequest,
 * processProtobufDeviceStatusResponse, the gc_oauth_request branch, getLocationRequest,
 * locationUpdatedSetEnabledRequest), GarminSupport.java onSetGpsLocation, GarminUtils.java toLocationData
 *
 * @param location where location answers come from.
 * @param send sends a protobuf request to the watch (the live location notifications).
 * @param liveIntervalMs how often live fixes are asked for (the reference uses 1 s).
 */
public class CorePbHandler(
    private val location: WatchLocationSource = WatchLocationSource.None,
    private val send: suspend (GarminSessionContext, Smart) -> Outcome<Unit> = { _, _ -> Outcome.Ok(Unit) },
    private val liveIntervalMs: Long = 1_000,
) : PbHandler {
    private val random = SecureRandom()
    private val liveLock = Any()
    private var live: Pair<GarminSessionContext, AutoCloseable>? = null

    override suspend fun onMessage(smart: Smart, isResponse: Boolean, session: GarminSessionContext): PbResult? {
        if (smart.hasCoreService()) return core(smart.coreService, session)
        if (smart.hasDeviceStatusService()) {
            val ds = smart.deviceStatusService
            if (ds.hasBatteryStatusResponse()) {
                val b = ds.batteryStatusResponse
                SwLog.i(TAG, "battery over protobuf: ${b.status}, ${b.currentBatteryLevel}%")
                if (b.status == DeviceStatusProto.BatteryStatusResponse.Status.OK && b.hasCurrentBatteryLevel() &&
                    b.currentBatteryLevel in 0..100
                ) {
                    session.emit(WatchEvent.Battery(b.currentBatteryLevel))
                }
            }
            return PbResult.Done
        }
        if (smart.hasCredentialsService() && smart.credentialsService.hasGcOauthRequest()) {
            if (!session.auth.allowFakeOAuth) {
                SwLog.w(TAG, "watch asked for Garmin Connect sign-in; answering it is off for this watch")
                session.emit(WatchEvent.GarminSignInRequested(answered = false))
                return null
            }
            SwLog.w(TAG, "answering Garmin Connect sign-in with made-up credentials (on for this watch)")
            session.emit(WatchEvent.GarminSignInRequested(answered = true))
            val creds = CredentialsProto.OAuthCredentials.newBuilder()
                .setConsumerKey(UUID.randomUUID().toString())
                .setConsumerSecret(randomText(35))
                .setOauthToken(UUID.randomUUID().toString())
                .setOauthSecret(randomText(35))
            val response = CredentialsProto.OAuthResponse.newBuilder()
                .setOauthCredentials(creds)
                .setLocation(CredentialsProto.ServerLocation.PRODUCTION)
            return PbResult.Reply(
                Smart.newBuilder()
                    .setCredentialsService(CredentialsProto.CredentialsService.newBuilder().setGcOauthResponse(response))
                    .build(),
            )
        }
        return null
    }

    private suspend fun core(core: CoreProto.CoreService, session: GarminSessionContext): PbResult? = when {
        core.hasConnectionReadyNotification() -> {
            SwLog.i(TAG, "watch says the connection is ready")
            PbResult.Done
        }
        core.hasSyncResponse() -> {
            SwLog.i(TAG, "sync status: ${core.syncResponse.status}")
            PbResult.Done
        }
        core.hasGetLocationRequest() -> {
            val fix = location.lastKnown()
            val response = CoreProto.GetLocationResponse.newBuilder()
            if (fix == null) {
                SwLog.i(TAG, "watch asked where it is; no location to give")
                response.setStatus(CoreProto.GetLocationResponse.Status.NO_VALID_LOCATION)
            } else {
                SwLog.i(TAG, "watch asked where it is; sent the phone's last known location")
                response.setStatus(CoreProto.GetLocationResponse.Status.OK)
                    .setLocationData(locationData(fix, CoreProto.LocationData.DataType.GENERAL_LOCATION))
            }
            PbResult.Reply(Smart.newBuilder().setCoreService(CoreProto.CoreService.newBuilder().setGetLocationResponse(response)).build())
        }
        core.hasLocationUpdatedSetEnabledRequest() -> PbResult.Reply(liveLocation(core.locationUpdatedSetEnabledRequest, session))
        else -> null
    }

    private suspend fun liveLocation(req: CoreProto.LocationUpdatedSetEnabledRequest, session: GarminSessionContext): Smart {
        val allowed = location.liveAllowed()
        val response = CoreProto.LocationUpdatedSetEnabledResponse.newBuilder()
            .setStatus(CoreProto.LocationUpdatedSetEnabledResponse.Status.OK)
        var realtime = false
        if (req.enabled) {
            for (r in req.requestsList) {
                val isRealtime = r.requested == CoreProto.LocationData.DataType.REALTIME_TRACKING
                if (isRealtime) realtime = true
                val status = if (isRealtime && allowed) {
                    CoreProto.LocationUpdatedSetEnabledResponse.RequestStatus.Status.OK
                } else {
                    CoreProto.LocationUpdatedSetEnabledResponse.RequestStatus.Status.NOT_AVAILABLE
                }
                response.addRequests(
                    CoreProto.LocationUpdatedSetEnabledResponse.RequestStatus.newBuilder().setRequested(r.requested).setStatus(status),
                )
            }
        }
        SwLog.i(
            TAG,
            "watch ${if (req.enabled) "asked for" else "stopped"} live location (realtime=$realtime); " +
                "phone GPS ${if (allowed) "allowed" else "not allowed"}",
        )
        if (allowed && realtime) startLive(session) else stopLive()
        return Smart.newBuilder().setCoreService(CoreProto.CoreService.newBuilder().setLocationUpdatedSetEnabledResponse(response)).build()
    }

    private fun startLive(session: GarminSessionContext) {
        synchronized(liveLock) {
            if (live?.first === session) return
            live?.second?.close()
            live = null
        }
        val handle = location.startLive(liveIntervalMs) { fix ->
            session.scope.launch {
                val n = CoreProto.LocationUpdatedNotification.newBuilder()
                    .addLocationData(locationData(fix, CoreProto.LocationData.DataType.REALTIME_TRACKING))
                send(session, Smart.newBuilder().setCoreService(CoreProto.CoreService.newBuilder().setLocationUpdatedNotification(n)).build())
            }
        } ?: return
        synchronized(liveLock) { live = session to handle }
        // The connection ending stops the phone's GPS too.
        session.scope.launch {
            try {
                awaitCancellation()
            } finally {
                synchronized(liveLock) {
                    if (live?.first === session) {
                        live?.second?.close()
                        live = null
                    }
                }
            }
        }
    }

    private fun stopLive() {
        synchronized(liveLock) {
            live?.second?.close()
            live = null
        }
    }

    private fun randomText(n: Int): String = buildString(n) { repeat(n) { append(ALPHANUM[random.nextInt(ALPHANUM.length)]) } }

    /** Conversions, shared with tests. */
    internal companion object {
        const val TAG = "garmin.pb"

        /** Degrees to Garmin semicircles (2^31 per 180 degrees). */
        fun semicircles(deg: Double): Int =
            Math.round(deg * (1L shl 31) / 180.0).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

        /** [fix] as the watch's LocationData (Ref: Gadgetbridge GarminUtils.toLocationData). */
        fun locationData(fix: GeoFix, type: CoreProto.LocationData.DataType): CoreProto.LocationData {
            val b = CoreProto.LocationData.newBuilder()
                .setPosition(CoreProto.ScPoint.newBuilder().setLat(semicircles(fix.latDeg)).setLon(semicircles(fix.lonDeg)))
                .setTimestamp(GarminTime.fromUnix(fix.timeMs / 1000))
                .setDatatype(type)
            fix.altitudeM?.let { b.setAltitude(it.toFloat()) }
            fix.horizontalAccuracyM?.let { b.setHorizontalAccuracy(it) }
            fix.verticalAccuracyM?.let { b.setVerticalAccuracy(it) }
            fix.courseDeg?.let { b.setCourse(it) }
            fix.speedMps?.let { b.setSpeed(it) }
            return b.build()
        }
        const val ALPHANUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    }
}
