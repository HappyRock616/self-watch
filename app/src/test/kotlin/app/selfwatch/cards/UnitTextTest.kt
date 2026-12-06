/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.cards

import android.app.Application
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Units are drawn smaller than numbers in the icon tiles (morning summary). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UnitTextTest {
    private fun small(text: String): List<String> {
        val s = UnitText.smallUnits(text) as Spanned
        return s.getSpans(0, s.length, RelativeSizeSpan::class.java).map { s.subSequence(s.getSpanStart(it), s.getSpanEnd(it)).toString() }
    }

    @Test
    fun unitsShrinkNumbersStay() {
        assertEquals(listOf("h", "m"), small("7h 12m"))
        assertEquals(listOf("ms"), small("45 ms"))
        assertEquals(listOf("°"), small("+0.4°"))
        assertEquals(emptyList<String>(), small("63"))
        assertEquals(listOf("bpm"), small("62 ↑ bpm").filter { it == "bpm" })
    }
}
