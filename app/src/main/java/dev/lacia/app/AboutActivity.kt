package dev.lacia.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity

/**
 * About screen: version, what the app is, links to the public site and source repository, and
 * the bundled font licence. Reached from the settings hub's System card.
 */
class AboutActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)
        DisplayInsets.applyToRoot(this, findViewById(R.id.about_root))

        findViewById<View>(R.id.about_back).setOnClickListener { finish() }

        findViewById<TextView>(R.id.about_version).text =
            getString(R.string.home_drawer_version, versionName())

        openLink(findViewById(R.id.about_website), WEBSITE_URL)
        openLink(findViewById(R.id.about_source), SOURCE_URL)
    }

    private fun openLink(view: View, url: String) {
        view.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (missing: ActivityNotFoundException) {
                Log.w(TAG, "no browser for $url", missing)
            }
        }
    }

    private fun versionName(): String = runCatching {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }.getOrDefault("").ifEmpty { "?" }

    private companion object {
        const val TAG = "Lacia.About"
        const val WEBSITE_URL = "https://lacia.canton.graphics"
        const val SOURCE_URL = "https://github.com/bctnry/project-lacia"
    }
}
