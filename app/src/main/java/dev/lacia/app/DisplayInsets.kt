package dev.lacia.app

import android.app.Activity
import android.view.View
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
 * report. The activity opts into edge-to-edge explicitly ([WindowCompat.setDecorFitsSystemWindows]
 * with false) so the behaviour is the same on every Android version, and the root pads itself by
 * the real insets, which moves each screen's first row below the bars. Nothing else in the screen
 * needs to know.
 *
 * The listener consumes the insets at the root: no child handles them itself. The padding lands
 * on all four sides so a cutout on the long edge in landscape is covered too.
 */
object DisplayInsets {

    fun applyToRoot(activity: Activity, root: View) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            v.updatePadding(
                top = bars.top,
                bottom = bars.bottom,
                left = bars.left,
                right = bars.right,
            )
            WindowInsetsCompat.CONSUMED
        }
    }
}
