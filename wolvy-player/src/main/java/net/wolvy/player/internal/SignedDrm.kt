package net.wolvy.player.internal

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallback
import java.util.UUID

/** The headers a proven app signs one licence request with, over the exact request body. */
internal fun interface LicenceSigner {
    fun headers(body: ByteArray): Map<String, String>
}

/**
 * Licence requests for one licence URL, each signed when it is made: a proven app's signature
 * covers the exact key request and a nonce that the server accepts once, so Media3's retries and
 * renewals each get a signature of their own. The HTTP is Media3's [HttpMediaDrmCallback], built
 * per request with that request's headers.
 *
 * Whenever there is a [licenceUrl], the key request goes there, never to a licence address the
 * media names (a manifest's `dashif:Laurl`): the request and its headers (a custom source's own,
 * or a proven app's signature over the token of that URL) reach only the licence server the
 * playback answer gave. Only without one is the media's address used. Provisioning requests are
 * sent unsigned, as before.
 */
@OptIn(UnstableApi::class)
internal class SignedDrmCallback(
    private val licenceUrl: String?,
    private val forceLicenceUrl: Boolean,
    private val headers: Map<String, String>,
    private val signer: LicenceSigner?,
    private val http: (url: String?, force: Boolean, headers: Map<String, String>) -> MediaDrmCallback,
) : MediaDrmCallback {

    constructor(
        licenceUrl: String?,
        forceLicenceUrl: Boolean,
        headers: Map<String, String>,
        signer: LicenceSigner?,
        dataSources: DataSource.Factory,
    ) : this(licenceUrl, forceLicenceUrl, headers, signer, { url, force, h ->
        HttpMediaDrmCallback(url, force, dataSources).apply { h.forEach { (k, v) -> setKeyRequestProperty(k, v) } }
    })

    override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): MediaDrmCallback.Response =
        http(licenceUrl, forceLicenceUrl, emptyMap()).executeProvisionRequest(uuid, request)

    override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): MediaDrmCallback.Response {
        val signed = signer?.headers(request.data) ?: emptyMap()
        val force = forceLicenceUrl || signer != null || !licenceUrl.isNullOrEmpty()
        return http(licenceUrl, force, headers + signed).executeKeyRequest(uuid, request)
    }
}

/**
 * Media3's [androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider], with the licence
 * requests made by a [SignedDrmCallback]. Every option of the media item's DRM configuration is
 * applied as Media3 does: the scheme, the licence URL, its headers, multi-session, clear content
 * without keys, forced session track types and an offline key set id. A licence URL is always
 * used over one the media names ([SignedDrmCallback]).
 */
@OptIn(UnstableApi::class)
internal class SignedDrmSessionManagerProvider(
    private val dataSources: DataSource.Factory,
    private val signer: LicenceSigner?,
) : DrmSessionManagerProvider {
    private val lock = Any()
    private var config: MediaItem.DrmConfiguration? = null
    private var manager: DrmSessionManager? = null

    override fun get(mediaItem: MediaItem): DrmSessionManager {
        val c = mediaItem.localConfiguration?.drmConfiguration ?: return DrmSessionManager.DRM_UNSUPPORTED
        synchronized(lock) {
            manager?.let { if (c == config) return it }
            return create(c).also { config = c; manager = it }
        }
    }

    private fun create(c: MediaItem.DrmConfiguration): DrmSessionManager {
        val callback = SignedDrmCallback(c.licenseUri?.toString(), c.forceDefaultLicenseUri, c.licenseRequestHeaders, signer, dataSources)
        return DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(c.scheme, FrameworkMediaDrm.DEFAULT_PROVIDER)
            .setMultiSession(c.multiSession)
            .setPlayClearSamplesWithoutKeys(c.playClearContentWithoutKey)
            .setUseDrmSessionsForClearContent(*c.forcedSessionTrackTypes.toIntArray())
            .build(callback)
            .apply { setMode(DefaultDrmSessionManager.MODE_PLAYBACK, c.keySetId) }
    }
}
