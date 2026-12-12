/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.presentation.viewmodel

import chromahub.rhythm.app.shared.data.model.ScanPhase
import chromahub.rhythm.app.shared.data.model.ScanProgress

/** Applies to the system notification only. The scan UI still receives every progress update. */
internal class ScanNotificationCadence {
    private var last: ScanProgress? = null
    private var lastAtMs = 0L

    fun shouldPost(update: ScanProgress, elapsedMs: Long): Boolean {
        if (update.stage == ScanPhase.Idle) return false
        val previous = last
        if (previous?.stage == update.stage) {
            if (previous.current == update.current && previous.total == update.total) return false
            val finished = update.total > 0 && update.current == update.total
            val inProgress = update.stage == ScanPhase.Songs ||
                update.stage == ScanPhase.Incremental || update.stage == ScanPhase.SavingDb
            if (inProgress && !finished && elapsedMs - lastAtMs < 2_000L) return false
        }
        last = update
        lastAtMs = elapsedMs
        return true
    }
}
