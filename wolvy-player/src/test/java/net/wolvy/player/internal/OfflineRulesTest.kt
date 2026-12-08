package net.wolvy.player.internal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline downloads: renditions, renewal, the signed report (against the server's PHP) and token claims. */
class OfflineRulesTest {

    @Test fun tiersMatchThePackager() {
        assertEquals("SD", OfflineRules.tier(144))
        assertEquals("SD", OfflineRules.tier(480))
        assertEquals("HD", OfflineRules.tier(481))
        assertEquals("HD", OfflineRules.tier(1080))
        assertEquals("UHD", OfflineRules.tier(1081))
        assertEquals("UHD", OfflineRules.tier(4320))
        assertNull(OfflineRules.tier(0))
        assertNull(OfflineRules.tier(4321))
    }

    @Test fun softwareDrmIsCappedAt480() {
        assertEquals(720, OfflineRules.heightCap(720, softwareDrm = false))
        assertEquals(480, OfflineRules.heightCap(720, softwareDrm = true))
        assertEquals(360, OfflineRules.heightCap(360, softwareDrm = true))
        assertEquals(2160, OfflineRules.heightCap(2160, softwareDrm = false))
    }

    @Test fun picksTheTallestAtOrUnderTheCap() {
        val ladder = listOf(
            OfflineRules.Rendition(0, 1080, 5_000_000),
            OfflineRules.Rendition(1, 720, 2_500_000),
            OfflineRules.Rendition(2, 720, 3_000_000),
            OfflineRules.Rendition(3, 480, 1_200_000),
            OfflineRules.Rendition(4, 360, 800_000),
        )
        assertEquals(2, OfflineRules.pick(ladder, 720)?.index)
        assertEquals(3, OfflineRules.pick(ladder, 480)?.index)
        assertEquals(0, OfflineRules.pick(ladder, 2160)?.index)
        assertEquals(4, OfflineRules.pick(ladder, 400)?.index)
        assertNull(OfflineRules.pick(ladder, 240))
        assertNull(OfflineRules.pick(emptyList(), 720))
    }

    @Test fun renewsOnlyPastHalfItsLife() {
        val week = 7 * 86400L
        assertFalse(OfflineRules.renewDue(licensedAt = 1000, seconds = week, now = 1000 + week / 2 - 1))
        assertTrue(OfflineRules.renewDue(licensedAt = 1000, seconds = week, now = 1000 + week / 2))
        assertTrue(OfflineRules.renewDue(licensedAt = 1000, seconds = week, now = 1000 + week * 3))
        assertFalse(OfflineRules.renewDue(licensedAt = 1000, seconds = 0, now = 999_999))
    }

    // Vectors from Wolvy-Backend offline_downloads.php: wolvy_offline_report_key(str_repeat("k", 32),
    // 12, 33, "vidAbc", "student-7"), wolvy_offline_sync_message and hash_hmac('sha256').
    private val reportKey = "eb711934de8e1e829a6557222019b07c5a53f4738aab7b607d664ed991a865ca"
    private val plays = listOf(
        OfflinePlay("3f1c2a9e-0000-4000-8000-000000000001", 1765180800, 95, 120, open = false),
        OfflinePlay("3f1c2a9e-0000-4000-8000-000000000002", 1765184400, 30, 31, open = false),
    )

    @Test fun reportMessageAndSignatureMatchTheServer() {
        val m = OfflineRules.syncMessage(12, false, plays)
        assertEquals(
            "12|0|3f1c2a9e-0000-4000-8000-000000000001,1765180800,95,120;3f1c2a9e-0000-4000-8000-000000000002,1765184400,30,31",
            m,
        )
        assertEquals("6f50154297703d758c9a48d72aef54ee8b0a6cf8a19318947cb678931a59fced", OfflineRules.signature(reportKey, m))
    }

    @Test fun aDeletionWithNoPlaysMatchesTheServer() {
        val m = OfflineRules.syncMessage(12, true, emptyList())
        assertEquals("12|1|", m)
        assertEquals("fa89fcc6c1a1b0a1510f0edd78e7d648ce61d906bcd4e86c24a7424041591f7a", OfflineRules.signature(reportKey, m))
    }

    // ---- token claims: read, never verified ----

    private fun viewerToken(payload: JSONObject) = AppSigning.b64url(payload.toString().toByteArray()) + ".c2ln"
    private fun jwt(payload: JSONObject) =
        AppSigning.b64url("""{"alg":"HS256","typ":"JWT"}""".toByteArray()) + "." +
            AppSigning.b64url(payload.toString().toByteArray()) + ".c2ln"

    @Test fun downloadClaim() {
        assertTrue(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", true))))
        assertTrue(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 3))))
        assertTrue(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 30.0))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", false))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 0))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("viewer", "s7"))))
        assertFalse(TokenClaims.allowsDownload("not a token"))
        assertFalse(TokenClaims.allowsDownload(""))
    }

    @Test fun expiryOfBothTokenShapes() {
        assertEquals(1765190000L, TokenClaims.expiresAt(viewerToken(JSONObject().put("exp", 1765190000))))
        assertEquals(1765190000L, TokenClaims.expiresAt(jwt(JSONObject().put("exp", 1765190000))))
        assertNull(TokenClaims.expiresAt(viewerToken(JSONObject().put("dl", true))))
    }

    @Test fun softwareDrmClaimOfTheLicenceToken() {
        assertTrue(TokenClaims.allowsSoftwareDrm(jwt(JSONObject().put("off", 1).put("of3", true))))
        assertTrue(TokenClaims.allowsSoftwareDrm(jwt(JSONObject().put("of3", 1))))
        assertFalse(TokenClaims.allowsSoftwareDrm(jwt(JSONObject().put("of3", false))))
        assertFalse(TokenClaims.allowsSoftwareDrm(jwt(JSONObject().put("off", 1))))
        assertFalse(TokenClaims.allowsSoftwareDrm("a.b"))
    }

    // ---- the kept record ----

    @Test fun recordSurvivesARoundTrip() {
        val r = OfflineRecord(
            videoId = "vidAbc", accountId = 33, viewerToken = "vt", downloadId = 12, reportKey = reportKey,
            seconds = 604800, licensedAt = 1765180000, expiresAt = 1765784800, tier = "HD", height = 720,
            manifestUri = "https://25001.wolvy-cdn.net/33/vidAbc/dash/manifest.mpd",
            streamKeys = listOf(intArrayOf(0, 0, 2), intArrayOf(0, 1, 0)),
            keySetId = byteArrayOf(1, 2, 3, -4),
            drm = listOf(OfflineRecord.SchemeRecord("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed", "video/mp4", byteArrayOf(9, 8, 7))),
            cdnToken = "cdn", cdnExp = 1765266400, sessionId = "abc",
            meta = JSONObject().put("title", "Lesson 1").put("viewer_id", "student-7"),
            status = OfflineRecord.STATUS_ACTIVE, reason = null,
            plays = plays.toMutableList(), captionLanguages = mutableListOf("en", "ar"), createdAt = 1765180000,
        )
        val back = OfflineRecord.decode(OfflineRecord.encode(listOf(r))).single()
        assertEquals("vidAbc", back.videoId)
        assertEquals(33L, back.accountId)
        assertEquals(12L, back.downloadId)
        assertEquals(reportKey, back.reportKey)
        assertEquals(1765784800L, back.expiresAt)
        assertEquals("HD", back.tier)
        assertEquals(listOf(listOf(0, 0, 2), listOf(0, 1, 0)), back.streamKeys.map { it.toList() })
        assertEquals(listOf<Byte>(1, 2, 3, -4), back.keySetId?.toList())
        assertEquals(listOf<Byte>(9, 8, 7), back.drm.single().data.toList())
        assertEquals("video/mp4", back.drm.single().mimeType)
        assertEquals(1765266400L, back.cdnExp)
        assertEquals("Lesson 1", back.meta.optString("title"))
        assertEquals(2, back.plays.size)
        assertEquals(95, back.plays[0].seconds)
        assertFalse(back.plays[0].open)
        assertEquals(listOf("en", "ar"), back.captionLanguages)
        assertTrue(back.active)
    }

    @Test fun aBrokenStoreReadsAsEmpty() {
        assertTrue(OfflineRecord.decode("not json").isEmpty())
        assertTrue(OfflineRecord.decode("""{"version":1,"downloads":[{"video_id":"x"}]}""").isEmpty())
        assertNotNull(OfflinePlay.fromJson(JSONObject().put("id", "p")))
        assertNull(OfflinePlay.fromJson(JSONObject()))
    }
}
