package net.wolvy.player

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A download answer of app_render_video, as Wolvy-Video-APIs sends it, and the local copy's data. */
class OfflineAnswerTest {
    private fun answer() = JSONObject()
        .put("status", "success").put("platform", "sdk").put("session_id", "0123456789abcdef0123456789abcdef")
        .put("token", "h.p.s").put("expires_in", 300).put("server_id", "25001").put("duration", "631.2")
        .put("poster", "https://25001.wolvy-cdn.net/33/vidAbc/poster.jpg")
        .put("captions", JSONArray().put(JSONObject().put("language_code", "en").put("label", "English")))
        .put("chapters", JSONArray()).put("moments", JSONArray())
        .put("cdn_token", "cdnTok").put("cdn_exp", 1765266400)
        .put("player_color", "#5B2EFF").put("viewer_id", "student-7")
        .put("watermark", JSONObject().put("enabled", true).put("mode", "moving").put("position", "bottom-right").put("opacity", 40))
        .put("app_only_l3", false).put("attested", true)
        .put("purpose", "download").put("title", "Lesson 1")
        .put("offline", JSONObject().put("download_id", 12).put("seconds", 604800).put("expires_at", 1765784800)
            .put("tier", "HD").put("report_key", "eb71").put("devices", JSONObject().put("limit", 2).put("used", 1)))

    @Test fun readsTheGrant() {
        val d = PlaybackData.fromJson(answer())
        val g = d.offline
        assertNotNull(g)
        assertEquals(12L, g!!.downloadId)
        assertEquals(604800L, g.seconds)
        assertEquals("HD", g.tier)
        assertEquals("eb71", g.reportKey)
        assertEquals(2, g.devicesLimit)
        assertEquals(1, g.devicesUsed)
    }

    @Test fun keptMetadataHasNoTokens() {
        val meta = PlaybackData.fromJson(answer()).meta!!
        assertEquals("Lesson 1", meta.optString("title"))
        assertEquals("student-7", meta.optString("viewer_id"))
        for (secret in listOf("token", "cdn_token", "cdn_exp", "session_id", "offline")) assertFalse(secret, meta.has(secret))
    }

    @Test fun theLocalCopyPlaysWithTheKeptLook() {
        val local = PlaybackData.local(PlaybackData.fromJson(answer()).meta!!)
        assertEquals("25001", local.serverId)
        assertNull(local.sessionId)
        assertTrue(local.cdnHeaders.isEmpty())
        assertEquals("student-7", local.viewerId)
        assertTrue(local.watermark.enabled)
        assertEquals(631.2, local.duration!!, 0.001)
        assertEquals(listOf("en"), local.captions.map { it.language })
        assertTrue(local.attested)
        assertNull(local.offline)
    }

    @Test fun streamingAnswersHaveNoGrant() {
        val a = answer().apply { remove("offline"); remove("purpose") }
        val d = PlaybackData.fromJson(a)
        assertNull(d.offline)
        assertNull(d.meta)
    }

    @Test fun aGrantWithoutItsKeyIsRefused() {
        val a = answer()
        a.getJSONObject("offline").remove("report_key")
        val e = assertThrows(WolvyError::class.java) { PlaybackData.fromJson(a) }
        assertEquals("bad_answer", e.reason)
    }
}
