/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import app.selfwatch.garmin.session.GarminTime
import app.selfwatch.model.time.Day
import app.selfwatch.model.watch.WeatherAirQuality
import app.selfwatch.model.watch.WeatherCondition
import app.selfwatch.model.watch.WeatherDay
import app.selfwatch.model.watch.WeatherHour
import app.selfwatch.model.watch.WeatherNow
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToLong

/**
 * FIT records for one weather push: [definitions] (all definition records, sent in one FIT_DEFINITION)
 * and [data] (one entry per data record, packed into FIT_DATA messages).
 */
public class WeatherRecords(public val definitions: ByteArray, public val data: List<ByteArray>)

/**
 * Encodes weather as FIT `weather_conditions` messages (global message 128) exactly as Gadgetbridge's
 * GarminSupport.encodeWeather does: one "current" record, up to 12 "hourly forecast" records, then a "daily forecast"
 * record for today and one for each of the next four days. Each record type has its own local message type, numbered
 * in the order they first appear; fields are written in the order Gadgetbridge sets them, big-endian; a value
 * Gadgetbridge would leave unset (or Self Watch doesn't know) is the FIT invalid value.
 *
 * Fields (Ref: Gadgetbridge 160beab41 FitCodeGenerator/src/main/resources/fit_profile.json WEATHER_CONDITIONS):
 * weather_report 0, temperature 1 (sint8 °C), condition 2 (WeatherStatus), wind_direction 3 (uint16 °), wind_speed 4
 * (uint16 m/s ×1000), precipitation_probability 5 (uint8 %), temperature_feels_like 6, relative_humidity 7, location 8
 * (string), observed_at_time 9, observed_location_lat 10 / long 11 (sint32 semicircles), day_of_week 12 (Sunday 0),
 * high_temperature 13, low_temperature 14, dew_point 15, uv_index 16 (float32), air_quality 17 (WeatherAqi),
 * atmospheric_pressure 18 (uint32 Pa), timestamp 253.
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/GarminSupport.java (encodeWeather),
 * fit/messages/FitWeatherConditions.java (value conversions), fit/FitRecordDataBuilder.java (field order = set order),
 * fit/FitLocalMessageBuilder.java (local message types).
 */
public object WeatherFit {
    /** Most forecast days sent: today plus the next four, as the reference. */
    public const val MAX_DAYS: Int = 5

    /** Most hourly records sent (the reference sends hours 0..11). */
    public const val MAX_HOURS: Int = 12

    /** FIT global message number of weather_conditions. */
    public const val GLOBAL_WEATHER_CONDITIONS: Int = 128

    private const val REPORT_CURRENT = 0L
    private const val REPORT_HOURLY = 1L
    private const val REPORT_DAILY = 2L

    // FIT base types.
    private const val ENUM = 0x00
    private const val SINT8 = 0x01
    private const val UINT8 = 0x02
    private const val UINT16 = 0x84
    private const val SINT32 = 0x85
    private const val UINT32 = 0x86
    private const val FLOAT32 = 0x88
    private const val STRING = 0x07

    private class Field(val num: Int, val size: Int, val type: Int, val value: Long?, val text: ByteArray? = null)

