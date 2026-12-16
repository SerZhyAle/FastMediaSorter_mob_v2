package com.sza.fastmediasorter.data.cloud.helpers

import android.content.Context
import android.content.SharedPreferences
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.security.EncryptedPrefsOpener
import com.sza.fastmediasorter.data.identity.transfer.TransferableSignInWriter
import com.sza.fastmediasorter.domain.identity.transfer.TransferableSignInProviderKeys
import com.sza.fastmediasorter.domain.identity.transfer.TransferableSignInRecord
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages Google Drive credentials storage using EncryptedSharedPreferences.
 *
 * S0200 Phase 04c: plaintext fallback removed per strategic §5.1 - Keystore failure now
 * propagates instead of silently downgrading to unencrypted storage. The legacy
 * `serializeAccount(GoogleSignInAccount)` / `deserializeAccount` helpers are deleted; the
 * identity domain owns primary-account persistence in [PrimaryGoogleAccountStore].
 *
 * Holds the encrypted Google Drive credential blobs used by both the legacy single-account
 * storage path and the new AppAuth browser OAuth fallback introduced for Quest / XR.
 */
@Singleton
class GoogleDriveCredentialsManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:ApplicationScope private val appScope: CoroutineScope,
    private val transferWriter: Lazy<TransferableSignInWriter>
) {
    companion object {
        private const val PREFS_NAME = "google_drive_credentials"
        private const val KEY_CREDENTIALS = "credentials"               // Legacy single-account key
        private const val KEY_CREDENTIALS_PREFIX = "credentials_"      // Per-account key prefix

        // Same field name GoogleDriveBrowserAuthManagerImpl writes into the blob it stores.
        private const val BLOB_ACCOUNT_EMAIL = "account_email"
    }

    /**
     * EncryptedSharedPreferences only - never a plaintext fallback (strategic §5.1). A keyset the Keystore master
     * key no longer decrypts is reset once by [EncryptedPrefsOpener]; the refresh token inside was unreadable
     * either way, so the user signs in again instead of the Drive app-data token failing on every call.
     */
    private val prefs: SharedPreferences by lazy { EncryptedPrefsOpener.open(context, PREFS_NAME) }

    /**
     * Save credentials to encrypted storage.
     * Saves both to the legacy single-account key and to the per-account key (keyed by accountEmail).
     */
    fun saveCredentials(credentialsJson: String, accountEmail: String? = null) {
        try {
            val edit = prefs.edit().putString(KEY_CREDENTIALS, credentialsJson)
            if (!accountEmail.isNullOrEmpty()) {
                edit.putString("$KEY_CREDENTIALS_PREFIX$accountEmail", credentialsJson)
            }
            edit.apply()
            Timber.d("Credentials saved successfully (account: ${accountEmail ?: "unknown"})")
        } catch (e: Exception) {
            Timber.e(e, "Failed to save credentials")
        }
        publishTransferableSecret(credentialsJson, accountEmail)
    }

    /**
     * Load stored credentials from encrypted storage.
     * If [accountEmail] is provided, tries the per-account key first, then the legacy single-account
     * blob - but only when that blob names the same account (FMSAND-5674): the single key holds
     * whichever account saved last, and handing it to a request for another account is how an
     * operation ended up running in the wrong one.
     */
    fun loadStoredCredentials(accountEmail: String? = null): String? {
        return try {
            val wanted = accountEmail?.takeIf { it.isNotEmpty() }
            val perAccount = wanted?.let { prefs.getString("$KEY_CREDENTIALS_PREFIX$it", null) }
            perAccount ?: prefs.getString(KEY_CREDENTIALS, null)
                ?.takeIf { wanted == null || blobNamesAccount(it, wanted) }
        } catch (e: Exception) {
            Timber.e(e, "Failed to load credentials")
            null
        }
    }

    /** The browser-route blob carries its account in `account_email`; any other shape names no account. */
    private fun blobNamesAccount(blob: String, accountEmail: String): Boolean = try {
        JSONObject(blob).optString(BLOB_ACCOUNT_EMAIL).equals(accountEmail, ignoreCase = true)
    } catch (e: JSONException) {
        Timber.d(e, "Stored Google Drive blob is not a browser credential")
        false
    }

    /** Clear stored credentials from encrypted storage. */
    fun clearStoredCredentials() {
        try {
            prefs.edit().remove(KEY_CREDENTIALS).apply()
            Timber.d("Credentials cleared")
        } catch (e: Exception) {
            Timber.e(e, "Failed to clear credentials")
        }
        forgetTransferableSecret()
    }

    /**
     * S0200 Phase 05: full wipe - clear the legacy single-account key + every per-account key.
     * Used by [S0200AuthStateWipe] on first launch after the S0200 release.
     */
    fun clearAllCredentials() {
        try {
            val editor = prefs.edit()
            // Drop the legacy single-account blob.
            editor.remove(KEY_CREDENTIALS)
            // Drop every per-account key.
            prefs.all.keys
                .filter { it.startsWith(KEY_CREDENTIALS_PREFIX) }
                .forEach { editor.remove(it) }
            editor.apply()
            Timber.i("all Google Drive credentials cleared from EncryptedSharedPreferences")
        } catch (e: Exception) {
            Timber.e(e, "Failed to clear ALL credentials")
        }
        // A wipe that spares the transferable copy would hand the wiped refresh token to the next
        // device, so the full wipe drops that entry too.
        forgetTransferableSecret()
    }

    /**
     * Mirror the browser-route credential into the transferable record so it survives a migration
     * (S2101). The GMS route stores no refresh token of its own and never reaches here.
     *
     * Fire and forget by design: the transfer write is best-effort and must never affect the
     * credential save the user just completed, so it neither blocks that save nor reports a failure
     * back to it. [TransferableSignInWriter] merges, leaving the other providers' entries intact.
     */
    private fun publishTransferableSecret(credentialsJson: String, accountEmail: String?) {
        appScope.launch {
            transferWriter.get().putEntry(
                TransferableSignInProviderKeys.GOOGLE_DRIVE_BROWSER,
                TransferableSignInRecord.Kind.SECRET,
                mapOf(
                    TransferredCredentialPayload.EMAIL to accountEmail.orEmpty(),
                    TransferredCredentialPayload.CREDENTIALS to credentialsJson
                )
            )
        }
    }

    /** Drop this provider's transferable entry on sign-out; fire and forget for the same reason. */
    private fun forgetTransferableSecret() {
        appScope.launch {
            transferWriter.get().removeEntry(TransferableSignInProviderKeys.GOOGLE_DRIVE_BROWSER)
        }
    }

    /**
     * S0200 Phase 05: snapshot every stored credentials blob for offline revocation.
     * Returns the JSON values (callers will store these in `pending_revocations` table for retry).
     */
    fun snapshotAllCredentialBlobs(): List<String> {
        return try {
            prefs.all
                .filter { (k, _) -> k == KEY_CREDENTIALS || k.startsWith(KEY_CREDENTIALS_PREFIX) }
                .mapNotNull { (_, v) -> v as? String }
        } catch (e: Exception) {
            Timber.e(e, "Failed to snapshot credentials")
            emptyList()
        }
    }

    /** Check if credentials are stored. */
    fun hasStoredCredentials(): Boolean = loadStoredCredentials() != null
}
