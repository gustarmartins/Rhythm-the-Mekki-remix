/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.screens.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsNavigationStateTest {
    @Test
    fun staleSettingsStateKeys_preservesActiveStackAndPinnedRoots() {
        val tracked = setOf("main_settings", "placeholder", "playback", "replay_gain", "crossfade")
        val pinned = setOf("main_settings", "placeholder")

        // Staying inside playback -> replay_gain keeps playback, replay_gain, and roots.
        assertEquals(
            setOf("crossfade"),
            staleSettingsStateKeys(
                trackedKeys = tracked,
                activeStack = listOf("playback", "replay_gain"),
                pinnedKeys = pinned
            )
        )

        // Popping replay_gain back to playback marks replay_gain and crossfade stale,
        // while keeping playback and main_settings intact.
        assertEquals(
            setOf("replay_gain", "crossfade"),
            staleSettingsStateKeys(
                trackedKeys = tracked,
                activeStack = listOf("playback"),
                pinnedKeys = pinned
            )
        )

        // Popping all the way back to root keeps main_settings and placeholder pinned.
        assertEquals(
            setOf("playback", "replay_gain", "crossfade"),
            staleSettingsStateKeys(
                trackedKeys = tracked,
                activeStack = emptyList(),
                pinnedKeys = pinned
            )
        )
    }
}