    /**
     * Encodes [now], [days] (days before [now]'s day are skipped) and [hours] in [zone] (the reference uses the phone's
     * time zone for the day of week).
     */
    public fun encode(now: WeatherNow, days: List<WeatherDay>, zone: ZoneId, hours: List<WeatherHour> = emptyList()): WeatherRecords {
        val today = Day.of(now.tSec, zone)
        val todayForecast = days.firstOrNull { it.day == today }
        // The reference's forecasts list: the days after today, in order.
        val forecasts = days.filter { it.day > today }.sortedBy { it.day }.take(MAX_DAYS - 1)
        val ts = garmin(now.tSec)
        val nowCode = WeatherCodes.owm(now.conditionCode, now.condition)
        val precip = now.precipPct ?: todayForecast?.precipPct

        val records = ArrayList<Pair<Int, List<Field>>>()
        var nextLocal = 0

        // Current conditions. Ref: GarminSupport.java encodeWeather, "today".
        val location = (now.location ?: "").let { app.selfwatch.garmin.gfdi.utf8Prefix(it, 254) + byteArrayOf(0) }
        val current = listOf(
            Field(0, 1, ENUM, REPORT_CURRENT),
            Field(253, 4, UINT32, ts),
            Field(9, 4, UINT32, ts),
            Field(1, 1, SINT8, temp(now.tempC10)),
            Field(14, 1, SINT8, todayForecast?.let { temp(it.minC10) }),
            Field(13, 1, SINT8, todayForecast?.let { temp(it.maxC10) }),
            Field(2, 1, ENUM, WeatherCodes.fitStatus(nowCode)),
            Field(3, 2, UINT16, direction(now.windDeg)),
            Field(5, 1, UINT8, percent(precip)),
            Field(4, 2, UINT16, windSpeed(now.windKmhX10)),
            Field(6, 1, SINT8, now.feelsLikeC10?.let { temp(it) }),
            Field(7, 1, UINT8, percent(now.humidityPct)),
            Field(10, 4, SINT32, now.latitude?.let { semicircles(it) }),
            Field(11, 4, SINT32, now.longitude?.let { semicircles(it) }),
            Field(17, 1, ENUM, aqi(now.airQuality)),
            Field(15, 1, SINT8, now.dewPointC10?.let { temp(it) }),
            Field(8, location.size, STRING, null, location),
        )
        records.add(nextLocal++ to current)

        // Hourly forecast. Ref: GarminSupport.java encodeWeather, hours 0..11.
        if (hours.isNotEmpty()) {
            val local = nextLocal++
            for (h in hours.take(MAX_HOURS)) {
                records.add(
                    local to listOf(
                        Field(0, 1, ENUM, REPORT_HOURLY),
                        Field(253, 4, UINT32, garmin(h.tSec)),
                        Field(1, 1, SINT8, temp(h.tempC10)),
                        Field(2, 1, ENUM, WeatherCodes.fitStatus(WeatherCodes.owm(h.conditionCode, h.condition))),
                        Field(3, 2, UINT16, direction(h.windDeg)),
                        Field(4, 2, UINT16, windSpeed(h.windKmhX10)),
                        Field(5, 1, UINT8, percent(h.precipPct)),
                        Field(6, 1, SINT8, temp(h.tempC10)), // the reference sends the temperature as feels-like (its TODO)
                        Field(7, 1, UINT8, percent(h.humidityPct)),
                        Field(15, 1, SINT8, h.dewPointC10?.let { temp(it) }),
                        Field(16, 4, FLOAT32, uv(h.uvIndex)),
                        Field(17, 1, ENUM, null), // the reference sets it null so the definition carries it
                        Field(18, 4, UINT32, pascal(h.pressureMb)),
                    ),
                )
            }
        }

        // Daily forecast: today from the current values, then the next days; all share one local message type.
        val daily = nextLocal
        records.add(
            daily to dailyFields(
                ts, todayForecast?.let { temp(it.minC10) }, todayForecast?.let { temp(it.maxC10) }, nowCode, precip,
                dayOfWeek(now.tSec, zone), now.airQuality, now.humidityPct, now.windKmhX10, now.windDeg, now.uvIndex,
                now.pressureMb,
            ),
        )
        for ((i, d) in forecasts.withIndex()) {
            records.add(
                daily to dailyFields(
                    ts, temp(d.minC10), temp(d.maxC10), WeatherCodes.owm(d.conditionCode, d.condition), d.precipPct,
                    dayOfWeek(now.tSec + (i + 1) * 86_400L, zone), d.airQuality, d.humidityPct, d.windKmhX10, d.windDeg,
                    d.uvIndex, d.pressureMb,
                ),
            )
        }

        val defs = ByteArrayOutputStream()
        val defined = HashSet<Int>()
        val data = ArrayList<ByteArray>()
        for ((local, fields) in records) {
            if (defined.add(local)) writeDefinition(defs, local, fields)
            data.add(dataRecord(local, fields))
        }
        return WeatherRecords(defs.toByteArray(), data)
    }

