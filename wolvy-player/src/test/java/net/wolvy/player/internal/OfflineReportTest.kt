package net.wolvy.player.internal

import net.wolvy.player.WolvyError
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The offline report: what goes in it, how it is cut into requests, and how it is sent. */
class OfflineReportTest {

    private val reportKey = "eb711934de8e1e829a6557222019b07c5a53f4738aab7b607d664ed991a865ca"

    private fun play(n: Int, startedAt: Long = 1_765_180_800L + n) =
        OfflinePlay("3f1c2a9e-0000-4000-8000-${"%012d".format(n)}", startedAt, 600 + n % 1000, 900 + n % 1000, open = false)

    private fun record(
        downloadId: Long,
        accountId: Long = 33,
        plays: List<OfflinePlay> = emptyList(),
        status: String = OfflineRecord.STATUS_ACTIVE,
    ) = OfflineRecord(
        videoId = "vid$downloadId", accountId = accountId, viewerToken = "vt", downloadId = downloadId, reportKey = reportKey,
        seconds = 1, licensedAt = 1, expiresAt = 2, tier = "HD", height = 720, manifestUri = "https://1.wolvy-cdn.net/m.mpd",
        streamKeys = emptyList(), keySetId = null, drm = emptyList(), cdnToken = null, cdnExp = null, sessionId = null,
        meta = JSONObject(), status = status, reason = null,
        plays = plays.toMutableList(), captionLanguages = mutableListOf(), createdAt = 1,
    )

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    // ---- cut into requests Wolvy takes ----

    @Test fun aLargeReportIsCutUnderTheSizeLimit() {
        // 50 downloads with 200 ended plays each: about a megabyte in one request, which Wolvy
        // would refuse for good. Cut by size, every request is under the limit.
        var n = 0
        val records = (1L..50L).map { id -> record(id, plays = List(200) { play(n++) }) }
        val requests = OfflineReport.requests(33, records, clockOffset = 0)
        assertTrue("cut into several requests", requests.size > 1)
        for (r in requests) {
            assertTrue("${bytes(r.body)} bytes", bytes(r.body) <= OfflineReport.MAX_BODY_BYTES)
            assertTrue(r.sent.size <= OfflineRules.SYNC_MAX_DOWNLOADS)
            val json = JSONObject(r.body)
            assertEquals(33L, json.getLong("user_id"))
            assertEquals(r.sent.size, json.getJSONArray("downloads").length())
        }
        // Every download once, in order, with all its plays.
        assertEquals((1L..50L).toList(), requests.flatMap { r -> r.sent.map { it.first.downloadId } })
        assertTrue(requests.flatMap { it.sent }.all { it.second.size == 200 })
    }

    @Test fun aSmallerLimitCutsSooner() {
        val records = (1L..10L).map { id -> record(id, plays = List(20) { play(it) }) }
        val one = OfflineReport.requests(33, records, 0).single()
        val limit = bytes(one.body) / 3
        val requests = OfflineReport.requests(33, records, 0, maxBytes = limit)
        assertTrue(requests.size >= 3)
        requests.forEach { assertTrue(bytes(it.body) <= limit) }
        assertEquals(10, requests.sumOf { it.sent.size })
    }

    @Test fun manyDownloadsAreCutByCount() {
        val requests = OfflineReport.requests(33, (1L..120L).map { record(it) }, 0)
        assertEquals(listOf(50, 50, 20), requests.map { it.sent.size })
    }

    @Test fun onlyEndedPlaysWithSecondsAreSent() {
        val open = OfflinePlay("open", 1_765_180_800L, 30, 30, open = true)
        val empty = OfflinePlay("empty", 1_765_180_800L, 0, 0, open = false)
        val r = record(1, plays = listOf(play(1), open, empty, play(2)))
        assertEquals(listOf(play(1).id, play(2).id), OfflineReport.playsToSend(r).map { it.id })
        val many = record(2, plays = List(250) { play(it) })
        assertEquals(OfflineRules.SYNC_MAX_PLAYS, OfflineReport.playsToSend(many).size)
        // A revoked download is reported only while it has ended plays.
        val revoked = record(3, status = OfflineRecord.STATUS_REVOKED)
        val revokedWithPlays = record(4, plays = listOf(play(3)), status = OfflineRecord.STATUS_REVOKED)
        assertEquals(listOf(1L, 2L, 4L), OfflineReport.due(listOf(r, many, revoked, revokedWithPlays)).map { it.downloadId })
    }

