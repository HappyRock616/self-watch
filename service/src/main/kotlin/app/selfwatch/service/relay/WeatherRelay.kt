/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.relay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.selfwatch.db.SelfWatchDb
import app.selfwatch.db.SettingKeys
import app.selfwatch.db.SettingsStore
import app.selfwatch.service.device.WatchLinkStatus
import app.selfwatch.model.json.Json
import app.selfwatch.model.json.JsonValue
import app.selfwatch.model.log.SwLog
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.result.SwError
import app.selfwatch.model.time.Day
import app.selfwatch.model.watch.WatchCommand
import app.selfwatch.model.watch.WeatherCondition
import app.selfwatch.model.watch.WeatherAirQuality
import app.selfwatch.model.watch.WeatherDay
import app.selfwatch.model.watch.WeatherHour
import app.selfwatch.model.watch.WeatherNow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.ZoneId
import java.util.zip.GZIPInputStream
import kotlin.math.roundToInt

/**
 * Reads the Gadgetbridge-format weather that weather apps such as Breezy Weather broadcast
 * (`nodomain.freeyourgadget.gadgetbridge.ACTION_GENERIC_WEATHER`). Temperatures arrive in kelvin,
 * wind in km/h, condition codes are OpenWeatherMap codes; today's min and max are on the top level and
 * `forecasts` starts with tomorrow.
 *
 * Ref: Gadgetbridge 160beab41 externalevents/GenericWeatherReceiver.java (extras WeatherJson,
 * WeatherSecondaryJson, WeatherGz; field names), model/WeatherSpec.kt (units: kelvin, km/h)
 */
public object GenericWeather {
    /** The broadcast action. */
    public const val ACTION: String = "nodomain.freeyourgadget.gadgetbridge.ACTION_GENERIC_WEATHER"

    /** Extra: the primary location's weather as a JSON object (`String`). */
    public const val EXTRA_JSON: String = "WeatherJson"

    /** Extra: gzipped JSON array of locations, the primary first (`byte[]`). */
    public const val EXTRA_GZ: String = "WeatherGz"

    private const val MAX_JSON_CHARS = 512 * 1024
    private const val MAX_GZ_BYTES = 1024 * 1024
    private const val MAX_DAYS = 10
    private const val MAX_HOURS = 72
    private const val KELVIN_X10 = 2731.5

    /** The weather in [intent]'s extras (gzip first, then plain JSON). */
    public fun fromIntent(intent: Intent, zone: ZoneId): Outcome<WatchCommand.Weather> {
        val gz = intent.getByteArrayExtra(EXTRA_GZ)
        if (gz != null) {
            val text = gunzip(gz) ?: return Outcome.Fail(SwError.BadInput("weather gzip unreadable"))
            return parse(text, zone)
        }
        val json = intent.getStringExtra(EXTRA_JSON) ?: return Outcome.Fail(SwError.BadInput("no weather extra"))
        return parse(json, zone)
    }

    /** Parses one weather object, or an array whose first element is the primary location. */
    public fun parse(text: String, zone: ZoneId): Outcome<WatchCommand.Weather> {
        if (text.length > MAX_JSON_CHARS) return Outcome.Fail(SwError.BadInput("weather JSON too large"))
        val root = when (val r = Json.parse(text, maxDepth = 16)) {
            is Outcome.Fail -> return r
            is Outcome.Ok -> r.value
        }
        val primary = if (root is JsonValue.Arr) root[0] else root
        if (primary !is JsonValue.Obj) return Outcome.Fail(SwError.BadInput("weather is not an object"))
        return map(primary, zone)
    }

