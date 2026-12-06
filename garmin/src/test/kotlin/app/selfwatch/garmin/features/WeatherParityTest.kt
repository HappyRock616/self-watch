/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import app.selfwatch.garmin.gfdi.ByteReader
import app.selfwatch.garmin.session.GarminTime
import app.selfwatch.model.json.Json
import app.selfwatch.model.json.JsonValue
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.time.Clock
import app.selfwatch.model.time.Day
import app.selfwatch.model.watch.WatchCommand
import app.selfwatch.model.watch.WeatherAirQuality
import app.selfwatch.model.watch.WeatherCondition
import app.selfwatch.model.watch.WeatherDay
import app.selfwatch.model.watch.WeatherHour
import app.selfwatch.model.watch.WeatherNow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * 0.0.7 weather parity with Gadgetbridge 160beab41: the FIT push (GarminSupport.encodeWeather) and the web answers
 * (WeatherInterceptor) carry every field Gadgetbridge sends, in its units, from a full Breezy-style forecast.
 */
class WeatherParityTest {
    private val zone = ZoneId.of("America/Detroit")

    /** 2026-11-23 12:00 in Detroit (a Monday). */
    private val t = 1_795_453_200L

    private val clock = object : Clock {
        override fun nowSec(): Long = t
        override fun zone(): ZoneId = zone
    }

    /** °C ×10 from whole Kelvin, as the relay stores it. */
    private fun k(kelvin: Int): Int = (kelvin * 10 - 2731.5).roundToInt()

    private val weather = WatchCommand.Weather(
        WeatherNow(
            tSec = t, tempC10 = k(276), feelsLikeC10 = k(272), condition = WeatherCondition.CLOUDY, humidityPct = 81,
            windKmhX10 = 185, windDeg = 240, location = "Traverse City",
            conditionCode = 803, conditionText = "Broken clouds", uvIndex = 2.5f, precipPct = 20, dewPointC10 = k(270),
            pressureMb = 1013.25f, cloudCoverPct = 75, visibilityM = 16000f, sunriseSec = t - 15_000, sunsetSec = t + 18_000,
            latitude = 44.76f.toDouble(), longitude = (-85.62f).toDouble(), isCurrentLocation = true,
            airQuality = WeatherAirQuality(aqi = 35),
        ),
        listOf(
            WeatherDay(Day(20261123), k(271), k(278), WeatherCondition.CLOUDY, 20, conditionCode = 803, humidityPct = 81),
            WeatherDay(
                Day(20261124), k(268), k(273), WeatherCondition.SNOW, 80, conditionCode = 601, humidityPct = 90,
                windKmhX10 = 100, windDeg = 180, uvIndex = 1f, airQuality = WeatherAirQuality(aqi = 120), pressureMb = 1005f,
            ),
            WeatherDay(Day(20261125), k(265), k(272), WeatherCondition.CLEAR, null, conditionCode = 800),
        ),
        listOf(
            WeatherHour(
                t + 3600, k(277), WeatherCondition.RAIN, conditionCode = 500, humidityPct = 85, windKmhX10 = 200, windDeg = 200,
                uvIndex = 1.5f, precipPct = 60, dewPointC10 = k(272), pressureMb = 1012f,
            ),
            WeatherHour(t + 7200, k(278), WeatherCondition.CLEAR, conditionCode = 800, windKmhX10 = 74, windDeg = 90),
        ),
    )

    private fun gt(unix: Long): Long = GarminTime.fromUnix(unix).toLong() and 0xFFFF_FFFFL

    private fun bits(f: Float): Long = java.lang.Float.floatToIntBits(f).toLong() and 0xFFFF_FFFFL

    /** Decodes definitions + data into one map per record: field number → raw value (strings skipped). */
    private fun decode(r: WeatherRecords): List<Pair<Int, Map<Int, Long>>> {
        val layouts = HashMap<Int, List<Triple<Int, Int, Int>>>()
        val d = ByteReader(r.definitions)
        while (d.remaining > 0) {
            val h = d.u8()
            assertEquals(0x40, h and 0xF0)
            d.u8()
            assertEquals(1, d.u8())
            assertEquals(128, (d.u8() shl 8) or d.u8())
            layouts[h and 0x0F] = List(d.u8()) { Triple(d.u8(), d.u8(), d.u8()) }
        }
        return r.data.map { msg ->
            val rr = ByteReader(msg)
            val local = rr.u8()
            val values = LinkedHashMap<Int, Long>()
            for ((num, size, type) in layouts.getValue(local)) {
                val bytes = rr.bytes(size)
                if (type != 0x07) values[num] = bytes.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
            }
            local to values
        }
    }

