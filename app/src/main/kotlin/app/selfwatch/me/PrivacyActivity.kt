/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.me

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.ViewGroup
import android.text.format.DateUtils
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.selfwatch.R
import app.selfwatch.data.AndroidHcOps
import app.selfwatch.db.SettingKeys
import app.selfwatch.devices.WatchPermissionsActivity
import app.selfwatch.devices.WeatherApps
import app.selfwatch.food.FoodViews
import app.selfwatch.graph
import app.selfwatch.interop.hc.HcStatus
import app.selfwatch.model.net.NetFeature
import app.selfwatch.service.relay.RelaySettings
import app.selfwatch.service.relay.WeatherStore
import app.selfwatch.ui.components.ListRow
import kotlinx.coroutines.launch

/**
 * Privacy center (C20, DESIGN §11). First what is coming in right now (from the internet in the last 24 hours, and
 * from other apps on this phone), then every source with what turns it off: a switch per internet feature, a line per
 * on-phone source naming its permission or setting. Then the app's own permissions (camera, Health Connect;
 * [PermissionList]); the watch's are on Devices → Permissions ([WatchPermissionsActivity]), linked from here. The
 * privacy promise is on the About page.
 */
class PrivacyActivity : MeScreenActivity() {

    private val vm: PrivacyViewModel by viewModels {
        val ctx = applicationContext
        PrivacyViewModel.factory(graph) { PermissionList.readAppPermissions(ctx) }
    }

    private val permissionList = PermissionList(this) { vm.refreshPermissions() }

    private lateinit var nowInternet: TextView
    private lateinit var nowLocal: TextView
    private val switches = LinkedHashMap<NetFeature, SwitchRow>()
    private val sources = LinkedHashMap<Source, ListRow>()

    /** The on-phone sources, in screen order. */
    private enum class Source(@StringRes val title: Int) {
        WEATHER(R.string.privacy_src_weather),
        LOCATION(R.string.privacy_src_location),
        CALENDAR(R.string.privacy_src_calendar),
        CONTACTS(R.string.privacy_src_contacts),
        HEALTH_CONNECT(R.string.privacy_src_hc),
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen(R.string.me_privacy_center)

        val now = MeViews.card(column, getString(R.string.privacy_now_title))
        nowInternet = MeViews.heading(this, null).also { MeViews.add(now.content, it, gap = false) }
        nowLocal = MeViews.body(this, null).also { MeViews.add(now.content, it) }
        now.tag = "privacy_now"

        val net = MeViews.card(column, getString(R.string.privacy_internet_title))
        MeViews.add(net.content, MeViews.caption(this, getString(R.string.privacy_internet_help)), gap = false)
        for (f in INTERNET) addSwitch(net.content, f)

        val local = MeViews.card(column, getString(R.string.privacy_local_title))
        MeViews.add(local.content, MeViews.caption(this, getString(R.string.privacy_local_help)), gap = false)
        for (f in ON_PHONE) addSwitch(local.content, f)
        for (s in Source.entries) {
            sources[s] = MeViews.row(local.content, getString(s.title)).apply {
                tag = "privacy_src_${s.name.lowercase()}"
                if (s == Source.LOCATION || s == Source.CALENDAR || s == Source.CONTACTS) {
                    showChevron = true
                    onClick = { startActivity(Intent(this@PrivacyActivity, WatchPermissionsActivity::class.java)) }
                }
            }
        }

        val perms = MeViews.card(column, getString(R.string.privacy_permissions_title))
        MeViews.add(perms.content, MeViews.caption(this, getString(R.string.privacy_permissions_help)), gap = false)
        val permRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        MeViews.add(perms.content, permRows)
        // The watch's permissions (Bluetooth, notifications, calls, location, calendar, battery) live with the watch.
        MeViews.add(
            perms.content,
            ListRow(this).apply {
                title = getString(R.string.privacy_watch_permissions)
                subtitle = getString(R.string.privacy_watch_permissions_help)
                showChevron = true
                tag = "privacy_watch_permissions"
                onClick = { startActivity(Intent(this@PrivacyActivity, WatchPermissionsActivity::class.java)) }
            },
        )
        MeViews.add(perms.content, FoodViews.outlinedButton(this, getString(R.string.privacy_manage)) { openAppSettings() })

        collect(vm.state) { s ->
            for ((f, row) in switches) row.checked = s.switches[f] ?: f.defaultOn
            permissionList.show(permRows, s.permissions)
            refreshSources()
        }
    }

