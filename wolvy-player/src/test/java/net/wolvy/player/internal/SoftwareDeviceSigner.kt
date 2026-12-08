package net.wolvy.player.internal

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/** A device key in memory, for JVM unit tests (they have no Android Keystore). */
internal class SoftwareDeviceSigner(private val privateKey: PrivateKey, override val publicPoint: ByteArray) : DeviceSigner {
    var signatures = 0
        private set

    override fun sign(message: ByteArray): ByteArray {
        signatures++
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }
    }

    companion object {
        /** DER SubjectPublicKeyInfo prefix of an uncompressed P-256 point (as the server builds it). */
        private const val SPKI_PREFIX = "3059301306072a8648ce3d020106082a8648ce3d030107034200"

        fun fromPkcs8Pem(pem: String, publicPoint: ByteArray): SoftwareDeviceSigner {
            val b64 = pem.lines().filter { it.isNotBlank() && !it.startsWith("-----") }.joinToString("")
            val der = java.util.Base64.getDecoder().decode(b64)
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
            return SoftwareDeviceSigner(key, publicPoint)
        }

        fun generate(): SoftwareDeviceSigner {
            val gen = KeyPairGenerator.getInstance("EC")
            gen.initialize(ECGenParameterSpec("secp256r1"))
            val pair = gen.generateKeyPair()
            return SoftwareDeviceSigner(pair.private, DeviceKeys.point(pair.public as ECPublicKey))
        }

        /** The public key of a 65-byte point, the way the server reads `device_key`. */
        fun publicKey(point: ByteArray): PublicKey =
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(unhex(SPKI_PREFIX) + point))

        fun verify(point: ByteArray, message: ByteArray, der: ByteArray): Boolean =
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(publicKey(point))
                update(message)
                verify(der)
            }

        fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }

        fun b64urlDecode(s: String): ByteArray = java.util.Base64.getUrlDecoder().decode(s)
    }
}
