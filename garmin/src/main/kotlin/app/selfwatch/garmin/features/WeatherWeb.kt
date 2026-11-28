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
import app.selfwatch.model.watch.WeatherCondition
import app.selfwatch.model.watch.WeatherDay
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import kotlin.math.roundToInt

/** The latest [WatchCommand.Weather] the app gave, shared by [WeatherHandler] (FIT push) and [WeatherWeb] (web answers). */
public class LatestWeather {
    /** The latest forecast, or null before the app has given one. */
    @Volatile
    public var current: WatchCommand.Weather? = null
}

/**
 * Answers the watch's own weather web requests on the phone, as Gadgetbridge's WeatherInterceptor does: requests to
 * `api.gcs.garmin.com`, `api.gcs.garmin.cn` or `cache.dciwx.com` whose path starts with `/weather/` get HTTP 200 JSON
 * built from [LatestWeather]; [answer] returns null (the watch hears "timed out") when there is no weather yet, for an
 * unknown weather path, or for pointWinds in a format other than JSON.
 *
 * Paths: `/weather/v1|v2/current`, `/weather/v1|v2/forecast/day`, `/weather/v1|v2/forecast/hour` and
 * `/weather/pointWinds`. Self Watch has no hourly forecast, so the hourly answer is `[]` and pointWinds has no
 * winds, exactly what the reference sends when its hourly list is empty. Values the model does not hold are left out
 * of the JSON (the reference's classes declare them nullable and Gson omits nulls) rather than sent as the
 * reference's zero defaults (0 K would show as -273 °C); the wind object is always present, with the reference's 0
 * defaults when unknown.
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
        val json: Any = when (val path = uri.path ?: "") {
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:87-111
            "/weather/v1/forecast/day", "/weather/v2/forecast/day" -> {
                val version = if (path.startsWith("/weather/v2/")) 2 else 1
                val duration = num(query, "duration", 5).toInt()
                val tempUnit = query["tempUnit"] ?: "CELSIUS"
                val speedUnit = query["speedUnit"] ?: "KILOMETERS_PER_HOUR"
                val zone = clock.zone()
                val today = Day.of(w.now.tSec, zone)
                val todayForecast = w.days.firstOrNull { it.day == today }
                // The reference's forecasts are the days after today, in order (WeatherSpec.kt:69-71).
                val forecasts = w.days.filter { it.day > today }.sortedBy { it.day }
                val out = ArrayList<Any>()
                // Today from the current values (Ref: Gadgetbridge 160beab41 model/WeatherSpec.kt:234-249 todayAsDaily).
                out.add(
                    day(
                        version, today, todayForecast?.minC10, todayForecast?.maxC10, w.now.condition, todayForecast?.precipPct,
                        w.now.windKmhX10, w.now.windDeg, w.now.humidityPct, tempUnit, speedUnit,
                    ),
                )
                // The reference adds min(duration, forecasts) - 1 more days (so today plus duration - 1 at most).
                for (i in 0 until minOf(duration, forecasts.size) - 1) {
                    val d: WeatherDay = forecasts[i]
                    // Daily wind is not in the model: the reference's Daily defaults (0 km/h, 0°) apply.
                    out.add(day(version, d.day, d.minC10, d.maxC10, d.condition, d.precipPct, null, null, null, tempUnit, speedUnit))
                }
                out
            }
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:112-139
            // (one entry per hourly forecast; Self Watch has none, so the list is empty)
            "/weather/v1/forecast/hour", "/weather/v2/forecast/hour" -> emptyList<Any>()
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:140-151, 300-333
            "/weather/v1/current", "/weather/v2/current" -> {
                val tempUnit = query["tempUnit"] ?: "CELSIUS"
                val speedUnit = query["speedUnit"] ?: "METERS_PER_SECOND"
                val n = w.now
                linkedMapOf(
                    "epochSeconds" to n.tSec.toInt(),
                    "temperature" to temperature(kelvin(n.tempC10), tempUnit),
                    // The reference sends the provider's condition text; the model has only the condition, so its
                    // English label is sent (left out when unknown, as a null text is).
                    "description" to owmCode(n.condition).let { OWM_LABELS[it] },
                    "icon" to garminIcon(owmCode(n.condition)),
                    "feelsLikeTemperature" to n.feelsLikeC10?.let { temperature(kelvin(it), tempUnit) },
                    "dewPoint" to null, // not in the model
                    "relativeHumidity" to n.humidityPct,
                    "wind" to wind(n.windKmhX10, n.windDeg, speedUnit),
                    "locationName" to n.location,
                    "visibility" to null, // not in the model
                    "pressure" to null, // not in the model
                    // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:330 (always 0)
                    "pressureChange" to value(0f, "INCHES_OF_MERCURY"),
                    "cloudCoverage" to null, // not in the model
                )
            }
            // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/WeatherInterceptor.java:158-168, 375-408
            // (winds come from the hourly forecast, which Self Watch does not have, so W is empty)
            "/weather/pointWinds" -> {
                if ((query["rspFmt"] ?: "json") != "json") return null
                linkedMapOf(
                    "CcPointWinds" to linkedMapOf(
                        "i" to w.now.tSec.toInt(),
                        "lat" to num(query, "lat", 0).toFloat(),
                        "lon" to num(query, "lon", 0).toFloat(),
                        "W" to emptyList<Any>(),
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
        condition: WeatherCondition,
        precipPct: Int?,
        windKmhX10: Int?,
        windDeg: Int?,
        humidityPct: Int?,
        tempUnit: String,
        speedUnit: String,
    ): Map<String, Any?> {
        val dow = date.toLocalDate().dayOfWeek.value // 1 Monday .. 7 Sunday
        val code = owmCode(condition)
        val label = OWM_LABELS[code] ?: "" // WeatherMapper.getConditionString: "" for an unknown code
        return linkedMapOf(
            // v2: 1 Monday .. 7 Sunday (BLETypeConversions.dayOfWeekToRawBytes); v1: 1 Sunday (Calendar.DAY_OF_WEEK).
            "dayOfWeek" to if (version == 2) dow else dow % 7 + 1,
            "description" to label,
            "summary" to label,
            "high" to maxC10?.let { temperature(kelvin(it), tempUnit) },
            "low" to minC10?.let { temperature(kelvin(it), tempUnit) },
            "precipProb" to precipPct,
            "icon" to garminIcon(code),
            // Sunrise and sunset: the model has none and no location to compute them, so they are left out (the
            // reference leaves them out too when its solar calculation finds no rise or set).
            "epochSunrise" to null,
            "epochSunset" to null,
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

        /**
         * °C ×10 back to the whole Kelvin the reference's WeatherSpec holds. The service's relay makes °C ×10 from
         * whole Kelvin as round(K × 10 − 2731.5), so this gives back the same Kelvin.
         */
        fun kelvin(c10: Int): Int = ((c10 + 2731.5) / 10.0).roundToInt()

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

        /**
         * The OpenWeatherMap code for a model condition (the codes the service's relay maps from); UNKNOWN is 3200,
         * WeatherSpec's default currentConditionCode (Ref: Gadgetbridge 160beab41 model/WeatherSpec.kt:45).
         */
        fun owmCode(c: WeatherCondition): Int = when (c) {
            WeatherCondition.CLEAR -> 800
            WeatherCondition.PARTLY_CLOUDY -> 801
            WeatherCondition.CLOUDY -> 804
            WeatherCondition.RAIN -> 501
            WeatherCondition.SHOWERS -> 521
            WeatherCondition.THUNDER -> 211
            WeatherCondition.SNOW -> 601
            WeatherCondition.SLEET -> 611
            WeatherCondition.FOG -> 741
            WeatherCondition.HAZE -> 721
            WeatherCondition.WINDY -> 905
            WeatherCondition.UNKNOWN -> 3200
        }

        // English labels for those codes. Ref: Gadgetbridge 160beab41 model/weather/OwmCondition.kt and
        // res/values/strings.xml (weather_condition_*), via WeatherMapper.getConditionString.
        val OWM_LABELS = mapOf(
            800 to "clear sky", 801 to "few clouds", 804 to "overcast clouds", 501 to "moderate rain",
            521 to "shower rain", 211 to "thunderstorm", 601 to "snow", 611 to "sleet", 741 to "fog",
            721 to "haze", 905 to "windy",
        )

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
