package com.sza.fastmediasorter.ui.player.helpers

import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.sza.fastmediasorter.util.createWebViewOrNull
import io.documentnode.epub4j.domain.Book
import timber.log.Timber

/** WebView configuration, asset interception, and full destroy/clean-up for [EpubViewerManager]. */
internal class EpubWebViewLifecycle(
    // S0380: root + safeViews seam instead of ActivityPlayerUnifiedBinding (works on trimmed layouts).
    // S1549: var so a host that re-inflates its layout can re-point this lifecycle (see [rebindLayoutRoot]).
    private var root: View,
    private val safeViews: PlayerBindingSafeViews,
    private val resourceContentHelper: EpubResourceContentHelper,
    private val selectionBridge: EpubViewerManager.EpubSelectionBridge,
    private val onPageRendered: () -> Unit,
    private val swipeGestureProvider: () -> android.view.GestureDetector,
    private val bookProvider: () -> Book?,
    // S0704: non-null only in the unified player; null in the document standalone (direct write).
    private val loadingIndicatorCoordinator: PlayerLoadingIndicatorCoordinator? = null,
) {
    private var webView: WebView? = null

    fun current(): WebView? = webView

    /**
     * S1549: move the live WebView into the re-inflated hierarchy. Re-creating it would reload the
     * book and lose the reading position, so the instance is detached from the discarded container
     * and added to the new one; [safeViews] is re-pointed by the owning viewer before this runs.
     */
    fun rebindLayoutRoot(newRoot: View) {
        root = newRoot
        val wv = webView ?: return
        (wv.parent as? android.view.ViewGroup)?.removeView(wv)
        safeViews.epubWebView.addView(
            wv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    /** Null when the device has no usable WebView provider. */
    fun getOrCreate(): WebView? = webView ?: create()

    private fun create(): WebView? {
        val container = safeViews.epubWebView
        return container.context.createWebViewOrNull("EPUB reader")?.also { wv ->
            container.addView(
                wv,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            webView = wv
            configure(wv)
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun configure(wv: WebView) {
        wv.settings.javaScriptEnabled = true
        wv.settings.loadWithOverviewMode = true
        wv.settings.useWideViewPort = true
        wv.settings.builtInZoomControls = true
        wv.settings.displayZoomControls = false
        wv.settings.setSupportZoom(true)
        wv.isLongClickable = true
        wv.isClickable = true
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.setOnLongClickListener(null)
        wv.addJavascriptInterface(selectionBridge, "EpubSelectionBridge")
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // S0704: page rendered = EPUB_LOAD complete (the deterministic hide site). Posted so
                // the hide lands after the WebView's own layout pass. Coordinator when present
                // (unified player), else a direct write (document standalone).
                val progress = safeViews.playerProgressBar
                val coord = loadingIndicatorCoordinator
                if (coord != null) {
                    progress.post { coord.hide(LoadingSource.EPUB_LOAD) }
                } else {
                    progress.post { progress.isVisible = false }
                }
                onPageRendered()
            }
            override fun shouldInterceptRequest(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
            ): android.webkit.WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (url.startsWith("file:///android_asset/")) {
                    val resourcePath = url.removePrefix("file:///android_asset/")
                    val book = bookProvider()
                    if (book != null) {
                        resourceContentHelper.assetResponse(resourcePath, book)?.let { return it }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
        wv.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) v.performClick()
            swipeGestureProvider().onTouchEvent(event)
            false
        }
    }

    /** Load "about:blank" - safely (Quest WebView throws SecurityException). */
    fun loadBlank() {
        try {
            webView?.loadUrl("about:blank")
        } catch (e: SecurityException) {
            Timber.w("EpubWebViewLifecycle: about:blank denied (Quest/HorizonOS) - ignored")
        }
    }

    /** Detach + destroy WebView; clear WebViewDatabase HTTP-auth credentials (ML-010). */
    fun destroyAndClear() {
        webView?.let { wv ->
            try {
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.clearCache(true)
                wv.destroy()
            } catch (e: Exception) {
                Timber.e(e, "EpubWebViewLifecycle: Error destroying WebView")
            }
        }
        try {
            android.webkit.WebViewDatabase.getInstance(root.context).clearHttpAuthUsernamePassword()
        } catch (e: Exception) {
            Timber.e(e, "EpubWebViewLifecycle: Error clearing WebViewDatabase credentials (ML-010)")
        }
        webView = null
    }
}