    // Ref: GarminSupport.java encodeWeather, todayDailyForecast / weatherDailyForecast (same fields, same order).
    private fun dailyFields(
        ts: Long,
        low: Long?,
        high: Long?,
        code: Int,
        precip: Int?,
        dayOfWeek: Long,
        air: WeatherAirQuality?,
        humidity: Int?,
        windKmhX10: Int?,
        windDeg: Int?,
        uvIndex: Float?,
        pressureMb: Float?,
    ): List<Field> = listOf(
        Field(0, 1, ENUM, REPORT_DAILY),
        Field(253, 4, UINT32, ts),
        Field(14, 1, SINT8, low),
        Field(13, 1, SINT8, high),
        Field(2, 1, ENUM, WeatherCodes.fitStatus(code)),
        Field(5, 1, UINT8, percent(precip)),
        Field(12, 1, ENUM, dayOfWeek),
        Field(17, 1, ENUM, aqi(air)),
        Field(7, 1, UINT8, percent(humidity)),
        Field(4, 2, UINT16, windSpeed(windKmhX10)),
        Field(3, 2, UINT16, direction(windDeg)),
        Field(16, 4, FLOAT32, uv(uvIndex)),
        Field(18, 4, UINT32, pascal(pressureMb)),
    )

    /** The FIT WeatherStatus for [c] (through its OpenWeatherMap code); null (invalid) for UNKNOWN. */
    public fun status(c: WeatherCondition): Long? = WeatherCodes.fitStatus(WeatherCodes.owm(null, c))

    // Kelvin − 273, the reference's deliberate whole-degree conversion (#4313), from the Kelvin it holds.
    private fun temp(c10: Int): Long? {
        val k = WeatherCodes.kelvin(c10)
        if (k <= 0) return null
        return (k - 273).toLong().takeIf { it in -128..126 } // out of sint8 range → invalid, as the reference's encoder
    }

    private fun percent(p: Int?): Long? = p?.takeIf { it >= 0 }?.coerceAtMost(100)?.toLong()

    private fun direction(deg: Int?): Long? = deg?.takeIf { it >= 0 }?.let { (it % 360).toLong() }

    // km/h → m/s (float arithmetic as the reference), capped at 65.53, then scale 1000.
    private fun windSpeed(kmhX10: Int?): Long? {
        val kmh = (kmhX10 ?: return null) / 10f
        if (kmh < 0f) return null
        var speed = kmh / 3600.0f * 1000.0f
        if (speed >= 65.53f) speed = 65.53f
        return (speed.toDouble() * 1000).roundToLong()
    }

    // UV clamped to 10 (FIT scale 0..10), as a float32.
    private fun uv(uv: Float?): Long? {
        val v = uv?.takeIf { it >= 0f }?.coerceAtMost(10.0f) ?: return null
        return java.lang.Float.floatToIntBits(v).toLong() and 0xFFFF_FFFFL
    }

    private fun pascal(mb: Float?): Long? = mb?.takeIf { it > 0f }?.let { Math.round(it * 100.0) }

    private fun aqi(a: WeatherAirQuality?): Long? = WeatherCodes.aqiLevel(a?.aqi)?.toLong()

    // Degrees as the float WeatherSpec holds, to semicircles. Ref: GarminUtils.degreesToSemicircles.
    private fun semicircles(deg: Double): Long = Math.round(deg.toFloat().toDouble() / (180.0 / 2147483648.0)) and 0xFFFF_FFFFL

    private fun dayOfWeek(unixSec: Long, zone: ZoneId): Long = (Instant.ofEpochSecond(unixSec).atZone(zone).dayOfWeek.value % 7).toLong()

    private fun garmin(unixSec: Long): Long = GarminTime.fromUnix(unixSec).toLong() and 0xFFFF_FFFFL

    private fun writeDefinition(out: ByteArrayOutputStream, local: Int, fields: List<Field>) {
        out.write(0x40 or local) // definition record header
        out.write(0) // reserved
        out.write(1) // architecture: big-endian
        out.write(GLOBAL_WEATHER_CONDITIONS shr 8)
        out.write(GLOBAL_WEATHER_CONDITIONS and 0xFF)
        out.write(fields.size)
        for (f in fields) {
            out.write(f.num)
            out.write(f.size)
            out.write(f.type)
        }
    }

    private fun dataRecord(local: Int, fields: List<Field>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(local)
        for (f in fields) {
            if (f.type == STRING) {
                out.write(f.text ?: ByteArray(f.size))
                continue
            }
            val v = f.value ?: invalid(f.type)
            for (i in f.size - 1 downTo 0) out.write(((v shr (8 * i)) and 0xFF).toInt())
        }
        return out.toByteArray()
    }

    private fun invalid(type: Int): Long = when (type) {
        SINT8 -> 0x7FL
        UINT16 -> 0xFFFFL
        SINT32 -> 0x7FFF_FFFFL
        UINT32, FLOAT32 -> 0xFFFF_FFFFL
        else -> 0xFFL
    }
}
