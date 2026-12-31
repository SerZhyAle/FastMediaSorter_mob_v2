package com.sza.fastmediasorter.ui.launcher.gadget

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.GadgetLauncherYoutubeBinding
import com.sza.fastmediasorter.util.addWebViewOrNotice
import com.sza.fastmediasorter.util.resolveActivityCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import timber.log.Timber
import javax.inject.Inject

/**
 * S2235: YouTube launcher frame gadget.
 * Displays embedded YouTube (https://m.youtube.com) in a WebView frame within desktop cell.
 */
class YouTubeGadget @Inject constructor() : LauncherGadget {

    override val key: String = LauncherGadgetRegistry.KEY_YOUTUBE
    override val defaultSpanW: Int = DEFAULT_SPAN_W
    override val defaultSpanH: Int = DEFAULT_SPAN_H
    override val minSpanW: Int = MIN_SPAN_W
    override val minSpanH: Int = MIN_SPAN_H
    override val labelRes: Int = R.string.launcher_gadget_youtube
    override val iconRes: Int = R.drawable.ic_youtube
    override val requiresResourceParam: Boolean = false

    override fun isAvailable(): Boolean = true

    override fun createView(container: FrameLayout, host: LauncherGadgetHost, param: String?): View =
        YouTubeGadgetView(container.context)

    private companion object {
        const val DEFAULT_SPAN_W = 3
        const val DEFAULT_SPAN_H = 2
        const val MIN_SPAN_W = 2
        const val MIN_SPAN_H = 2
    }
}

@SuppressLint("SetJavaScriptEnabled")
private class YouTubeGadgetView(context: Context) : LauncherGadgetView(context) {

    private val binding = GadgetLauncherYoutubeBinding.inflate(LayoutInflater.from(context), this)
    private var isLoaded = false
    private var webView: WebView? = null

    init {
        contentDescription = context.getString(R.string.launcher_gadget_youtube)
        val installedIcon = try {
            context.packageManager.getApplicationIcon("com.google.android.youtube")
        } catch (_: Exception) {
            null
        }
        if (installedIcon != null) {
            binding.gadgetYouTubeIcon.setImageDrawable(installedIcon)
        } else {
            binding.gadgetYouTubeIcon.setImageResource(R.drawable.ic_youtube)
        }
        setupWebView()
        binding.gadgetYouTubeRefresh.setOnClickListener {
            binding.gadgetYouTubeProgress.isVisible = true
            webView?.reload()
        }
        binding.gadgetYouTubeOpen.setOnClickListener {
            openExternal(context, webView?.url ?: TARGET_URL)
        }
    }

    private fun setupWebView() {
        val web = binding.gadgetYouTubeWebHost.addWebViewOrNotice("YouTubeGadget") ?: return
        webView = web
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.gadgetYouTubeProgress.isVisible = true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.gadgetYouTubeProgress.isVisible = false
                isLoaded = true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    binding.gadgetYouTubeProgress.isVisible = false
                }
            }
        }
    }

    override suspend fun CoroutineScope.onActive() {
        if (!isLoaded) {
            binding.gadgetYouTubeProgress.isVisible = true
            webView?.loadUrl(TARGET_URL)
        } else {
            webView?.onResume()
        }
        try {
            awaitCancellation()
        } finally {
            webView?.onPause()
        }
    }

    override fun onDetachedFromWindow() {
        webView?.run {
            stopLoading()
            onPause()
            destroy()
        }
        webView = null
        super.onDetachedFromWindow()
    }

    private fun openExternal(context: Context, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (context.packageManager.resolveActivityCompat(intent) != null) {
            runCatching { context.startActivity(intent) }
                .onFailure { Timber.w(it, "YouTube gadget: failed to open external url=%s", url) }
        }
    }

    companion object {
        private const val TARGET_URL = "https://m.youtube.com"
    }
}
