package com.sza.fastmediasorter.ui.storage

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.sza.fastmediasorter.core.storage.StorageFullGate
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.databinding.ActivityStorageFullBinding
import timber.log.Timber

/**
 * Shown instead of the main screen while [StorageFullGate] is active. Deliberately not a Hilt entry
 * point and not a BaseActivity: both pull in singletons that open the database, which is exactly
 * what a full partition cannot do.
 */
class StorageFullActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStorageFullBinding

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityStorageFullBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.root)

        binding.btnStorageFullOpenSettings.setOnClickListener { openStorageSettings() }
        binding.btnStorageFullRetry.setOnClickListener { retry() }
        binding.btnStorageFullOpenSettings.requestFocus()
    }

    private fun applySystemBarInsets(root: View) {
        val base = root.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = base + bars.left,
                top = base + bars.top,
                right = base + bars.right,
                bottom = base + bars.bottom
            )
            insets
        }
    }

    private fun openStorageSettings() {
        val opened = tryStart(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) ||
            tryStart(Intent(Settings.ACTION_SETTINGS))
        if (!opened) Timber.w("StorageFullActivity: no settings screen resolved")
    }

    private fun tryStart(intent: Intent): Boolean =
        try {
            startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "StorageFullActivity: %s not available", intent.action)
            false
        }

    /**
     * The database singleton and the startup work skipped by the gate live for the whole process,
     * so a retry with room restarts the process rather than re-opening anything in place.
     */
    private fun retry() {
        if (!StorageFullGate.hasRoomToStart(this)) {
            binding.storageFullStatus.visibility = View.VISIBLE
            return
        }
        Timber.i("StorageFullActivity: space available again, restarting the app")
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            startActivity(launch)
        }
        finishAffinity()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, StorageFullActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
