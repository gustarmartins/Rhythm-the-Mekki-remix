/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.presentation.viewmodel

import chromahub.rhythm.app.shared.data.model.ScanPhase
import chromahub.rhythm.app.shared.data.model.ScanProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanNotificationCadenceTest {
    @Test
    fun denseProgressStillPostsTheFirstAndLastItemAcrossAllStages() {
        val cadence = ScanNotificationCadence()
        for (phase in listOf(ScanPhase.Songs, ScanPhase.Incremental, ScanPhase.SavingDb)) {
            val posts = (0..99).filter {
                cadence.shouldPost(ScanProgress(it, 99, phase), it * 100L)
            }
            assertEquals(listOf(0, 20, 40, 60, 80, 99), posts)
        }
    }

    @Test
    fun terminalEventsAreImmediateAndEtaAloneNeverReposts() {
        val cadence = ScanNotificationCadence()
        assertFalse(cadence.shouldPost(ScanProgress(0, 0, ScanPhase.Idle), 10L))
        val first = ScanProgress(5, 100, ScanPhase.Songs)
        assertTrue(cadence.shouldPost(first, 15L))
        assertFalse(cadence.shouldPost(first.copy(estimatedTimeMs = 1100), 5000L))
        assertTrue(cadence.shouldPost(first.copy(current = 6), 5001L))
        for (stage in listOf(ScanPhase.Error, ScanPhase.PermissionDenied, ScanPhase.Complete)) {
            assertTrue(cadence.shouldPost(ScanProgress(0, 0, stage), 5002L))
        }
        assertTrue(ScanNotificationCadence().shouldPost(first, 5003L))
    }
}
