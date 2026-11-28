/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import java.net.URI
import java.net.URISyntaxException
import java.util.UUID

/**
 * Fake answers to the watch's Garmin sign-in token requests (HTTP POST over the protobuf HTTP service), used only
 * when fake sign-in is on for the watch (`devices.<id>.fake_auth`). Without an answer the watch asks again about
 * every minute and never asks for weather.
 *
 * - `/oauth/connect_exchange/token`, `/api/oauth/token`, `/oauth/refresh_token/token`: snake_case OAuth answer
 *   (the refresh paths keep the refresh token the watch sent).
 * - `/oauthTokenExchangeService/connectToIT`: camelCase answer.
 * - Any other path under the three prefixes: no answer (the caller answers "timed out").
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/OauthInterceptor.java:50-54 (paths),
 * 59-62 (POST only), 64-73 (fake OAuth off → no answer), 75-121 (scopes), 123-140 (connect_exchange,
 * snake_case; commit 37d15e615 "the watch discards the token, retries every minute and never requests weather"),
 * 141-155 (connectToIT, camelCase), 156-191 (refresh, same refresh token), 240-259 (field names);
 * HttpHandler.java:60-70 (interceptor order: weather, ephemeris, ..., OAuth, ..., firewall).
 */
public object OauthWeb {
    private val PREFIXES = listOf("/api/oauth/", "/oauth/", "/oauthTokenExchangeService/")

    /** 90 days, as the reference sends. */
    private const val EXPIRES_IN = 7_776_000

    /** One year (a string in the reference's answer). */
    private const val REFRESH_EXPIRES_IN = "31536000"

    private val SCOPES = linkedSetOf(
        "GCS_EPHEMERIS_SONY_READ", "GCS_CIQ_APPSTORE_MOBILE_READ", "GCS_EMERGENCY_ASSISTANCE_CREATE",
        "GCS_GEOLOCATION_ELEVATION_READ", "GCS_IMAGE_READ", "GCS_LIVETRACK_FIT_CREATE", "GCS_LIVETRACK_FIT_READ",
        "GCS_LIVETRACK_FIT_UPDATE", "OMT_GOLF_SUBSCRIPTION_READ", "OMT_SUBSCRIPTION_READ", "CSE_CDS_ACCOUNT_READ",
        "GCS_DEVICE_INSTRUCTION_OUTDOOR_READ", "GCS_IMAGE_STORAGE_READ", "GCS_LIVE_EVENT_SHARING_CREATE",
        "GCS_LTE_SIGNAL_UPDATE", "GCS_MESSAGING_FITNESS_CREATE", "GCS_MESSAGING_FITNESS_READ",
        "GCS_MESSAGING_FITNESS_UPDATE", "GCS_STOCKS_READ", "GCS_TIDE_READ", "GCS_WEATHER_RACEDAY_READ",
        "MARINE_SERVER_ACCESS", "MARINE_SERVER_CHARTS_SUBSCRIPTION_READ", "MARINE_SERVER_CHARTS_SUBSCRIPTION_WRITE",
        "OMT_BIRDSEYE_READ", "OMT_OUTDOOR_MAP_SUBSCRIPTION_CREATE", "OMT_OUTDOOR_MAP_SUBSCRIPTION_DELETE",
        "OMT_OUTDOOR_MAP_SUBSCRIPTION_READ", "YAR_BILLING_SUBSCRIBER_READ", "YAR_INREACH_HERMES_READ",
        "YAR_INREACH_IRIS_CREATE", "YAR_INREACH_IRIS_READ", "YAR_INREACH_IRIS_UPDATE", "YAR_INREACH_VOICE_EVENT_CREATE",
    ).joinToString(" ")

    /** True when [url]'s path is a sign-in path. */
    public fun supports(url: String): Boolean {
        val path = path(url) ?: return false
        return PREFIXES.any { path.startsWith(it) }
    }

    /** The JSON answer to a POST to [url] with form [body], or null for an unknown sign-in path. */
    public fun answer(url: String, body: String?): ByteArray? {
        val json = when (path(url)) {
            "/oauth/connect_exchange/token" -> snake(newToken())
            "/api/oauth/token", "/oauth/refresh_token/token" -> snake(refreshTokenOf(body) ?: newToken())
            "/oauthTokenExchangeService/connectToIT" ->
                "{\"accessToken\":\"${newToken()}\",\"tokenType\":\"Bearer\",\"refreshToken\":\"${newToken()}\"," +
                    "\"expiresIn\":$EXPIRES_IN,\"scope\":\"$SCOPES\",\"refreshTokenExpiresIn\":\"$REFRESH_EXPIRES_IN\"," +
                    "\"customerId\":\"${newToken()}\"}"
            else -> return null
        }
        return json.toByteArray(Charsets.UTF_8)
    }

    private fun snake(refreshToken: String): String =
        "{\"access_token\":\"${newToken()}\",\"token_type\":\"Bearer\",\"expires_in\":$EXPIRES_IN," +
            "\"scope\":\"$SCOPES\",\"refresh_token\":\"${escape(refreshToken)}\"," +
            "\"refresh_token_expires_in\":\"$REFRESH_EXPIRES_IN\",\"customerId\":\"${newToken()}\"}"

    /** `refresh_token` from a form body `grant_type=refresh_token&refresh_token=x&client_id=y`. */
    internal fun refreshTokenOf(body: String?): String? = body?.split('&')
        ?.map { it.split('=') }
        ?.firstOrNull { it.size == 2 && it[0] == "refresh_token" }
        ?.get(1)?.takeIf { it.isNotEmpty() }

    private fun newToken(): String = UUID.randomUUID().toString()

    private fun path(url: String): String? = try {
        URI(url).path
    } catch (e: URISyntaxException) {
        null
    }

    private fun escape(s: String): String = buildString {
        for (c in s) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c < ' ' -> append(String.format("\\u%04x", c.code))
                else -> append(c)
            }
        }
    }
}
