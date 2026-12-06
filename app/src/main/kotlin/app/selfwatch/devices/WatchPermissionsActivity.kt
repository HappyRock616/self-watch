/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.devices

import android.os.Bundle
import android.widget.LinearLayout
import app.selfwatch.R
import app.selfwatch.me.MeScreenActivity
import app.selfwatch.me.MeViews
import app.selfwatch.me.PermissionList

/**
 * Devices → Permissions: what the watch needs from this phone (Bluetooth, notifications, calls, location, calendar,
 * running in the background), each row its master control ([PermissionList]). Read again on every return, since the
 * user may have changed them in Android's settings.
 */
class WatchPermissionsActivity : MeScreenActivity() {

    private val permissionList = PermissionList(this) { refresh() }
    private lateinit var rows: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen(R.string.watch_perms_title)
        val card = MeViews.card(column, getString(R.string.watch_perms_card))
        MeViews.add(card.content, MeViews.caption(this, getString(R.string.watch_perms_help)), gap = false)
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        MeViews.add(card.content, rows)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        permissionList.show(rows, PermissionList.readWatchPermissions(this))
    }
}
