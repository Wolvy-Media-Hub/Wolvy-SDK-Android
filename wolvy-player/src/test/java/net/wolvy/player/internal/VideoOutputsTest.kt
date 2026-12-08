package net.wolvy.player.internal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which view shows the video, and whose screen protection counts. */
class VideoOutputsTest {
    private class View(val name: String) {
        var showing = true
        override fun toString() = name
    }

    private val outputs = VideoOutputs<View> { it.showing }
    private val inline = View("inline")
    private val fullscreen = View("fullscreen")

    @Test fun onlyTheViewShowingTheVideoCountsAsProtecting() {
        outputs.take(inline)
        assertTrue(outputs.confirm(inline))
        assertTrue(outputs.confirmed)
        outputs.take(fullscreen)                  // a fullscreen screen gets the player
        assertFalse(outputs.confirmed)            // its own window must be confirmed first
        assertFalse(outputs.confirm(inline))      // the inline view no longer counts
        assertTrue(outputs.confirm(fullscreen))
        assertTrue(outputs.confirmed)
    }

    @Test fun theSamePlayerGivenAgainTakesTheVideoBack() {
        outputs.take(inline)
        outputs.confirm(inline)
        outputs.take(fullscreen)
        outputs.confirm(fullscreen)
        // Back in the first screen, the app sets the same player again: it shows the video again
        // and confirms its window again before anything plays.
        outputs.take(inline)
        assertSame(inline, outputs.output)
        assertFalse(outputs.confirmed)
        outputs.confirm(inline)
        assertTrue(outputs.confirmed)
        // Taking it again while showing it changes nothing.
        outputs.take(inline)
        assertTrue(outputs.confirmed)
    }

    @Test fun aDestroyedFullscreenViewHandsTheVideoBackAndIsNotKept() {
        outputs.take(inline)
        outputs.confirm(inline)
        outputs.take(fullscreen)
        outputs.confirm(fullscreen)
        // The fullscreen Activity is destroyed without its view letting the player go.
        assertSame(inline, outputs.drop(fullscreen))
        assertNull(outputs.output)
        assertFalse(outputs.confirmed)
        outputs.take(inline)
        assertFalse(outputs.confirmed)            // re-confirmed for the view that takes over
        outputs.confirm(inline)
        assertTrue(outputs.confirmed)
        // The dropped view is gone: it is never handed the video again.
        assertNull(outputs.drop(inline))
        assertNull(outputs.output)
    }

    @Test fun aViewOffScreenIsNotHandedTheVideoNorKeepsIt() {
        val third = View("third")
        outputs.take(inline)
        outputs.add(third)                        // given the player, never shown it
        outputs.take(fullscreen)
        inline.showing = false
        assertSame(third, outputs.drop(fullscreen))   // the most recent view on screen
        third.showing = false
        outputs.take(inline)
        assertNull(outputs.drop(inline))          // nobody on screen: nobody takes over
    }

    @Test fun aViewTakesTheVideoByItselfOnlyWhenNoViewOnScreenShowsIt() {
        assertTrue(outputs.freeFor(inline))       // nobody shows it
        outputs.take(fullscreen)
        assertFalse(outputs.freeFor(inline))      // the fullscreen view is on screen
        assertTrue(outputs.freeFor(fullscreen))
        fullscreen.showing = false                // its window went away
        assertTrue(outputs.freeFor(inline))
    }

    @Test fun losingProtectionAndDroppingAnotherViewDoNotMoveTheVideo() {
        outputs.take(inline)
        outputs.confirm(inline)
        outputs.add(fullscreen)
        assertNull(outputs.drop(fullscreen))
        assertSame(inline, outputs.output)
        assertTrue(outputs.confirmed)
        outputs.unconfirm(fullscreen)
        assertTrue(outputs.confirmed)
        outputs.unconfirm(inline)
        assertFalse(outputs.confirmed)
    }
}
