/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.relay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import app.selfwatch.model.log.SwLog

/**
 * Which apps' notifications reach the watch. Like Gadgetbridge's per-app send state (always / never / default) with a
 * default action, but Self Watch's default is "don't send", except for communication apps (texts, chat, email and the
 * phone app), as Garmin Connect's smart notifications start with calls and texts. Calls themselves go through the call
 * relay (`calls.enabled`, on by default).
 *
 * - [denied] (`notify.apps_denied`): the user turned the app off. Never sent.
 * - [allowed] (`notify.apps_allowed`): the user turned the app on. Always sent.
 * - Otherwise: sent only when the app is a communication app ([communication]).
 *
 * Ref: Gadgetbridge 160beab41 externalevents/notifications/apps/NotificationAppRules.kt (NotificationAppSendState
 * ALWAYS / NEVER / DEFAULT, then the default action), NotificationAppRepository.kt (PREF_DEFAULT_ACTION)
 */
public object NotificationApps {
    /** Messaging, chat and email apps that are on by default (besides the phone's own SMS, dialer and email apps). */
    public val KNOWN_COMMUNICATION: Set<String> = setOf(
        // Texts and chat
        "com.google.android.apps.messaging", // Google Messages
        "com.samsung.android.messaging",
        "org.thoughtcrime.securesms", // Signal
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "com.facebook.orca", // Messenger
        "com.discord",
        "com.Slack",
        "com.microsoft.teams",
        "com.google.android.apps.dynamite", // Google Chat
        // Email
        "com.google.android.gm", // Gmail
        "com.microsoft.office.outlook",
        "ch.protonmail.android",
        "me.proton.android.mail",
        "com.samsung.android.email.provider",
        "com.fsck.k9", // K-9 Mail
        "net.thunderbird.android",
        "eu.faircode.email", // FairEmail
        // Phone app (missed calls, voicemail)
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.dialer",
    )

    /** True when notifications from [pkg] go to the watch. */
    public fun sends(pkg: String, allowed: Collection<String>, denied: Collection<String>, communication: Set<String>): Boolean = when {
        pkg in denied -> false
        pkg in allowed -> true
        else -> pkg in communication
    }

    /** [allowed] and [denied] after the user turns [pkg] [on] or off (an explicit choice either way). */
    public fun choose(pkg: String, on: Boolean, allowed: Collection<String>, denied: Collection<String>): Pair<List<String>, List<String>> {
        val a = allowed.toMutableSet()
        val d = denied.toMutableSet()
        if (on) {
            a.add(pkg)
            d.remove(pkg)
        } else {
            d.add(pkg)
            a.remove(pkg)
        }
        return a.sorted() to d.sorted()
    }

    /**
     * The communication apps on this phone: [KNOWN_COMMUNICATION] plus the default SMS app, the default phone app and
     * every app that handles `mailto:` (email apps), resolved now so a phone's own apps count too.
     */
    public fun communication(ctx: Context): Set<String> {
        val app = ctx.applicationContext ?: ctx
        val out = HashSet(KNOWN_COMMUNICATION)
        runCatching { Telephony.Sms.getDefaultSmsPackage(app) }.getOrNull()?.let { out.add(it) }
        runCatching { ContextCompat.getSystemService(app, TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()?.let { out.add(it) }
        try {
            val mail = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
            app.packageManager.queryIntentActivities(mail, 0).mapNotNullTo(out) { it.activityInfo?.packageName }
        } catch (e: RuntimeException) {
            SwLog.w(TAG, "could not list email apps", e)
        }
        return out
    }

    private const val TAG = "NotificationApps"
}
