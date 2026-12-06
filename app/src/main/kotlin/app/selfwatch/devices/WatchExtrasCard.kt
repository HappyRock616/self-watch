/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.devices

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.text.InputType
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.selfwatch.R
import app.selfwatch.db.SelfWatchDb
import app.selfwatch.db.SettingKeys
import app.selfwatch.db.Table
import app.selfwatch.garmin.features.WatchContact
import app.selfwatch.graph
import app.selfwatch.model.log.SwLog
import app.selfwatch.shell.Views
import app.selfwatch.watch.WatchExtrasCodec
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "On the watch" card of the Notifications screen: calendar events on the watch (asks for the calendar permission
 * when turned on), quick replies, call decline texts and the contacts the watch may use. Everything stays between
 * the phone and the watch. Create it as a fragment property (it registers activity-result launchers).
 */
class WatchExtrasCard(private val fragment: Fragment) {
    private val permissions = PermissionRequester(fragment)
    private val picker = fragment.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uri = r.data?.data
        if (r.resultCode == Activity.RESULT_OK && uri != null) addPicked(uri)
    }

    private lateinit var calendar: MaterialSwitch
    private lateinit var calendarNote: TextView
    private lateinit var repliesNote: TextView
    private lateinit var callsNote: TextView
    private lateinit var contactsBox: LinearLayout
    private lateinit var contactsNote: TextView
    private var updating = false

    private val ctx: Context get() = fragment.requireContext()
    private val db: SelfWatchDb get() = ctx.graph.db

    /** Adds the card to [column] and keeps it up to date while the screen is started. */
    fun build(column: LinearLayout) {
        val c = ctx
        val card = Views.card(column, c.getString(R.string.watch_extras_title))
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        card.addView(box)

        calendar = DevicesUi.switch(box, c.getString(R.string.watch_extras_calendar))
        calendarNote = DevicesUi.note(box, null)
        calendar.setOnCheckedChangeListener { _, on -> if (!updating) setCalendar(on) }

        repliesNote = DevicesUi.note(box, null)
        DevicesUi.button(box, c.getString(R.string.watch_extras_replies_edit), outlined = true) {
            editList(R.string.watch_extras_replies_title, SettingKeys.WATCH_REPLIES_MESSAGES)
        }
        callsNote = DevicesUi.note(box, null)
        DevicesUi.button(box, c.getString(R.string.watch_extras_calls_edit), outlined = true) {
            editList(R.string.watch_extras_calls_title, SettingKeys.WATCH_REPLIES_CALLS)
        }

        contactsNote = DevicesUi.note(box, null)
        contactsBox = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        box.addView(contactsBox, Views.matchWrap(c))
        DevicesUi.button(box, c.getString(R.string.watch_extras_contacts_add), outlined = true) { pickContact() }

        val owner = fragment.viewLifecycleOwner
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                db.changes.observe(setOf(Table.SETTING)).conflate().collect { render() }
            }
        }
    }

    private suspend fun render() {
        val s = db.settings
        val calendarOn = s.getBool(SettingKeys.WATCH_CALENDAR)
        val granted = calendarGranted()
        val replies = WatchExtrasCodec.replies(s.get(SettingKeys.WATCH_REPLIES_MESSAGES))
        val calls = WatchExtrasCodec.replies(s.get(SettingKeys.WATCH_REPLIES_CALLS))
        val contacts = WatchExtrasCodec.contacts(s.get(SettingKeys.WATCH_CONTACTS))
        if (!fragment.isAdded) return
        val c = ctx
        updating = true
        calendar.isChecked = calendarOn && granted
        updating = false
        calendarNote.text = c.getString(if (calendarOn && !granted) R.string.watch_extras_calendar_needs_permission else R.string.watch_extras_calendar_note)
        repliesNote.text = c.resources.getQuantityString(R.plurals.watch_extras_replies_count, replies.size, replies.size)
        callsNote.text = c.resources.getQuantityString(R.plurals.watch_extras_calls_count, calls.size, calls.size)
        contactsNote.text = if (contacts.isEmpty()) c.getString(R.string.watch_extras_contacts_none) else c.getString(R.string.watch_extras_contacts_note)
        contactsBox.removeAllViews()
        for (person in contacts) {
            DevicesUi.button(contactsBox, c.getString(R.string.watch_extras_contact_row, person.name, person.number)) { askRemove(person) }
        }
    }

    private fun calendarGranted(): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun setCalendar(on: Boolean) {
        val c = ctx
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            if (!on) {
                db.settings.setBool(SettingKeys.WATCH_CALENDAR, false)
                return@launch
            }
            if (!calendarGranted()) {
                if (!DevicesUi.askReason(c, R.string.watch_extras_calendar_reason)) {
                    render()
                    return@launch
                }
                val ok = permissions.request(listOf(Manifest.permission.READ_CALENDAR))[Manifest.permission.READ_CALENDAR] == true
                if (!ok) {
                    DevicesUi.toast(c, c.getString(R.string.devices_permission_refused), long = true)
                    render()
                    return@launch
                }
            }
            db.settings.setBool(SettingKeys.WATCH_CALENDAR, true)
        }
    }

    /** Edits the list stored under [key], one entry per line. */
    private fun editList(@StringRes title: Int, key: String) {
        val c = ctx
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val current = WatchExtrasCodec.replies(db.settings.get(key))
            val layout = TextInputLayout(c).apply { helperText = c.getString(R.string.watch_extras_list_help, WatchExtrasCodec.MAX_ENTRIES) }
            val input = TextInputEditText(layout.context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                minLines = 4
                setText(current.joinToString("\n"))
            }
            layout.addView(input)
            val pad = Views.dp(c, 20)
            val wrap = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, Views.dp(c, 8), pad, 0)
                addView(layout, Views.matchWrap(c))
            }
            MaterialAlertDialogBuilder(c)
                .setTitle(title)
                .setView(wrap)
                .setPositiveButton(R.string.devices_save) { _, _ ->
                    val text = WatchExtrasCodec.repliesText(input.text?.toString().orEmpty().lines())
                    fragment.viewLifecycleOwner.lifecycleScope.launch { db.settings.set(key, text) }
                }
                .setNegativeButton(R.string.devices_cancel, null)
                .show()
        }
    }

    private fun pickContact() {
        val ok = try {
            picker.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI))
            true
        } catch (e: android.content.ActivityNotFoundException) {
            SwLog.w(TAG, "no contact picker", e)
            false
        }
        if (!ok) DevicesUi.toast(ctx, ctx.getString(R.string.watch_extras_contacts_no_picker), long = true)
    }

    /** Reads the picked phone row (the picker grants access to that one row; no contacts permission needed). */
    private fun addPicked(uri: Uri) {
        val c = ctx
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val picked = withContext(Dispatchers.IO) {
                try {
                    c.contentResolver.query(
                        uri,
                        arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                        null,
                        null,
                        null,
                    )?.use { cur -> if (cur.moveToFirst()) WatchContact(cur.getString(0).orEmpty(), cur.getString(1).orEmpty()) else null }
                } catch (e: RuntimeException) {
                    SwLog.w(TAG, "picked contact unreadable", e)
                    null
                }
            }
            if (picked == null || picked.number.isBlank()) {
                DevicesUi.toast(c, c.getString(R.string.watch_extras_contacts_unreadable))
                return@launch
            }
            val list = WatchExtrasCodec.contacts(db.settings.get(SettingKeys.WATCH_CONTACTS))
            if (list.size >= MAX_CONTACTS) {
                DevicesUi.toast(c, c.getString(R.string.watch_extras_contacts_full, MAX_CONTACTS), long = true)
                return@launch
            }
            val name = picked.name.ifBlank { picked.number }
            db.settings.set(SettingKeys.WATCH_CONTACTS, WatchExtrasCodec.contactsText(list + WatchContact(name, picked.number)))
        }
    }

    private fun askRemove(person: WatchContact) {
        val c = ctx
        DevicesUi.confirm(c, c.getString(R.string.watch_extras_contact_remove_title, person.name), null, R.string.watch_extras_contact_remove) {
            fragment.viewLifecycleOwner.lifecycleScope.launch {
                val list = WatchExtrasCodec.contacts(db.settings.get(SettingKeys.WATCH_CONTACTS)).filterNot { it.number == person.number }
                db.settings.set(SettingKeys.WATCH_CONTACTS, WatchExtrasCodec.contactsText(list))
            }
        }
    }

    private companion object {
        const val TAG = "WatchExtrasCard"

        /** Contacts kept for the watch. */
        const val MAX_CONTACTS = 50
    }
}
