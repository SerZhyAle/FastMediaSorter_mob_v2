package com.sza.fastmediasorter.ui.exchange

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.exchange.CircleLocalSealResult
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverRequest
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverValidation
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.util.getApplicationInfoCompat
import com.sza.fastmediasorter.util.showBoundTo
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException

/**
 * Exported transparent host handling `com.sza.action.CIRCLE_LOCAL_HANDOVER` from another family app on the
 * same phone (ADR-2 of FMSAND-6050, DEVICE-EXCHANGE 1.43 items IU/IX).
 *
 * Uses no `sharedUserId`, no signature permission, and no certificate allowlist. Every sealing act requires
 * a valid `callingActivity` (framework-guaranteed sender package) and explicit P8 user confirmation naming
 * the caller's app label. Only the sealed `circle-join:<linkId>` box and inviter `(deviceId, e2eKey)` are
 * returned; `circleSecret` and private keys never enter Intents or logs.
 */
@AndroidEntryPoint
class CircleLocalHandoverActivity : AppCompatActivity() {

    private val viewModel: CircleLocalHandoverViewModel by viewModels()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val callerPackage = callingActivity?.packageName
        if (callerPackage.isNullOrBlank()) {
            Timber.i("CircleLocalHandoverActivity: rejected call without callingActivity")
            finishCanceled()
            return
        }
        val request = parseRequest(intent)
        if (request == null) {
            finishCanceled()
            return
        }
        val callerLabel = resolveAppLabel(callerPackage, request.joinerDisplayName)
        lifecycleScope.launch {
            val inviterEntry = viewModel.findInviterEntry(request.serverScope)
            if (inviterEntry == null) {
                Timber.i("CircleLocalHandoverActivity: no eligible personal-mode entry for handover")
                finishCanceled()
                return@launch
            }
            if (!isDestroyed && !isFinishing) {
                showConfirmationDialog(inviterEntry, request, callerLabel)
            }
        }
    }

    private fun parseRequest(incoming: Intent?): CircleLocalHandoverRequest? {
        val extras = incoming?.takeIf { it.action == CircleLocalHandoverContract.ACTION }?.extras
        val validation = extras?.let {
            CircleLocalHandoverContract.validateRequest(
                formatVersion = incoming.getIntExtra(CircleLocalHandoverContract.EXTRA_FORMAT_VERSION, 0),
                joinerDeviceId = incoming.getStringExtra(CircleLocalHandoverContract.EXTRA_JOINER_DEVICE_ID),
                joinerE2eKey = incoming.getStringExtra(CircleLocalHandoverContract.EXTRA_JOINER_E2E_KEY),
                joinerDisplayName = incoming.getStringExtra(CircleLocalHandoverContract.EXTRA_JOINER_DISPLAY_NAME),
                joinerCapabilities = incoming.getStringArrayListExtra(
                    CircleLocalHandoverContract.EXTRA_JOINER_CAPABILITIES,
                ),
                serverScope = incoming.getStringExtra(CircleLocalHandoverContract.EXTRA_SERVER_SCOPE),
                extraKeys = it.keySet().orEmpty(),
                needsEnroll = incoming.getBooleanExtra(CircleLocalHandoverContract.EXTRA_NEEDS_ENROLL, false),
            )
        }
        return when (validation) {
            is CircleLocalHandoverValidation.ValidRequest -> validation.request
            is CircleLocalHandoverValidation.Invalid -> {
                Timber.i("CircleLocalHandoverActivity: invalid request reason=%s", validation.reason)
                null
            }
            is CircleLocalHandoverValidation.ValidResponse, null -> null
        }
    }

    private fun showConfirmationDialog(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
        callerLabel: String,
    ) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.link_local_handover_confirm_title, callerLabel))
            .setMessage(getString(R.string.link_local_handover_confirm_body, callerLabel))
            .setPositiveButton(R.string.link_local_handover_allow) { _, _ ->
                sealAndReturn(entry, request, callerLabel)
            }
            .setNegativeButton(R.string.link_decline) { _, _ ->
                finishCanceled()
            }
            .setOnCancelListener {
                finishCanceled()
            }
            .showBoundTo(this)
    }

    private fun sealAndReturn(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
        callerLabel: String,
    ) {
        lifecycleScope.launch {
            val result = try {
                viewModel.sealForCaller(entry, request, callerLabel)
            } catch (error: IOException) {
                logSealFailureAndCancel(error)
                return@launch
            } catch (error: GeneralSecurityException) {
                logSealFailureAndCancel(error)
                return@launch
            } catch (error: IllegalArgumentException) {
                logSealFailureAndCancel(error)
                return@launch
            } catch (error: SecurityException) {
                logSealFailureAndCancel(error)
                return@launch
            } catch (error: IllegalStateException) {
                error.rethrowIfCancellation()
                logSealFailureAndCancel(error)
                return@launch
            }
            when (result) {
                is CircleLocalSealResult.Sealed -> {
                    val response = result.response
                    val data = Intent().apply {
                        putExtra(CircleLocalHandoverContract.EXTRA_RESULT_FORMAT_VERSION, response.formatVersion)
                        putExtra(CircleLocalHandoverContract.EXTRA_LINK_ID, response.linkId)
                        putExtra(CircleLocalHandoverContract.EXTRA_INVITER_DEVICE_ID, response.inviterDeviceId)
                        putExtra(CircleLocalHandoverContract.EXTRA_INVITER_E2E_KEY, response.inviterE2eKey)
                        putExtra(CircleLocalHandoverContract.EXTRA_JOIN_BOX_JSON, response.joinBoxJson)
                        if (response.formatVersion == CircleLocalHandoverContract.FORMAT_VERSION_V2) {
                            putExtra(CircleLocalHandoverContract.EXTRA_ENDPOINT, response.endpoint)
                            response.certificateFingerprint?.takeIf(String::isNotBlank)?.let {
                                putExtra(CircleLocalHandoverContract.EXTRA_CERTIFICATE_FINGERPRINT, it)
                            }
                            putExtra(CircleLocalHandoverContract.EXTRA_LOGIN, response.login)
                            putExtra(CircleLocalHandoverContract.EXTRA_PAIRING_CODE, response.pairingCode)
                        }
                    }
                    setResult(RESULT_OK, data)
                    finish()
                }
                is CircleLocalSealResult.Refused -> {
                    Timber.i("CircleLocalHandoverActivity: refused handover reason=%s", result.reason)
                    finishCanceled()
                }
            }
        }
    }

    private fun logSealFailureAndCancel(error: Throwable) {
        Timber.w(error, "CircleLocalHandoverActivity: failed sealing handover box")
        finishCanceled()
    }

    private fun resolveAppLabel(packageName: String, fallback: String): String = runCatching {
        val info = packageManager.getApplicationInfoCompat(packageName)
        packageManager.getApplicationLabel(info).toString().trim()
    }.getOrNull()?.takeIf(String::isNotEmpty) ?: fallback

    private fun finishCanceled() {
        setResult(RESULT_CANCELED)
        finish()
    }
}
