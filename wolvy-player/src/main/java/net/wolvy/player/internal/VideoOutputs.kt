package net.wolvy.player.internal

/**
 * Which of a player's views shows the video, and whether that view has confirmed screen
 * protection on its window. Playback needs both to be the same view: a view that has handed the
 * video to another one no longer counts. Main thread only.
 *
 * Views are kept only while they are given the player and attached to a window ([add], [take],
 * [drop]), so a destroyed screen's view is not held. [isShowing] says whether a view is on
 * screen now (attached, its window visible).
 */
internal class VideoOutputs<V : Any>(private val isShowing: (V) -> Boolean) {
    /** The views given this player, the most recent last. */
    private val views = LinkedHashSet<V>()
    private var protector: V? = null

    /** The view the video is drawn in: the last one to take it. */
    var output: V? = null
        private set

    /** True when the view showing the video has confirmed protection on its window. */
    val confirmed: Boolean get() = protector != null && protector === output

    /** [view] was given the player: it may take the video over later ([drop]). */
    fun add(view: V) {
        views.add(view)
    }

    /** [view] shows the video from now on; its protection must be confirmed again unless it already is. */
    fun take(view: V) {
        views.remove(view)
        views.add(view)
        if (output === view) return
        output = view
        if (protector !== view) protector = null
    }

    /**
     * Whether [view] may take the video by itself (its window attached again or visible again):
     * when no view shows it now, or the one that does is not on screen.
     */
    fun freeFor(view: V): Boolean = output.let { it == null || it === view || !isShowing(it) }

    /**
     * [view] lets the player go (given another player, or taken off the screen): it no longer
     * shows the video nor counts as protecting it, and is not kept. When it was showing the video,
     * returns the most recent other view that is on screen, which should take over; null otherwise.
     */
    fun drop(view: V): V? {
        views.remove(view)
        if (protector === view) protector = null
        if (output !== view) return null
        output = null
        return views.lastOrNull { isShowing(it) }
    }

    /** [view] confirmed protection on its window: counts only when it shows the video. */
    fun confirm(view: V): Boolean {
        if (output !== view) return false
        protector = view
        return true
    }

    /** [view] lost (or could not get) protection on its window. */
    fun unconfirm(view: V) {
        if (protector === view) protector = null
    }

    fun clear() {
        views.clear()
        output = null
        protector = null
    }
}
