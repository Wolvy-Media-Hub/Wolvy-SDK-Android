package net.wolvy.player.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The seconds of a downloaded video's play count from when that play started. */
class OfflinePlayCounterTest {

    /** Plays from [from] to [to] seconds, ticking every 250 ms; answers the last save. */
    private fun play(c: OfflinePlayCounter, from: Double, to: Double, clock: LongArray, ids: MutableList<String>): OfflinePlayCounter.Save? {
        var last: OfflinePlayCounter.Save? = null
        var t = from
        while (t <= to) {
            clock[0] += 250
            c.tick(t, 600.0, playing = true, nowMs = clock[0]) { "play-${ids.size + 1}".also { ids += it } }?.let { last = it }
            t += 0.25
        }
        return last
    }

    @Test fun aReplayAfterTheEndCountsOnlyItsOwnSeconds() {
        val c = OfflinePlayCounter()
        val clock = longArrayOf(1_000_000)
        val ids = mutableListOf<String>()
        play(c, 0.0, 599.75, clock, ids)
        val first = c.close(600.0)!!
        assertEquals("play-1", first.playId)
        assertEquals(600, first.seconds)
        assertEquals(true, first.ended)
        // Played again from the start for 20 s: a new play of 20 s, not 620 or 600.
        play(c, 0.0, 19.75, clock, ids)
        val second = c.close(20.0)!!
        assertEquals("play-2", second.playId)
        assertEquals(20, second.seconds)
        assertEquals(20, second.position)
        assertNull(c.close(20.0))              // nothing open any more
    }

    @Test fun aPlayOpensOnlyWhenPlaybackStartsAndIsSavedEvery15Seconds() {
        val c = OfflinePlayCounter()
        var opened = 0
        assertNull(c.tick(0.0, 600.0, playing = false, nowMs = 0) { opened++; "p" })
        assertEquals(0, opened)
        assertNotNull(c.tick(0.0, 600.0, playing = true, nowMs = 1000) { opened++; "p" })   // saved at once
        assertNull(c.tick(0.25, 600.0, playing = true, nowMs = 1250) { opened++; "q" })
        assertNull(c.tick(14.0, 600.0, playing = true, nowMs = 15_999) { opened++; "q" })
        val save = c.tick(14.25, 600.0, playing = true, nowMs = 16_000) { opened++; "q" }!!
        assertEquals("p", save.playId)
        assertEquals(false, save.ended)
        assertEquals(1, opened)
    }
}
