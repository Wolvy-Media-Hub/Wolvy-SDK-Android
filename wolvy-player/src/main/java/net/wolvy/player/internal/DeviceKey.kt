package net.wolvy.player.internal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * This install's device key: a P-256 signing key that never leaves the phone. Wolvy's app key is
 * bound to its public point, and every request a proven app makes is signed with it, so what is
 * seen on the network cannot be replayed or used from another phone.
 */
internal interface DeviceSigner {
    /** The public point, 65 bytes: `0x04 || X || Y`. */
    val publicPoint: ByteArray

    /** An ECDSA-SHA256 signature of [message], DER encoded. */
    fun sign(message: ByteArray): ByteArray
}

/** The public forms of a device key, as Wolvy's server reads them. */
internal object DeviceKeys {
    /** `device_key`: base64url, no padding, of the 65-byte point (always 87 characters). */
    fun deviceKey(point: ByteArray): String = AppSigning.b64url(point)

    /** The device id (header X-Wolvy-Device): the first 32 hex characters of SHA-256 of the point. */
    fun deviceId(point: ByteArray): String = AppSigning.sha256Hex(point).substring(0, 32)

    /** The 65-byte uncompressed point of a P-256 public key, X and Y padded to 32 bytes each. */
    fun point(key: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 0x04
        fixed32(key.w.affineX).copyInto(out, 1)
        fixed32(key.w.affineY).copyInto(out, 33)
        return out
    }

    private fun fixed32(n: BigInteger): ByteArray {
        val raw = n.toByteArray() // big-endian, may carry a sign byte or be shorter than 32
        require(raw.size <= 33 && (raw.size < 33 || raw[0].toInt() == 0)) { "not a P-256 coordinate" }
        val out = ByteArray(32)
        val from = maxOf(0, raw.size - 32)
        raw.copyInto(out, 32 - (raw.size - from), from, raw.size)
        return out
    }
}

/**
 * The device key in the Android Keystore (hardware-backed where the phone has it). Created on
 * first need under [ALIAS] and kept for the life of the install; Keystore keys are never in
 * backups, so a restored or copied app gets a key of its own.
 */
internal class KeystoreDeviceSigner private constructor(
    private val privateKey: PrivateKey,
    override val publicPoint: ByteArray,
) : DeviceSigner {

    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }

    companion object {
        const val ALIAS: String = "net.wolvy.player.device.v1"
        private const val TAG = "WolvyPlayer"

        @Volatile private var instance: KeystoreDeviceSigner? = null

        /** The install's key, created the first time; null when the Keystore cannot give one. */
        fun get(): KeystoreDeviceSigner? = instance ?: synchronized(this) {
            instance?.let { return it }
            val signer = try {
                load() ?: create()
            } catch (e: Exception) {
                Log.i(TAG, "device key unavailable (${e.javaClass.simpleName})")
                null
            }
            instance = signer
            signer
        }

        private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        private fun load(): KeystoreDeviceSigner? {
            val ks = keyStore()
            if (!ks.containsAlias(ALIAS)) return null
            val priv = ks.getKey(ALIAS, null) as? PrivateKey
            val pub = ks.getCertificate(ALIAS)?.publicKey as? ECPublicKey
            if (priv == null || pub == null) {
                // Not a usable key under our alias: replace it.
                ks.deleteEntry(ALIAS)
                return null
            }
            return KeystoreDeviceSigner(priv, DeviceKeys.point(pub))
        }

        private fun create(): KeystoreDeviceSigner {
            val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            gen.initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
            val pair = gen.generateKeyPair()
            return KeystoreDeviceSigner(pair.private, DeviceKeys.point(pair.public as ECPublicKey))
        }
    }
}
