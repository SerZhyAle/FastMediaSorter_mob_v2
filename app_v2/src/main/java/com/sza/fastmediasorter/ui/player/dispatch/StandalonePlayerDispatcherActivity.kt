package com.sza.fastmediasorter.ui.player.dispatch

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.ui.player.DefaultPlayerProbe
import com.sza.fastmediasorter.ui.player.standalone.AudioStandaloneActivity
import com.sza.fastmediasorter.ui.player.standalone.DocumentStandaloneActivity
import com.sza.fastmediasorter.ui.player.standalone.PhotoVideoStandaloneActivity
import com.sza.fastmediasorter.ui.player.standalone.TextStandaloneActivity
import com.sza.fastmediasorter.utils.queryDisplayName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * S0380: no-UI trampoline for external intents that carry no MIME type or a generic wildcard
 * (`* / *`). It resolves the real media family from the URI (MIME via ContentResolver + filename
 * extension) and forwards to the matching specialized activity, so a typeless intent never loads
 * the heavy media SDKs (ExoPlayer / Glide / PDF / WebView) just to pick a viewer. It renders
 * nothing itself (translucent theme, never inflates a layout) and finishes right after forwarding.
 *
 * S3750: the MIME and display-name lookups reach the provider, which for a cloud DocumentsProvider
 * can block for seconds, so they run on IO. That is legal only because the manifest theme is
 * translucent: a NoDisplay activity must finish before onResume and could not wait for them.
 */
@SuppressLint("UnsafeIntentLaunch")
class StandalonePlayerDispatcherActivity : ComponentActivity() {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uri = extractUri(intent)
        if (uri == null) {
            Toast.makeText(this, R.string.error_opening_file_simple, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (DefaultPlayerProbe.isProbe(uri)) {
            Timber.d("Dispatcher: ignoring default-player probe URI, finishing")
            finish()
            return
        }

        lifecycleScope.launch {
            val mimeType = intent?.type
                ?: withContext(Dispatchers.IO) { runCatching { contentResolver.getType(uri) }.getOrNull() }
            val fileName = contentResolver.queryDisplayName(uri) ?: uri.lastPathSegment
            forward(uri, mimeType, fileName)
        }
    }

    private fun forward(uri: Uri, mimeType: String?, fileName: String?) {
        val target = when (MediaFamilyResolver.resolve(mimeType, fileName)) {
            MediaFamily.PHOTO_VIDEO -> PhotoVideoStandaloneActivity::class.java
            MediaFamily.AUDIO -> AudioStandaloneActivity::class.java
            MediaFamily.DOCUMENT -> DocumentStandaloneActivity::class.java
            MediaFamily.TEXT -> TextStandaloneActivity::class.java
            null -> {
                // Unknown / binary type from a typeless intent: route to the lightest text surface,
                // which shows the explicit unsupported-format message rather than loading any heavy SDK.
                Timber.w("Dispatcher: unresolved media family for mime=$mimeType name=$fileName, routing to text surface")
                TextStandaloneActivity::class.java
            }
        }

        // S0393: normalize the forward to ACTION_VIEW + the resolved URI so the specialized host reads
        // it regardless of the original action (ACTION_SEND_MULTIPLE has no `data`, and the hosts only
        // read `data`/`EXTRA_STREAM`). Carries over type/extras/grants.
        val forward = Intent(intent).apply {
            setClass(this@StandalonePlayerDispatcherActivity, target)
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // The source may revoke its grant before this forward, or the item may be gone: the platform then
        // refuses FLAG_GRANT_READ_URI_PERMISSION for a URI this process holds no grant on.
        try {
            startActivity(forward)
        } catch (e: SecurityException) {
            Timber.w(e, "Dispatcher: no read grant for $uri, nothing to forward")
            Toast.makeText(this, R.string.error_opening_file_simple, Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    private fun extractUri(source: Intent?): Uri? = when (source?.action) {
        Intent.ACTION_SEND ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                source.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                source.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        // S0393: defensive parity with legacy - no manifest filter declares SEND_MULTIPLE today, but if
        // one is ever added, open the first stream URI rather than failing.
        Intent.ACTION_SEND_MULTIPLE ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                source.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.firstOrNull()
            } else {
                @Suppress("DEPRECATION")
                source.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.firstOrNull()
            }
        else -> source?.data
    }
}
