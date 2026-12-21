package com.geckohardened.chromium

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.geckohardened.relay.TunnelState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

class ChromiumBrowserActivity : AppCompatActivity() {

    private data class BrowserTab(
        val id: Int,
        val webView: WebView,
        var desktopMode: Boolean = false,
        var title: String = "New Tab",
        var url: String = "",
    )

    private lateinit var store: ChromiumBrowserStore
    private lateinit var tabHost: FrameLayout
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var pageProgress: ProgressBar
    private lateinit var urlInput: EditText
    private lateinit var btnTabs: Button
    private lateinit var findBar: View
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var topHeader: View
    private lateinit var bottomBar: View

    private val tabs = mutableListOf<BrowserTab>()
    private var activeTabIndex = -1
    private var nextTabId = 1
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingInitialUrl: String? = null

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = pendingFileCallback ?: return@registerForActivityResult
            pendingFileCallback = null
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            cb.onReceiveValue(uris)
        }

    inner class DebugBridge {
        @JavascriptInterface
        fun log(cat: String, msg: String, isErr: Boolean) {
            ChromiumDebugLog.record(cat, msg, isErr)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chromium)

        val barBg = Color.parseColor("#101726")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(barBg),
            navigationBarStyle = SystemBarStyle.dark(barBg),
        )
        val rootView = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        store = ChromiumBrowserStore(this)
        topHeader = findViewById(R.id.topTunnelHeader)
        bottomBar = findViewById(R.id.bottomBar)
        tabHost = findViewById(R.id.tabHost)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        pageProgress = findViewById(R.id.pageProgress)
        urlInput = findViewById(R.id.urlInput)
        btnTabs = findViewById(R.id.btnTabs)
        findBar = findViewById(R.id.findBar)
        findInput = findViewById(R.id.findInput)
        findCount = findViewById(R.id.findCount)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)

        val relay = ChromiumRelayController.get(this)

        swipeRefresh.setColorSchemeColors(Color.parseColor("#38BDF8"))
        swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            (activeTab()?.webView?.scrollY ?: 0) > 0
        }
        swipeRefresh.setOnRefreshListener {
            activeTab()?.webView?.reload()
        }

        setupControls(relay)
        setupFindInPage()
        createNewTab(initialUrl = null, select = true)
        armFailClosedProxy(relay)
        observeTunnelState(relay)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> activeTab()?.webView?.webChromeClient?.onHideCustomView()
                    findBar.visibility == View.VISIBLE -> closeFindInPage()
                    activeTab()?.webView?.canGoBack() == true -> activeTab()?.webView?.goBack()
                    tabs.size > 1 -> closeTab(activeTabIndex)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun activeTab(): BrowserTab? = tabs.getOrNull(activeTabIndex)

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(relay: ChromiumRelayController, tabId: Int): WebView {
        val wv = WebView(this)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setGeolocationEnabled(false)
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Full Chrome-style pinch-to-zoom & responsive viewport
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.addJavascriptInterface(DebugBridge(), "__geckoChromiumDbg")

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(buildDocumentStartGuardScript(relay), null)
                if (activeTab()?.id == tabId && !url.isNullOrBlank() && !urlInput.hasFocus()) {
                    urlInput.setText(url)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return true
                val scheme = u.scheme?.lowercase() ?: ""
                if (scheme != "http" && scheme != "https") {
                    ChromiumDebugLog.record("GUARD", "Blocked external scheme: $u", true)
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url ?: return null
                if (isForbiddenLocalHost(u.host ?: "")) {
                    ChromiumDebugLog.record("SSRF", "Blocked local host: ${u.host}", true)
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Forbidden",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                }
                return null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                swipeRefresh.isRefreshing = false
                val tab = tabs.find { it.id == tabId }
                if (tab != null && !url.isNullOrBlank()) {
                    tab.url = url
                    tab.title = view?.title?.ifBlank { url } ?: url
                    store.recordHistory(tab.title, url)
                }
                if (activeTab()?.id == tabId && !url.isNullOrBlank() && !urlInput.hasFocus()) {
                    urlInput.setText(url)
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                swipeRefresh.isRefreshing = false
                if (request != null) {
                    ChromiumDebugLog.record("HTTP", "ERR ${error?.description} ${request.url}", true)
                }
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (activeTab()?.id != tabId) return
                if (newProgress in 1..99) {
                    pageProgress.visibility = View.VISIBLE
                    pageProgress.progress = newProgress
                } else {
                    pageProgress.visibility = View.GONE
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                tabs.find { it.id == tabId }?.let { tab ->
                    if (!title.isNullOrBlank()) tab.title = title
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                val newTab = createNewTab(initialUrl = null, select = true)
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = newTab.webView
                resultMsg.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val allow = request.resources.filter {
                    it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                }.toTypedArray()
                if (allow.isNotEmpty()) {
                    ChromiumDebugLog.record("DRM", "Granted PROTECTED_MEDIA_ID for ${request.origin}", false)
                    request.grant(allow)
                } else {
                    request.deny()
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback
                val intent = runCatching { fileChooserParams?.createIntent() }.getOrNull()
                    ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                return runCatching {
                    fileChooserLauncher.launch(intent)
                    true
                }.getOrElse {
                    pendingFileCallback = null
                    false
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                customView = view
                customViewCallback = callback
                fullscreenContainer.removeAllViews()
                fullscreenContainer.addView(view)
                fullscreenContainer.visibility = View.VISIBLE
                topHeader.visibility = View.GONE
                bottomBar.visibility = View.GONE
                swipeRefresh.isEnabled = false
            }

            override fun onHideCustomView() {
                fullscreenContainer.removeAllViews()
                fullscreenContainer.visibility = View.GONE
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                topHeader.visibility = View.VISIBLE
                bottomBar.visibility = View.VISIBLE
                swipeRefresh.isEnabled = true
            }
        }

        // Long-press links & images menu (Open in New Tab, Copy Link, Download via Tunnel)
        wv.setOnLongClickListener {
            val hit = wv.hitTestResult
            val targetUrl = hit.extra ?: return@setOnLongClickListener false
            if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
                return@setOnLongClickListener false
            }
            val darkCtx = ContextThemeWrapper(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
            val actions = arrayOf("Open in New Tab", "Copy Link", "Download via Tunnel")
            val dlg = AlertDialog.Builder(darkCtx)
                .setTitle(targetUrl.take(64))
                .setItems(actions) { _, which ->
                    when (which) {
                        0 -> createNewTab(targetUrl, select = true)
                        1 -> copyText("Link", targetUrl, "Copied link")
                        2 -> downloadOverTunnel(targetUrl, null, null)
                    }
                }
                .create()
            dlg.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
            dlg.show()
            true
        }

        // Proxied downloads so files NEVER bypass LoopbackSocks5Server via Android DownloadManager
        wv.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            downloadOverTunnel(url, contentDisposition, mimeType)
        }

        wv.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
            if (activeTab()?.id == tabId) {
                findCount.text = if (numberOfMatches > 0) "${activeMatchOrdinal + 1}/$numberOfMatches" else "0/0"
            }
        }

        return wv
    }

    private fun createNewTab(initialUrl: String?, select: Boolean): BrowserTab {
        val relay = ChromiumRelayController.get(this)
        val id = nextTabId++
        val wv = createConfiguredWebView(relay, id)
        val tab = BrowserTab(id = id, webView = wv)
        tabs.add(tab)
        if (select) {
            switchToTab(tabs.lastIndex)
        } else {
            updateTabCountBadge()
        }
        if (!initialUrl.isNullOrBlank()) {
            loadInTab(tab, initialUrl)
        }
        return tab
    }

    private fun switchToTab(index: Int) {
        if (index !in tabs.indices) return
        activeTabIndex = index
        val tab = tabs[index]
        tabHost.removeAllViews()
        tabHost.addView(
            tab.webView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        if (!urlInput.hasFocus()) {
            urlInput.setText(tab.url)
        }
        updateTabCountBadge()
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        val removed = tabs.removeAt(index)
        removed.webView.destroy()
        if (tabs.isEmpty()) {
            createNewTab("https://www.google.com", select = true)
            return
        }
        val nextIdx = (index - 1).coerceAtLeast(0).coerceAtMost(tabs.lastIndex)
        switchToTab(nextIdx)
    }

    private fun updateTabCountBadge() {
        btnTabs.text = tabs.size.toString()
    }

    private fun armFailClosedProxy(relay: ChromiumRelayController) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ChromiumDebugLog.record("PROXY", "WebView PROXY_OVERRIDE unsupported on this device", true)
            return
        }
        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule("socks5://127.0.0.1:${relay.loopbackCreds.port}")
            .build()
        ProxyController.getInstance().setProxyOverride(
            proxyConfig,
            ContextCompat.getMainExecutor(this),
        ) {
            relay.proxyOverrideArmed = true
            ChromiumDebugLog.record("PROXY", "Fail-closed socks5://127.0.0.1:${relay.loopbackCreds.port} armed", false)
            pendingInitialUrl?.let { u ->
                pendingInitialUrl = null
                activeTab()?.let { loadInTab(it, u) }
            }
        }
    }

    private fun normalizeQueryToUrl(raw: String): String? {
        val q = raw.trim()
        if (q.isEmpty()) return null
        return when {
            q.startsWith("http://", ignoreCase = true) || q.startsWith("https://", ignoreCase = true) -> q
            !q.contains(' ') && q.contains('.') -> "https://$q"
            else -> "https://www.google.com/search?q=${Uri.encode(q)}"
        }
    }

    private fun loadInTab(tab: BrowserTab, raw: String) {
        val target = normalizeQueryToUrl(raw) ?: return
        val relay = ChromiumRelayController.get(this)
        if (!relay.proxyOverrideArmed) {
            pendingInitialUrl = target
            return
        }
        tab.url = target
        tab.webView.loadUrl(target)
    }

    private fun setupControls(relay: ChromiumRelayController) {
        urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                activeTab()?.let { loadInTab(it, urlInput.text.toString()) }
                urlInput.clearFocus()
                hideKeyboard(urlInput)
                true
            } else {
                false
            }
        }
        findViewById<Button>(R.id.btnBack).setOnClickListener {
            if (activeTab()?.webView?.canGoBack() == true) {
                activeTab()?.webView?.goBack()
            }
        }
        btnTabs.setOnClickListener { showTabsDialog() }
        findViewById<Button>(R.id.btnMenu).setOnClickListener { anchor -> showChromeMenu(anchor) }
        findViewById<View>(R.id.statusPill).setOnClickListener { ChromiumDialogs.showTunnelSettings(this) }
        findViewById<Button>(R.id.btnTunnel).setOnClickListener { ChromiumDialogs.showTunnelSettings(this) }
        findViewById<Button>(R.id.btnConfigureOverlay).setOnClickListener { ChromiumDialogs.showTunnelSettings(this) }
        findViewById<Button>(R.id.btnAudit).setOnClickListener {
            ChromiumDialogs.showAudit(this) { url ->
                activeTab()?.let { loadInTab(it, url) }
            }
        }
    }

    private fun showTabsDialog() {
        val darkCtx = ContextThemeWrapper(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
        val labels = tabs.mapIndexed { idx, t ->
            val prefix = if (idx == activeTabIndex) "● " else "   "
            "$prefix${t.title.take(42)}"
        }.toTypedArray()

        val dlg = AlertDialog.Builder(darkCtx)
            .setTitle("Open Tabs (${tabs.size})")
            .setItems(labels) { _, which -> switchToTab(which) }
            .setPositiveButton("+ New Tab") { _, _ ->
                createNewTab("https://www.google.com", select = true)
            }
            .setNegativeButton("Close Current") { _, _ ->
                closeTab(activeTabIndex)
            }
            .setNeutralButton("Done", null)
            .create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
        dlg.show()
    }

    private fun showChromeMenu(anchor: View) {
        val tab = activeTab() ?: return
        val popup = PopupMenu(this, anchor)
        val m = popup.menu
        m.add(0, 1, 0, "Forward")
        m.add(0, 2, 1, "Reload")
        m.add(0, 3, 2, "New Tab")
        m.add(0, 4, 3, if (tab.desktopMode) "Desktop Site: ON ✓" else "Desktop Site: OFF")
        m.add(0, 5, 4, if (store.isBookmarked(tab.url)) "Remove Bookmark ★" else "Add Bookmark ☆")
        m.add(0, 6, 5, "Bookmarks")
        m.add(0, 7, 6, "History")
        m.add(0, 8, 7, "Find in Page")
        m.add(0, 9, 8, "Copy Page Link")
        m.add(0, 10, 9, "Clear Browsing Data")
        m.add(0, 11, 10, "Tunnel Settings")
        m.add(0, 12, 11, "Audit & Debug")

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> if (tab.webView.canGoForward()) tab.webView.goForward()
                2 -> tab.webView.reload()
                3 -> createNewTab("https://www.google.com", select = true)
                4 -> {
                    tab.desktopMode = !tab.desktopMode
                    tab.webView.settings.userAgentString = if (tab.desktopMode) {
                        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
                    } else {
                        null
                    }
                    tab.webView.reload()
                }
                5 -> {
                    val added = store.toggleBookmark(tab.title, tab.url)
                    Toast.makeText(this, if (added) "Bookmarked" else "Removed bookmark", Toast.LENGTH_SHORT).show()
                }
                6 -> showSavedPagesDialog("Bookmarks", store.getBookmarks(), allowClear = false)
                7 -> showSavedPagesDialog("History", store.getHistory(), allowClear = true)
                8 -> openFindInPage()
                9 -> copyText("URL", tab.url, "Copied link")
                10 -> {
                    tab.webView.clearCache(true)
                    tab.webView.clearHistory()
                    CookieManager.getInstance().removeAllCookies(null)
                    store.clearHistory()
                    Toast.makeText(this, "Cleared cookies, cache & history", Toast.LENGTH_SHORT).show()
                }
                11 -> ChromiumDialogs.showTunnelSettings(this)
                12 -> ChromiumDialogs.showAudit(this) { url -> loadInTab(tab, url) }
            }
            true
        }
        popup.show()
    }

    private fun showSavedPagesDialog(title: String, items: List<SavedPage>, allowClear: Boolean) {
        val darkCtx = ContextThemeWrapper(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
        if (items.isEmpty()) {
            val dlg = AlertDialog.Builder(darkCtx)
                .setTitle(title)
                .setMessage("No items saved yet.")
                .setPositiveButton("OK", null)
                .create()
            dlg.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
            dlg.show()
            return
        }
        val labels = items.map { "${it.title.take(44)}\n${it.url.take(54)}" }.toTypedArray()
        val b = AlertDialog.Builder(darkCtx)
            .setTitle(title)
            .setItems(labels) { _, i -> activeTab()?.let { loadInTab(it, items[i].url) } }
            .setPositiveButton("Close", null)
        if (allowClear) {
            b.setNegativeButton("Clear History") { _, _ ->
                store.clearHistory()
                Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
            }
        }
        val dlg = b.create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
        dlg.show()
    }

    private fun setupFindInPage() {
        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString().orEmpty()
                if (q.isEmpty()) {
                    activeTab()?.webView?.clearMatches()
                    findCount.text = "0/0"
                } else {
                    activeTab()?.webView?.findAllAsync(q)
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        findViewById<Button>(R.id.btnFindNext).setOnClickListener { activeTab()?.webView?.findNext(true) }
        findViewById<Button>(R.id.btnFindPrev).setOnClickListener { activeTab()?.webView?.findNext(false) }
        findViewById<Button>(R.id.btnFindClose).setOnClickListener { closeFindInPage() }
    }

    private fun openFindInPage() {
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
    }

    private fun closeFindInPage() {
        findBar.visibility = View.GONE
        findInput.setText("")
        activeTab()?.webView?.clearMatches()
        hideKeyboard(findInput)
    }

    private fun downloadOverTunnel(url: String, contentDisposition: String?, mimeType: String?) {
        val relay = ChromiumRelayController.get(this)
        if (!relay.tunnelClient.isReadyForTraffic()) {
            Toast.makeText(this, "Download blocked: tunnel disconnected", Toast.LENGTH_SHORT).show()
            return
        }
        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        Toast.makeText(this, "Downloading $fileName via tunnel…", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", relay.loopbackCreds.port))
                val conn = (URL(url).openConnection(proxy) as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                }
                val detectedMime = conn.contentType ?: mimeType ?: MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(fileName.substringAfterLast('.', "")) ?: "application/octet-stream"

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, detectedMime)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        ?: error("MediaStore insert failed")
                    conn.inputStream.use { input ->
                        contentResolver.openOutputStream(uri)?.use { out -> input.copyTo(out) }
                    }
                    cv.clear()
                    cv.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, cv, null, null)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    dir.mkdirs()
                    val dst = File(dir, fileName)
                    conn.inputStream.use { input ->
                        FileOutputStream(dst).use { out -> input.copyTo(out) }
                    }
                }
                conn.disconnect()
            }
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    Toast.makeText(this@ChromiumBrowserActivity, "Downloaded $fileName", Toast.LENGTH_LONG).show()
                } else {
                    val msg = result.exceptionOrNull()?.message ?: "unknown error"
                    ChromiumDebugLog.record("DL", "Failed $fileName: $msg", true)
                    Toast.makeText(this@ChromiumBrowserActivity, "Download failed: $msg", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun observeTunnelState(relay: ChromiumRelayController) {
        val dot = findViewById<View>(R.id.statusDot)
        val txt = findViewById<TextView>(R.id.statusText)
        val overlay = findViewById<View>(R.id.failClosedOverlay)
        val overlayTitle = findViewById<TextView>(R.id.overlayTitle)
        val overlaySub = findViewById<TextView>(R.id.overlaySubtitle)

        lifecycleScope.launch {
            relay.tunnelClient.state.collectLatest { state ->
                when (state) {
                    is TunnelState.Unconfigured -> {
                        relay.hasEverConnected = false
                        dot.setBackgroundColor(Color.parseColor("#EF4444"))
                        txt.text = "Unconfigured — Tap Tunnel"
                        overlay.visibility = View.VISIBLE
                        overlayTitle.text = "Configure Encrypted Relay"
                        overlaySub.text = "Enter your Pangolin/Cloudflare URL and 64-hex Relay PSK."
                    }
                    is TunnelState.Connecting -> {
                        dot.setBackgroundColor(Color.parseColor("#F59E0B"))
                        txt.text = "Connecting (${state.attempt})…"
                        if (!relay.hasEverConnected) {
                            overlay.visibility = View.VISIBLE
                            overlayTitle.text = "Connecting to Encrypted Relay…"
                            overlaySub.text = state.serverUrl
                        } else {
                            overlay.visibility = View.GONE
                        }
                    }
                    is TunnelState.Connected -> {
                        relay.hasEverConnected = true
                        if (state.serverTimezone.isNotBlank()) {
                            relay.exitTimezone = state.serverTimezone
                            state.serverTzOffsetMin?.let { relay.exitOffsetMin = it }
                        }
                        dot.setBackgroundColor(Color.parseColor("#22C55E"))
                        txt.text = "Connected • ${state.rttMs} ms • ${state.exitIp}"
                        overlay.visibility = View.GONE
                        val tab = activeTab()
                        if (tab != null && tab.url.isBlank()) {
                            loadInTab(tab, "https://www.google.com")
                        }
                    }
                    is TunnelState.Blocked -> {
                        ChromiumDebugLog.record("TUNNEL", "Blocked: ${state.reason}", true)
                        dot.setBackgroundColor(Color.parseColor("#EF4444"))
                        txt.text = state.httpCode?.let { "Blocked ($it)" } ?: "Reconnecting…"
                        if (!relay.hasEverConnected || state.httpCode != null || state.isCaptivePortal) {
                            overlay.visibility = View.VISIBLE
                            overlayTitle.text = "Tunnel Blocked (Fail-Closed)"
                            overlaySub.text = state.reason
                        } else {
                            overlay.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    private fun copyText(label: String, text: String, toast: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun buildDocumentStartGuardScript(relay: ChromiumRelayController): String {
        val tz = relay.exitTimezone.ifBlank { "Asia/Kolkata" }
        val offset = relay.exitOffsetMin
        return """
            (function() {
              try {
                ["RTCPeerConnection", "webkitRTCPeerConnection", "mozRTCPeerConnection"].forEach(function(k) {
                  if (k in window) {
                    Object.defineProperty(window, k, {
                      value: function() { throw new Error("WebRTC disabled for leak protection"); },
                      configurable: false
                    });
                  }
                });
                var TARGET_TZ = "$tz";
                var TARGET_OFF = $offset;
                var OrigDTF = Intl.DateTimeFormat;
                function PatchedDTF(locales, options) {
                  var opts = Object.assign({}, options || {});
                  if (!opts.timeZone) opts.timeZone = TARGET_TZ;
                  return new OrigDTF(locales, opts);
                }
                PatchedDTF.prototype = OrigDTF.prototype;
                PatchedDTF.supportedLocalesOf = OrigDTF.supportedLocalesOf.bind(OrigDTF);
                Intl.DateTimeFormat = PatchedDTF;
                Date.prototype.getTimezoneOffset = function() { return TARGET_OFF; };
                var dbg = function(cat, msg, err) {
                  try { window.__geckoChromiumDbg && window.__geckoChromiumDbg.log(cat, location.hostname + ": " + msg, !!err); } catch (_) {}
                };
                window.addEventListener("error", function(e) {
                  if (e && e.message) dbg("JS", e.message, true);
                }, true);
                document.addEventListener("error", function(e) {
                  var el = e && e.target;
                  if (el && el.tagName === "VIDEO" && el.error) {
                    dbg("VIDEO", "ERR " + el.error.code + ": " + (el.error.message || ""), true);
                  }
                }, true);
                document.addEventListener("playing", function(e) {
                  var el = e && e.target;
                  if (el && el.tagName === "VIDEO") dbg("VIDEO", "playing " + el.videoWidth + "x" + el.videoHeight, false);
                }, true);
              } catch (_) {}
            })();
        """.trimIndent()
    }

    private fun isForbiddenLocalHost(host: String): Boolean {
        val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (h == "localhost" || h.endsWith(".localhost") || h == "::1" || h == "0.0.0.0") return true
        val parts = h.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() != null }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            if (a == 127 || a == 10 || a == 0) return true
            if (a == 169 && b == 254) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
            if (a == 100 && b in 64..127) return true
        }
        return h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
    }
}
