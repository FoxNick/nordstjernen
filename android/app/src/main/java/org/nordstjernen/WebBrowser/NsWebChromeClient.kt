/* Nordstjernen — WebView-shaped chrome callbacks for NsWebView. */

package org.nordstjernen.WebBrowser

/**
 * Mirror of the android.webkit.WebChromeClient surface, typed against
 * [NsWebView]. Progress and title arrive like WebView's; capability prompts
 * (WebGL, camera) replace onPermissionRequest with a decision callback.
 */
open class NsWebChromeClient {

    open fun onProgressChanged(view: NsWebView, newProgress: Int) {}

    open fun onReceivedTitle(view: NsWebView, title: String) {}

    /** `kind` is "webgl" or "camera"; call `allow(bool)` once with the answer. */
    open fun onPermissionRequest(
        view: NsWebView,
        kind: String,
        origin: String,
        allow: (Boolean) -> Unit,
    ) {}
}
