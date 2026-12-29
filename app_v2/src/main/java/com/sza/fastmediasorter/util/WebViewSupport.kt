package com.sza.fastmediasorter.util

import android.content.Context
import android.util.AndroidRuntimeException
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.TextView
import com.sza.fastmediasorter.R
import timber.log.Timber

// The WebView provider is a separate system package: disabled, missing or mid-update it makes the
// constructor throw, so no layout may declare a WebView - every instance is created through here.
fun Context.createWebViewOrNull(site: String): WebView? = try {
    WebView(this)
} catch (error: AndroidRuntimeException) {
    Timber.w(error, "%s: WebView provider unavailable", site)
    null
} catch (error: UnsupportedOperationException) {
    Timber.w(error, "%s: WebView not supported on this device", site)
    null
}

/** Puts a new WebView at the bottom of this container's z-order, or a localized notice in its place. */
fun ViewGroup.addWebViewOrNotice(site: String): WebView? {
    val webView = context.createWebViewOrNull(site)
    val content = webView ?: TextView(context).apply {
        setText(R.string.webview_unavailable)
        gravity = Gravity.CENTER
    }
    addView(
        content,
        0,
        ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    )
    return webView
}