    @Test
    fun fitPushCarriesEveryGadgetbridgeField() {
        val recs = decode(WeatherFit.encode(weather.now, weather.days, zone, weather.hours))
        // Current (local 0), two hourly records (local 1), today + two forecast days (local 2).
        assertEquals(listOf(0, 1, 1, 2, 2, 2), recs.map { it.first })

        val cur = recs[0].second
        assertEquals(listOf(0, 253, 9, 1, 14, 13, 2, 3, 5, 4, 6, 7, 10, 11, 17, 15), cur.keys.toList()) // + location 8 last
        assertEquals(0L, cur[0])
        assertEquals(gt(t), cur[253])
        assertEquals(gt(t), cur[9])
        assertEquals(3L, cur[1]) // 276 K - 273
        assertEquals(0xFEL, cur[14]) // -2
        assertEquals(5L, cur[13])
        assertEquals(2L, cur[2]) // 803 broken clouds → MOSTLY_CLOUDY
        assertEquals(240L, cur[3])
        assertEquals(20L, cur[5])
        assertEquals(5139L, cur[4]) // 18.5 km/h → 5.139 m/s
        assertEquals(0xFFL, cur[6]) // -1
        assertEquals(81L, cur[7])
        assertEquals(Math.round(44.76f.toDouble() * 2147483648.0 / 180.0) and 0xFFFF_FFFFL, cur[10])
        assertEquals(Math.round((-85.62f).toDouble() * 2147483648.0 / 180.0) and 0xFFFF_FFFFL, cur[11])
        assertEquals(1L, cur[17]) // AQI 35 → MODERATE
        assertEquals(0xFDL, cur[15]) // dew point -3

        val h1 = recs[1].second
        assertEquals(listOf(0, 253, 1, 2, 3, 4, 5, 6, 7, 15, 16, 17, 18), h1.keys.toList())
        assertEquals(1L, h1[0])
        assertEquals(gt(t + 3600), h1[253])
        assertEquals(4L, h1[1])
        assertEquals(16L, h1[2]) // 500 light rain → LIGHT_RAIN
        assertEquals(4L, h1[6]) // feels-like = temperature, as the reference
        assertEquals(bits(1.5f), h1[16])
        assertEquals(0xFFL, h1[17])
        assertEquals(101_200L, h1[18])
        assertEquals(0xFFL, h1[15]) // -1
        assertEquals(0xFFFF_FFFFL, recs[2].second[16]) // no UV → invalid float

        val today = recs[3].second
        assertEquals(listOf(0, 253, 14, 13, 2, 5, 12, 17, 7, 4, 3, 16, 18), today.keys.toList())
        assertEquals(2L, today[0])
        assertEquals(gt(t), today[253])
        assertEquals(2L, today[2])
        assertEquals(1L, today[12]) // Monday
        assertEquals(bits(2.5f), today[16])
        assertEquals(101_325L, today[18])
        assertEquals(1L, today[17])

        val tue = recs[4].second
        assertEquals(gt(t), tue[253]) // the reference stamps every daily record with the report time
        assertEquals(2L, tue[12]) // Tuesday
        assertEquals(4L, tue[2]) // snow
        assertEquals(0xFBL, tue[14]) // -5
        assertEquals(0L, tue[13])
        assertEquals(80L, tue[5])
        assertEquals(3L, tue[17]) // AQI 120 → UNHEALTHY
        assertEquals(100_500L, tue[18])
        assertEquals(2778L, tue[4]) // 10 km/h
        assertEquals(180L, tue[3])
        assertEquals(90L, tue[7])
        assertEquals(bits(1f), tue[16])
    }

    @Test
    fun fitHasNoHourlyTypeWithoutHours() {
        val recs = decode(WeatherFit.encode(weather.now, weather.days, zone))
        assertEquals(listOf(0, 1, 1, 1), recs.map { it.first })
    }

    private fun answer(url: String): JsonValue {
        val web = WeatherWeb(LatestWeather().also { it.current = weather }, clock)
        val bytes = web.answer(url) ?: error("no answer for $url")
        return (Json.parse(String(bytes, Charsets.UTF_8)) as Outcome.Ok).value
    }

    private fun num(v: JsonValue?): String = (v as JsonValue.Num).text

    @Test
    fun currentHasTheWeatherAppsTextAndEveryValue() {
        val c = answer("https://api.gcs.garmin.com/weather/v2/current?lat=44&lon=-85")
        assertEquals(
            listOf(
                "epochSeconds", "temperature", "description", "icon", "feelsLikeTemperature", "dewPoint", "relativeHumidity",
                "wind", "locationName", "visibility", "pressure", "pressureChange", "cloudCoverage",
            ),
            c.asMap!!.keys.toList(),
        )
        assertEquals("Broken clouds", c["description"]?.asString)
        assertEquals("15", num(c["icon"]))
        assertEquals("3", num(c["temperature"]?.get("value")))
        assertEquals("-1", num(c["feelsLikeTemperature"]?.get("value")))
        assertEquals("-3", num(c["dewPoint"]?.get("value")))
        assertEquals((18.5 / 3.6).toString(), num(c["wind"]?.get("speed")?.get("value")))
        assertEquals("16000.0", num(c["visibility"]?.get("value")))
        assertEquals("METER", c["visibility"]?.get("units")?.asString)
        assertEquals((1013.25f.toDouble() * 0.02953).toString(), num(c["pressure"]?.get("value")))
        assertEquals("75", num(c["cloudCoverage"]))
    }