    // ---- on Wolvy's clock ----

    @Test fun playsAreSentOnWolvysClockAndSignedAsSent() {
        // The phone's clock is two days behind: Wolvy would skip plays that seem to start before
        // the download. Sent with the app key's offset, they start where Wolvy expects them.
        val offset = 2 * 86400L
        val p = play(1, startedAt = 1_765_000_000L)
        val r = record(12, plays = listOf(p))
        val entry = OfflineReport.entry(r, listOf(p), offset)
        val sent = entry.getJSONArray("plays").getJSONObject(0)
        assertEquals(1_765_000_000L + offset, sent.getLong("started_at"))
        assertEquals(p.seconds, sent.getInt("seconds"))
        val message = "12|0|${p.id},${1_765_000_000L + offset},${p.seconds},${p.position}"
        assertEquals(OfflineRules.signature(reportKey, message), entry.getString("sig"))
        // The kept play is unchanged: it is settled by its id.
        assertEquals(1_765_000_000L, p.startedAt)
        // A deletion with no plays.
        val deleted = OfflineReport.entry(record(12, status = OfflineRecord.STATUS_DELETED), emptyList(), offset)
        assertEquals(true, deleted.getBoolean("deleted"))
        assertEquals("fa89fcc6c1a1b0a1510f0edd78e7d648ce61d906bcd4e86c24a7424041591f7a", deleted.getString("sig"))
    }

    // ---- sending ----

    private fun ok(count: Int) = WolvyHttp.Answer(200, JSONObject().put("status", "success")
        .put("downloads", JSONArray().apply { repeat(count) { put(JSONObject().put("result", "ok").put("state", "active")) } }))

    @Test fun aFailedAccountDoesNotStopTheOthers() {
        val records = listOf(
            record(1, accountId = 33), record(2, accountId = 34), record(3, accountId = 35),
        )
        val posted = mutableListOf<Long>()
        val settled = mutableListOf<Long>()
        OfflineReport.send(
            records,
            clockOffset = { a -> if (a == 35L) null else 0L },          // not proven for 35
            post = { a, _ ->
                posted += a
                if (a == 33L) throw WolvyError(WolvyError.Code.PLAYBACK_ERROR, "no", "attestation_required")
                ok(1)
            },
            settle = { r, _, result -> if (result != null) settled += r.downloadId },
            log = {},
        )
        assertEquals(listOf(33L, 34L), posted)
        assertEquals(listOf(2L), settled)
    }

    @Test fun aRefusedRequestEndsOnlyItsAccountsReport() {
        // Account 33 has three requests' worth of downloads; its first is refused.
        val records = (1L..120L).map { record(it, accountId = 33) } + record(500, accountId = 34)
        val posted = mutableListOf<Long>()
        val settled = mutableListOf<Long>()
        OfflineReport.send(
            records,
            clockOffset = { 0L },
            post = { a, body ->
                posted += a
                if (a == 33L) WolvyHttp.Answer(429, JSONObject().put("status", "error").put("code", "rate_limited"))
                else ok(JSONObject(body).getJSONArray("downloads").length())
            },
            settle = { r, _, _ -> settled += r.downloadId },
            log = {},
        )
        assertEquals(listOf(33L, 34L), posted)   // 33's other two requests wait for the next report
        assertEquals(listOf(500L), settled)
    }

    @Test fun eachDownloadGetsItsOwnResult() {
        val records = listOf(record(1, plays = listOf(play(1))), record(2))
        val got = mutableMapOf<Long, String?>()
        OfflineReport.send(
            records,
            clockOffset = { 0L },
            post = { _, _ ->
                WolvyHttp.Answer(200, JSONObject().put("status", "success").put("downloads", JSONArray()
                    .put(JSONObject().put("result", "ok"))
                    .put(JSONObject().put("result", "not_found"))))
            },
            settle = { r, plays, result -> got[r.downloadId] = result?.optString("result") + "/" + plays.size },
            log = {},
        )
        assertEquals(mapOf(1L to "ok/1", 2L to "not_found/0"), got)
    }
}
