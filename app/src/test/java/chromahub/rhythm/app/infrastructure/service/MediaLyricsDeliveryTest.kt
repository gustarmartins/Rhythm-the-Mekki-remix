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
        val asleepOff = delivery(pause = false)
        assertTrue(asleepOff.metadata)
        assertTrue(asleepOff.notification)
        assertFalse(asleepOff.suppressPhoneNotificationLyrics)

        val awakeOff = delivery(pause = false, interactive = true)
        assertTrue(awakeOff.metadata)
        assertTrue(awakeOff.notification)
        assertFalse(awakeOff.suppressPhoneNotificationLyrics)

        val awakeOn = delivery(interactive = true)
        assertTrue(awakeOn.metadata)
        assertTrue(awakeOn.notification)
        assertFalse(awakeOn.suppressPhoneNotificationLyrics)
    }

    @Test
    fun sleepingStopsTheTimerOnlyWhenNoConsumerNeedsIt() {
        val asleep = delivery()
        assertFalse(asleep.needsTiming)
        assertFalse(asleep.notification)
        assertFalse(asleep.suppressPhoneNotificationLyrics)

        val statusOnly = delivery(broadcast = true)
        assertFalse(statusOnly.metadata)
        assertFalse(statusOnly.notification)
        assertFalse(statusOnly.suppressPhoneNotificationLyrics)
        assertTrue(statusOnly.broadcast)
        assertTrue(statusOnly.needsTiming)
    }

    @Test
    fun onlyTheActiveCompatibilityOutputKeepsItsDisplayWhileAsleep() {
        val compatAsleep = delivery(compatibility = true)
        assertTrue(compatAsleep.metadata)
        assertFalse(compatAsleep.notification)
        assertTrue(compatAsleep.suppressPhoneNotificationLyrics)
        assertTrue(compatAsleep.needsTiming)

        val compatAwake = delivery(interactive = true, compatibility = true)
        assertTrue(compatAwake.metadata)
        assertTrue(compatAwake.notification)
        assertFalse(compatAwake.suppressPhoneNotificationLyrics)

        val standardAsleep = delivery(compatibility = false)
        assertFalse(standardAsleep.metadata)
        assertFalse(standardAsleep.notification)
        assertFalse(standardAsleep.suppressPhoneNotificationLyrics)
    }

    @Test
    fun masterOffWinsAcrossEveryDisplayAndBroadcastCombination() {
        for (i in 0..15) {
            val result = delivery(false, i and 1 != 0, i and 2 != 0, i and 4 != 0, i and 8 != 0)
            assertEquals(MediaLyricsDelivery(metadata = false, broadcast = false, notification = false), result)
            assertFalse(result.suppressPhoneNotificationLyrics)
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
