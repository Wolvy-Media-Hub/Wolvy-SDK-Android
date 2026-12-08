package net.wolvy.player.internal

import android.net.TrafficStats
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpDataSource.HttpDataSourceException
import androidx.media3.datasource.HttpUtil
import net.wolvy.player.PlaybackData
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * HTTP for media requests (manifests and segments, streamed or downloaded) that sends the CDN
 * headers (token, expiry, session) to Wolvy's CDN and nowhere else, redirects included.
 *
 * Media3's DefaultHttpDataSource lets HttpURLConnection follow redirects (or follows them in its
 * own loop) with the same request headers on every hop, so a redirect from the CDN to another
 * host would take the CDN token along. Here redirects are followed one hop at a time, and a hop
 * gets the CDN headers only when it is on the CDN ([PlaybackData.isCdnHost]: https, a host under
 * `.wolvy-cdn.net`). Everything else is as DefaultHttpDataSource does it with its defaults: the
 * timeouts, ranges, gzip, response codes and errors, and no redirect to another protocol.
 */
@OptIn(UnstableApi::class)
internal class CdnHttpDataSource(
    private val userAgent: String,
    private val cdnHeaders: (URL) -> Map<String, String>?,
    private val isCdn: (URL) -> Boolean = ::onCdn,
) : BaseDataSource(/* isNetwork = */ true), HttpDataSource {

    /** Makes [CdnHttpDataSource]s. [cdnHeaders] gives the CDN headers of a request to the CDN, by its address. */
    class Factory(
        private val userAgent: String,
        private val cdnHeaders: (URL) -> Map<String, String>?,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = CdnHttpDataSource(userAgent, cdnHeaders)
    }

    companion object {
        /** As Media3's DefaultHttpDataSource. */
        private const val MAX_REDIRECTS = 20
        private const val ERROR_BODY_BYTES = 64 * 1024
        private val REDIRECTS = setOf(300, 301, 302, 303, 307, 308)

        fun onCdn(url: URL): Boolean = PlaybackData.isCdnHost(url.protocol, url.host)

        /** One of the CDN headers (`X-CDN-…`), which only the CDN gets. */
        fun isCdnHeader(name: String): Boolean = name.startsWith("X-CDN-", ignoreCase = true)

        /**
         * Sends a request to [first] and follows redirects one hop at a time: at most 20, never to
         * another protocol, and a POST only after 300 to 303 (as a GET). Every hop gets [headers]
         * (any CDN header in them left out); a hop on the CDN ([isCdn]) also gets what
         * [cdnHeaders] gives for its address. Returns the connection of the last answer.
         */
        @Throws(IOException::class)
        fun connect(
            first: URL,
            method: String,
            body: ByteArray?,
            headers: Map<String, String>,
            cdnHeaders: (URL) -> Map<String, String>?,
            isCdn: (URL) -> Boolean,
            open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        ): HttpURLConnection {
            val plain = headers.filterKeys { !isCdnHeader(it) }
            var url = first
            var verb = method
            var payload = body
            var hops = 0
            while (true) {
                val c = open(url)
                val code: Int
                val location: String?
                try {
                    c.connectTimeout = DefaultHttpDataSource.DEFAULT_CONNECT_TIMEOUT_MILLIS
                    c.readTimeout = DefaultHttpDataSource.DEFAULT_READ_TIMEOUT_MILLIS
                    c.instanceFollowRedirects = false
                    plain.forEach { (k, v) -> c.setRequestProperty(k, v) }
                    if (isCdn(url)) cdnHeaders(url)?.forEach { (k, v) -> c.setRequestProperty(k, v) }
                    c.requestMethod = verb
                    val out = payload
                    if (out != null) {
                        c.doOutput = true
                        c.setFixedLengthStreamingMode(out.size)
                        c.connect()
                        c.outputStream.use { it.write(out) }
                    } else {
                        c.connect()
                    }
                    code = c.responseCode
                    location = c.getHeaderField("Location")
                } catch (e: IOException) {
                    c.disconnect()
                    throw e
                }
                val follow = code in REDIRECTS && location != null && (verb != "POST" || code in 300..303)
                if (!follow) return c
                val next = try { URL(url, location) } catch (e: MalformedURLException) { return c }
                if (!next.protocol.equals(url.protocol, ignoreCase = true)) return c
                c.disconnect()
                if (++hops > MAX_REDIRECTS) throw NoRouteToHostException("Too many redirects: $hops")
                if (verb == "POST") {
                    verb = "GET"
                    payload = null
                }
                url = next
            }
        }

        private fun readAtMost(input: InputStream, limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (out.size() < limit) {
                val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }

    private val requestProperties = HttpDataSource.RequestProperties()
    private var dataSpec: DataSpec? = null
    private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var transferStarted = false
    private var responseCode = 0
    private var bytesToRead = 0L
    private var bytesRead = 0L

    override fun getUri(): Uri? = connection?.let { Uri.parse(it.url.toString()) } ?: dataSpec?.uri

    override fun getResponseCode(): Int = if (connection == null || responseCode <= 0) -1 else responseCode

    override fun getResponseHeaders(): Map<String, List<String>> =
        connection?.headerFields?.filterKeys { it != null } ?: emptyMap()

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        bytesRead = 0
        bytesToRead = 0
        transferInitializing(dataSpec)
        TrafficStats.setThreadStatsTag(Thread.currentThread().id.toInt())
        val c: HttpURLConnection
        val message: String?
        try {
            c = connect(URL(dataSpec.uri.toString()), dataSpec.httpMethodString, dataSpec.httpBody, requestHeaders(dataSpec), cdnHeaders, isCdn)
            connection = c
            responseCode = c.responseCode
            message = c.responseMessage
        } catch (e: IOException) {
            closeConnectionQuietly()
            throw HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSourceException.TYPE_OPEN)
        }

        if (responseCode !in 200..299) {
            val headers = c.headerFields
            if (responseCode == 416 && dataSpec.position == HttpUtil.getDocumentSize(c.getHeaderField("Content-Range"))) {
                transferStarted = true
                transferStarted(dataSpec)
                return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else 0
            }
            val errorBody = try { c.errorStream?.use { readAtMost(it, ERROR_BODY_BYTES) } ?: ByteArray(0) } catch (e: IOException) { ByteArray(0) }
            closeConnectionQuietly()
            val cause = if (responseCode == 416) DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) else null
            throw HttpDataSource.InvalidResponseCodeException(responseCode, message, cause, headers, dataSpec, errorBody)
        }

        // A server that ignored the range answers 200 from the start: skip to the position.
        val skip = if (responseCode == 200 && dataSpec.position != 0L) dataSpec.position else 0L
        val compressed = "gzip".equals(c.getHeaderField("Content-Encoding"), ignoreCase = true)
        bytesToRead = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            compressed -> C.LENGTH_UNSET.toLong()
            else -> HttpUtil.getContentLength(c.getHeaderField("Content-Length"), c.getHeaderField("Content-Range"))
                .let { if (it != C.LENGTH_UNSET.toLong()) it - skip else C.LENGTH_UNSET.toLong() }
        }
        try {
            input = c.inputStream.let { if (compressed) GZIPInputStream(it) else it }
        } catch (e: IOException) {
            closeConnectionQuietly()
            throw HttpDataSourceException(e, dataSpec, PlaybackException.ERROR_CODE_IO_UNSPECIFIED, HttpDataSourceException.TYPE_OPEN)
        }
        transferStarted = true
        transferStarted(dataSpec)
        try {
            skipFully(skip, dataSpec)
        } catch (e: IOException) {
            closeConnectionQuietly()
            if (e is HttpDataSourceException) throw e
            throw HttpDataSourceException(e, dataSpec, PlaybackException.ERROR_CODE_IO_UNSPECIFIED, HttpDataSourceException.TYPE_OPEN)
        }
        return bytesToRead
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        try {
            readInternal(buffer, offset, length)
        } catch (e: IOException) {
            throw HttpDataSourceException.createForIOException(e, checkNotNull(dataSpec), HttpDataSourceException.TYPE_READ)
        }

    override fun close() {
        try {
            input?.let { stream ->
                try {
                    stream.close()
                } catch (e: IOException) {
                    throw HttpDataSourceException(e, checkNotNull(dataSpec), PlaybackException.ERROR_CODE_IO_UNSPECIFIED, HttpDataSourceException.TYPE_CLOSE)
                }
            }
        } finally {
            input = null
            closeConnectionQuietly()
            if (transferStarted) {
                transferStarted = false
                transferEnded()
            }
            connection = null
            dataSpec = null
            TrafficStats.clearThreadStatsTag()
        }
    }

    /** The request's headers, as DefaultHttpDataSource sends them (the CDN headers are added per hop). */
    private fun requestHeaders(spec: DataSpec): Map<String, String> = LinkedHashMap<String, String>().apply {
        putAll(requestProperties.snapshot)
        putAll(spec.httpRequestHeaders)
        HttpUtil.buildRangeRequestHeader(spec.position, spec.length)?.let { put("Range", it) }
        put("User-Agent", userAgent)
        put("Accept-Encoding", if (spec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)) "gzip" else "identity")
    }

    private fun readInternal(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        var len = length
        if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            val remaining = bytesToRead - bytesRead
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            len = minOf(len.toLong(), remaining).toInt()
        }
        val n = checkNotNull(input).read(buffer, offset, len)
        if (n == -1) return C.RESULT_END_OF_INPUT
        bytesRead += n
        bytesTransferred(n)
        return n
    }

    private fun skipFully(count: Long, spec: DataSpec) {
        if (count == 0L) return
        var left = count
        val buffer = ByteArray(4096)
        while (left > 0) {
            val n = checkNotNull(input).read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (Thread.currentThread().isInterrupted) {
                throw HttpDataSourceException(InterruptedIOException(), spec, PlaybackException.ERROR_CODE_IO_UNSPECIFIED, HttpDataSourceException.TYPE_OPEN)
            }
            if (n == -1) {
                throw HttpDataSourceException(spec, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, HttpDataSourceException.TYPE_OPEN)
            }
            left -= n
            bytesTransferred(n)
        }
    }

    /** Disconnects; the connection stays known (its address and code) until [close], as in Media3. */
    private fun closeConnectionQuietly() {
        try {
            connection?.disconnect()
        } catch (_: Exception) {
        }
    }
}
