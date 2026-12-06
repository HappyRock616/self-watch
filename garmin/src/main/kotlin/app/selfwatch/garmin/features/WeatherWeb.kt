/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import app.selfwatch.model.time.Clock
import app.selfwatch.model.time.Day
import app.selfwatch.model.watch.CiqValue
import app.selfwatch.model.watch.WatchCommand
import app.selfwatch.model.watch.WeatherDay
import app.selfwatch.model.watch.WeatherNow
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/** The latest [WatchCommand.Weather] the app gave, shared by [WeatherHandler] (FIT push) and [WeatherWeb] (web answers). */
public class LatestWeather {
    /** The latest forecast, or null before the app has given one. */
    @Volatile
    public var current: WatchCommand.Weather? = null
}

/**
 * Answers the watch's own weather web requests on the phone, as Gadgetbridge's WeatherInterceptor does: requests to
 * `api.gcs.garmin.com`, `api.gcs.garmin.cn` or `cache.dciwx.com` whose path starts with `/weather/` get HTTP 200 JSON
 * built from [LatestWeather], and are never sent to Garmin; [answer] returns null (the watch hears "timed out") when
 * there is no weather yet, for an unknown weather path, or for pointWinds in a format other than JSON.
 *
 * Paths: `/weather/v1|v2/current`, `/weather/v1|v2/forecast/day`, `/weather/v1|v2/forecast/hour` and
 * `/weather/pointWinds`, with the reference's fields, units and field order. One difference: a value the weather app
 * did not send is left out of the JSON (the reference's classes declare them nullable and Gson omits nulls) rather
 * than sent as the reference's zero default (0 K would show as -273 °C). The wind object is always present, with the
 * reference's 0 defaults when unknown.
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java (whole file)
 */
public class WeatherWeb(private val latest: LatestWeather, private val clock: Clock) {
    /** True for a weather request, by the reference's rule. */
    public fun supports(url: String): Boolean {
        val uri = parse(url) ?: return false
        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:64-69
        return uri.host in HOSTS && (uri.path ?: "").startsWith("/weather/")
    }

