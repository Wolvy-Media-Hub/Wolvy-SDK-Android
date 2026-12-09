package net.wolvy.player

import net.wolvy.player.WolvyDownloads.Ended
import net.wolvy.player.WolvyDownloads.Renewal
import org.junit.Assert.assertEquals
import org.junit.Test

/** Decisions of WolvyDownloads that need no phone. */
class DownloadRulesTest {

    @Test fun anEndedDownloadStreamsWhenWolvyWillNotRenewIt() {
        // Online and renewed: the copy plays.
        assertEquals(Ended.PLAY, WolvyDownloads.whenEnded(online = true, renewal = Renewal.RENEWED))
        // Online, and Wolvy would not renew it (no token that allows downloads, a refusal, the
        // download revoked): the video streams with the viewer's token instead.
        for (r in listOf(Renewal.NO_TOKEN, Renewal.FAILED, Renewal.REVOKED, Renewal.NOT_DUE)) {
            assertEquals(r.name, Ended.STREAM, WolvyDownloads.whenEnded(online = true, renewal = r))
        }
        // Wolvy could not be reached: wait for the network, as offline.
        assertEquals(Ended.EXPIRED, WolvyDownloads.whenEnded(online = true, renewal = Renewal.NETWORK))
        assertEquals(Ended.EXPIRED, WolvyDownloads.whenEnded(online = false, renewal = null))
    }

    @Test fun aRefusedDownloadLicenceIsLicenceRefusedOnEveryDevice() {
        // A software-DRM phone the account allows can still have its licence refused: that is
        // licence_refused, not hardware_drm_required (which is decided before the request).
        val refused = WolvyDownloads.licenceError(offline = false, httpStatus = 403, summary = "x")
        assertEquals("licence_refused", refused.reason)
        assertEquals(WolvyError.Code.PLAYBACK_ERROR, refused.code)
        assertEquals("HTTP 403", refused.cause?.message)
        val offline = WolvyDownloads.licenceError(offline = true, httpStatus = null, summary = "UnknownHostException")
        assertEquals("network", offline.reason)
        assertEquals(WolvyError.Code.NETWORK_ERROR, offline.code)
    }
}
