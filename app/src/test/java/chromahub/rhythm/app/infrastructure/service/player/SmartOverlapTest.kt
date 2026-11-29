package chromahub.rhythm.app.infrastructure.service.player

import org.junit.Assert.*
import org.junit.Test

class SmartOverlapTest {
    @Test fun densePairGetsShorterOverlapThanAQuietEntrance() {
        val full = DoubleArray(100) { .2 }
        val dense = SmartOverlap.duration(full, full, 4000, 1f)
        val quiet = SmartOverlap.duration(full, DoubleArray(100) { .02 }, 4000, 1f)
        assertEquals(1400, dense)
        assertTrue(quiet in (dense+1)..4000)
    }
    @Test fun fallbackPreservesRequestedTime() {
        val silence = DoubleArray(30)
        assertEquals(3200, SmartOverlap.duration(silence, silence, 3200, 2f))
        assertEquals(0, SmartOverlap.duration(silence, silence, 0, 1f))
        assertEquals(600, SmartOverlap.duration(doubleArrayOf(.5), silence, 600, .5f))
    }
    @Test fun speedChangesWhichPartOfTheRecordingOverlaps() {
        val outro = DoubleArray(60) { .25 }
        val intro = DoubleArray(60) { if (it < 20) .01 else .25 }
        assertTrue(SmartOverlap.duration(outro, intro, 3000, .5f) > SmartOverlap.duration(outro, intro, 3000, 2f))
    }
}