    /**
     * Every field Gadgetbridge's GenericWeatherReceiver.weatherFromJson reads. As there, numbers are read as whole
     * values where WeatherSpec holds an Int (Kelvin, %, seconds, degrees) and as floats where it holds a Float (km/h,
     * millibar, meters, UV). Gadgetbridge falls back to 0 for a missing field; here a missing field (and 0 where 0
     * means "unknown" in WeatherSpec: Kelvin, sun and moon times, pressure) is null, so it is left out rather than
     * shown as 0 K or 1970.
     */
    private fun map(w: JsonValue.Obj, zone: ZoneId): Outcome<WatchCommand.Weather> {
        val tSec = w.num("timestamp")?.toLong() ?: return Outcome.Fail(SwError.BadInput("weather has no timestamp"))
        val currentK = w.kelvin("currentTemp") ?: return Outcome.Fail(SwError.BadInput("weather has no temperature"))
        val code = w.int("currentConditionCode")
        val condition = condition(code)
        val humidity = w.int("currentHumidity")?.takeIf { it in 0..100 }
        val windX10 = w.windX10("windSpeed")
        val windDeg = w.int("windDirection")?.takeIf { it in 0..360 }
        val uv = w.float("uvIndex")?.takeIf { it >= 0f }
        val precip = w.int("precipProbability")?.takeIf { it in 0..100 }
        val sunrise = w.epoch("sunRise")
        val sunset = w.epoch("sunSet")
        val moonrise = w.epoch("moonRise")
        val moonset = w.epoch("moonSet")
        val moonPhase = w.int("moonPhase")
        val air = (w["airQuality"] as? JsonValue.Obj)?.let { airQuality(it) }
        val lat = w.float("latitude")
        val lon = w.float("longitude")
        val hasPosition = lat != null && lon != null && !(lat == 0f && lon == 0f) // WeatherSpec.getLocationObject
        val now = WeatherNow(
            tSec = tSec,
            tempC10 = c10(currentK.toDouble()),
            feelsLikeC10 = w.kelvin("feelsLikeTemp")?.let { c10(it.toDouble()) },
            condition = condition,
            humidityPct = humidity,
            windKmhX10 = windX10,
            windDeg = windDeg,
            location = w["location"]?.asString?.takeIf { it.isNotBlank() },
            conditionCode = code,
            conditionText = w["currentCondition"]?.asString,
            uvIndex = uv,
            precipPct = precip,
            dewPointC10 = w.kelvin("dewPoint")?.let { c10(it.toDouble()) },
            pressureMb = w.float("pressure")?.takeIf { it > 0f },
            cloudCoverPct = w.int("cloudCover")?.takeIf { it in 0..100 },
            visibilityM = w.float("visibility")?.takeIf { it >= 0f },
            sunriseSec = sunrise,
            sunsetSec = sunset,
            moonriseSec = moonrise,
            moonsetSec = moonset,
            moonPhaseDeg = moonPhase,
            latitude = if (hasPosition) lat.toDouble() else null,
            longitude = if (hasPosition) lon.toDouble() else null,
            isCurrentLocation = when (w.int("isCurrentLocation")) {
                1 -> true
                0 -> false
                else -> null
            },
            airQuality = air,
        )
        val today = Day.of(tSec, zone)
        val days = ArrayList<WeatherDay>()
        val tMin = w.kelvin("todayMinTemp")
        val tMax = w.kelvin("todayMaxTemp")
        if (tMin != null && tMax != null) {
            // Today as Gadgetbridge's WeatherSpec.todayAsDaily builds it: the current values for everything but min/max.
            days.add(
                WeatherDay(
                    today, c10(tMin.toDouble()), c10(tMax.toDouble()), condition, precip,
                    conditionCode = code, humidityPct = humidity, windKmhX10 = windX10, windDeg = windDeg, uvIndex = uv,
                    sunriseSec = sunrise, sunsetSec = sunset, moonriseSec = moonrise, moonsetSec = moonset,
                    moonPhaseDeg = moonPhase, airQuality = air,
                ),
            )
        }
        val forecasts = w["forecasts"]?.asList.orEmpty()
        for ((i, f) in forecasts.take(MAX_DAYS).withIndex()) {
            if (f !is JsonValue.Obj) continue
            val min = f.kelvin("minTemp") ?: continue
            val max = f.kelvin("maxTemp") ?: continue
            val fc = f.int("conditionCode")
            days.add(
                WeatherDay(
                    day = today.plusDays(i + 1),
                    minC10 = c10(min.toDouble()),
                    maxC10 = c10(max.toDouble()),
                    condition = condition(fc),
                    precipPct = f.int("precipProbability")?.takeIf { it in 0..100 },
                    conditionCode = fc,
                    humidityPct = f.int("humidity")?.takeIf { it in 0..100 },
                    windKmhX10 = f.windX10("windSpeed"),
                    windDeg = f.int("windDirection")?.takeIf { it in 0..360 },
                    uvIndex = f.float("uvIndex")?.takeIf { it >= 0f },
                    sunriseSec = f.epoch("sunRise"),
                    sunsetSec = f.epoch("sunSet"),
                    moonriseSec = f.epoch("moonRise"),
                    moonsetSec = f.epoch("moonSet"),
                    moonPhaseDeg = f.int("moonPhase"),
                    airQuality = (f["airQuality"] as? JsonValue.Obj)?.let { airQuality(it) },
                    pressureMb = f.float("pressure")?.takeIf { it > 0f },
                    cloudCoverPct = f.int("cloudCover")?.takeIf { it in 0..100 },
                ),
            )
        }
        val hours = ArrayList<WeatherHour>()
        for (h in w["hourly"]?.asList.orEmpty().take(MAX_HOURS)) {
            if (h !is JsonValue.Obj) continue
            val ht = h.num("timestamp")?.toLong()?.takeIf { it > 0 } ?: continue
            val hk = h.kelvin("temp") ?: continue
            val hc = h.int("conditionCode")
            hours.add(
                WeatherHour(
                    tSec = ht,
                    tempC10 = c10(hk.toDouble()),
                    condition = condition(hc),
                    conditionCode = hc,
                    humidityPct = h.int("humidity")?.takeIf { it in 0..100 },
                    windKmhX10 = h.windX10("windSpeed"),
                    windDeg = h.int("windDirection")?.takeIf { it in 0..360 },
                    uvIndex = h.float("uvIndex")?.takeIf { it >= 0f },
                    precipPct = h.int("precipProbability")?.takeIf { it in 0..100 },
                    dewPointC10 = h.kelvin("dewPoint")?.let { c10(it.toDouble()) },
                    pressureMb = h.float("pressure")?.takeIf { it > 0f },
                    cloudCoverPct = h.int("cloudCover")?.takeIf { it in 0..100 },
                ),
            )
        }
        return Outcome.Ok(WatchCommand.Weather(now, days, hours))
    }

