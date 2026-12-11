/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

import chromahub.rhythm.app.util.BluetoothMetadataRateLimiter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaLyricsDeliveryTest {
    private fun delivery(
        enabled: Boolean = true,
        pause: Boolean = true,
        interactive: Boolean = false,
        compatibility: Boolean = false,
        broadcast: Boolean = false,
    ) = mediaLyricsDelivery(enabled, pause, interactive, compatibility, broadcast)

    @Test
    fun originalTimingIsUnchangedWhenTheOptionIsOff() {
        assertTrue(delivery(pause = false).metadata)
        assertTrue(delivery(pause = false, interactive = true).metadata)
        assertTrue(delivery(interactive = true).metadata)
    }

    @Test
    fun sleepingStopsTheTimerOnlyWhenNoConsumerNeedsIt() {
        assertFalse(delivery().needsTiming)
        val statusOnly = delivery(broadcast = true)
        assertFalse(statusOnly.metadata)
        assertTrue(statusOnly.broadcast)
        assertTrue(statusOnly.needsTiming)
    }

    @Test
    fun onlyTheActiveCompatibilityOutputKeepsItsDisplayWhileAsleep() {
        assertTrue(delivery(compatibility = true).metadata)
        assertFalse(delivery(compatibility = false).metadata)
        assertTrue(delivery(compatibility = true).needsTiming)
    }

    @Test
    fun masterOffWinsAcrossEveryDisplayAndBroadcastCombination() {
        for (i in 0..15) {
            val result = delivery(false, i and 1 != 0, i and 2 != 0, i and 4 != 0, i and 8 != 0)
            assertEquals(MediaLyricsDelivery(metadata = false, broadcast = false), result)
        }
    }

    @Test
    fun aWakeCanRepublishTheCurrentLineWhileOrdinaryTicksStayCoalesced() {
        val limiter = BluetoothMetadataRateLimiter(1500L)
        assertTrue(limiter.shouldPublish("song", "now", 1000L))
        assertFalse(limiter.shouldPublish("song", "now", 1100L))
        limiter.reset()
        assertTrue(limiter.shouldPublish("song", "now", 1200L))
        assertFalse(limiter.shouldPublish("song", "next", 1300L))
    }
}
