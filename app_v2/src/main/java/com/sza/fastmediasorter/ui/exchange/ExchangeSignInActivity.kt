package com.sza.fastmediasorter.ui.exchange

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringCodec
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeIntakeLaunchers
import com.sza.fastmediasorter.ui.exchange.helpers.MyDevicesDialogManager
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.queryDisplayName
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject

/**
 * S4155: exported receiver for exchange connection strings - `.fmsexch` file (ACTION_VIEW) or shared text
 * (ACTION_SEND). A transparent host (like CompanionConfigImportActivity): shows the same quick sign-in dialog
 * with intake block, server summary and fields prefilled from the string.
 *
 * It only fills the form; nothing is saved without the user entering their password and tapping "Sign in".
 */
@AndroidEntryPoint
class ExchangeSignInActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private val viewModel: MyDevicesViewModel by viewModels()

    // Eager on purpose: registerForActivityResult throws once the lifecycle has reached STARTED, so the
    // launchers cannot wait for the first use of `dialogs` (a late onNewIntent or state render would hit it).
    private val launchers: ExchangeIntakeLaunchers = ExchangeIntakeLaunchers(
        this,
        onText = { text -> dialogs.applyIntakeText(text) },
        onFile = { result -> dialogs.applyIntakeFile(result) },
        readUri = { uri -> viewModel.readConnectionFile(contentResolver, uri) },
    )
    private val dialogs: MyDevicesDialogManager by lazy {
        MyDevicesDialogManager(this, viewModel, launchers)
    }

    private val openMyDevicesOnSuccess: Boolean
        get() = intent?.getBooleanExtra(EXTRA_OPEN_MY_DEVICES, true) ?: true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }

        collectOnLifecycle(viewModel.signIn) { state ->
            if (state is ExchangeSignInState.Done) {
                finishAfterSignIn(state)
            } else {
                dialogs.renderSignIn(state)
            }
        }

        handleIncomingIntent(intent)
    }

    private fun finishAfterSignIn(state: ExchangeSignInState.Done) {
        if (openMyDevicesOnSuccess) {
            dialogs.dismissSignInQuietly()
            // Stay in the calling task so Back from My devices returns directly to the launching app.
            startActivity(
                MyDevicesActivity.createPostSignInIntent(
                    context = this,
                    endpoint = state.endpoint.toString(),
                    identity = state.entryIdentity,
                    registered = state.registered,
                    askRemoteControl = state.askRemoteControl,
                )
            )
        } else {
            dialogs.renderSignIn(state)
            setResult(
                RESULT_OK,
                Intent().putExtra(EXTRA_ASK_REMOTE_CONTROL, state.askRemoteControl),
            )
        }
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) {
            finish()
            return
        }

        when (intent.action) {
            Intent.ACTION_VIEW -> handleViewIntent(intent.data)
            Intent.ACTION_SEND -> handleSendIntent(intent.getStringExtra(Intent.EXTRA_TEXT))
            ACTION_SIGN_IN_PREFILL -> handlePrefillIntent(intent)
            else -> {
                dialogs.showSignIn(onDismiss = { finish() })
            }
        }
    }

    private fun handleViewIntent(uri: Uri?) {
        if (uri == null) {
            finish()
            return
        }
        lifecycleScope.launch {
            if (LinkDeviceActivity.isLinkFile(contentResolver, uri, ioDispatcher)) {
                startActivity(LinkDeviceActivity.createIncomingLinkIntent(this@ExchangeSignInActivity, uri))
                finish()
                return@launch
            }
            dialogs.showSignIn(onDismiss = { finish() })
            val result = viewModel.readConnectionFile(contentResolver, uri)
            dialogs.applyIntakeFile(result)
        }
    }

    // A refused or empty share still opens the form: the refusal message is the only feedback a share gives,
    // and a silent finish() looks like the app did not receive the text at all.
    private fun handleSendIntent(text: String?) {
        dialogs.showSignIn(onDismiss = { finish() })
        dialogs.applyIntakeText(text?.trim().orEmpty())
    }

    private fun handlePrefillIntent(intent: Intent) {
        val raw = intent.getStringExtra(EXTRA_CONNECTION_STRING)
        dialogs.showSignIn(onDismiss = { finish() })
        if (!raw.isNullOrBlank()) {
            dialogs.applyIntakeText(raw)
        }
    }

    companion object {
        const val ACTION_SIGN_IN_PREFILL = "com.sza.fastmediasorter.action.EXCHANGE_SIGN_IN"
        const val EXTRA_CONNECTION_STRING = "extra_connection_string"
        const val EXTRA_OPEN_MY_DEVICES = "extra_open_my_devices"
        const val EXTRA_ASK_REMOTE_CONTROL = "extra_ask_remote_control"
        private const val SNIFF_HEADER_BYTES = 32
        private const val FILE_EXTENSION_DOT = ".${ExchangeConnectionStringCodec.FILE_EXTENSION}"

        fun createIntent(
            context: Context,
            connectionString: String? = null,
            openMyDevicesOnSuccess: Boolean = true,
        ): Intent = Intent(context, ExchangeSignInActivity::class.java).apply {
            putExtra(EXTRA_OPEN_MY_DEVICES, openMyDevicesOnSuccess)
            if (connectionString != null) {
                action = ACTION_SIGN_IN_PREFILL
                putExtra(EXTRA_CONNECTION_STRING, connectionString)
            }
        }

        internal fun createIncomingFileIntent(context: Context, uri: Uri): Intent =
            Intent(context, ExchangeSignInActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

        internal suspend fun isExchangeConnectionFile(
            contentResolver: ContentResolver,
            uri: Uri,
            ioDispatcher: CoroutineDispatcher,
        ): Boolean {
            val name = contentResolver.queryDisplayName(uri, ioDispatcher) ?: uri.lastPathSegment.orEmpty()
            if (name.endsWith(FILE_EXTENSION_DOT, ignoreCase = true)) return true
            return withContext(ioDispatcher) { hasExchangeHeader(contentResolver, uri) }
        }

        private fun hasExchangeHeader(contentResolver: ContentResolver, uri: Uri): Boolean = try {
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(SNIFF_HEADER_BYTES)
                var total = 0
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read <= 0) break
                    total += read
                }
                total > 0 && ExchangeConnectionStringCodec.looksLikeConnectionString(
                    String(buffer, 0, total, Charsets.UTF_8),
                )
            } ?: false
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
