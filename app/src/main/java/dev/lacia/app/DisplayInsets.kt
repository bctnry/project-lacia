package dev.lacia.app

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Edge-to-edge with inset-aware padding for a screen's root view.
 *
 * Android 15+ forces edge-to-edge for targetSdk 35, and this build is a 全面屏 phone's guest:
 * the window runs under the status bar, the gesture bar and the camera cutout, and a top bar
 * laid out at the view's top edge sits underneath them — the "hamburger blocked by the top bar"
 * report. Padding the root by the real insets moves every screen's first row below the bars.
 *
 * The IME is handled on the SCROLLABLE'S CONTENT, the way e2e scrollables are meant to absorb
 * it: the keyboard becomes padding UNDER the content (the scroll range grows with it), and
 * when the keyboard shows, the focused editor is scrolled fully above the fold with explicit
 * on-screen arithmetic 350 ms after the dispatch — late enough to run after ViewRootImpl's own
 * focus scroll, whose math re-covered the field every time measured.
 *
 * The scroller is found in two shapes: the root itself (every settings screen passes its
 * ScrollView), or, for the onboarding shell, the single step view under the container — the
 * steps swap at runtime, so the listener re-resolves the scroller on every dispatch. Windows
 * that hold no scroller (the home shell) pad the root with the bars-and-IME union, which is
 * the resize behaviour their fixed content relies on.
 *
 * The listener consumes the insets at the root so children handle none of them. On a window
 * that is not edge-to-edge the dispatched insets are zero and all of this is a no-op.
 *
 * Insets are ADDED to the padding the layout declares, never substituted for it: the roots
 * of the settings screens carry horizontal design padding, and a screen that pads its own
 * root (the recordings page) would otherwise get its sides flattened to the (zero) side
 * insets. The declared padding is captured once, before the first dispatch, so repeated
 * dispatches (rotation, keyboard show/hide) cannot compound the sums.
 */
object DisplayInsets {

    /** Padding a view was laid out with; insets ride on top of this. */
    private class Edges(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        companion object {
            fun of(view: View) = Edges(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)

            fun applyTo(view: View, base: Edges, left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0) {
                view.setPadding(base.left + left, base.top + top, base.right + right, base.bottom + bottom)
            }
        }
    }

    fun applyToRoot(activity: Activity, root: View) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        scrollFocusedFieldIntoView(root)
        val rootBase = Edges.of(root)
        // The scroller is swapped at runtime in the onboarding shell, so its base padding
        // is captured on first sight rather than up front.
        val childBases = HashMap<View, Edges>()
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            val barOnly = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val scroller = (v as? ScrollView)
                ?: (v as? ViewGroup)?.takeIf { it.childCount == 1 }?.getChildAt(0) as? ScrollView
            val scrollChild = scroller?.getChildAt(0)
            // A step view may be replaced at runtime; capture each one's design padding
            // the first time it shows up.
            fun baseOf(child: View) = childBases.getOrPut(child) { Edges.of(child) }
            when {
                // Not a scrolling screen (the home shell, the recordings page): everything,
                // ime included, pads here, on top of whatever the layout already declares.
                scroller == null -> Edges.applyTo(
                    v, rootBase,
                    left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom,
                )

                // A settings screen: the scroller is the root. Bars/cutout pad the viewport;
                // the keyboard pads the CONTENT, extending the scroll range instead of hiding
                // a scroll position.
                scroller === v -> {
                    Edges.applyTo(
                        v, rootBase,
                        top = barOnly.top, left = barOnly.left, right = barOnly.right,
                    )
                    scrollChild?.let { Edges.applyTo(it, baseOf(it), bottom = bars.bottom) }
                }

                // The onboarding shell: the step view is the scroller. Bars pad the container;
                // the keyboard pads the step's content by the ime alone (the container already
                // carries the gesture-bar pad, so the delta avoids double-spacing).
                else -> {
                    Edges.applyTo(
                        v, rootBase,
                        top = barOnly.top, bottom = barOnly.bottom,
                        left = barOnly.left, right = barOnly.right,
                    )
                    scrollChild?.let { child ->
                        Edges.applyTo(
                            child, baseOf(child),
                            bottom = (bars.bottom - barOnly.bottom).coerceAtLeast(0),
                        )
                    }
                }
            }
            if (imeBottom > 0 && scroller != null) {
                root.findFocus()?.let { focused ->
                    // Late on purpose: the padded layout must settle first, or the scroll
                    // request measures the pre-keyboard tree and scrolls nothing.
                    root.postDelayed({
                        if (focused.parent == null) return@postDelayed
                        // On-screen coordinates only: every other space here (layout, scroll,
                        // padded content) measured differently from what it moved.
                        val field = IntArray(2)
                        focused.getLocationOnScreen(field)
                        val fieldBottom = field[1] + focused.height
                        val screenHeight = root.resources.displayMetrics.heightPixels
                        val fold = screenHeight - imeBottom
                        val extra = fieldBottom - fold
                        if (extra > 0) scroller.smoothScrollBy(0, extra)
                    }, 350)
                }
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    /** Give every editor an on-focus request as well: it covers the focus-before-IME order. */
    private fun scrollFocusedFieldIntoView(root: View) {
        if (root is EditText) {
            root.setOnFocusChangeListener { field, hasFocus ->
                if (hasFocus) field.postDelayed({
                    field.requestRectangleOnScreen(
                        android.graphics.Rect(0, 0, field.width, field.height),
                        true,
                    )
                }, 120)
            }
        }
        (root as? ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) scrollFocusedFieldIntoView(group.getChildAt(index))
        }
    }
}
