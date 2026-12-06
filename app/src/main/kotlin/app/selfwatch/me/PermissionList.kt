/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.me

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.selfwatch.R
import app.selfwatch.data.AndroidHcOps
import app.selfwatch.devices.AndroidPermissionChecker
import app.selfwatch.food.FoodViews
import app.selfwatch.interop.hc.HcAvailability
import app.selfwatch.interop.hc.HcPermissions
import app.selfwatch.interop.hc.HcStatus
import app.selfwatch.model.log.SwLog
import app.selfwatch.service.SyncCommands
import app.selfwatch.ui.components.ListRow

/**
 * The permission rows of a screen (Privacy center: the app's own; Devices → Permissions: the watch's). Each row is
 * its master control ([PermissionAction]): it asks when Android still can, else opens the Android page closest to
 * that one permission (its own page where Android has one; otherwise App info with a toast naming the taps).
 * Create it as an activity property: it registers activity-result launchers, which must happen before STARTED.
 * [onChanged] runs when an answer comes back, so the screen reads the permissions again.
 */
class PermissionList(private val activity: ComponentActivity, private val onChanged: () -> Unit) {

    private var requested: List<String> = emptyList()
    private var requestedKind: PermissionKind? = null
    private var requestedAtMs = 0L

    private val runtimeRequest = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val names = requested
        val kind = requestedKind
        requested = emptyList()
        requestedKind = null
        // Denied at once, with no dialog: Android won't ask again, so open its page instead.
        if (kind != null && result.values.none { it } && SystemClock.elapsedRealtime() - requestedAtMs < NO_DIALOG_MS &&
            names.none { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
        ) {
            open(kind, if (kind == PermissionKind.NOTIFICATIONS) PermissionAction.APP_NOTIFICATIONS else PermissionAction.APP_DETAILS)
        }
        // The running watch service adds its location type once location is allowed.
        if (kind == PermissionKind.LOCATION && result.values.any { it }) SyncCommands.start(activity, SyncCommands.ACTION_START)
        onChanged()
    }