    // Ref: Gadgetbridge 160beab41 externalevents/GenericWeatherReceiver.java:217-234 (-1 = not sent)
    private fun airQuality(o: JsonValue.Obj): WeatherAirQuality = WeatherAirQuality(
        aqi = o.int("aqi")?.takeIf { it >= 0 },
        co = o.float("co")?.takeIf { it >= 0f },
        no2 = o.float("no2")?.takeIf { it >= 0f },
        o3 = o.float("o3")?.takeIf { it >= 0f },
        pm10 = o.float("pm10")?.takeIf { it >= 0f },
        pm25 = o.float("pm25")?.takeIf { it >= 0f },
        so2 = o.float("so2")?.takeIf { it >= 0f },
        coAqi = o.int("coAqi")?.takeIf { it >= 0 },
        no2Aqi = o.int("no2Aqi")?.takeIf { it >= 0 },
        o3Aqi = o.int("o3Aqi")?.takeIf { it >= 0 },
        pm10Aqi = o.int("pm10Aqi")?.takeIf { it >= 0 },
        pm25Aqi = o.int("pm25Aqi")?.takeIf { it >= 0 },
        so2Aqi = o.int("so2Aqi")?.takeIf { it >= 0 },
    )

    /** A whole number, truncated as Gadgetbridge's getInt (Number.intValue) does. */
    private fun JsonValue.int(key: String): Int? = num(key)?.takeIf { it in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() }?.toInt()

