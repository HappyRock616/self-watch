/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.me

import android.os.Bundle
import app.selfwatch.AppInfo
import app.selfwatch.R

/**
 * About (C20): version, the slogan, licences (AGPL app, Apache-2.0 client kit, ODbL food data with
 * the Open Food Facts attribution), thanks to the reference projects and open-source notices for every
 * library in the app. Export logs lives in Data and backups.
 */
class AboutActivity : MeScreenActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen(R.string.me_about)

        val head = MeViews.card(column, getString(R.string.app_name))
        MeViews.add(head.content, MeViews.body(this, getString(R.string.about_version, AppInfo.versionName(this), AppInfo.versionCode(this))), gap = false)
        MeViews.add(head.content, MeViews.caption(this, getString(R.string.about_slogan)))

        // The privacy promise (what is happening right now is in the Privacy center).
        val promise = MeViews.card(column, getString(R.string.privacy_promise_title))
        promise.tag = "about_privacy"
        for (line in resources.getStringArray(R.array.privacy_promises)) MeViews.add(promise.content, MeViews.body(this, "• $line"))

        val lic = MeViews.card(column, getString(R.string.about_licences))
        for (text in listOf(R.string.about_licence_app, R.string.about_licence_kit, R.string.about_licence_food, R.string.about_licence_icons)) {
            MeViews.add(lic.content, MeViews.body(this, getString(text)))
        }

        val thanks = MeViews.card(column, getString(R.string.about_thanks))
        MeViews.add(thanks.content, MeViews.body(this, getString(R.string.about_thanks_text)), gap = false)

        val notices = MeViews.card(column, getString(R.string.about_notices))
        MeViews.add(notices.content, MeViews.caption(this, getString(R.string.about_notices_help)), gap = false)
        for (line in resources.getStringArray(R.array.about_libraries)) {
            val (name, licence) = line.split('|', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            MeViews.row(notices.content, name, licence)
        }
        // Logs moved to Data and backups (Export logs, Include logs with backups).
    }
}