    private val hcRequest = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onChanged() }

    private val asked by lazy { activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    /** Replaces the rows in [box] with [permissions]. */
    fun show(box: LinearLayout, permissions: List<HeldPermission>) {
        box.removeAllViews()
        for (p in permissions) {
            val action = actionFor(p)
            box.addView(
                ListRow(activity).apply {
                    title = activity.getString(permissionLabel(p.kind))
                    subtitle = activity.getString(
                        when {
                            p.granted -> R.string.privacy_perm_tap_revoke
                            action == PermissionAction.REQUEST || action == PermissionAction.HEALTH_CONNECT_REQUEST -> R.string.privacy_perm_tap_allow
                            else -> R.string.privacy_perm_tap_settings
                        },
                    )
                    trailing = activity.getString(if (p.granted) R.string.privacy_allowed else R.string.privacy_not_allowed)
                    showChevron = true
                    tag = "perm_${p.kind.name.lowercase()}"
                    onClick = { onTap(p) }
                },
                FoodViews.matchWrap(),
            )
        }
    }

    private fun actionFor(p: HeldPermission): PermissionAction {
        val names = runtimePermissions(p.kind)
        val key = names.firstOrNull() ?: p.kind.name
        val rationale = names.any { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
        return PermissionAction.of(p, asked.getBoolean(key, false), rationale)
    }

    /** The row tap: ask, or open the Android page for [p]. */
    private fun onTap(p: HeldPermission) {
        when (val action = actionFor(p)) {
            PermissionAction.REQUEST -> {
                val names = runtimePermissions(p.kind)
                if (names.isEmpty()) return open(p.kind, PermissionAction.APP_DETAILS)
                asked.edit().putBoolean(names.first(), true).apply()
                requested = names
                requestedKind = p.kind
                requestedAtMs = SystemClock.elapsedRealtime()
                try {
                    runtimeRequest.launch(names.toTypedArray())
                } catch (e: ActivityNotFoundException) {
                    SwLog.w(TAG, "no permission dialog", e)
                    open(p.kind, PermissionAction.APP_DETAILS)
                }
            }
            PermissionAction.HEALTH_CONNECT_REQUEST -> {
                asked.edit().putBoolean(p.kind.name, true).apply()
                try {
                    hcRequest.launch(HcPermissions.build(write = true, read = true).toTypedArray())
                } catch (e: ActivityNotFoundException) {
                    SwLog.w(TAG, "no Health Connect permission screen", e)
                    open(p.kind, PermissionAction.HEALTH_CONNECT_SETTINGS)
                }
            }
            else -> open(p.kind, action)
        }
    }

    /**
     * Opens the Android page for [action] (falling back to App info). Android has no public page for one runtime
     * permission, so for those App info opens with its Permissions row highlighted and a toast says which to tap.
     */
    fun open(kind: PermissionKind?, action: PermissionAction) {
        openSettings(activity, kind, action)
    }

    /** Labels, intents and permission reading. */
    companion object {
        private const val TAG = "PermissionList"
        private const val PREFS = "privacy_permissions_asked"
        private const val NO_DIALOG_MS = 400L

        /** Android Settings: highlights the preference with this key on the page it opens (ignored where unsupported). */
        private const val EXTRA_HIGHLIGHT = ":settings:fragment_args_key"
        private const val EXTRA_SHOW_ARGS = ":settings:show_fragment_args"

        /** App info's Permissions row and App battery usage row. */
        private const val KEY_PERMISSIONS = "permission_settings"
        private const val KEY_BATTERY = "battery"

        /** The Android runtime permissions behind [k] (asked together), empty for special access. */
        fun runtimePermissions(k: PermissionKind): List<String> = when (k) {
            PermissionKind.NEARBY_DEVICES ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
            PermissionKind.NOTIFICATIONS ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
            PermissionKind.CAMERA -> listOf(Manifest.permission.CAMERA)
            PermissionKind.PHONE -> listOf(Manifest.permission.READ_PHONE_STATE)
            PermissionKind.CALL_LOG -> listOf(Manifest.permission.READ_CALL_LOG)
            PermissionKind.CONTACTS -> listOf(Manifest.permission.READ_CONTACTS)
            PermissionKind.ANSWER_CALLS -> listOf(Manifest.permission.ANSWER_PHONE_CALLS)
            // Both, so Android offers precise or approximate (asking for fine alone is ignored from Android 12).
            PermissionKind.LOCATION -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            PermissionKind.CALENDAR -> listOf(Manifest.permission.READ_CALENDAR)
            PermissionKind.NOTIFICATION_ACCESS, PermissionKind.HEALTH_CONNECT, PermissionKind.BATTERY_OPTIMIZATION -> emptyList()
        }

        /** Android's app details page for this app, with [highlight] (a preference key) marked where supported. */
        fun appDetails(ctx: Context, highlight: String? = null): Intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)).apply {
                if (highlight != null) {
                    putExtra(EXTRA_HIGHLIGHT, highlight)
                    putExtra(EXTRA_SHOW_ARGS, Bundle().apply { putString(EXTRA_HIGHLIGHT, highlight) })
                }
            }

        /** The Android page for [action] about [kind] (null for the request actions, which show a dialog instead). */
        fun settingsIntent(ctx: Context, action: PermissionAction, kind: PermissionKind? = null): Intent? = when (action) {
            PermissionAction.REQUEST, PermissionAction.HEALTH_CONNECT_REQUEST -> null
            PermissionAction.APP_DETAILS -> appDetails(ctx, if (kind == null) null else KEY_PERMISSIONS)
            PermissionAction.APP_NOTIFICATIONS ->
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            PermissionAction.NOTIFICATION_LISTENER -> AndroidPermissionChecker.notificationAccessIntent(ctx)
            // App info, App battery usage highlighted (one tap to Unrestricted); the old list made you find the app.
            PermissionAction.BATTERY_OPTIMIZATION -> appDetails(ctx, KEY_BATTERY)
            PermissionAction.HEALTH_CONNECT_SETTINGS -> HcAvailability.settingsIntent(ctx)
        }

        /**
         * Opens the Android page for [action] about [kind] from [ctx] (falling back to App info); on App info, a toast
         * says what to tap for [kind]. False when no page opened.
         */
        fun openSettings(ctx: Context, kind: PermissionKind?, action: PermissionAction): Boolean {
            for (i in listOfNotNull(settingsIntent(ctx, action, kind), appDetails(ctx))) {
                try {
                    ctx.startActivity(i)
                    if (i.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS && kind != null) {
                        hint(kind)?.let { Toast.makeText(ctx, ctx.getString(it), Toast.LENGTH_LONG).show() }
                    }
                    return true
                } catch (e: ActivityNotFoundException) {
                    SwLog.w(TAG, "no screen for ${i.action}", e)
                } catch (e: SecurityException) {
                    SwLog.w(TAG, "screen refused for ${i.action}", e)
                }
            }
            return false
        }

        /** What to tap on App info for [kind], or null when nothing is left to say. */
        @StringRes
        fun hint(kind: PermissionKind): Int? = when (kind) {
            PermissionKind.NEARBY_DEVICES -> R.string.perm_hint_nearby
            PermissionKind.CAMERA -> R.string.perm_hint_camera
            PermissionKind.PHONE, PermissionKind.CALL_LOG, PermissionKind.ANSWER_CALLS -> R.string.perm_hint_phone
            PermissionKind.CONTACTS -> R.string.perm_hint_contacts
            PermissionKind.LOCATION -> R.string.perm_hint_location
            PermissionKind.CALENDAR -> R.string.perm_hint_calendar
            PermissionKind.BATTERY_OPTIMIZATION -> R.string.perm_hint_battery
            PermissionKind.NOTIFICATIONS, PermissionKind.NOTIFICATION_ACCESS, PermissionKind.HEALTH_CONNECT -> null
        }

        /** The label for [k]. */
        @StringRes
        fun permissionLabel(k: PermissionKind): Int = when (k) {
            PermissionKind.NEARBY_DEVICES -> R.string.perm_nearby
            PermissionKind.NOTIFICATIONS -> R.string.perm_notifications
            PermissionKind.NOTIFICATION_ACCESS -> R.string.perm_notification_access
            PermissionKind.CAMERA -> R.string.perm_camera
            PermissionKind.PHONE -> R.string.perm_phone
            PermissionKind.CALL_LOG -> R.string.perm_call_log
            PermissionKind.CONTACTS -> R.string.perm_contacts
            PermissionKind.ANSWER_CALLS -> R.string.perm_answer_calls
            PermissionKind.LOCATION -> R.string.perm_location
            PermissionKind.CALENDAR -> R.string.perm_calendar
            PermissionKind.HEALTH_CONNECT -> R.string.perm_health_connect
            PermissionKind.BATTERY_OPTIMIZATION -> R.string.perm_battery
        }

        /**
         * The watch's permissions this app declares (and this Android version has), each with whether it is granted
         * now, in the order the Devices → Permissions screen lists them. Location counts when precise or approximate is.
         */
        fun readWatchPermissions(ctx: Context): List<HeldPermission> {
            val declared = declaredPermissions(ctx)
            val out = ArrayList<HeldPermission>()
            fun runtime(kind: PermissionKind) {
                val names = runtimePermissions(kind).filter { it in declared }
                if (names.isNotEmpty()) {
                    out += HeldPermission(kind, names.any { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED })
                }
            }
            runtime(PermissionKind.NEARBY_DEVICES)
            if (declaresListener(ctx)) {
                out += HeldPermission(PermissionKind.NOTIFICATION_ACCESS, ctx.packageName in NotificationManagerCompat.getEnabledListenerPackages(ctx))
            }
            runtime(PermissionKind.NOTIFICATIONS)
            runtime(PermissionKind.PHONE)
            runtime(PermissionKind.CALL_LOG)
            runtime(PermissionKind.CONTACTS)
            runtime(PermissionKind.ANSWER_CALLS)
            runtime(PermissionKind.LOCATION)
            runtime(PermissionKind.CALENDAR)
            ctx.getSystemService(PowerManager::class.java)?.let { pm ->
                out += HeldPermission(PermissionKind.BATTERY_OPTIMIZATION, pm.isIgnoringBatteryOptimizations(ctx.packageName))
            }
            return out
        }

        /** The app's own permissions (not the watch's): the Privacy center lists these. */
        suspend fun readAppPermissions(ctx: Context): List<HeldPermission> {
            val declared = declaredPermissions(ctx)
            val out = ArrayList<HeldPermission>()
            if (Manifest.permission.CAMERA in declared) {
                out += HeldPermission(
                    PermissionKind.CAMERA,
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
                )
            }
            val hc = AndroidHcOps(ctx)
            if (hc.status() == HcStatus.AVAILABLE) out += HeldPermission(PermissionKind.HEALTH_CONNECT, hc.granted().isNotEmpty())
            return out
        }

        private fun declaredPermissions(ctx: Context): Set<String> = try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
            }
            info.requestedPermissions?.toSet().orEmpty()
        } catch (e: PackageManager.NameNotFoundException) {
            SwLog.w(TAG, "own package not found", e)
            emptySet()
        }

        private fun declaresListener(ctx: Context): Boolean {
            val i = Intent("android.service.notification.NotificationListenerService").setPackage(ctx.packageName)
            return try {
                @Suppress("DEPRECATION")
                ctx.packageManager.queryIntentServices(i, 0).isNotEmpty()
            } catch (e: RuntimeException) {
                SwLog.w(TAG, "listener query failed", e)
                false
            }
        }
    }
}
