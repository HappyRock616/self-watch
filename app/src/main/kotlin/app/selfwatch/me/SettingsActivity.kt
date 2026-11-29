/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.me

import android.os.Bundle
import androidx.activity.viewModels
import app.selfwatch.R
import app.selfwatch.debug.DebugTools
import app.selfwatch.graph
import app.selfwatch.ui.SwTheme
import app.selfwatch.ui.components.ThemeSwatch

/**
 * Preferences (C20): the user's own choices, not tied to a watch: food tracking, units, light/dark and color
 * theme. Watch connection (always connected or sync only, and how often) and the debug Bluetooth capture live
 * in Devices > Watch settings, so nothing is set in two places.
 */
class SettingsActivity : MeScreenActivity() {

    private val vm: SettingsViewModel by viewModels { SettingsViewModel.factory(graph, DebugTools.ENABLED) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen(R.string.me_preferences)

        val food = MeViews.card(column, getString(R.string.settings_food))
        val foodSwitch = SwitchRow(this, getString(R.string.settings_food_tracking), getString(R.string.settings_food_tracking_help))
        foodSwitch.onChange = { vm.setFoodEnabled(it) }
        MeViews.add(food.content, foodSwitch, gap = false)

        val units = MeViews.card(column, getString(R.string.settings_units))
        val unitsRow = MeViews.row(units.content, getString(R.string.settings_units)) {
            MeViews.choose(this, getString(R.string.settings_units), SettingsViewModel.UNITS.map { unitsLabel(it) }, SettingsViewModel.UNITS.indexOf(vm.state.value.units)) {
                vm.setUnits(SettingsViewModel.UNITS[it])
            }
        }

        val look = MeViews.card(column, getString(R.string.me_appearance))
        val theme = MeViews.row(look.content, getString(R.string.settings_theme)) {
            val modes = SwTheme.NightMode.entries
            MeViews.choose(this, getString(R.string.settings_theme), modes.map { getString(MeFragment.nightLabel(it)) }, modes.indexOf(vm.state.value.appearance.night)) {
                vm.setTheme(modes[it])
            }
        }
        val colorRow = MeViews.row(look.content, getString(R.string.settings_color_theme)) {
            val themes = SwTheme.Theme.entries
            val labels = themes.map { ThemeSwatch.label(this, it, getString(MeFragment.themeLabel(it))) }
            MeViews.choose(this, getString(R.string.settings_color_theme), labels, themes.indexOf(vm.state.value.appearance.theme)) {
                vm.setColorTheme(themes[it])
            }
        }

        collect(vm.state) { s ->
            foodSwitch.checked = s.foodEnabled
            unitsRow.trailing = unitsLabel(s.units)
            theme.trailing = getString(MeFragment.nightLabel(s.appearance.night))
            colorRow.trailing = getString(MeFragment.themeLabel(s.appearance.theme))
        }
    }

    private fun unitsLabel(value: String): String = getString(
        when (value) {
            SettingsViewModel.UNITS_METRIC -> R.string.settings_units_metric
            SettingsViewModel.UNITS_IMPERIAL -> R.string.settings_units_imperial
            else -> R.string.settings_units_phone
        },
    )
}
