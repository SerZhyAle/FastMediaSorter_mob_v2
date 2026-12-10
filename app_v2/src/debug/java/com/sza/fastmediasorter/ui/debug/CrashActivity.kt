package com.sza.fastmediasorter.ui.debug

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.ui.main.helpers.MainResumePlaybackHelper

class CrashActivity : AppCompatActivity() {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    companion object {
        private const val EXTRA_REPORT = "extra_crash_report"

        fun createIntent(context: Context, report: String): Intent {
            return Intent(context, CrashActivity::class.java).apply {
                putExtra(EXTRA_REPORT, report)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_crash)
        applyEdgeToEdgeInsets()

        val report = intent.getStringExtra(EXTRA_REPORT).orEmpty()
        findViewById<TextView>(R.id.tvCrashReport).text = report

        findViewById<MaterialButton>(R.id.btnCopyCrash).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("crash_report", report))
            Toast.makeText(this, R.string.debug_copy_done, Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btnShareCrash).setOnClickListener {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "FastMediaSorter debug crash report")
                putExtra(Intent.EXTRA_TEXT, report)
            }
            startActivity(Intent.createChooser(shareIntent, getString(R.string.debug_share_report)))
        }

        findViewById<MaterialButton>(R.id.btnRestartApp).setOnClickListener {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.putExtra(MainResumePlaybackHelper.EXTRA_SKIP_RESUME, true)
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                startActivity(launchIntent)
            }
            finish()
            Runtime.getRuntime().exit(0)
        }

        findViewById<MaterialButton>(R.id.btnIgnoreCrash).setOnClickListener {
            finish()
        }
    }

    // Android targets edge-to-edge by default, so the report would draw under the status and
    // navigation bars. Pad the root by the system-bar + cutout insets on top of its base padding.
    private fun applyEdgeToEdgeInsets() {
        val root = findViewById<View>(R.id.rootCrash)
        val basePadding = root.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = basePadding + bars.left,
                top = basePadding + bars.top,
                right = basePadding + bars.right,
                bottom = basePadding + bars.bottom
            )
            insets
        }
    }
}