/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.content.ContextCompat
import app.selfwatch.model.log.SwLog
import app.selfwatch.service.SyncCommands

/**
 * Tells the watch service when the location permission may have changed while Self Watch was away, for
 * example granted on Android's App info page. The service (its own process) adds or drops its location
 * foreground type only when told, and Android allows adding that type only while Self Watch is on screen, so
 * the nudge is sent as a Self Watch screen comes to the front: on the first screen after the app starts
 * (the permission may have changed while it was closed) and whenever the permission changed since.
 *
 * [granted] reads the permission now; [kick] asks the service to check its types ([SyncCommands.ACTION_REFRESH_TYPES]).
 */
class LocationGrantWatcher(
    private val granted: () -> Boolean,
    private val kick: () -> Unit,
) {
    private var last: Boolean? = null

    /** A Self Watch screen came to the front: kicks the service on the first one and when the permission changed since. */
    fun onScreenResumed() {
        val now = granted()
        if (now == last) return
        last = now
        SwLog.i(TAG, "location permission ${if (now) "allowed" else "not allowed"}; service checks its types")
        kick()
    }

    /** Constants and wiring. */
    companion object {
        private const val TAG = "LocationGrant"

        /** Watches [app]'s activities in the main process. */
        fun install(app: Application) {
            val ctx: Context = app.applicationContext
            val watcher = LocationGrantWatcher(
                granted = {
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                },
                kick = { SyncCommands.refreshForegroundTypes(ctx) },
            )
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) = watcher.onScreenResumed()
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            })
        }
    }
}