    @Test
    fun dailyHasSunTimesWindAndHumidity() {
        // The reference sends today plus min(duration, forecast days) - 1 more: here today + 1 of the 2 later days.
        val days = answer("https://api.gcs.garmin.com/weather/v2/forecast/day?duration=3&tempUnit=CELSIUS&speedUnit=KILOMETERS_PER_HOUR").asList!!
        assertEquals(2, days.size)
        val today = days[0]
        assertEquals("broken clouds", today["description"]?.asString)
        assertEquals((t - 15_000).toString(), num(today["epochSunrise"]))
        assertEquals((t + 18_000).toString(), num(today["epochSunset"]))
        assertEquals("18.5", num(today["wind"]?.get("speed")?.get("value")))
        assertEquals("81", num(today["humidity"]))
        val tue = days[1]
        assertEquals("2", num(tue["dayOfWeek"]))
        assertEquals("snow", tue["description"]?.asString)
        assertEquals("0", num(tue["high"]?.get("value")))
        assertEquals("-5", num(tue["low"]?.get("value")))
        assertEquals("10.0", num(tue["wind"]?.get("speed")?.get("value")))
        assertEquals("S", tue["wind"]?.get("directionString")?.asString)
        assertEquals("90", num(tue["humidity"]))
        // No sun times from the weather app for Tuesday: computed at the forecast's position (Traverse City).
        val rise = Instant.ofEpochSecond(num(tue["epochSunrise"]).toLong()).atZone(zone)
        val set = Instant.ofEpochSecond(num(tue["epochSunset"]).toLong()).atZone(zone)
        assertEquals(24, rise.dayOfMonth)
        assertTrue(rise.toString(), rise.hour == 7 || (rise.hour == 8 && rise.minute < 15))
        assertTrue(set.toString(), set.hour == 16 && set.minute >= 50 || set.hour == 17 && set.minute < 20)
    }

    @Test
    fun hourlyAndPointWindsComeFromTheHourlyForecast() {
        val hours = answer("https://api.gcs.garmin.com/weather/v2/forecast/hour?lat=44&lon=-85").asList!!
        assertEquals(2, hours.size)
        val h = hours[0]
        assertEquals(
            listOf("epochSeconds", "description", "temp", "precipProb", "wind", "icon", "uvIndex", "relativeHumidity", "airQuality"),
            h.asMap!!.keys.toList(),
        )
        assertEquals((t + 3600).toString(), num(h["epochSeconds"]))
        assertEquals("light rain", h["description"]?.asString)
        assertEquals("4", num(h["temp"]?.get("value")))
        assertEquals("60", num(h["precipProb"]))
        assertEquals((20.0 / 3.6).toString(), num(h["wind"]?.get("speed")?.get("value"))) // default m/s
        assertEquals("17", num(h["icon"]))
        assertEquals("1.5", num(h["uvIndex"]))
        assertEquals("1", num(h["airQuality"]))
        assertEquals(1, answer("https://api.gcs.garmin.com/weather/v2/forecast/hour?duration=1").asList!!.size)

        val w = answer("https://api.gcs.garmin.com/weather/pointWinds?lat=44.5&lon=-85.5&rspFmt=json")["CcPointWinds"]!!
        val winds = w["W"]!!.asList!!
        assertEquals(2, winds.size)
        assertEquals("0", num(winds[0]["t"]))
        assertEquals((20f / 1.852f).toString(), num(winds[0]["s"]))
        assertEquals("200", num(winds[0]["d"]))
        assertEquals((20f / 1.852f * 1.47f).toString(), num(winds[0]["g"]))
        assertEquals("3600", num(winds[1]["t"]))
    }

    @Test
    fun conditionTextAndFitStatusTables() {
        assertEquals("shower sleet", WeatherCodes.text(613))
        assertEquals("", WeatherCodes.text(42))
        assertEquals(14L, WeatherCodes.fitStatus(221))
        assertNull(WeatherCodes.fitStatus(903)) // cold: no FIT status in the reference
        assertEquals(12L, WeatherCodes.fitStatus(906))
        assertNull(WeatherCodes.aqiLevel(null))
        assertEquals(5, WeatherCodes.aqiLevel(300))
        assertNull("polar night: no sunrise", WeatherCodes.sunTimes(java.time.LocalDate.of(2026, 12, 21), ZoneId.of("UTC"), 80.0, 0.0))
    }
}