    /** A float, as Gadgetbridge's getFloat. */
    private fun JsonValue.float(key: String): Float? = num(key)?.toFloat()

    /** Kelvin as WeatherSpec holds it (a whole number); 0 or below means unknown. */
    private fun JsonValue.kelvin(key: String): Int? = int(key)?.takeIf { it > 0 }

    /** A Unix time in seconds; 0 means unknown in WeatherSpec. */
    private fun JsonValue.epoch(key: String): Long? = num(key)?.toLong()?.takeIf { it != 0L }

    /** km/h (WeatherSpec Float) to km/h ×10. */
    private fun JsonValue.windX10(key: String): Int? = float(key)?.takeIf { it >= 0f }?.let { (it * 10).roundToInt() }

    private fun JsonValue.num(key: String): Double? = (this[key] as? JsonValue.Num)?.let {
        try {
            it.toDouble().takeIf { d -> d.isFinite() }
        } catch (e: NumberFormatException) {
            SwLog.d(TAG) { "bad number for $key: $e" }
            null
        }
    }

    /** Kelvin to °C ×10. */
    public fun c10(kelvin: Double): Int = (kelvin * 10 - KELVIN_X10).roundToInt()

    /** OpenWeatherMap condition code to the watch's condition. */
    public fun condition(code: Int?): WeatherCondition = when (code) {
        null -> WeatherCondition.UNKNOWN
        in 200..299 -> WeatherCondition.THUNDER
        in 300..399 -> WeatherCondition.SHOWERS
        511 -> WeatherCondition.SLEET
        in 520..531 -> WeatherCondition.SHOWERS
        in 500..599 -> WeatherCondition.RAIN
        in 611..616 -> WeatherCondition.SLEET
        in 600..699 -> WeatherCondition.SNOW
        701, 741 -> WeatherCondition.FOG
        711, 721, 731, 751, 761, 762 -> WeatherCondition.HAZE
        771, 781 -> WeatherCondition.WINDY
        800 -> WeatherCondition.CLEAR
        801, 802 -> WeatherCondition.PARTLY_CLOUDY
        803, 804 -> WeatherCondition.CLOUDY
        900, 901, 902, 905, 957 -> WeatherCondition.WINDY
        else -> WeatherCondition.UNKNOWN
    }

    private fun gunzip(bytes: ByteArray): String? = try {
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_GZ_BYTES) return null
            }
            out.toString(Charsets.UTF_8.name())
        }
    } catch (e: IOException) {
        SwLog.w(TAG, "weather gzip unreadable", e)
        null
    }

    private const val TAG = "GenericWeather"
}

/** Keeps the last forecast (setting [RelaySettings.WEATHER_LAST]) so a watch that connects later gets it. */
public class WeatherStore(private val settings: SettingsStore) {

    /** Saves [w]. */
    public suspend fun save(w: WatchCommand.Weather) {
        settings.set(RelaySettings.WEATHER_LAST, encode(w))
    }

    /** The last forecast if it is at most [maxAgeSec] old at [nowSec], else null. */
    public suspend fun fresh(nowSec: Long, maxAgeSec: Long = MAX_AGE_SEC): WatchCommand.Weather? {
        val w = settings.get(RelaySettings.WEATHER_LAST)?.let { decode(it) } ?: return null
        return w.takeIf { nowSec - it.now.tSec in 0..maxAgeSec }
    }

