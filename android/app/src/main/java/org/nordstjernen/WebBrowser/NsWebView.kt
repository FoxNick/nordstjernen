/* Nordstjernen — drop-in WebView-shaped facade over the native engine. */

package org.nordstjernen.WebBrowser

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import android.util.AttributeSet
import android.util.Log
import android.widget.FrameLayout
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [FrameLayout] hosting the Nordstjernen engine through [PageView] and
 * exposing the commonly used android.webkit.WebView surface: loadUrl /
 * loadDataWithBaseURL / reload, back-forward with saveState/restoreState,
 * evaluateJavascript, find, WebViewClient-style navigation callbacks,
 * WebChromeClient-style progress/title/permission callbacks, downloads and
 * content scrolling. Swap `WebView` for `NsWebView` and retype the client
 * classes; the surrounding code keeps working.
 *
 * Not covered (the engine has no counterpart): HTTP POST bodies, file
 * chooser, geolocation, popup windows, per-origin storage APIs, and
 * per-page plugin settings.
 */
class NsWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "nordstjernen"
        private const val STATE_URL = "ns_url"
        private const val STATE_HISTORY = "ns_history"
        private const val STATE_HISTORY_INDEX = "ns_history_index"
    }

    val settings = NsWebSettings { post { applySettings() } }

    var webViewClient: NsWebViewClient? = null
    var webChromeClient: NsWebChromeClient? = null

    var onLinkLongPress: ((String) -> Unit)?
        get() = pageView.onLinkLongPress
        set(value) { pageView.onLinkLongPress = value }

    var onSelectionStarted: (() -> Unit)?
        get() = pageView.onSelectionStarted
        set(value) { pageView.onSelectionStarted = value }

    var onMediaTapped: ((url: String, isVideo: Boolean) -> Unit)?
        get() = pageView.onMediaTapped
        set(value) { pageView.onMediaTapped = value }

    val pageView = PageView(context)

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val loadGen = AtomicInteger(0)
    private val history = ArrayList<String>()
    private var historyIndex = -1
    private var initialized = false
    private var currentUrl: String? = null
    private var progress = 0
    private var downloadListener: ((url: String, filename: String) -> Unit)? = null
    private var lastFindQuery = ""

    init {
        pageView.layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(pageView)
        pageView.renderScale = resources.displayMetrics.density.toDouble()
        pageView.onNavigate = { url -> navigateFromPage(url) }
        pageView.onDownload = { download -> handleDownload(download) }
        pageView.onWebglPrompt = { origin -> prompt("webgl", origin) }
        pageView.onCameraPrompt = { origin -> prompt("camera", origin) }
        pageView.onViewportWidthChanged = { relayoutForViewport() }
    }

    // --- Loading -------------------------------------------------------------

    fun loadUrl(url: String) {
        val target = url.trim()
        if (target.isEmpty()) return
        pushHistory(target)
        load(history[historyIndex], reuseCurrent = false, fromHistory = false)
    }

    /** Extra headers are accepted for API compatibility; the engine does not send them. */
    fun loadUrl(url: String, additionalHttpHeaders: Map<String, String>) = loadUrl(url)

    /** The engine has no POST path; the URL is loaded with GET. */
    fun postData(url: String, postData: ByteArray) = loadUrl(url)

    fun loadData(data: String, mimeType: String?, encoding: String?) {
        loadDataWithBaseURL(null, data, mimeType, encoding, null)
    }

    fun loadDataWithBaseURL(
        baseUrl: String?,
        data: String,
        mimeType: String?,
        encoding: String?,
        historyUrl: String?,
    ) {
        pushHistory(historyUrl ?: baseUrl ?: "about:blank")
        loadHtml(history[historyIndex], baseUrl ?: "about:blank", data)
    }

    fun reload() {
        currentUrl?.let { load(it, reuseCurrent = true, fromHistory = false) }
    }

    fun stopLoading() {
        loadGen.incrementAndGet()
        progress = 100
        webChromeClient?.onProgressChanged(this, progress)
    }

    private fun loadHtml(url: String, baseUrl: String, html: String) {
        ensureEngine {
            if (!pageView.hasDocument) {
                ioExecutor.execute {
                    val settleMs = NativeBrowser.nativeDefaultSettleMs()
                    val (vw, vh) = viewportCss()
                    val handle = NativeBrowser.nativeOpen(baseUrl, vw, vh, settleMs)
                    val size = if (handle != 0L)
                        NativeBrowser.nativePageSize(handle) else null
                    post {
                        if (handle == 0L || size == null) {
                            if (handle != 0L) NativeBrowser.nativeClose(handle)
                            finishLoad(false, url, null, null, null, fresh = true)
                            return@post
                        }
                        pageView.setDocument(handle, size[0], size[1])
                        loadHtml(url, baseUrl, html)
                    }
                }
                return@ensureEngine
            }
            val gen = loadGen.incrementAndGet()
            currentUrl = url
            pageView.requestFocus()
            setProgress(10)
            webViewClient?.onPageStarted(this, url, null)
            NativeBrowser.nativeSetDesktopMode(settings.desktopMode)
            pageView.renderScale = viewportScale()
            val settleMs = NativeBrowser.nativeDefaultSettleMs()
            ioExecutor.execute {
                val ok = runCatching {
                    NativeBrowser.nativeOpenHtml(pageView.documentHandle, baseUrl,
                        html, viewportCss().first, viewportCss().second, settleMs,
                        false)
                }.getOrDefault(false)
                val size = if (ok) NativeBrowser.nativePageSize(pageView.documentHandle)
                    else null
                post {
                    if (gen != loadGen.get()) return@post
                    if (!ok || size == null) {
                        finishLoad(false, url, null, null, null, fresh = true)
                    } else {
                        finishLoad(true, url, size, url, null, fresh = true)
                    }
                }
            }
        }
    }

    // --- Back-forward ----------------------------------------------------------

    fun goBack(): Boolean {
        if (historyIndex <= 0) return false
        historyIndex--
        load(history[historyIndex], reuseCurrent = true, fromHistory = true)
        return true
    }

    fun goForward(): Boolean {
        if (historyIndex >= history.size - 1) return false
        historyIndex++
        load(history[historyIndex], reuseCurrent = true, fromHistory = true)
        return true
    }

    fun canGoBack(): Boolean = historyIndex > 0

    fun canGoForward(): Boolean = historyIndex in 0 until history.size - 1

    /** Drops the back/forward entries, keeping the current page like WebView. */
    fun clearHistory() {
        val current = currentUrl
        history.clear()
        historyIndex = -1
        if (current != null) {
            history.add(current)
            historyIndex = 0
        }
    }

    fun saveState(outState: Bundle): Bundle? {
        if (history.isEmpty()) return null
        outState.putString(STATE_URL, currentUrl)
        outState.putStringArrayList(STATE_HISTORY, ArrayList(history))
        outState.putInt(STATE_HISTORY_INDEX, historyIndex)
        return outState
    }

    fun restoreState(inState: Bundle): Boolean {
        val saved = inState.getStringArrayList(STATE_HISTORY) ?: return false
        history.clear()
        history.addAll(saved)
        historyIndex = inState.getInt(STATE_HISTORY_INDEX, history.size - 1)
        currentUrl = inState.getString(STATE_URL)
        return historyIndex in 0 until history.size
    }

    // --- Page state ------------------------------------------------------------

    fun getUrl(): String? {
        return currentUrl ?: takeIf { pageView.hasDocument }
            ?.let { NativeBrowser.nativeUrl(pageView.documentHandle) }
    }

    fun getTitle(): String? {
        if (!pageView.hasDocument) return null
        return NativeBrowser.nativeTitle(pageView.documentHandle)
    }

    fun getProgress(): Int = progress

    fun getFavicon(): Bitmap? =
        if (pageView.hasDocument) NativeBrowser.favicon(pageView.documentHandle) else null

    fun security(): Int = pageView.security()

    fun evaluateJavascript(script: String, callback: ((String?) -> Unit)? = null) {
        ioExecutor.execute {
            val h = pageView.documentHandle
            val result = if (h != 0L) runCatching {
                NativeBrowser.nativeEval(h, script)
            }.getOrNull() else null
            post { callback?.invoke(result ?: "null") }
        }
    }

    fun findAllAsync(find: String) {
        lastFindQuery = find
        pageView.find(find, 0) { _, _ -> }
    }

    fun findNext(forward: Boolean) {
        pageView.find(lastFindQuery, if (forward) 1 else 2) { _, _ -> }
    }

    fun clearMatches() {
        lastFindQuery = ""
        pageView.find("", 0) { _, _ -> }
    }

    fun selectAll() = pageView.selectAll()

    fun selectionText(cb: (String?) -> Unit) = pageView.selectionText(cb)

    fun clearSelection() = pageView.clearSelection()

    fun exportPage(path: String, cb: (Boolean) -> Unit) = pageView.exportPage(path, cb)

    // --- Scrolling ---------------------------------------------------------------

    override fun scrollTo(x: Int, y: Int) {
        pageView.scrollContentTo(x, y)
    }

    override fun scrollBy(x: Int, y: Int) {
        pageView.scrollContentTo(pageView.contentScrollX() + x,
            pageView.contentScrollY() + y)
    }

    fun contentScrollX(): Int = pageView.contentScrollX()

    fun contentScrollY(): Int = pageView.contentScrollY()

    // --- Lifecycle ----------------------------------------------------------------

    fun onPause() {
        pageView.releaseTextInput()
    }

    fun onResume() {
        pageView.redrawCurrentPage()
    }

    fun pauseTimers() {}

    fun resumeTimers() {}

    fun destroy() {
        pageView.recycleDocument()
        ioExecutor.shutdown()
    }

    fun setDownloadListener(listener: ((url: String, filename: String) -> Unit)?) {
        downloadListener = listener
    }

    // --- Internals ------------------------------------------------------------------

    private fun ensureEngine(body: () -> Unit) {
        if (initialized) {
            body()
            return
        }
        ioExecutor.execute {
            if (!initialized) {
                val rc = NativeBrowser.nativeInit(
                    context.filesDir.absolutePath, caBundlePath())
                initialized = rc == 0
                if (initialized) applyDisplayPrefs()
                Log.i(TAG, "NsWebView engine init rc=$rc")
            }
            val ok = initialized
            post {
                if (ok) body()
                else webViewClient?.onReceivedError(this,
                    currentUrl ?: "", "engine unavailable")
            }
        }
    }

    private fun load(url: String, reuseCurrent: Boolean, fromHistory: Boolean) {
        ensureEngine {
            val gen = loadGen.incrementAndGet()
            currentUrl = url
            pageView.requestFocus()
            setProgress(10)
            webViewClient?.onPageStarted(this, url, null)
            val scale = viewportScale()
            val (vwCss, vhCss) = viewportCss(scale)
            pageView.renderScale = scale
            NativeBrowser.nativeSetDesktopMode(settings.desktopMode)
            val settleMs = NativeBrowser.nativeDefaultSettleMs()
            if (reuseCurrent && pageView.hasDocument) {
                pageView.navigateCurrent(url, vwCss, vhCss,
                    settleMs, fromHistory) nav@{ ok, size, finalUrl, title ->
                    if (gen != loadGen.get()) return@nav
                    finishLoad(ok, url, size, finalUrl, title, fresh = false)
                }
                return@ensureEngine
            }
            ioExecutor.execute {
                val handle = NativeBrowser.nativeOpen(url, vwCss, vhCss, settleMs)
                val size = if (handle != 0L) NativeBrowser.nativePageSize(handle)
                    else null
                val finalUrl = if (handle != 0L) NativeBrowser.nativeUrl(handle)
                    else null
                val title = if (handle != 0L) NativeBrowser.nativeTitle(handle)
                    else null
                post {
                    if (gen != loadGen.get()) {
                        if (handle != 0L) NativeBrowser.nativeClose(handle)
                        return@post
                    }
                    if (handle == 0L || size == null) {
                        if (handle != 0L) NativeBrowser.nativeClose(handle)
                        finishLoad(false, url, null, null, null, fresh = true)
                        return@post
                    }
                    pageView.setDocument(handle, size[0], size[1])
                    finishLoad(true, url, size, finalUrl, title, fresh = true)
                }
            }
        }
    }

    private fun viewportScale(): Double {
        val density = resources.displayMetrics.density.toDouble()
        val widthPx = if (pageView.width > 0) pageView.width
            else resources.displayMetrics.widthPixels
        return if (settings.desktopMode) widthPx / 1000.0 else density
    }

    private fun viewportCss(scale: Double = viewportScale()): Pair<Int, Int> {
        val widthPx = if (pageView.width > 0) pageView.width
            else resources.displayMetrics.widthPixels
        val heightPx = if (pageView.height > 0) pageView.height
            else resources.displayMetrics.heightPixels
        val w = if (settings.desktopMode) 1000
            else Math.max(320, (widthPx / scale).toInt())
        val h = Math.max(240, (heightPx / scale).toInt())
        return Pair(w, h)
    }

    private fun finishLoad(
        ok: Boolean,
        url: String,
        size: IntArray?,
        finalUrl: String?,
        title: String?,
        fresh: Boolean,
    ) {
        if (!ok || size == null) {
            progress = 0
            webChromeClient?.onProgressChanged(this, progress)
            webViewClient?.onReceivedError(this, url, "load failed")
            webViewClient?.onPageFinished(this, url)
            return
        }
        val displayUrl = if (!finalUrl.isNullOrEmpty()) finalUrl else url
        if (displayUrl != currentUrl) {
            currentUrl = displayUrl
            if (historyIndex >= 0 && historyIndex < history.size)
                history[historyIndex] = displayUrl
        }
        if (!fresh) pageView.updateDocument(size[0], size[1])
        if (!title.isNullOrEmpty()) webChromeClient?.onReceivedTitle(this, title)
        webViewClient?.onHttpSecurityChanged(this, pageView.security())
        progress = 100
        webChromeClient?.onProgressChanged(this, progress)
        webViewClient?.onPageFinished(this, displayUrl)
    }

    private fun navigateFromPage(url: String) {
        if (url.isEmpty()) return
        val handled = webViewClient?.shouldOverrideUrlLoading(this, url) ?: false
        if (handled) return
        pushHistory(url)
        load(history[historyIndex], reuseCurrent = true, fromHistory = false)
    }

    /** Rotation: re-lay the open page out at the new viewport, as WebView does. */
    private fun relayoutForViewport() {
        if (!pageView.hasDocument) return
        val scale = viewportScale()
        val (vwCss, vhCss) = viewportCss(scale)
        pageView.renderScale = scale
        pageView.relayoutViewport(vwCss, vhCss)
    }

    private fun pushHistory(url: String) {
        if (historyIndex >= 0 && history[historyIndex] == url) return
        while (history.size > historyIndex + 1) {
            history.removeAt(history.size - 1)
        }
        history.add(url)
        historyIndex = history.size - 1
    }

    private fun handleDownload(download: String) {
        val tab = download.indexOf('\t')
        val url = if (tab >= 0) download.substring(0, tab) else download
        val suggested = if (tab >= 0) download.substring(tab + 1) else ""
        val listener = downloadListener
        if (listener != null) {
            listener.invoke(url, suggested)
            return
        }
        runCatching {
            val request = android.app.DownloadManager.Request(android.net.Uri.parse(url))
                .setTitle(suggested.ifEmpty { "download" })
                .setNotificationVisibility(
                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    android.os.Environment.DIRECTORY_DOWNLOADS,
                    suggested.ifEmpty { "download" })
            (context.getSystemService(Context.DOWNLOAD_SERVICE)
                as android.app.DownloadManager).enqueue(request)
        }.onFailure { t -> Log.e(TAG, "download failed url=$url", t) }
    }

    private fun prompt(kind: String, origin: String) {
        val client = webChromeClient
        if (client == null) {
            resolvePermission(kind, origin, false)
            return
        }
        client.onPermissionRequest(this, kind, origin) { allow ->
            resolvePermission(kind, origin, allow)
            if (allow) currentUrl?.let { load(it, reuseCurrent = true, fromHistory = false) }
        }
    }

    private fun resolvePermission(kind: String, origin: String, allow: Boolean) {
        when (kind) {
            "webgl" -> pageView.resolveWebgl(origin, allow)
            "camera" -> pageView.resolveCamera(origin, allow)
        }
    }

    private fun applySettings() {
        NativeBrowser.nativeSetDesktopMode(settings.desktopMode)
        currentUrl?.let { load(it, reuseCurrent = true, fromHistory = false) }
    }

    /**
     * Mirror the system dark theme and "remove animations" switch into the
     * engine, matching what the host app does.
     */
    private fun applyDisplayPrefs() {
        val night = (resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val animScale = runCatching {
            Settings.Global.getFloat(context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        runCatching { NativeBrowser.nativeSetDisplayPrefs(night, animScale == 0f) }
    }

    private fun caBundlePath(): String {
        val system = File("/system/etc/security/cacerts.pem")
        if (system.exists()) return system.absolutePath
        val out = File(context.filesDir, "cacert.pem")
        if (!out.exists()) {
            val resId = runCatching {
                resources.getIdentifier("cacert", "raw", context.packageName)
            }.getOrDefault(0)
            if (resId != 0) {
                runCatching {
                    resources.openRawResource(resId).use { input ->
                        out.outputStream().use { input.copyTo(it) }
                    }
                }
            }
        }
        return if (out.exists()) out.absolutePath else ""
    }

    private fun setProgress(value: Int) {
        progress = value
        webChromeClient?.onProgressChanged(this, progress)
    }
}