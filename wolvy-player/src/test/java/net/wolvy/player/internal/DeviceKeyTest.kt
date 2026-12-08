package net.wolvy.player.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.interfaces.ECPublicKey

/**
 * The device key and request signatures, against a vector Wolvy's server checks too (a throwaway
 * key, never used anywhere else).
 */
class DeviceKeyTest {
    companion object {
        const val PEM = """-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgJa06iEIOMreXRSCS
6BXPWUpSdztIbVhgk0Wwr30ZvLKhRANCAAS5n486YN7LmX8MIPLItD1km32t4p0x
WAnLd1x1hHcPw5XveycFJYhEnwy0VL1zmHjvmQVExaK+xNVtg55cpDJe
-----END PRIVATE KEY-----"""
        const val POINT_HEX = "04b99f8f3a60decb997f0c20f2c8b43d649b7dade29d315809cb775c7584770fc395ef7b27052588449f0cb454bd739878ef990544c5a2bec4d56d839e5ca4325e"
        const val DEVICE_KEY = "BLmfjzpg3suZfwwg8si0PWSbfa3inTFYCct3XHWEdw_Dle97JwUliESfDLRUvXOYeO-ZBUTFor7E1W2DnlykMl4"
        const val DEVICE_ID = "014b468e67755a73519182ef8754aeb7"
        const val KEY_ID = "4.1794000000.$DEVICE_KEY.07625750195b68379c34ab42976d2386"
        const val BODY = "user_id=33&video_id=abc123&vt=x.y"
        const val MESSAGE = "wolvy-sig-4\nrender\n$KEY_ID\n1793990000\n00112233445566778899aabbccddeeff\n\n" +
            "fab30a43ad1053872002c9f60cc2d1a8dc6bf8e4b4ffeea3e75d607c310b06fe\n"
        const val SERVER_SIGNATURE = "MEUCIFr-5ssvbmu3U-OD0kd9lLRDWKER3ZcYMrsbJiyemP_eAiEAm8xGSi-Rtyyk0x3OvcmH_NmDrU-qFdIt9pkQq-ri0HQ"

        val point: ByteArray = SoftwareDeviceSigner.unhex(POINT_HEX)
        internal fun signer(): SoftwareDeviceSigner = SoftwareDeviceSigner.fromPkcs8Pem(PEM, point)
    }

    @Test fun deviceKeyAndDeviceIdMatchTheServer() {
        assertEquals(DEVICE_KEY, DeviceKeys.deviceKey(point))
        assertEquals(87, DeviceKeys.deviceKey(point).length)
        assertEquals(DEVICE_ID, DeviceKeys.deviceId(point))
    }

    @Test fun boundCoversTheDeviceKey() {
        // php: wolvy_attest_bound(str_repeat('ab', 32), 33, 'android', 'com.example.app', $point)
        assertEquals(
            "wolvy-attest|2|${"ab".repeat(32)}|33|android|com.example.app|014b468e67755a73519182ef8754aeb7219c66d09542235d92c216d0ad95d264",
            AppSigning.bound("ab".repeat(32), 33, "android", "com.example.app", point),
        )
    }

    @Test fun messageMatchesTheServer() {
        val m = AppSigning.requestMessage(
            "render", KEY_ID, "1793990000", "00112233445566778899aabbccddeeff", "",
            AppSigning.sha256Hex(BODY.toByteArray()), "",
        )
        assertEquals(MESSAGE, m)
        assertEquals(8, m.split("\n").size) // eight lines, no trailing newline of its own
    }

    @Test fun theServersSignatureVerifiesWithThePoint() {
        assertTrue(SoftwareDeviceSigner.verify(point, MESSAGE.toByteArray(), SoftwareDeviceSigner.b64urlDecode(SERVER_SIGNATURE)))
        assertFalse(SoftwareDeviceSigner.verify(point, (MESSAGE + "x").toByteArray(), SoftwareDeviceSigner.b64urlDecode(SERVER_SIGNATURE)))
    }

    @Test fun ourSignatureVerifiesWithThePoint() {
        val headers = AppAttestor.AppKey(33, KEY_ID, 1794000000, signer())
            .headers("render", BODY.toByteArray(), "", "", 1793990000, "00112233445566778899aabbccddeeff")
        assertEquals(KEY_ID, headers["X-Wolvy-App-Key-Id"])
        assertEquals("1793990000", headers["X-Wolvy-App-Timestamp"])
        assertEquals("00112233445566778899aabbccddeeff", headers["X-Wolvy-App-Nonce"])
        val sig = headers.getValue("X-Wolvy-App-Signature")
        assertTrue(Regex("^[A-Za-z0-9_-]+$").matches(sig)) // base64url, unpadded
        assertTrue(SoftwareDeviceSigner.verify(point, MESSAGE.toByteArray(), SoftwareDeviceSigner.b64urlDecode(sig)))
        // For checking with PHP: openssl_verify($message, wolvy_sdk_b64url_decode($sig), wolvy_sdk_p256_pem($point), OPENSSL_ALGO_SHA256)
        println("v4 vector signature (base64url DER): $sig")
    }

    @Test fun everyRequestGetsANewNonce() {
        val nonces = (1..200).map { AppSigning.newNonce() }
        nonces.forEach { assertTrue(it, Regex("^[0-9a-f]{32}$").matches(it)) }
        assertEquals(nonces.size, nonces.toSet().size)
    }

    @Test fun pointsArePaddedTo65Bytes() {
        // Coordinates with leading zero bytes (about 1 key in 128) must still be 32 bytes each.
        repeat(300) {
            val s = SoftwareDeviceSigner.generate()
            val p = s.publicPoint
            assertEquals(65, p.size)
            assertEquals(0x04, p[0].toInt())
            val back = SoftwareDeviceSigner.publicKey(p) as ECPublicKey
            assertEquals(back.w, (SoftwareDeviceSigner.publicKey(DeviceKeys.point(back)) as ECPublicKey).w)
            val msg = "m$it".toByteArray()
            assertTrue(SoftwareDeviceSigner.verify(p, msg, s.sign(msg)))
        }
        assertEquals(POINT_HEX, AppSigning.hex(DeviceKeys.point(SoftwareDeviceSigner.publicKey(point) as ECPublicKey)))
    }

    @Test fun onlyAV4KeyIdForThisDeviceIsAccepted() {
        assertTrue(AppAttestor.validKeyId(KEY_ID, DEVICE_KEY, 1794000000))
        assertFalse(AppAttestor.validKeyId(KEY_ID, DEVICE_KEY, 1794000001))                         // another end
        assertFalse(AppAttestor.validKeyId(KEY_ID, DEVICE_KEY.reversed(), 1794000000))              // another device
        assertFalse(AppAttestor.validKeyId("3.1794000000.${"b".repeat(32)}", DEVICE_KEY, 1794000000)) // v3
        assertFalse(AppAttestor.validKeyId("$KEY_ID\r\nX-Injected: 1", DEVICE_KEY, 1794000000))
        assertFalse(AppAttestor.validKeyId("", DEVICE_KEY, 0))
    }

    @Test fun differentDevicesHaveDifferentIds() {
        assertNotEquals(DeviceKeys.deviceId(SoftwareDeviceSigner.generate().publicPoint), DEVICE_ID)
    }
}
