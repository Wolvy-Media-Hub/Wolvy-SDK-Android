package net.wolvy.player.internal

import net.wolvy.player.WolvyError
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One POST to Wolvy that answers JSON. Used by the playback source, app protection and the offline report. */
internal object WolvyHttp {
    class Answer(val status: Int, val json: JSONObject)

    /** Posts [form] with [headers]; any HTTP status with a JSON body is an [Answer]. */
    @Throws(WolvyError::class)
    fun postForm(url: String, headers: Map<String, String>, form: Map<String, String>): Answer =
        postBytes(url, headers, "application/x-www-form-urlencoded", formBody(form))

    /** The bytes of an `application/x-www-form-urlencoded` body, in [form]'s order. */
    fun formBody(form: Map<String, String>): ByteArray =
        form.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }.toByteArray(Charsets.UTF_8)

    /**
     * Posts exactly [body] (a signed request sends the bytes it signed); any HTTP status with a
     * JSON body is an [Answer]. The body is read up to [Limits.JSON_BYTES] and may nest
     * [Limits.JSON_DEPTH] deep: a larger or deeper one is `bad_answer`.
     */
    @Throws(WolvyError::class)
    fun postBytes(url: String, headers: Map<String, String>, contentType: String, body: ByteArray): Answer {
        for ((k, v) in headers) {
            if (!headerSafe(k) || !headerSafe(v)) {
                throw WolvyError(WolvyError.Code.FAILED, "A request header is not valid.", "invalid_header")
            }
        }
        val conn = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw WolvyError(WolvyError.Code.NETWORK_ERROR, "Could not reach Wolvy.", "network", e)
        }
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", contentType)
            conn.setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(body) }
            val status = conn.responseCode
            val text = try {
                (if (status < 400) conn.inputStream else conn.errorStream)?.use { Limits.readText(it, Limits.JSON_BYTES) } ?: ""
            } catch (e: AnswerTooLarge) {
                throw if (status >= 500) notJson(status, null) else badAnswer("Wolvy's answer is too large.")
            }
            return Answer(status, parse(text, status))
        } catch (e: WolvyError) {
            throw e
        } catch (e: IOException) {
            throw WolvyError(WolvyError.Code.NETWORK_ERROR, "Could not reach Wolvy.", "network", e)
        } catch (e: RuntimeException) {
            throw WolvyError(WolvyError.Code.FAILED, "The request could not be sent.", "request_failed", ScrubbedCause(Scrub.summary(e)))
        } finally {
            conn.disconnect()
        }
    }

    /** [text] as a JSON object; nested too deep is `bad_answer`, not a stack overflow. */
    private fun parse(text: String, status: Int): JSONObject {
        if (!Limits.jsonDepthOk(text)) throw if (status >= 500) notJson(status, null) else badAnswer("Wolvy's answer is not valid.")
        return try {
            JSONObject(text)
        } catch (e: StackOverflowError) {
            // Nested deeper than the stack in a form the depth check does not read: still one failed request.
            throw if (status >= 500) notJson(status, null) else badAnswer("Wolvy's answer is not valid.")
        } catch (e: Exception) {
            throw notJson(status, e)
        }
    }

    private fun notJson(status: Int, cause: Throwable?) = WolvyError(
        if (status >= 500) WolvyError.Code.NETWORK_ERROR else WolvyError.Code.FAILED,
        "Wolvy answered HTTP $status without JSON.", "http_$status", cause,
    )

    private fun badAnswer(message: String) = WolvyError(WolvyError.Code.FAILED, message, "bad_answer")

    /**
     * Whether [s] can go in a request header as it is: printable ASCII (and tab) only, so no value
     * from an answer can add a line (CR, LF) or a header of its own.
     */
    fun headerSafe(s: String): Boolean = s.all { it == '\t' || it in ' '..'~' }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
