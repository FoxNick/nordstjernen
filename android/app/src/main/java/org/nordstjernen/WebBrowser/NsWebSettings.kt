/* Nordstjernen — WebView-shaped settings for NsWebView. */

package org.nordstjernen.WebBrowser

/**
 * The WebView settings subset the engine can honour. JavaScript is always on
 * (the engine has no runtime toggle), zoom is always the built-in
 * pinch/double-tap of [PageView], and `userAgentString`/`desktopMode`
 * switch the same mobile/desktop page preference the host app exposes.
 */
class NsWebSettings internal constructor(private val onChanged: () -> Unit) {

    var userAgentString: String = USER_AGENT_MOBILE
        set(value) {
            field = value
            desktopMode = value.contains("mobile", ignoreCase = true)
        }

    var desktopMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            onChanged()
        }

    var javaScriptEnabled: Boolean = true

    var builtInZoomControls: Boolean = true

    var displayZoomControls: Boolean = false

    var useWideViewPort: Boolean = false

    companion object {
        const val USER_AGENT_MOBILE = "nordstjernen-mobile"
        const val USER_AGENT_DESKTOP = "nordstjernen-desktop"
    }
}
