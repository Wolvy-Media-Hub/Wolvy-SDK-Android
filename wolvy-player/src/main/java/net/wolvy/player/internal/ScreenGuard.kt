package net.wolvy.player.internal

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.Window
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * FLAG_SECURE on the window that actually shows the video, confirmed before playback. The flag
 * belongs to the whole window: while a player is on screen, everything in that window is
 * protected from capture.
 *
 * The window is the one the view is attached to, found from its root view: the Activity's window
 * when the view is in the Activity's own layout, otherwise the window of a Dialog, a bottom sheet,
 * a PopupWindow or a React Native `<Modal>` (its root view's [WindowManager.LayoutParams],
 * updated through the [WindowManager]). The flag is read back from the root view's layout
 * params to confirm it. Call [enable] again when the view is attached again: it follows the view
 * to its new window.
 *
 * Several views can share one window (two players, or a new view that appears before the old one
 * is removed, as Flutter and React Native do when a layout changes). The flag is counted per
 * window and cleared only when the last view leaves, and only if the SDK set it.
 */
internal class ScreenGuard(private val view: View) {
    /** The root view of the window this view holds the flag on. */
    private var held: View? = null

    /** Holds the flag on the window this view is attached to; true when it is set. Calling it again is harmless. */
    fun enable(): Boolean {
        if (!view.isAttachedToWindow) return false
        val root = view.rootView ?: return false
        if (root.layoutParams !is WindowManager.LayoutParams) return false
        held?.let { old ->
            if (old === root) return isSet(root)
            // The view moved to another window: let go of the old one first.
            disable()
        }
        return try {
            activity(view.context)?.window?.takeIf { it.peekDecorView() === root }?.let { ACTIVITY_WINDOWS[root] = WeakReference(it) }
            WINDOWS.acquire(root)
            held = root
            isSet(root)
        } catch (e: Exception) {
            if (WINDOWS.holders(root) == 0) ACTIVITY_WINDOWS.remove(root)
            false
        }
    }

    /** Lets go of this view's hold; the flag goes when no view holds it. */
    fun disable() {
        val root = held ?: return
        held = null
        try { WINDOWS.release(root) } catch (_: Exception) {}
        if (WINDOWS.holders(root) == 0) ACTIVITY_WINDOWS.remove(root)
    }

    private fun activity(c: Context?): Activity? {
        var cur = c
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    private companion object {
        /**
         * Root views that are an Activity's decor view, and that Activity's window, while a view
         * holds the flag there. The window is held weakly: it holds its decor view (the key) and
         * its Activity, so a strong value would keep every Activity that showed a player.
         */
        val ACTIVITY_WINDOWS = WeakHashMap<View, WeakReference<Window>>()

        fun isSet(root: View): Boolean =
            ((root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0) and WindowManager.LayoutParams.FLAG_SECURE != 0

        fun setSecure(root: View, on: Boolean) {
            val flag = WindowManager.LayoutParams.FLAG_SECURE
            val window = ACTIVITY_WINDOWS[root]?.get()
            if (window != null && window.peekDecorView() === root) {
                if (on) window.addFlags(flag) else window.clearFlags(flag)
                return
            }
            // A window of its own (Dialog, PopupWindow…): its root view's params, updated in place
            // (a Dialog's window keeps the same object as its attributes) and applied.
            val lp = root.layoutParams as? WindowManager.LayoutParams ?: throw IllegalStateException("not a window")
            lp.flags = if (on) lp.flags or flag else lp.flags and flag.inv()
            val wm = (root.context?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                ?: throw IllegalStateException("no window manager")
            wm.updateViewLayout(root, lp)
        }

        val WINDOWS = SecureFlagCounter<View>(
            isSet = ::isSet,
            set = { setSecure(it, true) },
            clear = { setSecure(it, false) },
            holds = WeakHashMap(),
        )
    }
}

/**
 * Counts the holders of a flag per key (a window). The first holder sets the flag unless it was
 * already set; the last one to let go clears it, only if it was set here. Main thread only.
 */
internal class SecureFlagCounter<K>(
    private val isSet: (K) -> Boolean,
    private val set: (K) -> Unit,
    private val clear: (K) -> Unit,
    private val holds: MutableMap<K, Hold> = HashMap(),
) {
    class Hold(var count: Int, val setHere: Boolean)

    fun acquire(key: K) {
        val h = holds[key]
        if (h != null) { h.count++; return }
        val had = isSet(key)
        if (!had) set(key)
        holds[key] = Hold(1, setHere = !had)
    }

    fun release(key: K) {
        val h = holds[key] ?: return
        h.count--
        if (h.count > 0) return
        holds.remove(key)
        if (h.setHere) clear(key)
    }

    fun holders(key: K): Int = holds[key]?.count ?: 0
}
