package io.github.yamichi77.musedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadTimingTest {
    @Test fun waitsForSlowOutputAndDecaysAfterFastResponses() {
        val timing = ReadTiming()
        val initial = timing.limit(7)
        timing.record(7, 190)
        val slow = timing.limit(7)
        assertTrue(slow > initial)
        repeat(8) { timing.record(7, 12) }
        assertTrue(timing.limit(7) < initial)
        assertTrue(timing.limit(7) > 120L)
    }

    @Test fun ignoresTimingFromAnotherWindowAndBoundsOutliers() {
        val timing = ReadTiming()
        val initial = timing.limit(7)
        timing.record(7, 4_000)
        assertEquals(800L, timing.limit(7))
        assertEquals(initial, timing.limit(8))
        timing.record(8, 15)
        assertEquals(initial, timing.limit(7))
    }
}
