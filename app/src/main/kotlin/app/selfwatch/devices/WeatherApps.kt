/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.devices

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.annotation.StringRes
import app.selfwatch.R

/**
 * Weather apps that fetch forecasts themselves and hand them to Self Watch on the phone, in the Gadgetbridge
 * broadcast format (`nodomain.freeyourgadget.gadgetbridge.ACTION_GENERIC_WEATHER`); Self Watch makes no weather
 * network calls of its own. Only apps whose broadcast can reach Self Watch are listed:
 * - Breezy Weather sends to the receiving apps the user ticks (it offers every app with a receiver for the action).
 *   Ref: breezy-weather sources/RefreshHelper.kt (queryBroadcastReceivers, then setPackage per ticked package)
 * - QuickWeather sends to every app with a receiver. Ref: QuickWeather api/Gadgetbridge.java:139-150
 * - Tiny Weather Forecast Germany sends to one package name that the user can change in its settings.
 *   Ref: TinyWeatherForecastGermany GadgetbridgeAPI.java:200-208 (setPackage(getGadgetBridgePackageName))
 * Setup steps: https://gadgetbridge.org/basics/integrations/weather/ (read 2026-11-29). The app manifest already
 * queries launcher apps, so [isInstalled] can see these (all three have a launcher icon).
 */
object WeatherApps {

    /** One compatible app: its [pkg], display [name] and the [steps] that make it send forecasts to Self Watch. */
    data class App(val pkg: String, @StringRes val name: Int, @StringRes val steps: Int)

    /** Compatible apps, the one most people use first. */
    val ALL: List<App> = listOf(
        App("org.breezyweather", R.string.weather_app_breezy, R.string.weather_app_breezy_steps),
        App("com.ominous.quickweather", R.string.weather_app_quickweather, R.string.weather_app_quickweather_steps),
        App("de.kaffeemitkoffein.tinyweatherforecastgermany", R.string.weather_app_twfg, R.string.weather_app_twfg_steps),
    )

    /** True when [app] is installed on this phone. */
    fun isInstalled(ctx: Context, app: App): Boolean = try {
        ctx.packageManager.getPackageInfo(app.pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** The compatible apps installed on this phone. */
    fun installed(ctx: Context): List<App> = ALL.filter { isInstalled(ctx, it) }

    /** An intent that opens [app], or null when it has no launcher entry. */
    fun launchIntent(ctx: Context, app: App): Intent? = ctx.packageManager.getLaunchIntentForPackage(app.pkg)

    /** [app]'s steps, with this build's own package name filled in where the steps need it. */
    fun steps(ctx: Context, app: App): String = ctx.getString(app.steps, ctx.packageName)
}
