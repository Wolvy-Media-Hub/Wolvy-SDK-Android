package net.wolvy.player.internal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline downloads: renditions, renewal, the signed report (against Wolvy's server) and token claims. */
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

    @Test fun aLicenceCountTheDrmModuleLeavesOutIsUnknownNotZero() {
        val unset = androidx.media3.common.C.TIME_UNSET
        assertEquals(50L, OfflineRules.secondsLeft(50, 100, unset))
        assertEquals(100L, OfflineRules.secondsLeft(unset, 100, unset))   // one count only: that one
        assertEquals(30L, OfflineRules.secondsLeft(30, unset, unset))
        assertNull(OfflineRules.secondsLeft(unset, unset, unset))         // neither: the clock decides
        assertNull(OfflineRules.secondsLeft(null, null, unset))
        assertEquals(0L, OfflineRules.secondsLeft(0, 100, unset))         // ended
        assertEquals(0L, OfflineRules.secondsLeft(-5, 100, unset))
    }

    // Vectors from Wolvy's server: the report key for (32 × "k", download 12, account 33, "vidAbc",
    // "student-7"), the sync message and its HMAC-SHA256.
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
        // Wolvy's rule: true, or a whole number of days from 1 to 30. Anything else is no right.
        assertTrue(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 1))))
        assertTrue(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 30))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 31))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 45))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 7.5))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", -3))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", 1L shl 40))))
        assertFalse(TokenClaims.allowsDownload(viewerToken(JSONObject().put("dl", "7"))))
        assertFalse(TokenClaims.allowsDownload("eyJkbCI6MS4wZTN9.c2ln"))          // {"dl":1.0e3}
        assertTrue(TokenClaims.allowsDownload("eyJkbCI6Ny4wfQ.c2ln"))             // {"dl":7.0}, a whole number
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

    @Test fun aFailedDownloadsDeletionIsKeptUntilItIsReported() {
        // Wolvy opened the download but the phone never got its media (the licence failed): the
        // deleted record has no manifest, and must survive a restart so its report frees the
        // viewer's device.
        val failed = OfflineRecord(
            "vidAbc", 33, "vt", 12, reportKey, 0, 0, 0, "HD", 0, "", emptyList(), null, emptyList(), null, null, null,
            JSONObject(), OfflineRecord.STATUS_DELETED, "failed", mutableListOf(), mutableListOf(), 1765180000,
        )
        val back = OfflineRecord.decode(OfflineRecord.encode(listOf(failed))).single()
        assertEquals(12L, back.downloadId)
        assertEquals(OfflineRecord.STATUS_DELETED, back.status)
        assertEquals("", back.manifestUri)
        // An active record still needs its manifest.
        val active = JSONObject(OfflineRecord.encode(listOf(record()))).getJSONArray("downloads").getJSONObject(0).put("manifest_uri", "")
        assertTrue(OfflineRecord.decode(JSONObject().put("version", 1).put("downloads", org.json.JSONArray().put(active)).toString()).isEmpty())
    }

    // ---- a download plays for its own viewer only ----

    @Test fun viewerClaimAsTheServerReadsIt() {
        assertEquals("student-7", TokenClaims.viewerId(viewerToken(JSONObject().put("vid", "student-7"))))
        assertEquals("33", TokenClaims.viewerId(viewerToken(JSONObject().put("vid", 33))))
        assertNull(TokenClaims.viewerId(viewerToken(JSONObject().put("vid", ""))))
        assertNull(TokenClaims.viewerId(viewerToken(JSONObject().put("viewer", "s7"))))
        assertNull(TokenClaims.viewerId("not a token"))
    }

    @Test fun onlyTheSameViewerPlaysTheLocalCopy() {
        val mine = viewerToken(JSONObject().put("vid", "Student-7").put("dl", true))
        val theirs = viewerToken(JSONObject().put("vid", "student-8").put("dl", true))
        assertTrue(OfflineRules.sameViewer(mine, "student-7"))   // ASCII case does not matter, as on the server
        assertFalse(OfflineRules.sameViewer(theirs, "student-7"))
        assertFalse(OfflineRules.sameViewer(mine, null))
        assertFalse(OfflineRules.sameViewer(mine, ""))
        assertFalse(OfflineRules.sameViewer("opaque-token", "student-7"))
        assertTrue(OfflineRules.sameViewer(viewerToken(JSONObject().put("vid", 33)), "33"))
        val r = OfflineRecord.decode(OfflineRecord.encode(listOf(record()))).single()
        assertEquals("student-7", r.viewerId)
    }

    private fun record() = OfflineRecord(
        videoId = "vidAbc", accountId = 33, viewerToken = "vt", downloadId = 12, reportKey = reportKey,
        seconds = 1, licensedAt = 1, expiresAt = 2, tier = "HD", height = 720, manifestUri = "https://1.wolvy-cdn.net/m.mpd",
        streamKeys = emptyList(), keySetId = null, drm = emptyList(), cdnToken = null, cdnExp = null, sessionId = null,
        meta = JSONObject().put("viewer_id", "student-7"), status = OfflineRecord.STATUS_ACTIVE, reason = null,
        plays = mutableListOf(), captionLanguages = mutableListOf(), createdAt = 1,
    )

    // ---- token providers ----

    @Test fun clearingTokenProvidersForgetsThemAll() {
        val providers = TokenProviders()
        val global = net.wolvy.player.ViewerTokenProvider { "g" }
        val perVideo = net.wolvy.player.ViewerTokenProvider { "v" }
        val given = net.wolvy.player.ViewerTokenProvider { "x" }
        val video = net.wolvy.player.WolvyVideo("vidAbc", 33, "vt")
        providers.global = global
        providers.put("vidAbc", perVideo)
        assertEquals("v", providers.pick("vidAbc")?.fetchViewerToken(video))          // the video's own wins
        assertEquals("x", providers.pick("vidAbc", given)?.fetchViewerToken(video))
        assertEquals("g", providers.pick("other")?.fetchViewerToken(video))
        providers.clear()
        assertNull(providers.pick("vidAbc"))
        assertNull(providers.pick("other"))
        assertNull(providers.global)
        assertEquals("x", providers.pick("vidAbc", given)?.fetchViewerToken(video))
    }

    @Test fun aProviderPickedBeforeAClearIsNeverAsked() {
        val providers = TokenProviders()
        val video = net.wolvy.player.WolvyVideo("vidAbc", 33, "vt")
        var asked = 0
        providers.global = net.wolvy.player.ViewerTokenProvider { asked++; "g" }
        val picked = providers.pick("vidAbc")!!   // a renewal is under way with it
        providers.clear()                         // the code that gave it went away
        assertNull(picked.fetchViewerToken(video))
        // The video's own provider, given before the clear, is not asked either.
        val given = net.wolvy.player.ViewerTokenProvider { asked++; "x" }
        val pickedGiven = providers.pick("vidAbc", given)!!
        providers.clear()
        assertNull(pickedGiven.fetchViewerToken(video))
        assertEquals(0, asked)
    }

    @Test fun aPickedProviderIsLookedUpAgainBeforeEachCall() {
        val providers = TokenProviders()
        val video = net.wolvy.player.WolvyVideo("vidAbc", 33, "vt")
        providers.put("vidAbc", net.wolvy.player.ViewerTokenProvider { "old" })
        val picked = providers.pick("vidAbc")!!
        providers.put("vidAbc", net.wolvy.player.ViewerTokenProvider { "new" })
        assertEquals("new", picked.fetchViewerToken(video))
        providers.remove("vidAbc")                // remove(videoId): its provider is forgotten
        assertNull(picked.fetchViewerToken(video))
        providers.global = net.wolvy.player.ViewerTokenProvider { "g" }
        assertEquals("g", picked.fetchViewerToken(video))
    }

    // ---- a renewal racing remove() or a revocation ----

    @Test fun aRenewedLicenceIsNeverWrittenIntoARemovedOrRevokedDownload() {
        val store = OfflineStore(kotlin.io.path.createTempDirectory("wolvy-store").toFile())
        val r = record()
        store.put(r)
        assertTrue(store.updateIfActive(r) { it.keySetId = byteArrayOf(1) })
        assertEquals(1, r.keySetId?.single()?.toInt())
        // remove() while the licence was being fetched.
        store.markDeleted("vidAbc")
        assertFalse(store.updateIfActive(r) { it.keySetId = byteArrayOf(2) })
        assertNull(r.keySetId)
        // Revoked (the report said so) while the licence was being fetched.
        val revoked = record()
        store.put(revoked)
        store.update(revoked) { it.status = OfflineRecord.STATUS_REVOKED; it.keySetId = null }
        assertFalse(store.updateIfActive(revoked) { it.keySetId = byteArrayOf(3) })
        assertNull(revoked.keySetId)
        // Replaced by a new download of the video: the old record is not written either.
        val old = record()
        store.put(old)
        val replacement = record()
        store.put(replacement)
        assertFalse(store.updateIfActive(old) { it.keySetId = byteArrayOf(4) })
        assertTrue(store.updateIfActive(replacement) { it.keySetId = byteArrayOf(5) })
    }

    // ---- request headers ----

    @Test fun headerValuesWithLineBreaksAreRefused() {
        assertTrue(WolvyHttp.headerSafe("4.1794000000.abc_-.0123"))
        assertFalse(WolvyHttp.headerSafe("a\r\nX-Injected: 1"))
        assertFalse(WolvyHttp.headerSafe("a\nb"))
        assertFalse(WolvyHttp.headerSafe("caf\u00e9"))
        val e = org.junit.Assert.assertThrows(net.wolvy.player.WolvyError::class.java) {
            WolvyHttp.postForm("http://127.0.0.1:9/api/x", mapOf("X-Wolvy-App-Key-Id" to "k\r\nX-Injected: 1"), emptyMap())
        }
        assertEquals("invalid_header", e.reason)
    }
}
