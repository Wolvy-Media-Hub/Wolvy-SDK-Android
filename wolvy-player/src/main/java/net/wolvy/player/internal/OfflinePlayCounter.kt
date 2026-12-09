package net.wolvy.player.internal

/**
 * The play of a downloaded video being recorded for analytics: its id, and the seconds watched
 * since that play started, each second counted once (the web player's rule). Every play counts
 * from zero: playing again after the end opens a new play that does not carry the first one's
 * seconds.
 */
internal class OfflinePlayCounter(private val saveEveryMs: Long = 15_000) {
    /** What to keep for the play: [ended] closes it. */
    class Save(val playId: String, val seconds: Int, val position: Int, val ended: Boolean)

    private val watched = ProgressTracker()
    private var savedAt = 0L

    /** The open play's id, or null. */
    var playId: String? = null
        private set

    /**
     * A tick of the player. Opens a play when playback starts (its id from [newId]) and answers
     * a save every [saveEveryMs] while one is open, the first at once.
     */
    fun tick(position: Double, duration: Double, playing: Boolean, nowMs: Long, newId: () -> String): Save? {
        val id = playId ?: if (playing) {
            watched.reset()
            savedAt = Long.MIN_VALUE
            newId().also { playId = it }
        } else {
            return null
        }
        watched.tick(position, duration, playing)
        if (savedAt != Long.MIN_VALUE && nowMs - savedAt < saveEveryMs) return null
        savedAt = nowMs
        return Save(id, watched.seconds, position.toInt(), ended = false)
    }

    /** Closes the open play (the video ended, another load, release): its last save, or null. */
    fun close(position: Double): Save? {
        val id = playId ?: return null
        playId = null
        return Save(id, watched.seconds, position.toInt(), ended = true)
    }
}
