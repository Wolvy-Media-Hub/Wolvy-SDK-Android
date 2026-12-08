package net.wolvy.player.internal

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Licence requests: signed inside each key request, over that request's own bytes. */
@OptIn(UnstableApi::class)
class SignedDrmCallbackTest {
    private class Sent(val url: String?, val force: Boolean, val headers: Map<String, String>, val body: ByteArray?)

    private val sent = mutableListOf<Sent>()
    private val keyId = DeviceKeyTest.KEY_ID
    private val token = "lic.tok.en"
    private val tokenHash = AppSigning.sha256Hex(token.toByteArray())
    private val key: AppAttestor.AppKey = AppAttestor.AppKey(33, keyId, 1794000000, DeviceKeyTest.signer())
    private val signer: LicenceSigner = LicenceSigner { body -> key.headers("licence", body, "", tokenHash, 1793990000, AppSigning.newNonce()) }

    private val licenceUrl = "https://wolvy.net/api/process_videos/widevine?token=$token"

    private fun callback(
        signer: LicenceSigner?, force: Boolean = false, static: Map<String, String> = emptyMap(), url: String? = licenceUrl,
    ) =
        SignedDrmCallback(url, force, static, signer) { url, f, h ->
            object : MediaDrmCallback {
                override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): MediaDrmCallback.Response {
                    sent += Sent(url, f, h, null)
                    return MediaDrmCallback.Response(byteArrayOf())
                }

                override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): MediaDrmCallback.Response {
                    sent += Sent(url, f, h, request.data)
                    return MediaDrmCallback.Response(byteArrayOf(42))
                }
            }
        }

    private fun verifies(s: Sent): Boolean {
        val h = s.headers
        val message = AppSigning.requestMessage(
            "licence", h.getValue("X-Wolvy-App-Key-Id"), h.getValue("X-Wolvy-App-Timestamp"), h.getValue("X-Wolvy-App-Nonce"),
            "", AppSigning.sha256Hex(s.body!!), tokenHash,
        )
        return SoftwareDeviceSigner.verify(DeviceKeyTest.point, message.toByteArray(), SoftwareDeviceSigner.b64urlDecode(h.getValue("X-Wolvy-App-Signature")))
    }

    @Test fun eachKeyRequestIsSignedWithANewNonce() {
        val cb = callback(signer, static = mapOf("X-Custom" to "1"))
        val first = byteArrayOf(8, 1, 2, 3)
        val retry = byteArrayOf(8, 1, 2, 3)
        val renewal = byteArrayOf(8, 9, 9)
        assertArrayEquals(byteArrayOf(42), cb.executeKeyRequest(C.WIDEVINE_UUID, ExoMediaDrm.KeyRequest(first, "")).data)
        cb.executeKeyRequest(C.WIDEVINE_UUID, ExoMediaDrm.KeyRequest(retry, ""))
        cb.executeKeyRequest(C.WIDEVINE_UUID, ExoMediaDrm.KeyRequest(renewal, "", ExoMediaDrm.KeyRequest.REQUEST_TYPE_RENEWAL))
        assertEquals(3, sent.size)
        sent.forEach { s ->
            assertEquals(keyId, s.headers["X-Wolvy-App-Key-Id"])
            assertEquals("1", s.headers["X-Custom"])
            assertFalse(s.headers.containsKey("X-Wolvy-Device"))
            assertTrue(verifies(s))
        }
        assertEquals(3, sent.map { it.headers["X-Wolvy-App-Nonce"] }.toSet().size)
        assertArrayEquals(renewal, sent[2].body)
    }

    @Test fun aSignedRequestAlwaysGoesToTheLicenceUrlOfItsToken() {
        val cb = callback(signer, force = false)
        cb.executeKeyRequest(C.WIDEVINE_UUID, ExoMediaDrm.KeyRequest(byteArrayOf(1), "https://elsewhere.example/licence"))
        assertTrue(sent.single().force)
        assertEquals("https://wolvy.net/api/process_videos/widevine?token=$token", sent.single().url)
    }

    @Test fun anUnsignedRequestAlsoGoesOnlyToTheLicenceUrl() {
        // An unproven app: a manifest's own licence address (dashif:Laurl) must not get the
        // challenge nor a custom source's licence headers.
        val cb = callback(null, force = false, static = mapOf("X-Custom" to "1"))
        cb.executeKeyRequest(C.WIDEVINE_UUID, ExoMediaDrm.KeyRequest(byteArrayOf(1), "https://elsewhere.example/licence"))
        assertTrue(sent.single().force)
        assertEquals(licenceUrl, sent.single().url)
        assertEquals(mapOf("X-Custom" to "1"), sent.single().headers)
    }

    @Test fun withoutALicenceUrlTheMediasOwnIsUsed() {
        for (none in listOf(null, "")) {
            sent.clear()
            callback(null, force = false, url = none).executeKeyRequest(C.WIDEVINE_UUID, ExoMediaDrm.KeyRequest(byteArrayOf(1), "https://media.example/licence"))
            assertFalse(sent.single().force)
        }
    }

    @Test fun provisioningIsNeverSigned() {
        val cb = callback(signer)
        cb.executeProvisionRequest(C.WIDEVINE_UUID, ExoMediaDrm.ProvisionRequest(byteArrayOf(1), "https://provisioning.example"))
        assertTrue(sent.single().headers.isEmpty())
        assertNotEquals(0, sent.size)
    }
}
