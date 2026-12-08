package net.wolvy.player.internal

import net.wolvy.player.ViewerTokenProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The viewer token providers of offline downloads: one per video (given with the download), which
 * wins, and one for every video. Thread-safe: asked on the downloads thread, set on the main one.
 */
internal class TokenProviders {
    private val perVideo = ConcurrentHashMap<String, ViewerTokenProvider>()

    /** Changes at every [clear]: a provider picked before a clear is never asked after it. */
    private val generation = AtomicInteger()

    @Volatile var global: ViewerTokenProvider? = null

    fun put(videoId: String, provider: ViewerTokenProvider) { perVideo[videoId] = provider }

    fun remove(videoId: String) { perVideo.remove(videoId) }

    /**
     * A provider for [videoId], or null when there is none now: [given] (the video's own), else the
     * one kept for [videoId], else the global one. It is looked up again right before each call, so
     * a provider forgotten ([clear], [remove]) or replaced meanwhile is never asked; after [clear]
     * the call answers null without asking anyone (a provider whose code went away cannot hold up
     * the downloads thread).
     */
    fun pick(videoId: String, given: ViewerTokenProvider? = null): ViewerTokenProvider? {
        val gen = generation.get()
        if (current(videoId, given, gen) == null) return null
        return ViewerTokenProvider { video -> current(videoId, given, gen)?.fetchViewerToken(video) }
    }

    private fun current(videoId: String, given: ViewerTokenProvider?, gen: Int): ViewerTokenProvider? =
        if (generation.get() != gen) null else given ?: perVideo[videoId] ?: global

    /** Forgets every provider, per video and global, and the ones already picked. */
    fun clear() {
        generation.incrementAndGet()
        perVideo.clear()
        global = null
    }
}
