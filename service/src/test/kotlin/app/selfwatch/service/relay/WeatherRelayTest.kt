/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.relay

import android.content.Intent
import app.selfwatch.db.SettingKeys
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.time.Day
import app.selfwatch.model.watch.WatchCommand
import app.selfwatch.model.watch.WeatherCondition
import app.selfwatch.service.ServiceDbTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** B22: Gadgetbridge-format weather JSON to the watch model, storage, and the receiver. */
class WeatherRelayTest : ServiceDbTest() {

    /** 2026-11-23 12:00 in Detroit. */
    private val t = 1_795_453_200L

    // Own sample in the broadcast format: kelvin, km/h, OpenWeatherMap codes; forecasts start tomorrow.
    private val sample = """
        {"timestamp":$t,"location":"Traverse City","currentTemp":276,"currentConditionCode":803,
         "currentCondition":"Broken clouds","currentHumidity":81,"windSpeed":18.5,"windDirection":240,
         "feelsLikeTemp":272,"todayMinTemp":271,"todayMaxTemp":278,"precipProbability":20,
         "forecasts":[
           {"conditionCode":601,"minTemp":268,"maxTemp":273,"precipProbability":80},
           {"conditionCode":800,"minTemp":265,"maxTemp":272},
           {"conditionCode":211,"minTemp":"bad","maxTemp":280}
         ],
         "hourly":[{"timestamp":$t,"temp":276,"conditionCode":803}]}
    """.trimIndent()

    @Test
    fun mapsTheSample() {
        val w = (GenericWeather.parse(sample, zone) as Outcome.Ok).value
        val n = w.now
        assertEquals(t, n.tSec)
        assertEquals(29, n.tempC10) // 276 K = 2.85 °C
        assertEquals(-11, n.feelsLikeC10)
        assertEquals(WeatherCondition.CLOUDY, n.condition)
        assertEquals(81, n.humidityPct)
        assertEquals(185, n.windKmhX10)
        assertEquals(240, n.windDeg)
        assertEquals("Traverse City", n.location)
        assertEquals(3, w.days.size)
        assertEquals(Day(20261123), w.days[0].day)
        assertEquals(-21, w.days[0].minC10)
        assertEquals(49, w.days[0].maxC10)
        assertEquals(20, w.days[0].precipPct)
        assertEquals(Day(20261124), w.days[1].day)
        assertEquals(WeatherCondition.SNOW, w.days[1].condition)
        assertEquals(80, w.days[1].precipPct)
        assertEquals(Day(20261125), w.days[2].day)
        assertEquals(WeatherCondition.CLEAR, w.days[2].condition)
        assertNull(w.days[2].precipPct)
    }

    @Test
    fun arrayFormTakesThePrimaryAndBadInputFails() {
        val w = GenericWeather.parse("[$sample, {\"timestamp\":1,\"currentTemp\":300}]", zone)
        assertEquals("Traverse City", (w as Outcome.Ok).value.now.location)
        assertTrue(GenericWeather.parse("{\"currentTemp\":280}", zone) is Outcome.Fail)
        assertTrue(GenericWeather.parse("not json", zone) is Outcome.Fail)
        assertTrue(GenericWeather.parse("42", zone) is Outcome.Fail)
    }

    @Test
    fun conditionCodes() {
        assertEquals(WeatherCondition.THUNDER, GenericWeather.condition(202))
        assertEquals(WeatherCondition.SHOWERS, GenericWeather.condition(301))
        assertEquals(WeatherCondition.RAIN, GenericWeather.condition(501))
        assertEquals(WeatherCondition.SLEET, GenericWeather.condition(511))
        assertEquals(WeatherCondition.SHOWERS, GenericWeather.condition(521))
        assertEquals(WeatherCondition.SLEET, GenericWeather.condition(612))
        assertEquals(WeatherCondition.FOG, GenericWeather.condition(741))
        assertEquals(WeatherCondition.HAZE, GenericWeather.condition(721))
        assertEquals(WeatherCondition.PARTLY_CLOUDY, GenericWeather.condition(801))
        assertEquals(WeatherCondition.UNKNOWN, GenericWeather.condition(null))
        assertEquals(WeatherCondition.UNKNOWN, GenericWeather.condition(42))
    }