    private fun addSwitch(parent: ViewGroup, f: NetFeature) {
        if (!f.listed) return
        switches[f] = SwitchRow(this, getString(featureLabel(f)), getString(featureHelp(f))).also { row ->
            row.onChange = { on -> vm.setAllowed(f, on) }
            row.tag = "net_${f.name.lowercase()}"
            MeViews.add(parent, row)
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshPermissions()
        refreshSources()
    }

    /**
     * Reads what each source is doing now: internet features with when they last got an answer, the on-phone
     * sources with whether they are on; then the "Right now" lines. Read again on every return and switch change.
     */
    private fun refreshSources() {
        if (!::nowInternet.isInitialized) return
        val ctx = this
        val settings = graph.db.settings
        lifecycleScope.launch {
            val nowSec = System.currentTimeMillis() / 1000
            val usedRecently = ArrayList<String>()
            val activeLocal = ArrayList<String>()
            for ((f, row) in switches) {
                val on = settings.netAllowed(f)
                val last = settings.getLong(SettingKeys.netLastUse(f))
                val state = when {
                    !on -> getString(R.string.privacy_off)
                    f in ON_PHONE && f != NetFeature.LOCAL_PHONE_APP -> null
                    last != null -> getString(R.string.privacy_last_used, ago(last, nowSec))
                    else -> getString(R.string.privacy_never_used)
                }
                row.subtitle = listOfNotNull(getString(featureHelp(f)), state).joinToString("\n")
                val recent = on && last != null && nowSec - last <= DAY_SEC
                if (recent && f in INTERNET) usedRecently += getString(featureLabel(f))
                if (recent && f == NetFeature.LOCAL_PHONE_APP) activeLocal += getString(featureLabel(f))
            }

            // Weather: a weather app on this phone sends forecasts.
            val wxOn = settings.getBool(SettingKeys.WEATHER_ENABLED)
            val wxLast = settings.get(RelaySettings.WEATHER_LAST)?.let { WeatherStore.decode(it) }?.now?.tSec
            val wxApp = WeatherApps.installed(ctx).firstOrNull()?.let { getString(it.name) }
            show(
                Source.WEATHER,
                on = wxOn,
                what = when {
                    wxApp == null -> getString(R.string.privacy_src_weather_none)
                    wxLast != null -> getString(R.string.privacy_src_weather_from, wxApp, ago(wxLast, nowSec))
                    else -> getString(R.string.privacy_src_weather_waiting, wxApp)
                },
                off = R.string.privacy_src_weather_off,
            )
            if (wxOn && wxApp != null) activeLocal += getString(R.string.privacy_src_weather)

            // Location: the phone's position, for watches that share it.
            val locGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)
            val sharing = graph.db.devices.active().any { settings.getBool(SettingKeys.deviceShareLocation(it.id), fallback = true) }
            show(Source.LOCATION, locGranted && sharing, getString(R.string.privacy_src_location_what), R.string.privacy_src_location_off)
            if (locGranted && sharing) activeLocal += getString(R.string.privacy_src_location)

            val calOn = settings.getBool(SettingKeys.WATCH_CALENDAR) && granted(Manifest.permission.READ_CALENDAR)
            show(Source.CALENDAR, calOn, getString(R.string.privacy_src_calendar_what), R.string.privacy_src_calendar_off)
            if (calOn) activeLocal += getString(R.string.privacy_src_calendar)

            val contactsOn = granted(Manifest.permission.READ_CONTACTS)
            show(Source.CONTACTS, contactsOn, getString(R.string.privacy_src_contacts_what), R.string.privacy_src_contacts_off)
            if (contactsOn) activeLocal += getString(R.string.privacy_src_contacts)

            val hc = AndroidHcOps(ctx)
            val hcOn = settings.getBool(SettingKeys.HC_ENABLED) && hc.status() == HcStatus.AVAILABLE && hc.granted().isNotEmpty()
            show(Source.HEALTH_CONNECT, hcOn, getString(R.string.privacy_src_hc_what), R.string.privacy_src_hc_off)
            if (hcOn) activeLocal += getString(R.string.privacy_src_hc)

            nowInternet.text = if (usedRecently.isEmpty()) {
                getString(R.string.privacy_now_internet_none)
            } else {
                getString(R.string.privacy_now_internet, usedRecently.joinToString(", "))
            }
            nowLocal.text = if (activeLocal.isEmpty()) {
                getString(R.string.privacy_now_local_none)
            } else {
                getString(R.string.privacy_now_local, activeLocal.joinToString(", "))
            }
        }
    }

    private fun show(s: Source, on: Boolean, what: String, @StringRes off: Int) {
        val row = sources[s] ?: return
        row.subtitle = what + "\n" + getString(R.string.privacy_turn_off, getString(off))
        row.trailing = getString(if (on) R.string.privacy_on else R.string.privacy_off)
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun ago(tSec: Long, nowSec: Long): String =
        DateUtils.getRelativeTimeSpanString(tSec * 1000L, nowSec * 1000L, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()

    private fun openAppSettings() {
        permissionList.open(null, PermissionAction.APP_DETAILS)
    }

    /** Labels and groups. */
    companion object {
        private const val DAY_SEC = 86_400L

        /** Features that reach the internet. */
        private val INTERNET = listOf(NetFeature.FOOD_DATA, NetFeature.OPEN_FOOD_FACTS, NetFeature.WATCH_APP_WEB, NetFeature.RECIPE_BOOK)

        /** Switches that never leave the phone. */
        private val ON_PHONE = listOf(NetFeature.LOCAL_PHONE_APP, NetFeature.GPS_ASSIST)

        /** The switch label for [f]. */
        @StringRes
        fun featureLabel(f: NetFeature): Int = when (f) {
            NetFeature.FOOD_DATA -> R.string.net_food_data
            NetFeature.OPEN_FOOD_FACTS -> R.string.net_open_food_facts
            NetFeature.WATCH_APP_WEB -> R.string.net_watch_app_web
            NetFeature.GPS_ASSIST -> R.string.net_gps_assist
            NetFeature.RECIPE_BOOK -> R.string.net_recipe_book
            NetFeature.LOCAL_PHONE_APP -> R.string.net_local_phone_app
        }

        /** A few words saying what [f] gets from where. */
        @StringRes
        fun featureHelp(f: NetFeature): Int = when (f) {
            NetFeature.FOOD_DATA -> R.string.net_food_data_help
            NetFeature.OPEN_FOOD_FACTS -> R.string.net_open_food_facts_help
            NetFeature.WATCH_APP_WEB -> R.string.net_watch_app_web_help
            NetFeature.GPS_ASSIST -> R.string.net_gps_assist_help
            NetFeature.RECIPE_BOOK -> R.string.net_recipe_book_help
            NetFeature.LOCAL_PHONE_APP -> R.string.net_local_phone_app_help
        }
    }
}
