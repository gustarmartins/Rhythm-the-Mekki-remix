/* SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later */

package chromahub.rhythm.app.util

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtmosLeadInTest {
    /** A silent 3072-byte frame carries about 500 bytes of data; the rest is padding. */
    private fun frame(dataBytes: Int) = ByteArray(3_072).also { Random(7).nextBytes(it, 0, dataBytes) }

    @Test
    fun paddingIsSilentAndSoundIsNot() {
        assertTrue(AtmosLeadIn.isSilentFrame(frame(500)))
        assertFalse(AtmosLeadIn.isSilentFrame(frame(1_800)))
        assertFalse(AtmosLeadIn.isSilentFrame(frame(3_072)))
        assertFalse(AtmosLeadIn.isSilentFrame(ByteArray(0)))
    }

    @Test
    fun onlyLateStartsMoveLyrics() {
        // Latest start measured on a release that is in step with its stereo version.
        assertEquals(0L, AtmosLeadIn.shiftForSoundStart(420L))
        assertEquals(0L, AtmosLeadIn.shiftForSoundStart(null))
        // August (Taylor Swift): the real difference is 959 ms.
        assertEquals(959.0, AtmosLeadIn.shiftForSoundStart(992L).toDouble(), 100.0)
    }
}
