/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import app.selfwatch.model.watch.WeatherCondition
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * The conversions Gadgetbridge's weather code shares between the FIT push and the web answers: condition codes, their
 * English text, Kelvin and the fallback sunrise and sunset.
 */
public object WeatherCodes {
    /**
     * The OpenWeatherMap code to use: the weather app's own [code] when it sent one, else a code for the model
     * [condition] (forecasts stored before 0.0.7 have no code). UNKNOWN is 3200, WeatherSpec's default
     * currentConditionCode (Ref: Gadgetbridge 160beab41 model/WeatherSpec.kt:45).
     */
    public fun owm(code: Int?, condition: WeatherCondition): Int = code ?: when (condition) {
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

    /**
     * WeatherMapper.getConditionString: the English text for [code], "" for a code Gadgetbridge doesn't know.
     * Ref: Gadgetbridge 160beab41 model/weather/OwmCondition.kt and res/values/strings.xml (weather_condition_*).
     */
    public fun text(code: Int): String = LABELS[code] ?: ""

    private val LABELS: Map<Int, String> = mapOf(
        200 to "thunderstorm with light rain", 201 to "thunderstorm with rain", 202 to "thunderstorm with heavy rain",
        210 to "light thunderstorm", 211 to "thunderstorm", 212 to "heavy thunderstorm", 221 to "ragged thunderstorm",
        230 to "thunderstorm with light drizzle", 231 to "thunderstorm with drizzle", 232 to "thunderstorm with heavy drizzle",
        300 to "light intensity drizzle", 301 to "drizzle", 302 to "heavy intensity drizzle",
        310 to "light intensity drizzle rain", 311 to "drizzle rain", 312 to "heavy intensity drizzle rain",
        313 to "shower rain and drizzle", 314 to "heavy shower rain and drizzle", 321 to "shower drizzle",
        500 to "light rain", 501 to "moderate rain", 502 to "heavy intensity rain", 503 to "very heavy rain",
        504 to "extreme rain", 511 to "freezing rain", 520 to "light intensity shower rain", 521 to "shower rain",
        522 to "heavy intensity shower rain", 531 to "ragged shower rain",
        600 to "light snow", 601 to "snow", 602 to "heavy snow", 611 to "sleet", 612 to "light shower sleet",
        613 to "shower sleet", 615 to "light rain and snow", 616 to "rain and snow", 620 to "light shower snow",
        621 to "shower snow", 622 to "heavy shower snow",
        701 to "mist", 711 to "smoke", 721 to "haze", 731 to "sandcase dust whirls", 741 to "fog", 751 to "sand",
        761 to "dust", 762 to "volcanic ash", 771 to "squalls", 781 to "tornado",
        800 to "clear sky", 801 to "few clouds", 802 to "scattered clouds", 803 to "broken clouds", 804 to "overcast clouds",
        900 to "tornado", 901 to "tropical storm", 902 to "hurricane", 903 to "cold", 904 to "hot", 905 to "windy",
        906 to "hail", 951 to "calm", 952 to "light breeze", 953 to "gentle breeze", 954 to "moderate breeze",
        955 to "fresh breeze", 956 to "strong breeze", 957 to "high windcase near gale", 958 to "gale",
        959 to "severe gale", 960 to "storm", 961 to "violent storm", 962 to "hurricane",
    )

    /**
     * °C ×10 back to the whole Kelvin Gadgetbridge's WeatherSpec holds. The relay makes °C ×10 from whole Kelvin as
     * round(K × 10 − 2731.5), so this gives back the same Kelvin.
     */
    public fun kelvin(c10: Int): Int = ((c10 + 2731.5) / 10.0).roundToInt()

    /**
     * The FIT WeatherStatus for an OpenWeatherMap [code], or null (sent as invalid) where Gadgetbridge has none.
     * Ref: Gadgetbridge 160beab41 service/devices/garmin/fit/fieldDefinitions/FieldDefinitionWeatherStatus.java:71-152
     * and fit_profile.json WeatherStatus.
     */
    public fun fitStatus(code: Int): Long? = when (code) {
        200, 201, 202, 210, 211, 212, 230, 231, 232 -> 6L // THUNDERSTORMS
        221 -> 14L // SCATTERED_THUNDERSTORMS
        300, 301, 310, 313, 500, 520, 521 -> 16L // LIGHT_RAIN
        302, 312, 314, 502, 503, 504, 522 -> 17L // HEAVY_RAIN
        311, 501, 531 -> 3L // RAIN
        321 -> 13L // SCATTERED_SHOWERS
        511 -> 15L // UNKNOWN_PRECIPITATION
        600 -> 18L // LIGHT_SNOW
        601, 620, 621 -> 4L // SNOW
        602, 622 -> 19L // HEAVY_SNOW
        611, 612, 613 -> 7L // WINTRY_MIX
        615 -> 20L // LIGHT_RAIN_SNOW
        616 -> 21L // HEAVY_RAIN_SNOW
        701, 711, 721, 731, 751, 761, 762 -> 11L // HAZY
        741 -> 8L // FOG
        771, 781, 905 -> 5L // WINDY
        800 -> 0L // CLEAR
        801, 802 -> 1L // PARTLY_CLOUDY
        803 -> 2L // MOSTLY_CLOUDY
        804 -> 22L // CLOUDY
        900, 901, 902, 962 -> 6L // THUNDERSTORMS
        906 -> 12L // HAIL
        else -> null // cold, hot, calm ... storm, and unknown codes
    }

    /**
     * WeatherAqi for an AQI value: GOOD 0 … HAZARDOUS 5, null when unknown.
     * Ref: Gadgetbridge 160beab41 fit/fieldDefinitions/FieldDefinitionWeatherAqi.java:71-88 and
     * http/interceptors/WeatherInterceptor.java:463-480 (the same thresholds).
     */
    public fun aqiLevel(aqi: Int?): Int? = when {
        aqi == null || aqi < 0 -> null
        aqi < 20 -> 0
        aqi < 50 -> 1
        aqi < 100 -> 2
        aqi < 150 -> 3
        aqi < 250 -> 4
        else -> 5
    }

    /**
     * Sunrise and sunset (Unix seconds) on [date] in [zone] at [latitude]/[longitude], or null when the sun doesn't
     * rise or set that day. Gadgetbridge computes these with its solar library when the weather app sent none
     * (WeatherInterceptor.java:240-252, at the phone's last known location); this uses the standard sunrise equation
     * (zenith 90.833°, Almanac for Computers 1990) at the forecast's own position, within a few minutes of it.
     */
    public fun sunTimes(date: LocalDate, zone: ZoneId, latitude: Double, longitude: Double): Pair<Long, Long>? {
        val rise = sunEvent(date, zone, latitude, longitude, rising = true) ?: return null
        val set = sunEvent(date, zone, latitude, longitude, rising = false) ?: return null
        return rise to set
    }

    private fun sunEvent(date: LocalDate, zone: ZoneId, lat: Double, lon: Double, rising: Boolean): Long? {
        val rad = Math.PI / 180
        val n = date.dayOfYear
        val lngHour = lon / 15
        val t = n + ((if (rising) 6.0 else 18.0) - lngHour) / 24
        val m = 0.9856 * t - 3.289
        val l = (m + 1.916 * sin(m * rad) + 0.020 * sin(2 * m * rad) + 282.634).mod(360.0)
        var ra = (atan(0.91764 * tan(l * rad)) / rad).mod(360.0)
        ra += floor(l / 90) * 90 - floor(ra / 90) * 90
        ra /= 15
        val sinDec = 0.39782 * sin(l * rad)
        val cosDec = cos(asin(sinDec))
        val cosH = (cos(90.833 * rad) - sinDec * sin(lat * rad)) / (cosDec * cos(lat * rad))
        if (cosH > 1 || cosH < -1) return null
        val h = (if (rising) 360 - acos(cosH) / rad else acos(cosH) / rad) / 15
        val localMean = h + ra - 0.06571 * t - 6.622
        val ut = (localMean - lngHour).mod(24.0)
        var epoch = date.atStartOfDay(ZoneId.of("UTC")).toEpochSecond() + (ut * 3600).roundToInt()
        // UT can fall on the UTC day before or after the local date.
        val local = Instant.ofEpochSecond(epoch).atZone(zone).toLocalDate()
        if (local.isBefore(date)) epoch += 86_400 else if (local.isAfter(date)) epoch -= 86_400
        return epoch
    }
}