    /**
     * Where the last stored forecast is for, whatever its age, or null when no forecast is stored or the weather app
     * sent no position. A fallback for answering the watch's location requests without the phone's location.
     */
    public suspend fun forecastPosition(): ForecastPosition? {
        val n = settings.get(RelaySettings.WEATHER_LAST)?.let { decode(it) }?.now ?: return null
        val lat = n.latitude ?: return null
        val lon = n.longitude ?: return null
        return ForecastPosition(lat, lon, n.tSec)
    }

    /** Encoding and limits. */
    public companion object {
        /** A forecast older than this (6 h) is not pushed on connect. */
        public const val MAX_AGE_SEC: Long = 6 * 3600

        /** [w] as compact JSON (keys absent for unknown values). */
        public fun encode(w: WatchCommand.Weather): String {
            val n = w.now
            val now = buildMap<String, JsonValue> {
                put("t", JsonValue.Num.of(n.tSec))
                put("temp", JsonValue.Num.of(n.tempC10.toLong()))
                int("feels", n.feelsLikeC10)
                put("cond", JsonValue.Str(n.condition.name))
                int("hum", n.humidityPct)
                int("wind", n.windKmhX10)
                int("windDeg", n.windDeg)
                n.location?.let { put("loc", JsonValue.Str(it)) }
                int("code", n.conditionCode)
                n.conditionText?.let { put("text", JsonValue.Str(it)) }
                float("uv", n.uvIndex)
                int("p", n.precipPct)
                int("dew", n.dewPointC10)
                float("pres", n.pressureMb)
                int("cloud", n.cloudCoverPct)
                float("vis", n.visibilityM)
                long("sunR", n.sunriseSec)
                long("sunS", n.sunsetSec)
                long("moonR", n.moonriseSec)
                long("moonS", n.moonsetSec)
                int("moonP", n.moonPhaseDeg)
                n.latitude?.let { put("lat", JsonValue.Num.of(it)) }
                n.longitude?.let { put("lon", JsonValue.Num.of(it)) }
                n.isCurrentLocation?.let { put("here", JsonValue.Bool(it)) }
                n.airQuality?.let { put("aq", air(it)) }
            }
            val days = w.days.map { d ->
                JsonValue.Obj(
                    buildMap {
                        put("d", JsonValue.Num.of(d.day.yyyymmdd.toLong()))
                        put("min", JsonValue.Num.of(d.minC10.toLong()))
                        put("max", JsonValue.Num.of(d.maxC10.toLong()))
                        put("cond", JsonValue.Str(d.condition.name))
                        int("p", d.precipPct)
                        int("code", d.conditionCode)
                        int("hum", d.humidityPct)
                        int("wind", d.windKmhX10)
                        int("windDeg", d.windDeg)
                        float("uv", d.uvIndex)
                        long("sunR", d.sunriseSec)
                        long("sunS", d.sunsetSec)
                        long("moonR", d.moonriseSec)
                        long("moonS", d.moonsetSec)
                        int("moonP", d.moonPhaseDeg)
                        d.airQuality?.let { put("aq", air(it)) }
                        float("pres", d.pressureMb)
                        int("cloud", d.cloudCoverPct)
                    },
                )
            }
            val hours = w.hours.map { h ->
                JsonValue.Obj(
                    buildMap {
                        put("t", JsonValue.Num.of(h.tSec))
                        put("temp", JsonValue.Num.of(h.tempC10.toLong()))
                        put("cond", JsonValue.Str(h.condition.name))
                        int("code", h.conditionCode)
                        int("hum", h.humidityPct)
                        int("wind", h.windKmhX10)
                        int("windDeg", h.windDeg)
                        float("uv", h.uvIndex)
                        int("p", h.precipPct)
                        int("dew", h.dewPointC10)
                        float("pres", h.pressureMb)
                        int("cloud", h.cloudCoverPct)
                    },
                )
            }
            val root = buildMap<String, JsonValue> {
                put("now", JsonValue.Obj(now))
                put("days", JsonValue.Arr(days))
                if (hours.isNotEmpty()) put("hours", JsonValue.Arr(hours))
            }
            return Json.write(JsonValue.Obj(root))
        }

        /** The forecast in [text] (from [encode], including the shorter form older versions stored), or null when unreadable. */
        public fun decode(text: String): WatchCommand.Weather? {
            val root = (Json.parse(text) as? Outcome.Ok)?.value ?: return null
            val n = root["now"] ?: return null
            val lat = n["lat"]?.asDouble
            val lon = n["lon"]?.asDouble
            val now = WeatherNow(
                tSec = n["t"]?.asLong ?: return null,
                tempC10 = n["temp"]?.asLong?.toInt() ?: return null,
                feelsLikeC10 = n.i("feels"),
                condition = cond(n["cond"]?.asString),
                humidityPct = n.i("hum"),
                windKmhX10 = n.i("wind"),
                windDeg = n.i("windDeg"),
                location = n["loc"]?.asString,
                conditionCode = n.i("code"),
                conditionText = n["text"]?.asString,
                uvIndex = n.f("uv"),
                precipPct = n.i("p"),
                dewPointC10 = n.i("dew"),
                pressureMb = n.f("pres"),
                cloudCoverPct = n.i("cloud"),
                visibilityM = n.f("vis"),
                sunriseSec = n["sunR"]?.asLong,
                sunsetSec = n["sunS"]?.asLong,
                moonriseSec = n["moonR"]?.asLong,
                moonsetSec = n["moonS"]?.asLong,
                moonPhaseDeg = n.i("moonP"),
                latitude = if (lat != null && lon != null) lat else null,
                longitude = if (lat != null && lon != null) lon else null,
                isCurrentLocation = n["here"]?.asBoolean,
                airQuality = (n["aq"] as? JsonValue.Obj)?.let { airOf(it) },
            )
            val days = root["days"]?.asList.orEmpty().mapNotNull { d ->
                WeatherDay(
                    day = Day(d["d"]?.asLong?.toInt() ?: return@mapNotNull null),
                    minC10 = d["min"]?.asLong?.toInt() ?: return@mapNotNull null,
                    maxC10 = d["max"]?.asLong?.toInt() ?: return@mapNotNull null,
                    condition = cond(d["cond"]?.asString),
                    precipPct = d.i("p"),
                    conditionCode = d.i("code"),
                    humidityPct = d.i("hum"),
                    windKmhX10 = d.i("wind"),
                    windDeg = d.i("windDeg"),
                    uvIndex = d.f("uv"),
                    sunriseSec = d["sunR"]?.asLong,
                    sunsetSec = d["sunS"]?.asLong,
                    moonriseSec = d["moonR"]?.asLong,
                    moonsetSec = d["moonS"]?.asLong,
                    moonPhaseDeg = d.i("moonP"),
                    airQuality = (d["aq"] as? JsonValue.Obj)?.let { airOf(it) },
                    pressureMb = d.f("pres"),
                    cloudCoverPct = d.i("cloud"),
                )
            }
            val hours = root["hours"]?.asList.orEmpty().mapNotNull { h ->
                WeatherHour(
                    tSec = h["t"]?.asLong ?: return@mapNotNull null,
                    tempC10 = h["temp"]?.asLong?.toInt() ?: return@mapNotNull null,
                    condition = cond(h["cond"]?.asString),
                    conditionCode = h.i("code"),
                    humidityPct = h.i("hum"),
                    windKmhX10 = h.i("wind"),
                    windDeg = h.i("windDeg"),
                    uvIndex = h.f("uv"),
                    precipPct = h.i("p"),
                    dewPointC10 = h.i("dew"),
                    pressureMb = h.f("pres"),
                    cloudCoverPct = h.i("cloud"),
                )
            }
            return WatchCommand.Weather(now, days, hours)
        }

        private fun MutableMap<String, JsonValue>.int(key: String, v: Int?) {
            if (v != null) put(key, JsonValue.Num.of(v.toLong()))
        }

        private fun MutableMap<String, JsonValue>.long(key: String, v: Long?) {
            if (v != null) put(key, JsonValue.Num.of(v))
        }

        // Float.toString round-trips the exact float (and is valid JSON for finite values).
        private fun MutableMap<String, JsonValue>.float(key: String, v: Float?) {
            if (v != null && v.isFinite()) put(key, JsonValue.Num(v.toString()))
        }

        private fun JsonValue.i(key: String): Int? = this[key]?.asLong?.toInt()

        private fun JsonValue.f(key: String): Float? = this[key]?.asDouble?.toFloat()

        private fun air(a: WeatherAirQuality): JsonValue = JsonValue.Obj(
            buildMap {
                int("aqi", a.aqi)
                float("co", a.co)
                float("no2", a.no2)
                float("o3", a.o3)
                float("pm10", a.pm10)
                float("pm25", a.pm25)
                float("so2", a.so2)
                int("coAqi", a.coAqi)
                int("no2Aqi", a.no2Aqi)
                int("o3Aqi", a.o3Aqi)
                int("pm10Aqi", a.pm10Aqi)
                int("pm25Aqi", a.pm25Aqi)
                int("so2Aqi", a.so2Aqi)
            },
        )

        private fun airOf(o: JsonValue): WeatherAirQuality = WeatherAirQuality(
            aqi = o.i("aqi"), co = o.f("co"), no2 = o.f("no2"), o3 = o.f("o3"), pm10 = o.f("pm10"), pm25 = o.f("pm25"),
            so2 = o.f("so2"), coAqi = o.i("coAqi"), no2Aqi = o.i("no2Aqi"), o3Aqi = o.i("o3Aqi"), pm10Aqi = o.i("pm10Aqi"),
            pm25Aqi = o.i("pm25Aqi"), so2Aqi = o.i("so2Aqi"),
        )

        private fun cond(name: String?): WeatherCondition =
            WeatherCondition.entries.firstOrNull { it.name == name } ?: WeatherCondition.UNKNOWN
    }
}

