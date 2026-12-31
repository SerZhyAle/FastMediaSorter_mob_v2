package com.sza.fastmediasorter.ui.companionimport.qr

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.zxing.WriterException
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.databinding.ActivityCompanionQrShareBinding
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintIds
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintManager
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.min

/**
 * S1039: renders the compact `FMSCFG1:` payload of an SFTP resource as a QR the recipient scans in
 * AddResource -> Scan QR. The QR may embed the plaintext password, so the window is secured against
 * screenshots / recents thumbnails. S1045: this protection is now gated on the user setting
 * `secureSensitiveScreens` (default ON) - applied secure-first, then relaxed only if the user opted
 * out, so there is never an unprotected first frame. Pure rendering otherwise.
 */
@AndroidEntryPoint
class CompanionQrShareActivity : AppCompatActivity() {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    // S1045: this screen does not extend BaseActivity (pure rendering, no ViewBinding generics), so it
    // cannot use BaseActivity.isSensitiveScreen(). S1195: the setting now arrives through this ViewModel
    // rather than a repository injected into the Activity.
    private val viewModel: CompanionQrShareViewModel by viewModels()

    private lateinit var binding: ActivityCompanionQrShareBinding
    private val hintManager by lazy { OneTimeHintManager(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // S1045: secure-first - protect the credential QR before any frame renders; the settings
        // collector below clears the flag only when the user has disabled the protection.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivityCompanionQrShareBinding.inflate(layoutInflater)
        setContentView(binding.root)

        collectOnLifecycle(viewModel.secureSensitiveScreens) { secureSensitiveScreens ->
            if (secureSensitiveScreens) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }

        val payload = intent.getStringExtra(EXTRA_PAYLOAD).orEmpty()
        val resourceName = intent.getStringExtra(EXTRA_RESOURCE_NAME).orEmpty()
        val passwordIncluded = intent.getBooleanExtra(EXTRA_PASSWORD_INCLUDED, true)

        binding.tvQrResourceName.text = resourceName
        binding.tvQrNoPasswordNote.visibility = if (passwordIncluded) View.GONE else View.VISIBLE
        binding.btnQrClose.setOnClickListener { finish() }
        hintManager.bind(
            hintId = OneTimeHintIds.COMPANION_QR_SHARE,
            container = binding.layoutQrHint,
            closeButton = binding.btnDismissQrHint,
            focusFallback = { binding.btnQrClose },
        )

        renderQr(payload)
    }

    private fun renderQr(payload: String) {
        val metrics = resources.displayMetrics
        val size = (min(metrics.widthPixels, metrics.heightPixels) * QR_SIZE_FRACTION)
            .toInt()
            .coerceIn(QR_SIZE_MIN_PX, QR_SIZE_MAX_PX)
        lifecycleScope.launch {
            try {
                binding.imgQr.setImageBitmap(QrCodeEncoder.encodeOffMain(payload, size))
            } catch (e: WriterException) {
                failEncode(e)
            } catch (e: IllegalArgumentException) {
                failEncode(e)
            }
        }
    }

    // Expected when a payload is too dense to fit a scannable QR - user-facing recovery, not a crash.
    private fun failEncode(e: Exception) {
        Timber.w(e, "QR encode failed")
        Toast.makeText(this, R.string.companion_qr_share_encode_failed, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        const val EXTRA_PAYLOAD = "extra_qr_payload"
        const val EXTRA_RESOURCE_NAME = "extra_qr_resource_name"
        const val EXTRA_PASSWORD_INCLUDED = "extra_qr_password_included"

        private const val QR_SIZE_FRACTION = 0.7
        private const val QR_SIZE_MIN_PX = 320
        private const val QR_SIZE_MAX_PX = 720

        fun createIntent(
            context: Context,
            payload: String,
            resourceName: String,
            passwordIncluded: Boolean
        ): Intent = Intent(context, CompanionQrShareActivity::class.java)
            .putExtra(EXTRA_PAYLOAD, payload)
            .putExtra(EXTRA_RESOURCE_NAME, resourceName)
            .putExtra(EXTRA_PASSWORD_INCLUDED, passwordIncluded)
    }
}
