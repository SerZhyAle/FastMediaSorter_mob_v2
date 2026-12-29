package com.sza.fastmediasorter.ui.companionimport.qr

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.databinding.ActivityCompanionQrScanBinding
import com.sza.fastmediasorter.domain.model.PermissionTask
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintIds
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintManager
import com.sza.fastmediasorter.ui.common.permissions.permissionRationaleShort
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import timber.log.Timber

/**
 * S0988: camera QR scan for the companion `.fmscfg` import. Decodes a QR into the raw payload string
 * and returns it via [EXTRA_PAYLOAD]; the caller (AddResource) feeds it to the existing
 * [com.sza.fastmediasorter.data.companion.CompanionConfigParser] and import use-case, so this screen
 * is transport-neutral (it never inspects the string). CAMERA is already declared app-wide (S0359);
 * this only requests the runtime grant. Injects nothing - it purely returns a string.
 */
class CompanionQrScanActivity : AppCompatActivity() {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    private lateinit var binding: ActivityCompanionQrScanBinding
    private val session by lazy { QrScanSessionManager(this) }
    private val hintManager by lazy { OneTimeHintManager(this) }
    private var torchOn = false
    private var finishedWithResult = false

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) startScan() else denyAndFinish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityCompanionQrScanBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Preserve horizontal layout padding while respecting status/navigation bars and display cutouts.
        binding.layoutQrHint.applySystemBarInsetPadding(applyBottom = false)
        binding.layoutQrControls.applySystemBarInsetPadding(applyTop = false)

        binding.btnQrCancel.setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }
        binding.btnQrTorch.setOnClickListener { toggleTorch() }
        hintManager.bind(
            hintId = OneTimeHintIds.COMPANION_QR_SCAN,
            container = binding.layoutQrHint,
            closeButton = binding.btnDismissQrHint,
            focusFallback = { binding.btnQrCancel },
        )

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startScan()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startScan() {
        session.bind(binding.qrPreview) { payload -> onPayload(payload) }
    }

    /** Runs on the analyzer thread; hop to main before touching the result/finish. */
    private fun onPayload(payload: String) {
        runOnUiThread {
            if (finishedWithResult) return@runOnUiThread
            finishedWithResult = true
            // The length only: a companion code carries the server password.
            Timber.i("QR scan: code read, %d chars", payload.length)
            setResult(RESULT_OK, Intent().putExtra(EXTRA_PAYLOAD, payload))
            finish()
        }
    }

    private fun toggleTorch() {
        torchOn = !torchOn
        session.setTorch(torchOn)
        binding.btnQrTorch.setIconResource(
            if (torchOn) R.drawable.ic_camera_flash_on else R.drawable.ic_camera_flash_off
        )
    }

    private fun denyAndFinish() {
        Timber.i("QR scan: camera permission denied")
        val message = permissionRationaleShort(Manifest.permission.CAMERA, PermissionTask.QR_PAIRING)
        // No rationale right after a refusal means the system will not prompt again.
        if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            cancelAndFinish()
        } else {
            showSettingsDialog(message)
        }
    }

    private fun showSettingsDialog(message: String) {
        // Cancel and click listeners, not a dismiss listener: the dismiss on destroy must not finish.
        MaterialAlertDialogBuilder(this)
            .setMessage(message)
            .setPositiveButton(R.string.perm_btn_open_system_settings) { _, _ ->
                PermissionHelper.launchAppDetailsSettings(this)
                cancelAndFinish()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> cancelAndFinish() }
            .setOnCancelListener { cancelAndFinish() }
            .showBoundTo(this)
    }

    private fun cancelAndFinish() {
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        // The cancel button and system back both end here; a rotation is not the end of a scan.
        if (isFinishing && !finishedWithResult) {
            Timber.i("QR scan: closed without a code")
        }
        session.unbind()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PAYLOAD = "extra_qr_payload"

        fun createIntent(context: Context): Intent =
            Intent(context, CompanionQrScanActivity::class.java)
    }
}
