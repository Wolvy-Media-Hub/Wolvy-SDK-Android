package net.wolvy.player.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** What the SDK reads from the network is bounded, and hostile answers fail a request, not the app. */
class LimitsTest {
    @Test fun bodiesAreReadUpToTheLimit() {
        assertEquals("abc", Limits.readText(ByteArrayInputStream("abc".toByteArray()), 3))
        assertThrows(AnswerTooLarge::class.java) { Limits.readText(ByteArrayInputStream(ByteArray(4)), 3) }
        // UTF-8 characters split across reads come out whole.
        val text = "é→".repeat(20_000)
        assertEquals(text, Limits.readText(ByteArrayInputStream(text.toByteArray()), Limits.JSON_BYTES))
    }

    @Test fun nestingIsCountedOutsideStringsOnly() {
        assertTrue(Limits.jsonDepthOk("""{"a":[1,{"b":2}]}""", 3))
        assertFalse(Limits.jsonDepthOk("""{"a":[1,{"b":[2]}]}""", 3))
        assertTrue(Limits.jsonDepthOk("""{"a":"[[[[{{{{\"[[[["}""", 1))
        assertTrue(Limits.jsonDepthOk("""{"a":"\\"}""", 1))          // an escaped backslash, then the string ends
        assertFalse(Limits.jsonDepthOk("""{"a":"\\",
            "b":[[1]]}""", 2))
        assertTrue(Limits.jsonDepthOk("[".repeat(Limits.JSON_DEPTH) + "]".repeat(Limits.JSON_DEPTH)))
        assertFalse(Limits.jsonDepthOk("[".repeat(Limits.JSON_DEPTH + 1)))
    }

    @Test fun onlyErrorsAThreadCanGoOnAfterAreCaught() {
        assertTrue(Limits.survivable(IllegalStateException()))
        assertTrue(Limits.survivable(StackOverflowError()))
        assertTrue(Limits.survivable(OutOfMemoryError()))
        assertFalse(Limits.survivable(LinkageError()))
        assertFalse(Limits.survivable(InternalError()))
    }
}
