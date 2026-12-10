/* Nordstjernen — WebView-shaped client callbacks for NsWebView. */

package org.nordstjernen.WebBrowser

import android.graphics.Bitmap

/**
 * Mirror of the android.webkit.WebViewClient surface, typed against
 * [NsWebView] so an embedder's navigation policy transfers with minimal
 * edits: override the same methods, returning the same values.
 */
open class NsWebViewClient {

    /**
     * Return true to take over the navigation yourself (the facade will not
     * load it), false to let the engine follow it.
     */
    open fun shouldOverrideUrlLoading(view: NsWebView, url: String): Boolean = false

    open fun onPageStarted(view: NsWebView, url: String, favicon: Bitmap?) {}

    open fun onPageFinished(view: NsWebView, url: String) {}

    open fun onReceivedError(view: NsWebView, url: String, description: String) {}

    open fun onHttpSecurityChanged(view: NsWebView, security: Int) {}
}
