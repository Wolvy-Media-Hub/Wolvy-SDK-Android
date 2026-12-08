package net.wolvy.player.internal

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Limits on what the SDK reads from the network, and which errors a background task survives. An
 * answer that is far too large, or nested far too deep, must fail that one request, never end the
 * app's process.
 */
internal object Limits {
    /** The largest JSON answer read from Wolvy (1 MiB). */
    const val JSON_BYTES: Int = 1 shl 20

    /** The largest caption file read (4 MiB). */
    const val CAPTION_BYTES: Int = 4 shl 20

    /** The deepest nesting of objects and arrays a JSON answer may have. */
    const val JSON_DEPTH: Int = 64

    /** Reads [input] as UTF-8, at most [limit] bytes: a longer body throws [AnswerTooLarge]. */
    @Throws(IOException::class)
    fun readText(input: InputStream, limit: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw AnswerTooLarge(limit)
            out.write(buffer, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * Whether [json]'s objects and arrays nest at most [max] deep (brackets inside strings do not
     * count). The JSON parser is recursive: a deeper document could overflow the thread's stack.
     */
    fun jsonDepthOk(json: String, max: Int = JSON_DEPTH): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in json) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> if (++depth > max) return false
                '}', ']' -> depth--
            }
        }
        return true
    }

    /**
     * Whether a background task may catch [t] and report it as a failure: any [Exception], and the
     * errors a hostile answer can cause while it is read or parsed (a stack overflow from deep
     * nesting, running out of memory on a huge value), after which the thread can go on.
     */
    fun survivable(t: Throwable): Boolean = t is Exception || t is StackOverflowError || t is OutOfMemoryError
}

/** A body longer than the SDK reads. */
internal class AnswerTooLarge(limit: Int) : IOException("answer larger than $limit bytes")
