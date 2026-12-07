package dev.lacia.app

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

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
 */
object DisplayInsets {

    fun applyToRoot(activity: Activity, root: View) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        scrollFocusedFieldIntoView(root)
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
            when {
                // Not a scrolling screen (the home shell): everything, ime included, pads here.
                scroller == null -> v.updatePadding(
                    top = bars.top,
                    bottom = bars.bottom,
                    left = bars.left,
                    right = bars.right,
                )

                // A settings screen: the scroller is the root. Bars/cutout pad the viewport;
                // the keyboard pads the CONTENT, extending the scroll range instead of hiding
                // a scroll position.
                scroller === v -> {
                    v.updatePadding(
                        top = barOnly.top,
                        left = barOnly.left,
                        right = barOnly.right,
                    )
                    scrollChild?.updatePadding(bottom = bars.bottom)
                }

                // The onboarding shell: the step view is the scroller. Bars pad the container;
                // the keyboard pads the step's content by the ime alone (the container already
                // carries the gesture-bar pad, so the delta avoids double-spacing).
                else -> {
                    v.updatePadding(
                        top = barOnly.top,
                        bottom = barOnly.bottom,
                        left = barOnly.left,
                        right = barOnly.right,
                    )
                    scrollChild?.updatePadding(
                        bottom = (bars.bottom - barOnly.bottom).coerceAtLeast(0),
                    )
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
