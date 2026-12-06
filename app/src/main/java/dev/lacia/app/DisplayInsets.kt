package dev.lacia.app

import android.app.Activity
import android.view.View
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
 * when the keyboard shows, the focused editor is scrolled fully above the fold with the
 * framework's own requestRectangleOnScreen. Hand-rolled scroll arithmetic fought the
 * framework's focus measurements and lost in every combination measured; the standard pattern
 * won on the emulator against the bottom-most field and the dialog case alike.
 *
 * The system-bars/cutout padding stays on the root; the listener consumes the insets there so
 * children handle none of them. On a window that is not edge-to-edge the dispatched insets are
 * zero and all of this is a no-op.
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
            val scrollChild = (v as? ScrollView)?.getChildAt(0)
            if (scrollChild == null) {
                // Not a scrolling screen (the home shell): everything, ime included, pads here.
                v.updatePadding(
                    top = bars.top,
                    bottom = bars.bottom,
                    left = bars.left,
                    right = bars.right,
                )
            } else {
                // A scrolling screen: bars/cutout pad the viewport; the keyboard pads the
                // CONTENT, which extends the scroll range instead of hiding a scroll position.
                v.updatePadding(
                    top = bars.top,
                    left = bars.left,
                    right = bars.right,
                )
                scrollChild.updatePadding(bottom = bars.bottom)
            }
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            when (imeBottom > 0) {
                true -> root.findFocus()?.let { focused ->
                    // Late on purpose, and explicit: ViewRootImpl scrolls the focused editor
                    // to the IME's TOP when the keyboard shows (its own math knows nothing of
                    // this padding), which re-covers everything below the fold. After the
                    // animation and layout have settled, measure how far the field's bottom
                    // hangs behind the fold and scroll it back up ourselves — the last
                    // writer wins, and this runs last.
                    root.postDelayed({
                        val scroll = root as? ScrollView
                        if (scroll == null || focused.parent == null) return@postDelayed
                        // On-screen coordinates only: every other space here (layout, scroll,
                        // padded content) measured differently from what it moved.
                        val field = IntArray(2)
                        focused.getLocationOnScreen(field)
                        val fieldBottom = field[1] + focused.height
                        val screenHeight = root.resources.displayMetrics.heightPixels
                        val fold = screenHeight - imeBottom
                        val extra = fieldBottom - fold
                        android.util.Log.d(
                            "Lacia.Insets",
                            "rescroll: fieldBottom=$fieldBottom fold=$fold extra=$extra",
                        )
                        if (extra > 0) scroll.smoothScrollBy(0, extra)
                    }, 350)
                }

                else -> Unit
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
        (root as? android.view.ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) scrollFocusedFieldIntoView(group.getChildAt(index))
        }
    }
}