/** Where a stored forecast is for: [latitude] and [longitude] in degrees, from the forecast made at [tSec] (Unix seconds). */
public data class ForecastPosition(val latitude: Double, val longitude: Double, val tSec: Long)

/**
 * Receives weather from weather apps (B22; exported so they can reach it, process `:watch`).
 * On by default (`weather.enabled`; the user can turn it off in Devices > Weather). Each forecast is stored
 * ([WeatherStore]) and sent to every connected watch; [app.selfwatch.service.SyncService] sends the
 * stored one to a watch when it connects. No weather network calls of our own.
 */
public class WeatherReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != GenericWeather.ACTION) return
        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                handle(context.applicationContext ?: context, intent)
            } finally {
                pending.finish()
                scope.cancel()
            }
        }
    }

    private suspend fun handle(ctx: Context, intent: Intent) {
        val settings = SelfWatchDb.get(ctx).settings
        if (!settings.getBool(SettingKeys.WEATHER_ENABLED)) {
            SwLog.d(TAG) { "weather broadcast ignored (weather off)" }
            return
        }
        when (val r = GenericWeather.fromIntent(intent, ZoneId.systemDefault())) {
            is Outcome.Fail -> SwLog.w(TAG, "weather broadcast unreadable: ${r.error}")
            is Outcome.Ok -> {
                WeatherStore(settings).save(r.value)
                WatchLinkStatus.weatherReceived(settings, System.currentTimeMillis() / 1000)
                RelayHub.sendToAll(r.value)
                SwLog.i(TAG, "weather received (${r.value.days.size} days)")
            }
        }
    }

    private companion object {
        const val TAG = "WeatherReceiver"
    }
}