    @Test
    fun intentExtrasPlainAndGzip() {
        val plain = Intent(GenericWeather.ACTION).putExtra(GenericWeather.EXTRA_JSON, sample)
        assertTrue(GenericWeather.fromIntent(plain, zone) is Outcome.Ok)
        val bytes = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write("[$sample]".toByteArray()) } }.toByteArray()
        val gz = Intent(GenericWeather.ACTION).putExtra(GenericWeather.EXTRA_GZ, bytes)
        assertEquals(3, (GenericWeather.fromIntent(gz, zone) as Outcome.Ok).value.days.size)
        assertTrue(GenericWeather.fromIntent(Intent(GenericWeather.ACTION).putExtra(GenericWeather.EXTRA_GZ, byteArrayOf(1, 2)), zone) is Outcome.Fail)
        assertTrue(GenericWeather.fromIntent(Intent(GenericWeather.ACTION), zone) is Outcome.Fail)
    }

    @Test
    fun storeKeepsTheLastForecastWhileFresh() = runBlocking {
        val w = (GenericWeather.parse(sample, zone) as Outcome.Ok).value
        assertEquals(w, WeatherStore.decode(WeatherStore.encode(w)))
        val store = WeatherStore(db.settings)
        assertNull(store.fresh(t))
        store.save(w)
        assertEquals(w, store.fresh(t + 3600))
        assertNull("older than 6 h is not pushed", store.fresh(t + 7 * 3600))
    }

    // Every field Gadgetbridge's GenericWeatherReceiver reads, as Breezy Weather sends them.
    private val full = """
        {"timestamp":$t,"location":"Traverse City","currentTemp":276,"currentConditionCode":803,
         "currentCondition":"Broken clouds","currentHumidity":81,"todayMinTemp":271,"todayMaxTemp":278,
         "windSpeed":18.5,"windDirection":240,"uvIndex":2.5,"precipProbability":20,"dewPoint":270,"pressure":1013.25,
         "cloudCover":75,"visibility":16000,"sunRise":${t - 15_000},"sunSet":${t + 18_000},"moonRise":${t - 3600},
         "moonSet":${t + 30_000},"moonPhase":90,"latitude":44.76,"longitude":-85.62,"feelsLikeTemp":272.9,
         "isCurrentLocation":1,
         "airQuality":{"aqi":35,"co":0.3,"no2":12.5,"o3":40,"pm10":15,"pm25":8.5,"so2":-1,"coAqi":3,"no2Aqi":10,
                       "o3Aqi":35,"pm10Aqi":12,"pm25Aqi":30,"so2Aqi":-1},
         "forecasts":[{"conditionCode":601,"humidity":90,"maxTemp":273,"minTemp":268,"windSpeed":10,"windDirection":180,
                       "uvIndex":1,"precipProbability":80,"sunRise":${t + 72_000},"sunSet":${t + 104_000},"moonPhase":102,
                       "pressure":1005,"cloudCover":95,"airQuality":{"aqi":120}}],
         "hourly":[{"timestamp":${t + 3600},"temp":277,"conditionCode":500,"humidity":85,"windSpeed":20,
                    "windDirection":200,"uvIndex":1.5,"precipProbability":60,"dewPoint":272,"pressure":1012,"cloudCover":90},
                   {"timestamp":${t + 7200},"temp":278.6,"conditionCode":800}]}
    """.trimIndent()

    @Test
    fun readsEveryGadgetbridgeField() {
        val w = (GenericWeather.parse(full, zone) as Outcome.Ok).value
        val n = w.now
        assertEquals(803, n.conditionCode)
        assertEquals("Broken clouds", n.conditionText)
        assertEquals(2.5f, n.uvIndex)
        assertEquals(20, n.precipPct)
        assertEquals(-31, n.dewPointC10) // 270 K
        assertEquals(1013.25f, n.pressureMb)
        assertEquals(75, n.cloudCoverPct)
        assertEquals(16000f, n.visibilityM)
        assertEquals(t - 15_000, n.sunriseSec)
        assertEquals(t + 18_000, n.sunsetSec)
        assertEquals(t - 3600, n.moonriseSec)
        assertEquals(t + 30_000, n.moonsetSec)
        assertEquals(90, n.moonPhaseDeg)
        assertEquals(44.76f.toDouble(), n.latitude!!, 0.0)
        assertEquals((-85.62f).toDouble(), n.longitude!!, 0.0)
        assertEquals(true, n.isCurrentLocation)
        assertEquals(-11, n.feelsLikeC10) // 272.9 K read as a whole 272, as Gadgetbridge's getInt
        val air = n.airQuality!!
        assertEquals(35, air.aqi)
        assertEquals(0.3f, air.co)
        assertEquals(8.5f, air.pm25)
        assertNull("-1 = not sent", air.so2)
        assertNull(air.so2Aqi)
        assertEquals(30, air.pm25Aqi)

        // Today carries the current values (todayAsDaily); tomorrow its own.
        val today = w.days[0]
        assertEquals(Day(20261123), today.day)
        assertEquals(803, today.conditionCode)
        assertEquals(81, today.humidityPct)
        assertEquals(185, today.windKmhX10)
        assertEquals(t - 15_000, today.sunriseSec)
        assertEquals(35, today.airQuality?.aqi)
        val tue = w.days[1]
        assertEquals(601, tue.conditionCode)
        assertEquals(90, tue.humidityPct)
        assertEquals(100, tue.windKmhX10)
        assertEquals(180, tue.windDeg)
        assertEquals(1f, tue.uvIndex)
        assertEquals(t + 72_000, tue.sunriseSec)
        assertEquals(102, tue.moonPhaseDeg)
        assertEquals(1005f, tue.pressureMb)
        assertEquals(95, tue.cloudCoverPct)
        assertEquals(120, tue.airQuality?.aqi)

        assertEquals(2, w.hours.size)
        val h = w.hours[0]
        assertEquals(t + 3600, h.tSec)
        assertEquals(39, h.tempC10) // 277 K
        assertEquals(WeatherCondition.RAIN, h.condition)
        assertEquals(500, h.conditionCode)
        assertEquals(85, h.humidityPct)
        assertEquals(200, h.windKmhX10)
        assertEquals(200, h.windDeg)
        assertEquals(1.5f, h.uvIndex)
        assertEquals(60, h.precipPct)
        assertEquals(-11, h.dewPointC10)
        assertEquals(1012f, h.pressureMb)
        assertEquals(90, h.cloudCoverPct)
        assertEquals(49, w.hours[1].tempC10) // 278.6 K read as 278
        assertNull(w.hours[1].humidityPct)
    }

    @Test
    fun noPositionWhenTheAppSendsNone() {
        val w = (GenericWeather.parse(sample, zone) as Outcome.Ok).value
        assertNull(w.now.latitude)
        assertNull(w.now.longitude)
        assertNull(w.now.isCurrentLocation)
        val zero = (GenericWeather.parse(sample.replace("\"location\"", "\"latitude\":0,\"longitude\":0,\"location\""), zone) as Outcome.Ok).value
        assertNull("0,0 means no position (WeatherSpec.getLocationObject)", zero.now.latitude)
    }

    @Test
    fun storeKeepsEveryFieldReadsOldFormAndGivesThePosition() = runBlocking {
        val w = (GenericWeather.parse(full, zone) as Outcome.Ok).value
        assertEquals(w, WeatherStore.decode(WeatherStore.encode(w)))
        // The shorter form 0.0.6 stored still reads.
        val old = """{"now":{"t":$t,"temp":29,"feels":-11,"cond":"CLOUDY","hum":81,"wind":185,"windDeg":240,"loc":"Traverse City"},""" +
            """"days":[{"d":20261123,"min":-21,"max":49,"cond":"CLOUDY","p":20}]}"""
        val o = WeatherStore.decode(old)!!
        assertEquals(29, o.now.tempC10)
        assertEquals("Traverse City", o.now.location)
        assertNull(o.now.conditionCode)
        assertEquals(1, o.days.size)
        assertTrue(o.hours.isEmpty())

        val store = WeatherStore(db.settings)
        assertNull(store.forecastPosition())
        store.save(w)
        val p = store.forecastPosition()!!
        assertEquals(44.76f.toDouble(), p.latitude, 0.0)
        assertEquals((-85.62f).toDouble(), p.longitude, 0.0)
        assertEquals(t, p.tSec)
        store.save((GenericWeather.parse(sample, zone) as Outcome.Ok).value)
        assertNull("the newest forecast has no position", store.forecastPosition())
    }

    @Test
    fun receiverIsOnByDefaultStoresAndSendsAndCanBeTurnedOff() {
        val got = ArrayList<WatchCommand>()
        val b = WatchBroadcaster { got.add(it) }
        RelayHub.attach(b)
        try {
            val intent = Intent(GenericWeather.ACTION).putExtra(GenericWeather.EXTRA_JSON, sample)
            // On by default: no setting stored, the forecast is stored and sent.
            deliver(intent) { got.isNotEmpty() }
            assertEquals(1, got.size)
            assertTrue(got[0] is WatchCommand.Weather)
            assertEquals(got[0], runBlocking { WeatherStore(db.settings).fresh(t) })
            // Turned off by the user: ignored.
            runBlocking { db.settings.setBool(SettingKeys.WEATHER_ENABLED, false) }
            val start = System.currentTimeMillis()
            deliver(intent) { System.currentTimeMillis() - start > 500 }
            assertEquals(1, got.size)
        } finally {
            RelayHub.detach(b)
        }
    }

    private fun deliver(intent: Intent, until: () -> Boolean) {
        app.sendBroadcast(intent.setClass(app, WeatherReceiver::class.java))
        // The receiver works on Dispatchers.IO.
        val end = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < end && !until()) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
    }
}