    /** The JSON answer (UTF-8; sent as HTTP 200 `application/json`) to a [supports] request, or null to answer "timed out". */
    public fun answer(url: String): ByteArray? {
        val uri = parse(url) ?: return null
        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:78-83 (no weather → null)
        val w = latest.current ?: return null
        val query = query(uri.rawQuery)
        val n = w.now
        val nowCode = WeatherCodes.owm(n.conditionCode, n.condition)
        val json: Any = when (val path = uri.path ?: "") {
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:87-111
            "/weather/v1/forecast/day", "/weather/v2/forecast/day" -> {
                val version = if (path.startsWith("/weather/v2/")) 2 else 1
                val duration = num(query, "duration", 5).toInt()
                val tempUnit = query["tempUnit"] ?: "CELSIUS"
                val speedUnit = query["speedUnit"] ?: "KILOMETERS_PER_HOUR"
                val zone = clock.zone()
                val today = Day.of(n.tSec, zone)
                val todayForecast = w.days.firstOrNull { it.day == today }
                // The reference's forecasts are the days after today, in order (WeatherSpec.kt:69-71).
                val forecasts = w.days.filter { it.day > today }.sortedBy { it.day }
                val out = ArrayList<Any>()
                // Today from the current values (Ref: Gadgetbridge 160beab41 model/WeatherSpec.kt:234-249 todayAsDaily).
                out.add(
                    day(
                        version, today, todayForecast?.minC10, todayForecast?.maxC10, nowCode,
                        n.precipPct ?: todayForecast?.precipPct, n.sunriseSec, n.sunsetSec,
                        n.windKmhX10, n.windDeg, n.humidityPct, n, tempUnit, speedUnit,
                    ),
                )
                // The reference adds min(duration, forecasts) - 1 more days (so today plus duration - 1 at most), each
                // dated the forecast's day plus one more day (Calendar.add(DAY_OF_MONTH, 1)).
                for (i in 0 until minOf(duration, forecasts.size) - 1) {
                    val d: WeatherDay = forecasts[i]
                    out.add(
                        day(
                            version, today.plusDays(i + 1), d.minC10, d.maxC10, WeatherCodes.owm(d.conditionCode, d.condition),
                            d.precipPct, d.sunriseSec, d.sunsetSec, d.windKmhX10, d.windDeg, d.humidityPct, n, tempUnit, speedUnit,
                        ),
                    )
                }
                out
            }
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:112-139, 259-298
            "/weather/v1/forecast/hour", "/weather/v2/forecast/hour" -> {
                val duration = num(query, "duration", 13).toInt()
                val speedUnit = query["speedUnit"] ?: "METERS_PER_SECOND"
                val tempUnit = query["tempUnit"] ?: "CELSIUS"
                // Air quality comes from the current conditions, as in the reference.
                val air = n.airQuality?.let { WeatherCodes.aqiLevel(it.aqi) }
                w.hours.take(maxOf(0, minOf(duration, w.hours.size))).map { h ->
                    val code = WeatherCodes.owm(h.conditionCode, h.condition)
                    linkedMapOf(
                        "epochSeconds" to h.tSec.toInt(),
                        "description" to WeatherCodes.text(code),
                        "temp" to temperature(WeatherCodes.kelvin(h.tempC10), tempUnit),
                        "precipProb" to h.precipPct,
                        "wind" to wind(h.windKmhX10, h.windDeg, speedUnit),
                        "icon" to garminIcon(code),
                        "uvIndex" to h.uvIndex,
                        "relativeHumidity" to h.humidityPct,
                        "airQuality" to air,
                    )
                }
            }
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:140-151, 300-333
            "/weather/v1/current", "/weather/v2/current" -> {
                val tempUnit = query["tempUnit"] ?: "CELSIUS"
                val speedUnit = query["speedUnit"] ?: "METERS_PER_SECOND"
                linkedMapOf(
                    "epochSeconds" to n.tSec.toInt(),
                    "temperature" to temperature(WeatherCodes.kelvin(n.tempC10), tempUnit),
                    // The weather app's own text, as the reference; forecasts stored before 0.0.7 have none, so the
                    // English text for the condition code is sent.
                    "description" to (n.conditionText ?: WeatherCodes.text(nowCode).ifEmpty { null }),
                    "icon" to garminIcon(nowCode),
                    "feelsLikeTemperature" to n.feelsLikeC10?.let { temperature(WeatherCodes.kelvin(it), tempUnit) },
                    "dewPoint" to n.dewPointC10?.let { temperature(WeatherCodes.kelvin(it), tempUnit) },
                    "relativeHumidity" to n.humidityPct,
                    "wind" to wind(n.windKmhX10, n.windDeg, speedUnit),
                    "locationName" to n.location,
                    "visibility" to n.visibilityM?.let { value(it, "METER") },
                    // millibar × 0.02953 = inches of mercury (float × double, as the reference).
                    "pressure" to n.pressureMb?.let { value(it.toDouble() * 0.02953, "INCHES_OF_MERCURY") },
                    // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:330 (always 0)
                    "pressureChange" to value(0f, "INCHES_OF_MERCURY"),
                    "cloudCoverage" to n.cloudCoverPct,
                )
            }
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:158-168, 375-426
            // (winds from the first four hours of the hourly forecast, in knots, gusts = speed × 1.47)
            "/weather/pointWinds" -> {
                if ((query["rspFmt"] ?: "json") != "json") return null
                val t0 = w.hours.firstOrNull()?.tSec ?: 0L
                linkedMapOf(
                    "CcPointWinds" to linkedMapOf(
                        "i" to n.tSec.toInt(),
                        "lat" to num(query, "lat", 0).toFloat(),
                        "lon" to num(query, "lon", 0).toFloat(),
                        "W" to w.hours.take(4).map { h ->
                            val knots = ((h.windKmhX10 ?: 0) / 10f) / 1.852f
                            linkedMapOf(
                                "t" to (h.tSec - t0).toInt(),
                                "s" to knots,
                                "d" to (h.windDeg ?: 0),
                                "g" to knots * 1.47f,
                            )
                        },
                    ),
                )
            }
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:169-171
            else -> return null
        }
        return StringBuilder().also { write(json, it) }.toString().toByteArray(Charsets.UTF_8)
    }

    // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:207-257
    private fun day(
        version: Int,
        date: Day,
        minC10: Int?,
        maxC10: Int?,
        code: Int,
        precipPct: Int?,
        sunriseSec: Long?,
        sunsetSec: Long?,
        windKmhX10: Int?,
        windDeg: Int?,
        humidityPct: Int?,
        now: WeatherNow,
        tempUnit: String,
        speedUnit: String,
    ): Map<String, Any?> {
        val dow = date.toLocalDate().dayOfWeek.value // 1 Monday .. 7 Sunday
        val label = WeatherCodes.text(code) // WeatherMapper.getConditionString: "" for an unknown code
        // The weather app's sunrise and sunset when it sent both, else computed for the day (the reference computes
        // at the phone's last known location; Self Watch uses the forecast's position). Left out when neither works.
        val sun: Pair<Long, Long>? = if (sunriseSec != null && sunsetSec != null) {
            sunriseSec to sunsetSec
        } else {
            val lat = now.latitude
            val lon = now.longitude
            if (lat != null && lon != null) WeatherCodes.sunTimes(date.toLocalDate(), clock.zone(), lat, lon) else null
        }
        return linkedMapOf(
            // v2: 1 Monday .. 7 Sunday (BLETypeConversions.dayOfWeekToRawBytes); v1: 1 Sunday (Calendar.DAY_OF_WEEK).
            "dayOfWeek" to if (version == 2) dow else dow % 7 + 1,
            "description" to label,
            "summary" to label,
            "high" to maxC10?.let { temperature(WeatherCodes.kelvin(it), tempUnit) },
            "low" to minC10?.let { temperature(WeatherCodes.kelvin(it), tempUnit) },
            "precipProb" to precipPct,
            "icon" to garminIcon(code),
            "epochSunrise" to sun?.first?.toInt(),
            "epochSunset" to sun?.second?.toInt(),
            "wind" to wind(windKmhX10, windDeg, speedUnit),
            "humidity" to humidityPct,
        )
    }

    // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:361-373
    private fun wind(kmhX10: Int?, deg: Int?, speedUnit: String): Map<String, Any?> {
        val direction = deg ?: 0 // WeatherSpec default windDirection = 0
        return linkedMapOf(
            "speed" to speed((kmhX10 ?: 0) / 10f, speedUnit),
            "directionString" to windDirection(direction),
            "direction" to direction,
        )
    }

    private companion object {
        val HOSTS = setOf("api.gcs.garmin.com", "api.gcs.garmin.cn", "cache.dciwx.com")

        fun parse(url: String): URI? = try {
            URI(url)
        } catch (e: URISyntaxException) {
            null
        }

        // Ref: Gadgetbridge 160beab41 util/HttpUtils.java:22-42 (urlQueryParameters)
        fun query(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in raw.split('&')) {
                val parts = pair.split("=", limit = 2)
                try {
                    out[URLDecoder.decode(parts[0], "UTF-8")] = if (parts.size == 2) URLDecoder.decode(parts[1], "UTF-8") else ""
                } catch (e: IllegalArgumentException) {
                    // skipped, as the reference logs and skips it
                }
            }
            return out
        }

        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:184-196
        // (the default when missing or not a number)
        fun num(query: Map<String, String>, key: String, default: Int): Double =
            query[key]?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: default.toDouble()

        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:437-450
        fun temperature(kelvin: Int, unit: String): Map<String, Any?> = when (unit) {
            "FAHRENHEIT" -> value((kelvin - 273.15) * (9.0 / 5.0) + 32.0, "FAHRENHEIT")
            "KELVIN" -> value(kelvin, "KELVIN")
            // #4313: the reference subtracts 273 on purpose.
            else -> value(kelvin - 273, "CELSIUS")
        }

        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:452-461
        fun speed(kmph: Float, unit: String): Map<String, Any?> = when (unit) {
            "METERS_PER_SECOND" -> value(kmph.toDouble() / 3.6, "METERS_PER_SECOND")
            else -> value(kmph, "KILOMETERS_PER_HOUR")
        }

        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:350-359
        fun value(v: Number, units: String): Map<String, Any?> = linkedMapOf("value" to v, "units" to units)

        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:428-435
        fun windDirection(degrees: Int): String {
            val d = (degrees % 360 + 360) % 360
            val index = Math.round((d % 360).toDouble() / 45).toInt()
            return arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")[index % 8]
        }

        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:482-630
        fun garminIcon(owm: Int): Int = when (owm) {
            200, 201, 202, 210, 211, 212, 221, 230, 231, 232 -> 27
            901, 781, 900, 771, 960, 961, 902, 962 -> 46
            300, 301, 302, 310, 311, 312, 313, 314, 321, 500, 501, 502, 503, 504, 520, 521, 522, 531 -> 17
            906, 615, 616, 511 -> 40
            611, 612, 600, 601, 602, 620, 621, 622 -> 38
            701, 711, 721, 731, 741, 751, 761, 762 -> 47
            800, 904 -> 5
            801, 802 -> 8
            803, 804 -> 15
            905, 951, 952, 953, 954, 955, 956, 957, 958, 959 -> 46
            else -> 35
        }

        /** JSON as Gson writes it: fields in order, nulls left out, Float and Double in their own toString. */
        fun write(v: Any?, sb: StringBuilder) {
            when (v) {
                null -> sb.append("null")
                is String -> sb.append(CiqJson.write(CiqValue.Str(v)))
                is Int, is Long -> sb.append(v.toString())
                is Float -> sb.append(v.toString())
                is Double -> sb.append(v.toString())
                is Map<*, *> -> {
                    sb.append('{')
                    var first = true
                    for ((k, e) in v) {
                        if (e == null) continue
                        if (!first) sb.append(',')
                        first = false
                        sb.append(CiqJson.write(CiqValue.Str(k.toString()))).append(':')
                        write(e, sb)
                    }
                    sb.append('}')
                }
                is List<*> -> {
                    sb.append('[')
                    v.forEachIndexed { i, e ->
                        if (i > 0) sb.append(',')
                        write(e, sb)
                    }
                    sb.append(']')
                }
                else -> sb.append(CiqJson.write(CiqValue.Str(v.toString())))
            }
        }
    }
}
