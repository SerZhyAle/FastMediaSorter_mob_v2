package com.sza.fastmediasorter.ui.companionimport

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.sza.core.exchange.circle.CircleLinkCodec
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.data.companion.CompanionConfigDto
import com.sza.fastmediasorter.ui.companionimport.helpers.CompanionConfigImportManager
import com.sza.fastmediasorter.ui.exchange.ExchangeSignInActivity
import com.sza.fastmediasorter.ui.exchange.LinkDeviceActivity
import com.sza.fastmediasorter.ui.streams.StreamsActivity
import com.sza.fastmediasorter.util.showBoundToHost
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * S0984/FMSAND-6128: sole `content://` `application/octet-stream` and typed `content://` `.fmslink`
 * VIEW intake host, plus `.fmscfg` vendor MIME and `file://` imports. Dispatches `.fmsbcast`,
 * `.fmslink`, `.fmsexch`, and `.fmscfg` internally so "Open with" shows Fast Media Sorter once.
 * A transparent host: only the confirm/result dialogs are visible; garbage is rejected by the parser.
 *
 * Kept separate from [com.sza.fastmediasorter.ui.resourceimport.ResourceImportActivity] so the
 * `.fmscfg` (JSON) and `.fmsr` (XML) contracts stay decoupled.
 */
@AndroidEntryPoint
class CompanionConfigImportActivity : AppCompatActivity() {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject
    lateinit var importManager: CompanionConfigImportManager

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    // Held so a recreation (or finish) dismisses it instead of leaking the window.
    private var activeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only start the import flow once. On recreation (or process restore) do not re-parse and
        // re-confirm - that risks a duplicate import; the user can re-open the attachment instead.
        val firstStart = savedInstanceState == null
        val uri = if (firstStart) resolveUri() else null
        if (uri == null) {
            if (firstStart) {
                Timber.w("CompanionConfigImportActivity: no URI in intent (action=%s)", intent?.action)
            }
            finish()
            return
        }
        lifecycleScope.launch {
            val mimeType = intent?.type
            when {
                importManager.isBroadcastDescriptor(contentResolver, uri) -> forwardToStreamsImport(uri)
                mimeType.equals(CircleLinkCodec.MEDIA_TYPE, ignoreCase = true) ||
                    LinkDeviceActivity.isLinkFile(contentResolver, uri, ioDispatcher) -> {
                    startActivity(LinkDeviceActivity.createIncomingLinkIntent(this@CompanionConfigImportActivity, uri))
                    finish()
                }
                ExchangeSignInActivity.isExchangeConnectionFile(contentResolver, uri, ioDispatcher) -> {
                    startActivity(
                        ExchangeSignInActivity.createIncomingFileIntent(this@CompanionConfigImportActivity, uri),
                    )
                    finish()
                }
                else -> loadAndConfirm(uri)
            }
        }
    }

    /** S3052: same-uid hand-off, so the descriptor reaches the streams import instead of the config parser. */
    private fun forwardToStreamsImport(uri: Uri) {
        val forwarded = Intent(this, StreamsActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(forwarded)
        finish()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun resolveUri(): Uri? = when (intent?.action) {
        Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        else -> intent?.data
    }

    private suspend fun loadAndConfirm(uri: Uri) {
        importManager.readConfig(contentResolver, uri).fold(
            onSuccess = { dto ->
                // S4649, Q2: the import refuses a config without an acceptable fingerprint whole
                // (FMSCFG 2.6 C2), so the confirm dialog refuses before it opens instead of warning
                // about a server the import would reject anyway.
                if (importManager.hasAcceptableFingerprint(dto)) {
                    showConfirmDialog(dto)
                } else {
                    showResultAndFinish(
                        getString(R.string.companion_import_fingerprint_error),
                        R.string.companion_import_failed_title
                    )
                }
            },
            onFailure = { e ->
                showResultAndFinish(
                    getString(importManager.rejectionMessageRes(e)),
                    R.string.companion_import_failed_title
                )
            }
        )
    }

    private fun showConfirmDialog(dto: CompanionConfigDto) {
        val host = dto.accessPaths?.firstOrNull()?.host.orEmpty()
        val name = dto.resourceName ?: host
        val view = layoutInflater.inflate(R.layout.dialog_companion_import_confirm, null, false)
        view.findViewById<TextView>(R.id.textImportSummary).text =
            getString(R.string.companion_import_confirm_message, name, host, dto.roots?.size ?: 0)
        val needsPassword = dto.password.isNullOrBlank()
        val passwordLayout = view.findViewById<TextInputLayout>(R.id.layoutImportPassword)
        val passwordField = view.findViewById<TextInputEditText>(R.id.editImportPassword)
        if (needsPassword) passwordLayout.visibility = View.VISIBLE

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.companion_import_title)
            .setView(view)
            .setPositiveButton(R.string.companion_import_action, null)
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create()
        // Custom positive handler so a blank password does not dismiss the dialog and does not clobber
        // an existing stored credential with an empty one on import.
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val entered = passwordField.text?.toString().orEmpty()
                if (needsPassword && entered.isBlank()) {
                    passwordLayout.error = getString(R.string.companion_import_password_required)
                } else {
                    dialog.dismiss()
                    runImport(if (needsPassword) dto.copy(password = entered) else dto)
                }
            }
        }
        activeDialog = dialog
        dialog.showBoundToHost(this@CompanionConfigImportActivity)
    }

    private fun runImport(dto: CompanionConfigDto) {
        lifecycleScope.launch {
            importManager.import(dto).fold(
                onSuccess = { result ->
                    showResultAndFinish(
                        getString(R.string.companion_import_success, result.resourceNames.joinToString(), result.host),
                        R.string.companion_import_title
                    )
                },
                onFailure = { e ->
                    Timber.e(e, "Companion import from incoming intent failed")
                    showResultAndFinish(
                        getString(importManager.failureMessageRes(e)),
                        R.string.companion_import_failed_title
                    )
                }
            )
        }
    }

    // The title is the outcome: a refusal under the confirm dialog's own title read as no result at all.
    private fun showResultAndFinish(message: String, @StringRes titleRes: Int) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setMessage(message)
            .setPositiveButton(R.string.ok) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create()
        activeDialog = dialog
        dialog.showBoundToHost(this@CompanionConfigImportActivity)
    }
}
