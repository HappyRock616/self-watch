/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.devices

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import app.selfwatch.R
import app.selfwatch.db.SelfWatchDb
import app.selfwatch.db.SettingKeys
import app.selfwatch.me.PermissionList
import app.selfwatch.model.net.NetFeature
import app.selfwatch.service.device.WatchLinkStatus
import app.selfwatch.ui.components.ListRow
import app.selfwatch.ui.components.SwCard
import com.google.android.material.button.MaterialButton
import app.selfwatch.ui.R as UiR

/**
 * Shows the [WatchHealth] lights in a card on the Devices page: one line per link (a colored dot, its name and a
 * few words of state). Tapping a line shows one sentence and, where the user can fix it, a button ([onAction]).
 * The level is also spoken (content description), so color is never the only cue. The last row opens the watch's
 * permissions ([onPermissions]) and says how many are not allowed.
 */
class WatchStatusCard(
    private val card: SwCard,
    private val onPermissions: (() -> Unit)? = null,
    private val onAction: (WatchHealth.Action) -> Unit,
) {
    private val ctx: Context get() = card.context

    /** Rows the user opened; kept across the minute refresh. */
    private val open = HashSet<WatchHealth.Kind>()

    init {
        card.title = ctx.getString(R.string.ws_title)
    }

    /** Replaces the rows with [lights]. */
    fun show(lights: List<WatchHealth.Light>, nowSec: Long) {
        val box = card.content
        box.removeAllViews()
        for (l in lights) box.addView(row(l, nowSec))
        onPermissions?.let { go -> box.addView(permissionsRow(go)) }
    }

    /** "Permissions · All allowed" (or "2 not allowed"), opening Devices → Permissions. */
    private fun permissionsRow(go: () -> Unit): View {
        val c = ctx
        val missing = PermissionList.readWatchPermissions(c).count { !it.granted }
        return ListRow(c).apply {
            title = c.getString(R.string.watch_perms_row)
            trailing = if (missing == 0) {
                c.getString(R.string.watch_perms_all)
            } else {
                c.resources.getQuantityString(R.plurals.watch_perms_missing, missing, missing)
            }
            showChevron = true
            tag = "ws_permissions"
            onClick = { go() }
        }
    }

    private fun row(l: WatchHealth.Light, nowSec: Long): View {
        val c = ctx
        val pad = c.resources.getDimensionPixelSize(UiR.dimen.sw_space_1)
        val density = c.resources.displayMetrics.density
        val dotSize = (12 * density).toInt()
        val outer = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, pad, 0, pad)
            isClickable = true
            isFocusable = true
        }
        val line = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(c).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(c, colorOf(l.level)))
            }
        }
        line.addView(dot, LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = pad + pad / 2 })
        val title = TextView(c).apply {
            TextViewCompat.setTextAppearance(this, UiR.style.TextAppearance_SelfWatch_BodyLarge)
            text = c.getString(kindName(l.kind))
        }
        line.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val state = TextView(c).apply {
            TextViewCompat.setTextAppearance(this, UiR.style.TextAppearance_SelfWatch_Caption)
            text = stateText(c, l, nowSec)
            maxLines = 1
        }
        line.addView(state)
        outer.addView(line)

        // Behind the tap: one sentence and the fix button.
        val detail = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dotSize + pad + pad / 2, pad / 2, 0, 0)
            isVisible = l.kind in open
        }
        val sentence = TextView(c).apply {
            TextViewCompat.setTextAppearance(this, UiR.style.TextAppearance_SelfWatch_Caption)
            text = c.getString(detailText(l.msg))
        }
        detail.addView(sentence)
        val action = l.action
        if (action != null) {
            val b = MaterialButton(c, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = c.getString(actionName(action))
                setOnClickListener { onAction(action) }
                minimumHeight = 0
                minHeight = 0
                setPadding(0, 0, 0, 0)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            detail.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        outer.addView(detail)
        outer.setOnClickListener {
            val show = !detail.isVisible
            detail.isVisible = show
            if (show) open.add(l.kind) else open.remove(l.kind)
        }
        outer.contentDescription = "${title.text}: ${c.getString(levelName(l.level))}. ${state.text}"
        outer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        return outer
    }

    /** Text helpers, shared with tests. */
    companion object {
        /** The dot color of [level]. */
        fun colorOf(level: WatchHealth.Level): Int = when (level) {
            WatchHealth.Level.GREEN -> R.color.ws_green
            WatchHealth.Level.YELLOW -> R.color.ws_yellow
            WatchHealth.Level.RED -> R.color.ws_red
            WatchHealth.Level.OFF -> R.color.ws_off
        }

        /** The spoken name of [level]. */
        @StringRes
        fun levelName(level: WatchHealth.Level): Int = when (level) {
            WatchHealth.Level.GREEN -> R.string.ws_level_green
            WatchHealth.Level.YELLOW -> R.string.ws_level_yellow
            WatchHealth.Level.RED -> R.string.ws_level_red
            WatchHealth.Level.OFF -> R.string.ws_level_off
        }

        /** The row title of [kind]. */
        @StringRes
        fun kindName(kind: WatchHealth.Kind): Int = when (kind) {
            WatchHealth.Kind.BLUETOOTH -> R.string.ws_kind_bluetooth
            WatchHealth.Kind.SYNC -> R.string.ws_kind_sync
            WatchHealth.Kind.WEATHER -> R.string.ws_kind_weather
            WatchHealth.Kind.NOTIFICATIONS -> R.string.ws_kind_notifications
            WatchHealth.Kind.INTERNET -> R.string.ws_kind_internet
            WatchHealth.Kind.LOCATION -> R.string.ws_kind_location
        }

        /** The button label of [action]. */
        @StringRes
        fun actionName(action: WatchHealth.Action): Int = when (action) {
            WatchHealth.Action.BLUETOOTH_SETTINGS -> R.string.ws_action_bluetooth
            WatchHealth.Action.APP_SETTINGS -> R.string.ws_action_app_settings
            WatchHealth.Action.SYNC_NOW -> R.string.ws_action_sync
            WatchHealth.Action.WEATHER_PAGE -> R.string.ws_action_weather
            WatchHealth.Action.NOTIFICATION_ACCESS -> R.string.ws_action_notification_access
            WatchHealth.Action.NOTIFICATION_PAGE -> R.string.ws_action_notification_page
            WatchHealth.Action.PRIVACY -> R.string.ws_action_privacy
            WatchHealth.Action.LOCATION_PERMISSION -> R.string.ws_action_location
            WatchHealth.Action.CONNECT -> R.string.ws_action_connect
        }

        /** The few words on the card for [l] ("Connected", "Synced 5 min. ago", "Off"). */
        fun stateText(ctx: Context, l: WatchHealth.Light, nowSec: Long): String {
            val ago = l.sec?.let {
                DateUtils.getRelativeTimeSpanString(it * 1000L, nowSec * 1000L, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE)
                    .toString()
            } ?: ctx.getString(R.string.dash)
            return when (l.msg) {
                WatchHealth.Msg.BT_OFF -> ctx.getString(R.string.ws_s_bt_off)
                WatchHealth.Msg.BT_PERMISSION, WatchHealth.Msg.BT_TURNED_OFF, WatchHealth.Msg.SYNC_OFF, WatchHealth.Msg.WX_OFF,
                WatchHealth.Msg.NOTIFY_OFF, WatchHealth.Msg.NOTIFY_NO_ACCESS, WatchHealth.Msg.NET_OFF, WatchHealth.Msg.LOC_OFF,
                WatchHealth.Msg.LOC_SHARING_OFF,
                -> ctx.getString(R.string.ws_off)
                WatchHealth.Msg.BT_CONNECTED -> ctx.getString(R.string.ws_s_connected)
                WatchHealth.Msg.BT_CONNECTING -> ctx.getString(R.string.ws_s_connecting)
                WatchHealth.Msg.BT_RETRYING -> ctx.getString(R.string.ws_s_reconnecting)
                WatchHealth.Msg.BT_WAITING -> ctx.getString(R.string.ws_s_not_nearby)
                WatchHealth.Msg.BT_FAILED -> ctx.getString(R.string.ws_s_cant_connect)
                WatchHealth.Msg.SYNC_RUNNING -> ctx.getString(R.string.ws_s_syncing)
                WatchHealth.Msg.SYNC_OK, WatchHealth.Msg.SYNC_OLD, WatchHealth.Msg.SYNC_STALE -> ctx.getString(R.string.ws_s_synced, ago)
                WatchHealth.Msg.SYNC_NEVER -> ctx.getString(R.string.ws_s_not_synced)
                WatchHealth.Msg.SYNC_FAILED -> ctx.getString(R.string.ws_s_sync_failed)
                WatchHealth.Msg.WX_NO_APP -> ctx.getString(R.string.ws_s_no_weather_app)
                WatchHealth.Msg.WX_FRESH, WatchHealth.Msg.WX_AGING, WatchHealth.Msg.WX_STOPPED -> ctx.getString(R.string.ws_s_forecast, ago)
                WatchHealth.Msg.WX_ASKED_NO_DATA -> ctx.getString(R.string.ws_s_no_forecast)
                WatchHealth.Msg.NOTIFY_OK, WatchHealth.Msg.NET_OK -> ctx.getString(R.string.ws_s_on)
                WatchHealth.Msg.NOTIFY_UNBOUND -> ctx.getString(R.string.ws_s_not_working)
                WatchHealth.Msg.NET_FAILED -> ctx.getString(R.string.ws_s_failing)
                WatchHealth.Msg.LOC_SHARED -> ctx.getString(R.string.ws_s_shared, ago)
                WatchHealth.Msg.LOC_NO_FIX -> ctx.getString(R.string.ws_s_no_fix)
                WatchHealth.Msg.LOC_READY -> ctx.getString(R.string.ws_s_ready)
            }
        }

        /** The one sentence behind the tap for [msg]. */
        @StringRes
        fun detailText(msg: WatchHealth.Msg): Int = when (msg) {
            WatchHealth.Msg.BT_OFF -> R.string.ws_d_bt_off
            WatchHealth.Msg.BT_PERMISSION -> R.string.ws_d_bt_permission
            WatchHealth.Msg.BT_TURNED_OFF -> R.string.ws_d_bt_turned_off
            WatchHealth.Msg.BT_CONNECTED -> R.string.ws_d_connected
            WatchHealth.Msg.BT_CONNECTING -> R.string.ws_d_connecting
            WatchHealth.Msg.BT_RETRYING -> R.string.ws_d_reconnecting
            WatchHealth.Msg.BT_WAITING -> R.string.ws_d_not_nearby
            WatchHealth.Msg.BT_FAILED -> R.string.ws_d_cant_connect
            WatchHealth.Msg.SYNC_OFF -> R.string.ws_d_sync_off
            WatchHealth.Msg.SYNC_RUNNING -> R.string.ws_d_syncing
            WatchHealth.Msg.SYNC_OK -> R.string.ws_d_synced
            WatchHealth.Msg.SYNC_OLD -> R.string.ws_d_sync_old
            WatchHealth.Msg.SYNC_STALE -> R.string.ws_d_sync_stale
            WatchHealth.Msg.SYNC_NEVER -> R.string.ws_d_not_synced
            WatchHealth.Msg.SYNC_FAILED -> R.string.ws_d_sync_failed
            WatchHealth.Msg.WX_OFF -> R.string.ws_d_wx_off
            WatchHealth.Msg.WX_NO_APP -> R.string.ws_d_no_weather_app
            WatchHealth.Msg.WX_FRESH -> R.string.ws_d_forecast
            WatchHealth.Msg.WX_AGING -> R.string.ws_d_wx_aging
            WatchHealth.Msg.WX_STOPPED -> R.string.ws_d_wx_stopped
            WatchHealth.Msg.WX_ASKED_NO_DATA -> R.string.ws_d_no_forecast
            WatchHealth.Msg.NOTIFY_OFF -> R.string.ws_d_notify_off
            WatchHealth.Msg.NOTIFY_NO_ACCESS -> R.string.ws_d_notify_no_access
            WatchHealth.Msg.NOTIFY_UNBOUND -> R.string.ws_d_notify_unbound
            WatchHealth.Msg.NOTIFY_OK -> R.string.ws_d_notify_ok
            WatchHealth.Msg.NET_OFF -> R.string.ws_d_net_off
            WatchHealth.Msg.NET_FAILED -> R.string.ws_d_net_failed
            WatchHealth.Msg.NET_OK -> R.string.ws_d_net_ok
            WatchHealth.Msg.LOC_OFF -> R.string.ws_d_loc_off
            WatchHealth.Msg.LOC_SHARING_OFF -> R.string.ws_d_loc_sharing_off
            WatchHealth.Msg.LOC_SHARED -> R.string.ws_d_loc_shared
            WatchHealth.Msg.LOC_NO_FIX -> R.string.ws_d_loc_no_fix
            WatchHealth.Msg.LOC_READY -> R.string.ws_d_loc_ready
        }

        /** Reads everything [WatchHealth.lights] needs for [watch] (the Devices page's watch). */
        suspend fun inputs(ctx: Context, db: SelfWatchDb, watch: WatchCard, nowSec: Long): WatchHealth.Inputs {
            val app = ctx.applicationContext ?: ctx
            val settings = db.settings
            return WatchHealth.Inputs(
                nowSec = nowSec,
                state = watch.state,
                lastSyncSec = watch.lastSyncSec,
                bluetoothOn = bluetoothOn(app),
                bluetoothPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(app, Manifest.permission.BLUETOOTH_CONNECT),
                link = WatchLinkStatus.load(settings),
                weatherOn = settings.getBool(SettingKeys.WEATHER_ENABLED),
                notifyOn = settings.getBool(SettingKeys.NOTIFY_ENABLED, true),
                notifyAccess = AndroidPermissionChecker(app).notificationAccess(),
                gpsHelpOn = settings.netAllowed(NetFeature.GPS_ASSIST),
                watchWebOn = settings.netAllowed(NetFeature.WATCH_APP_WEB),
                locationPermission = granted(app, Manifest.permission.ACCESS_FINE_LOCATION) ||
                    granted(app, Manifest.permission.ACCESS_COARSE_LOCATION),
                locationSharing = settings.getBool(SettingKeys.deviceShareLocation(watch.id), fallback = true),
            )
        }

        private fun granted(ctx: Context, permission: String): Boolean =
            ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

        private fun bluetoothOn(ctx: Context): Boolean = try {
            ContextCompat.getSystemService(ctx, BluetoothManager::class.java)?.adapter?.isEnabled ?: false
        } catch (_: SecurityException) {
            true
        }
    }
}
