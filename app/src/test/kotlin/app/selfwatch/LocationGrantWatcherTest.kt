/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch

import org.junit.Assert.assertEquals
import org.junit.Test

class LocationGrantWatcherTest {

    @Test
    fun firstScreenThenOnlyChanges() {
        var granted = false
        var kicks = 0
        val w = LocationGrantWatcher(granted = { granted }, kick = { kicks++ })

        w.onScreenResumed()
        assertEquals("first screen after start: the permission may have changed while the app was closed", 1, kicks)
        w.onScreenResumed()
        assertEquals("no change, no kick", 1, kicks)

        granted = true // allowed on Android's App info page while Self Watch was away
        w.onScreenResumed()
        assertEquals(2, kicks)
        w.onScreenResumed()
        assertEquals("same state again: no second kick", 2, kicks)

        granted = false // removed again
        w.onScreenResumed()
        assertEquals(3, kicks)
    }

    @Test
    fun grantedWhileTheAppWasClosedIsNoticedOnTheFirstScreen() {
        var kicks = 0
        val w = LocationGrantWatcher(granted = { true }, kick = { kicks++ })
        repeat(3) { w.onScreenResumed() }
        assertEquals(1, kicks)
    }
}
