package com.example.webtv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.KeyEvent
import android.view.InputDevice
import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.content.res.ColorStateList
import android.widget.Toast
import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.webtv.adblock.AdBlocker
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import kotlin.math.min

class WebActivity : Activity() {

    companion object {
        const val SMART = 0
        const val CURSOR = 1
        const val NATIVE = 2

        /** A Samsung smart-TV browser, so sites with a TV interface (e.g. YouTube) serve it. */
        const val TV_UA = "Mozilla/5.0 (SMART-TV; LINUX; Tizen 6.5) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "85.0.4183.93/6.5 TV Safari/537.36"

        /** Sign-in providers whose pop-up windows are always allowed. */
        private val LOGIN_HOSTS = listOf(
            "accounts.google.com", "appleid.apple.com", "login.microsoftonline.com", "login.live.com",
            "www.facebook.com", "m.facebook.com", "github.com", "api.twitter.com", "x.com", "twitter.com",
            "discord.com", "accounts.spotify.com", "id.twitch.tv", "auth0.com", "okta.com", "login.yahoo.com",
            "www.amazon.com", "www.paypal.com", "checkout.stripe.com", "id.atlassian.com", "steamcommunity.com"
        )

        /** Click-tracking parameters Brave strips from links ("query filtering"). */
        private val TRACKING_PARAMS = setOf(
            "fbclid", "gclid", "gclsrc", "dclid", "gbraid", "wbraid", "msclkid", "mc_eid", "yclid", "_openstat",
            "twclid", "ttclid", "igshid", "mkt_tok", "oly_anon_id", "oly_enc_id", "vero_conv", "vero_id",
            "wickedid", "__hsfp", "__hssc", "__hstc", "_hsenc", "hsctatracking", "rb_clickid", "s_cid",
            "ml_subscriber", "ml_subscriber_hash", "ss_email_id", "epik", "srsltid", "_kx", "irclickid"
        )
    }

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var cursor: CursorView

    /** A real pop-up window (e.g. "Sign in with Google") shown on top of the page. */
    private var popup: WebView? = null
    private val active: WebView get() = popup ?: web

    private var navScript = ""
    private var loginScript = ""
    private var adblockScript = ""
    private var docStartSupported = false
    private var customView: View? = null
    private lateinit var progress: ProgressBar
    private var mobileUa = ""
    private var desktopUa = ""
    private var screenAwake = false
    private val awakeCheck = object : Runnable {
        override fun run() {
            checkPlaying()
            root.postDelayed(this, 5000)
        }
    }
    /** Fullscreen video: 0 = playback keys, 1 = moving between the player's buttons, 2 = pointer. */
    private var videoControls = 0
    private var okLongFired = false
    private val controlsIdle = Runnable { exitVideoControls() }
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var mode = SMART
    private var errorShown = false
    private var cx = 0f
    private var cy = 0f
    private var cursorSize = 0
    private var lastPlayPause = 0L
    private var lastEdgeScroll = 0L
    private var probePending = false
    private val hideCursor = Runnable { cursor.animate().alpha(0f).setDuration(400).start() }
    private var lastNav = 0L
    private var textDialog: AlertDialog? = null
    @Volatile private var topUrl: String? = null

    // Login saving
    private val pendingUser = HashMap<String, String>()
    private var lastOffer = ""
    private var saveDialog: AlertDialog? = null

    private val chrome = object : WebChromeClient() {
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) { callback.onCustomViewHidden(); return }
            customView = view
            customCallback = callback
            active.visibility = View.GONE
            root.addView(
                view, root.indexOfChild(cursor),
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            videoControls = 0
            progress.visibility = View.GONE
            setAwake(true)
            toast(getString(R.string.video_hint))
        }

        override fun onHideCustomView() {
            val v = customView ?: return
            exitVideoControls()
            root.removeView(v)
            customView = null
            active.visibility = View.VISIBLE
            customCallback?.onCustomViewHidden()
            customCallback = null
            active.requestFocus()
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            if (!isUserGesture && AdBlocker.isEnabled(this@WebActivity)) {
                toast(getString(R.string.popup_blocked))
                return false
            }
            val opener = view.url
            val child = WebView(this@WebActivity)
            setupWebView(child)
            var decided = false
            var pending = false
            child.webViewClient = object : PageClient() {
                /** Returns true to hold this load while we decide whether the window may open. */
                fun decide(u: String?): Boolean {
                    if (decided) return false
                    if (u == null || !(u.startsWith("http:") || u.startsWith("https:"))) return false
                    if (pending) return true
                    pending = true
                    child.post { child.stopLoading() }
                    checkPopup(view, opener, u) { allowed ->
                        decided = true
                        when {
                            !allowed -> {
                                toast(getString(R.string.popup_blocked))
                                child.destroy()
                            }
                            popup != null || view !== web -> {
                                // Already showing a pop-up: open in it instead of stacking windows.
                                child.destroy()
                                load(active, u)
                            }
                            else -> {
                                showPopup(child)
                                child.loadUrl(u)
                            }
                        }
                    }
                    return true
                }

                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean =
                    if (!decided) decide(request.url.toString()) else super.shouldOverrideUrlLoading(v, request)

                override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                    if (!decided && decide(url)) return
                    super.onPageStarted(v, url, favicon)
                }
            }
            // A window that never navigates anywhere is dropped.
            root.postDelayed({ if (!decided && !pending) try { child.destroy() } catch (e: Exception) {} }, 15000)
            (resultMsg.obj as WebView.WebViewTransport).webView = child
            resultMsg.sendToTarget()
            return true
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (view !== active) return
            progress.progress = newProgress
            progress.visibility = if (newProgress in 1..99 && customView == null) View.VISIBLE else View.GONE
        }

        override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
            if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR)
                Log.w("WebTV", "console: ${m.message()} @${m.sourceId()}:${m.lineNumber()}")
            return false
        }

        override fun onCloseWindow(window: WebView) {
            if (window === popup) closePopup()
        }
    }

    /** Methods the page script (tvnav.js) can call. */
    private inner class Bridge {
        @JavascriptInterface
        fun askText(value: String, hint: String, type: String, search: Boolean) {
            runOnUiThread { showTextDialog(value, hint, type, search) }
        }

        @JavascriptInterface
        fun tap(x: Double, y: Double, viewportCssWidth: Double) {
            runOnUiThread {
                val w: View = customView ?: active
                if (viewportCssWidth > 0 && w.width > 0) {
                    val s = w.width / viewportCssWidth.toFloat()
                    sendTap(w, (x * s).toFloat(), (y * s).toFloat())
                }
            }
        }

        @JavascriptInterface
        fun hideKeyboard() {
            runOnUiThread { hideIme() }
        }
    }

    /** Shared by the main page and pop-up windows. */
    private open inner class PageClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            val s = uri.scheme
            if (s != "http" && s != "https") return true
            if (request.isForMainFrame && request.method == "GET") {
                val fixed = cleanNavigation(uri.toString())
                if (fixed != uri.toString()) { load(view, fixed); return true }
                if (applyUa(view, fixed)) { load(view, fixed); return true }
            }
            return false
        }

        override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
            handler.cancel()
            if (httpsFallback(view, error.url)) return
            Log.w("WebTV", "SSL error ${error.primaryError} for ${error.url}")
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val top = if (view === web) topUrl else popupUrl
            if (safeMode) return null
            return try { AdBlocker.intercept(applicationContext, request, top) } catch (t: Throwable) { null }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (view === web) {
                if (url != null && url.startsWith("http")) { errorShown = false; topUrl = url }
                AdBlocker.pageBlocked.set(0)
            } else popupUrl = url
            inject(view, true)
        }

        override fun onPageCommitVisible(view: WebView, url: String?) = inject(view, false)

        override fun onPageFinished(view: WebView, url: String?) {
            Log.i("WebTV", "page finished: $url (blocked ${AdBlocker.pageBlocked.get()})")
            inject(view, false)
            if (view === web && !errorShown && url != null && url.startsWith("http")) {
                Prefs.getUrl(this@WebActivity)?.let { home -> Prefs.setLastPage(this@WebActivity, home, url) }
            }
            CookieManager.getInstance().flush()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (url != null && url.startsWith("http")) { if (view === web) topUrl = url else popupUrl = url }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) Log.w("WebTV", "page error ${error.errorCode} ${error.description} for ${request.url}")
            if (request.isForMainFrame && httpsFallback(view, request.url.toString())) return
            if (request.isForMainFrame && view === web) {
                errorShown = true
                val html = "<html><body style='background:#0f1014;color:#fff;font-family:sans-serif;" +
                    "display:flex;align-items:center;justify-content:center;height:100vh;margin:0;text-align:center'>" +
                    "<div><h1>Can't load the page</h1><p>Check your connection, then press Back " +
                    "and choose Reload page.</p></div></body></html>"
                view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            }
        }
    }

    @Volatile private var popupUrl: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Prefs.safeMode(this)) AdBlocker.init(applicationContext)


        navScript = asset("tvnav.js")
        loginScript = asset("logins.js")
        adblockScript = if (Prefs.safeMode(this)) "" else asset("adblock.js")
        safeMode = Prefs.safeMode(this)
        docStartSupported = !safeMode && feature(WebViewFeature.DOCUMENT_START_SCRIPT)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
            progressTintList = ColorStateList.valueOf(Color.parseColor("#4F8CFF"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            visibility = View.GONE
        }
        root.addView(progress, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4).toInt()))

        cursorSize = dp(36).toInt()
        cursor = CursorView(this).apply { isFocusable = false }
        root.addView(cursor, FrameLayout.LayoutParams(cursorSize, cursorSize))
        setContentView(root)
        hideSystemBars()

        setupWebView(web)
        web.webViewClient = PageClient()

        // Service workers fetch on their own: run their requests through the shields too.
        if (!safeMode && feature(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
            feature(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)) {
            try {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                        try { AdBlocker.intercept(applicationContext, request, topUrl) } catch (t: Throwable) { null }
                })
            } catch (t: Throwable) { Log.w("WebTV", "service worker hook", t) }
        }


        mode = Prefs.siteMode(this, Prefs.getUrl(this))
        applyMode()
        root.post {
            cx = root.width / 2f
            cy = root.height / 2f
            updateCursor()
        }

        if (!Prefs.hinted(this)) {
            Toast.makeText(this, "Tip: OK selects, Back opens the menu, Menu/Info key also opens it", Toast.LENGTH_LONG).show()
            Prefs.setHinted(this)
        }

        openSite(Prefs.getUrl(this), resume = true)
        web.requestFocus()
    }

    @Deprecated("Back is handled here for every Android version")
    override fun onBackPressed() {
        val p = popup
        when {
            customView != null && videoControls != 0 -> exitVideoControls()
            customView != null -> chrome.onHideCustomView()
            // A site pop-up (sign-in prompt, "open in app"...) is closed first; otherwise go back.
            else -> active.evaluateJavascript(
                if (Prefs.isTvSite(this, active.url)) "window.__tv&&__tv.back?__tv.back():0"
                else "window.__tv&&__tv.closeOverlay?__tv.closeOverlay():0") { r ->
                if (r?.trim('"') == "1") return@evaluateJavascript
                val p2 = popup
                when {
                    p2 != null -> if (p2.canGoBack()) p2.goBack() else closePopup()
                    web.canGoBack() && !errorShown -> web.goBack()
                    else -> showMenu()
                }
            }
        }
    }

    private fun hideSystemBars() = try { hideSystemBarsInner() } catch (t: Throwable) { Log.w("WebTV", "system bars", t) }

    private fun hideSystemBarsInner() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    private var safeMode = false

    /** androidx.webkit feature check that can never crash the app. */
    private fun feature(name: String): Boolean = try {
        WebViewFeature.isFeatureSupported(name)
    } catch (t: Throwable) {
        Log.w("WebTV", "feature check $name", t); false
    }

    private fun asset(name: String) = try {
        assets.open(name).bufferedReader().use { it.readText() }
    } catch (e: Exception) { "" }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(w: WebView) {
        with(w.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            // Look like regular Chrome: some sites (and Google sign-in) refuse the WebView markers.
            if (mobileUa.isEmpty()) {
                mobileUa = userAgentString.replace("; wv", "").replace(Regex(" Version/\\d+(\\.\\d+)*"), "")
                val chrome = Regex("Chrome/[\\d.]+").find(mobileUa)?.value ?: "Chrome/120.0.0.0"
                desktopUa = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $chrome Safari/537.36"
            }
            userAgentString = mobileUa
            textZoom = Prefs.textZoom(this@WebActivity)
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(w, !AdBlocker.blockCrossSiteCookies(this@WebActivity))
        }
        w.addJavascriptInterface(Bridge(), "AndroidTV")
        w.addJavascriptInterface(AdBlocker.Bridge(applicationContext) { if (w === web) topUrl else popupUrl }, "__wtvAdb")
        w.webChromeClient = chrome

        if (docStartSupported && adblockScript.isNotEmpty()) {
            try { WebViewCompat.addDocumentStartJavaScript(w, adblockScript, setOf("*")) }
            catch (t: Throwable) { Log.w("WebTV", "document-start script", t); docStartSupported = false }
        }
        if (!safeMode && feature(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            try {
                WebViewCompat.addWebMessageListener(w, "wtvLogin", setOf("*"),
                    WebViewCompat.WebMessageListener { _: WebView, message: WebMessageCompat, sourceOrigin: Uri,
                                                       isMainFrame: Boolean, reply: JavaScriptReplyProxy ->
                        try { onLoginMessage(message.data, sourceOrigin, isMainFrame, reply) } catch (t: Throwable) { Log.w("WebTV", "login", t) }
                    })
            } catch (t: Throwable) { Log.w("WebTV", "login listener", t) }
        }
    }

    private fun inject(view: WebView, starting: Boolean) {
        // Without document-start support, run the shields as early as WebView allows.
        if (!docStartSupported && adblockScript.isNotEmpty()) view.evaluateJavascript(adblockScript, null)
        if (navScript.isNotEmpty()) view.evaluateJavascript(navScript, null)
        if (!starting && loginScript.isNotEmpty()) view.evaluateJavascript(loginScript, null)
    }

    private fun stripTracking(uri: Uri): String? {
        if (!AdBlocker.isEnabled(this)) return null
        val names = try { uri.queryParameterNames } catch (e: Exception) { return null }
        if (names.none { it.lowercase() in TRACKING_PARAMS || it.lowercase().startsWith("utm_") }) return null
        val b = uri.buildUpon().clearQuery()
        for (n in names) {
            val l = n.lowercase()
            if (l in TRACKING_PARAMS || l.startsWith("utm_")) continue
            for (v in uri.getQueryParameters(n)) b.appendQueryParameter(n, v)
        }
        return b.build().toString()
    }

    // ---------- Pop-up windows ----------

    /**
     * Pop-up / new-window policy. Free streaming sites open an ad window whenever you press anything
     * ("pop-unders"). A new window is allowed only when it's on the same site, a sign-in page, or the
     * link you actually selected points there.
     */
    private fun checkPopup(opener: WebView, openerUrl: String?, url: String, done: (Boolean) -> Unit) {
        if (!AdBlocker.isEnabled(this) || AdBlocker.isSiteAllowed(this, openerUrl)) { done(true); return }
        if (AdBlocker.isBlockedPopup(applicationContext, url, openerUrl)) { done(false); return }
        val target = AdBlocker.siteKey(url)
        if (target.isNotEmpty() && target == AdBlocker.siteKey(openerUrl)) { done(true); return }
        val host = Uri.parse(url).host?.lowercase() ?: ""
        if (LOGIN_HOSTS.any { host == it || host.endsWith(".$it") }) { done(true); return }
        opener.evaluateJavascript("window.__tv&&__tv.lastClick?__tv.lastClick():''") { r ->
            val allowed = try {
                val raw = org.json.JSONTokener(r ?: "null").nextValue() as? String ?: ""
                val o = JSONObject(raw)
                val href = o.optString("href")
                href.isNotEmpty() && o.optLong("age", Long.MAX_VALUE) < 5000 && AdBlocker.siteKey(href) == target
            } catch (e: Exception) { false }
            done(allowed)
        }
    }

    private fun showPopup(child: WebView) {
        popup = child
        child.setBackgroundColor(Color.WHITE)
        root.addView(child, root.indexOfChild(cursor),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        web.visibility = View.INVISIBLE
        child.requestFocus()
        toast(getString(R.string.popup_opened))
    }

    private fun closePopup() {
        val p = popup ?: return
        popup = null
        popupUrl = null
        root.removeView(p)
        p.destroy()
        web.visibility = View.VISIBLE
        web.requestFocus()
        CookieManager.getInstance().flush()
    }

    // ---------- Saved logins ----------

    private fun onLoginMessage(data: String?, sourceOrigin: Uri, isMainFrame: Boolean, reply: JavaScriptReplyProxy) {
        if (!isMainFrame || data == null || !LoginStore.isEnabled(this)) return
        val origin = sourceOrigin.toString().trimEnd('/')
        if (!origin.startsWith("https://") && !origin.startsWith("http://")) return
        val msg = try { JSONObject(data) } catch (e: Exception) { return }
        when (msg.optString("type")) {
            "need" -> {
                val l = LoginStore.forOrigin(this, origin).firstOrNull() ?: return
                reply.postMessage(JSONObject().put("type", "creds").put("user", l.user).put("pass", l.pass).toString())
            }
            "user" -> pendingUser[origin] = msg.optString("user").take(200)
            "submit" -> {
                val pass = msg.optString("pass")
                if (pass.isEmpty() || pass.length > 500) return
                val user = msg.optString("user").ifEmpty { pendingUser[origin] ?: "" }.take(200)
                offerSave(origin, user, pass)
            }
        }
    }

    private fun offerSave(origin: String, user: String, pass: String) {
        if (LoginStore.isNever(this, origin)) return
        val existing = LoginStore.find(this, origin, user)
        if (existing != null && existing.pass == pass) { LoginStore.touch(this, existing); return }
        val key = "$origin\u0000$user\u0000$pass"
        if (key == lastOffer || saveDialog?.isShowing == true) return
        lastOffer = key
        val host = Uri.parse(origin).host ?: origin
        val who = if (user.isNotEmpty()) "\n\n$user" else ""
        saveDialog = AlertDialog.Builder(this)
            .setTitle(if (existing != null) getString(R.string.update_password_title) else getString(R.string.save_password_title))
            .setMessage(getString(R.string.save_password_msg, host) + who)
            .setPositiveButton(if (existing != null) "Update" else "Save") { _, _ ->
                if (LoginStore.save(this, origin, user, pass)) toast(getString(R.string.password_saved))
                else toast(getString(R.string.password_save_failed))
            }
            .setNeutralButton("Never for this site") { _, _ -> LoginStore.setNever(this, origin) }
            .setNegativeButton("Not now", null)
            .create()
        saveDialog?.setOnDismissListener { active.requestFocus() }
        saveDialog?.show()
    }

    private fun showSavedLogins() {
        val list = LoginStore.all(this).sortedBy { it.origin }
        if (list.isEmpty()) {
            AlertDialog.Builder(this).setTitle(R.string.saved_passwords)
                .setMessage(R.string.no_saved_passwords).setPositiveButton("Close", null).show()
            return
        }
        val labels = list.map { (Uri.parse(it.origin).host ?: it.origin) + "  —  " + it.user.ifEmpty { "(no username)" } }
            .toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.saved_passwords)
            .setItems(labels) { _, which ->
                val l = list[which]
                AlertDialog.Builder(this)
                    .setTitle(labels[which])
                    .setMessage(R.string.delete_password_q)
                    .setPositiveButton("Delete") { _, _ -> LoginStore.remove(this, l); toast("Deleted") }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun signOutEverywhere() {
        AlertDialog.Builder(this)
            .setTitle(R.string.sign_out_all)
            .setMessage(R.string.sign_out_all_msg)
            .setPositiveButton("Sign out") { _, _ ->
                CookieManager.getInstance().removeAllCookies {
                    CookieManager.getInstance().flush()
                    WebStorage.getInstance().deleteAllData()
                    web.clearCache(true)
                    toast(getString(R.string.signed_out))
                    openSite(Prefs.getUrl(this), resume = false)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Shields ----------

    private fun showShields() {
        val url = active.url
        val on = AdBlocker.isEnabled(this)
        val siteAllowed = AdBlocker.isSiteAllowed(this, url)
        val site = AdBlocker.siteKey(url).ifEmpty { "this site" }
        val updated = AdBlocker.lastUpdate(this).let {
            if (it == 0L) "built-in lists" else "updated " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it))
        }
        fun onOff(b: Boolean) = if (b) "ON" else "OFF"
        val items = listOf<Pair<String, () -> Unit>>(
            "Shields for $site: " + (if (siteAllowed) "DOWN (everything allowed)" else "UP") to {
                AdBlocker.setSiteAllowed(this, url, !siteAllowed); reloadPage()
            },
            "Block ads & trackers (all sites): " + onOff(on) to { AdBlocker.setEnabled(this, !on); reloadPage() },
            "Block fingerprinting: " + onOff(AdBlocker.fingerprinting(this)) to {
                AdBlocker.setFingerprinting(this, !AdBlocker.fingerprinting(this)); reloadPage()
            },
            "Upgrade connections to HTTPS: " + onOff(AdBlocker.httpsUpgrade(this)) to {
                AdBlocker.setHttpsUpgrade(this, !AdBlocker.httpsUpgrade(this))
            },
            "Block cross-site cookies: " + onOff(AdBlocker.blockCrossSiteCookies(this)) + "  (may sign you out of some sites)" to {
                val b = !AdBlocker.blockCrossSiteCookies(this)
                AdBlocker.setBlockCrossSiteCookies(this, b)
                CookieManager.getInstance().setAcceptThirdPartyCookies(web, !b)
                popup?.let { CookieManager.getInstance().setAcceptThirdPartyCookies(it, !b) }
                reloadPage()
            },
            "Hide cookie consent pop-ups: " + onOff(AdBlocker.cookieNotices(this)) to {
                AdBlocker.setCookieNotices(this, !AdBlocker.cookieNotices(this))
                toast(getString(R.string.applies_after_reload))
            },
            "Hide site pop-ups (sign-in prompts, app banners, newsletters): " + onOff(AdBlocker.annoyances(this)) to {
                AdBlocker.setAnnoyances(this, !AdBlocker.annoyances(this))
                toast(getString(R.string.applies_after_reload))
            },
            "Save passwords: " + onOff(LoginStore.isEnabled(this)) to { LoginStore.setEnabled(this, !LoginStore.isEnabled(this)) },
            "Update filter lists now ($updated)" to {
                toast(getString(R.string.updating_lists))
                AdBlocker.update(applicationContext) { ok, fail ->
                    runOnUiThread {
                        toast(if (ok > 0) getString(R.string.lists_updated, ok) + if (fail > 0) " ($fail failed)" else ""
                              else getString(R.string.lists_update_failed))
                    }
                }
            }
        )
        AdBlocker.flushTotal(this)
        AlertDialog.Builder(this)
            .setTitle("Shields — ${AdBlocker.pageBlocked.get()} blocked on this page, " +
                "${AdBlocker.totalBlocked(this)} in total")
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun js(code: String) = active.evaluateJavascript(code, null)
    private fun mediaAction(a: String) = js("window.__tv&&__tv.media('$a')")

    // ---------- Remote control handling ----------

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        val down = e.action == KeyEvent.ACTION_DOWN
        val up = e.action == KeyEvent.ACTION_UP

        // Keys that work in every mode
        when (code) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_PROG_YELLOW -> { if (up) showMenu(); return true }
            KeyEvent.KEYCODE_PROG_RED -> { if (up) reloadPage(); return true }
            KeyEvent.KEYCODE_PROG_BLUE -> { if (up) showShields(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (down && e.repeatCount == 0) {
                    val now = SystemClock.uptimeMillis()
                    mediaAction("toggle")
                    if (now - lastPlayPause < 450 && customView == null) {
                        // Pressed twice: undo the play/pause and switch between pointer and smart focus.
                        lastPlayPause = 0L
                        mediaAction("toggle")
                        togglePointer()
                    } else lastPlayPause = now
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (down) mediaAction("play"); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (down) mediaAction("pause"); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (down) mediaAction("ff"); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { if (down) mediaAction("rw"); return true }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { if (down) js("window.__tv&&__tv.scroll('up')"); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { if (down) js("window.__tv&&__tv.scroll('down')"); return true }
        }

        // Hold OK (about a second) anywhere: open the menu. Works even without a Menu key on the remote.
        val isOk = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (isOk) {
            if (down && e.repeatCount == 0) okLongFired = false
            if (down && e.repeatCount > 0 && !okLongFired &&
                (e.flags and KeyEvent.FLAG_LONG_PRESS != 0 || e.eventTime - e.downTime >= 800)) {
                okLongFired = true
                showMenu()
                return true
            }
            if (okLongFired) { if (up) okLongFired = false; return true }
            if (down && e.repeatCount > 0) return true
        }

        if (customView != null) {
            // The fullscreen video view handles Back itself (it leaves fullscreen), so take it first.
            if (code == KeyEvent.KEYCODE_BACK && videoControls != 0) {
                if (up) exitVideoControls()
                return true
            }
            val dir = when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> "up"
                KeyEvent.KEYCODE_DPAD_DOWN -> "down"
                KeyEvent.KEYCODE_DPAD_LEFT -> "left"
                KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
                else -> null
            }
            when (videoControls) {
                // Playback keys: OK = play/pause, Left/Right = seek 10 s, Up/Down = player controls
                0 -> {
                    if (isOk) { if (up) toggleOrTapVideo(); return true }
                    when (dir) {
                        "left" -> { if (down) mediaAction("rw"); return true }
                        "right" -> { if (down) mediaAction("ff"); return true }
                        "up", "down" -> { if (down && e.repeatCount == 0) enterVideoControls(); return true }
                    }
                }
                // Moving between the player's own buttons with the focus ring
                1 -> {
                    if (isOk) { if (up) { js("window.__tv&&__tv.ok()"); bumpVideoControls() }; return true }
                    if (dir != null) {
                        if (down) {
                            val now = SystemClock.uptimeMillis()
                            if (e.repeatCount == 0 || now - lastNav > 120) {
                                lastNav = now
                                js("window.__tv&&__tv.nav('$dir')")
                            }
                            bumpVideoControls()
                        }
                        return true
                    }
                }
                // Pointer over the player
                2 -> {
                    if (isOk) {
                        if (up) { customView?.let { sendTap(it, cx, cy) }; bumpVideoControls() }
                        return true
                    }
                    if (dir != null) {
                        if (down) { moveCursor(code, e); js("window.__tv&&__tv.wake()"); bumpVideoControls() }
                        return true
                    }
                }
            }
            return super.dispatchKeyEvent(e)
        }

        when (mode) {
            SMART -> when (code) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (down) {
                        val now = SystemClock.uptimeMillis()
                        if (e.repeatCount == 0 || now - lastNav > 90) {
                            lastNav = now
                            val dir = when (code) {
                                KeyEvent.KEYCODE_DPAD_UP -> "up"
                                KeyEvent.KEYCODE_DPAD_DOWN -> "down"
                                KeyEvent.KEYCODE_DPAD_LEFT -> "left"
                                else -> "right"
                            }
                            js("window.__tv&&__tv.nav('$dir')")
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (up) js("window.__tv&&__tv.ok()")
                    return true
                }
            }
            CURSOR -> when (code) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (down) moveCursor(code, e)
                    if (up) probePointer(snap = true)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (up) { showCursor(); sendTap(active, cx, cy) }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun enterVideoControls() {
        active.evaluateJavascript("window.__tv ? __tv.fsControls() : 0") { r ->
            if (customView == null) return@evaluateJavascript
            val n = r?.trim('"')?.toIntOrNull() ?: 0
            if (n > 0) {
                videoControls = 1
            } else {
                // The player's buttons aren't reachable from the page (e.g. a plain <video>): use a pointer.
                videoControls = 2
                cx = root.width / 2f
                cy = root.height * 0.85f
                updateCursor()
                cursor.visibility = View.VISIBLE
                showCursor()
            }
            toast(getString(R.string.video_controls_hint))
            bumpVideoControls()
        }
    }

    private fun bumpVideoControls() {
        root.removeCallbacks(controlsIdle)
        root.postDelayed(controlsIdle, 15000)
    }

    private fun exitVideoControls() {
        root.removeCallbacks(controlsIdle)
        if (videoControls == 0) return
        videoControls = 0
        cursor.visibility = if (mode == CURSOR) View.VISIBLE else View.GONE
        js("window.__tv&&__tv.clearFocus()")
    }

    private fun toggleOrTapVideo() {
        active.evaluateJavascript("window.__tv ? __tv.media('toggle') : 'none'") { r ->
            if (r == null || !r.contains("ok")) {
                val v: View = customView ?: active
                sendTap(v, v.width / 2f, v.height / 2f)
            }
        }
    }

    /** A real touch tap (counts as a genuine user gesture, so fullscreen etc. work). */
    private fun sendTap(target: View, x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        target.dispatchTouchEvent(down)
        down.recycle()
        target.postDelayed({
            val t2 = SystemClock.uptimeMillis()
            val up = MotionEvent.obtain(t, t2, MotionEvent.ACTION_UP, x, y, 0)
            target.dispatchTouchEvent(up)
            up.recycle()
        }, 50)
    }

    /** Pointer: starts slow for precision and speeds up the longer an arrow is held. */
    private fun moveCursor(code: Int, e: KeyEvent) {
        showCursor()
        val held = (e.eventTime - e.downTime).coerceAtLeast(0L)
        val step = if (e.repeatCount == 0) dp(14) else dp(8) + dp(44) * (min(held, 1200L) / 1200f)
        var dx = 0f
        var dy = 0f
        val dir = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> { dy = -step; "up" }
            KeyEvent.KEYCODE_DPAD_DOWN -> { dy = step; "down" }
            KeyEvent.KEYCODE_DPAD_LEFT -> { dx = -step; "left" }
            else -> { dx = step; "right" }
        }
        val w = root.width.toFloat()
        val h = root.height.toFloat()
        val nx = (cx + dx).coerceIn(0f, w - 1)
        val ny = (cy + dy).coerceIn(0f, h - 1)
        val atEdge = nx == cx && ny == cy || nx <= 0f || ny <= 0f || nx >= w - 1 || ny >= h - 1
        cx = nx
        cy = ny
        updateCursor()
        hover()
        // Pushing against an edge scrolls the box or page under the pointer.
        if (atEdge && customView == null) {
            val now = SystemClock.uptimeMillis()
            if (now - lastEdgeScroll > 50) {
                lastEdgeScroll = now
                js("window.__tv&&__tv.scrollAt(${cx / w},${cy / h},'$dir')")
            }
        }
        probePointer(snap = false)
    }

    private fun showCursor() {
        if (mode != CURSOR && videoControls != 2) return
        cursor.visibility = View.VISIBLE
        cursor.animate().cancel()
        cursor.alpha = 1f
        root.removeCallbacks(hideCursor)
        root.postDelayed(hideCursor, 5000)
    }

    /** Real mouse movement, so the site's hover menus and :hover styles react. */
    private fun hover() {
        val target: View = customView ?: active
        try {
            val t = SystemClock.uptimeMillis()
            val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
            val coords = MotionEvent.PointerCoords().apply { x = cx; y = cy }
            val ev = MotionEvent.obtain(t, t, MotionEvent.ACTION_HOVER_MOVE, 1, arrayOf(props), arrayOf(coords),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
            target.dispatchGenericMotionEvent(ev)
            ev.recycle()
        } catch (t: Throwable) {}
    }

    /** Asks the page what's under the pointer: shows the "clickable" look and, on release, snaps onto it. */
    private fun probePointer(snap: Boolean) {
        if (customView != null || mode != CURSOR) return
        if (!snap && probePending) return
        probePending = true
        val w = root.width.toFloat().coerceAtLeast(1f)
        val h = root.height.toFloat().coerceAtLeast(1f)
        val px = cx
        val py = cy
        active.postDelayed({
            active.evaluateJavascript("window.__tv&&__tv.probe?__tv.probe(${px / w},${py / h},$snap):''") { r ->
                probePending = false
                val o = try { JSONObject(org.json.JSONTokener(r ?: "null").nextValue() as? String ?: return@evaluateJavascript) }
                    catch (e: Exception) { return@evaluateJavascript }
                cursor.clickable = o.optInt("click") == 1
                cursor.invalidate()
                val sx = o.optDouble("sx", -1.0)
                val sy = o.optDouble("sy", -1.0)
                if (snap && sx >= 0 && sy >= 0 && px == cx && py == cy) animateCursorTo((sx * w).toFloat(), (sy * h).toFloat())
            }
        }, if (snap) 0L else 90L)
    }

    private fun animateCursorTo(x: Float, y: Float) {
        val sx = cx
        val sy = cy
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 140
            addUpdateListener {
                val f = it.animatedValue as Float
                cx = sx + (x - sx) * f
                cy = sy + (y - sy) * f
                updateCursor()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { hover() }
            })
            start()
        }
    }

    private fun togglePointer() {
        mode = if (mode == CURSOR) SMART else CURSOR
        Prefs.setSiteMode(this, Prefs.getUrl(this), mode)
        applyMode()
        if (mode == CURSOR) {
            if (cx <= 0f && cy <= 0f) { cx = root.width / 2f; cy = root.height / 2f }
            updateCursor()
            showCursor()
            probePointer(snap = true)
        }
        toast(if (mode == CURSOR) getString(R.string.pointer_on) else getString(R.string.pointer_off))
    }

    private fun updateCursor() {
        // The arrow's tip is the hot spot.
        cursor.translationX = cx - cursorSize * 0.12f
        cursor.translationY = cy - cursorSize * 0.06f
    }

    private fun applyMode() {
        cursor.visibility = if (mode == CURSOR) View.VISIBLE else View.GONE
        if (mode == CURSOR) showCursor() else root.removeCallbacks(hideCursor)
        active.requestFocus()
    }

    private fun modeName() = when (mode) {
        SMART -> "Smart focus"
        CURSOR -> "Cursor"
        else -> "Native"
    }

    /** Uses the desktop or TV/phone version of a site as chosen. Returns true when it changed. */
    private fun applyUa(view: WebView, url: String?): Boolean {
        if (desktopUa.isEmpty()) return false
        val want = when {
            Prefs.isTvSite(this, url) -> TV_UA
            Prefs.isDesktop(this, url) -> desktopUa
            else -> mobileUa
        }
        if (view.settings.userAgentString == want) return false
        view.settings.userAgentString = want
        return true
    }

    /** Opens a saved website, on the page you last had open there unless [resume] is false. */
    private fun openSite(home: String?, resume: Boolean) {
        closePopup()
        if (home == null) { web.loadUrl("about:blank"); return }
        var start = if (resume) Prefs.lastPage(this, home)?.takeIf { Prefs.sameSite(it, home) } ?: home else home
        if (Prefs.isTvSite(this, start)) tvStartPage(start)?.let { if (!start.contains("/tv")) start = it }
        start = cleanNavigation(start)
        applyUa(web, start)
        load(web, start)
    }

    /** Loads with the Global Privacy Control header ("don't sell or share my data"), like Brave. */
    private fun load(view: WebView, url: String) {
        if (AdBlocker.isEnabled(this) && url.startsWith("http")) view.loadUrl(url, mapOf("Sec-GPC" to "1"))
        else view.loadUrl(url)
    }

    // ---------- Brave-style navigation protections ----------

    private val httpOnlyHosts = HashSet<String>()
    private val upgradedHosts = HashSet<String>()

    /** Tracking-link skipping, AMP removal and HTTPS upgrade for a page about to open. */
    private fun cleanNavigation(url: String): String {
        if (!AdBlocker.isEnabled(this) || AdBlocker.isSiteAllowed(this, url)) return url
        var u = url
        for (i in 0 until 3) { val d = debounce(u) ?: break; u = d }
        u = deAmpUrl(u) ?: u
        stripTracking(Uri.parse(u))?.let { u = it }
        if (AdBlocker.httpsUpgrade(this) && u.startsWith("http://")) {
            val host = Uri.parse(u).host?.lowercase() ?: ""
            val local = host.isEmpty() || host == "localhost" || !host.contains('.') || host.endsWith(".local") ||
                Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$").matches(host)
            if (!local && host !in httpOnlyHosts) { upgradedHosts.add(host); u = "https://" + u.substring(7) }
        }
        return u
    }

    /** An upgraded https:// page failed: go back to http:// for that host (this session). */
    private fun httpsFallback(view: WebView, url: String?): Boolean {
        if (url == null || !url.startsWith("https://")) return false
        val host = Uri.parse(url).host?.lowercase() ?: return false
        if (host !in upgradedHosts || host in httpOnlyHosts) return false
        httpOnlyHosts.add(host)
        upgradedHosts.remove(host)
        view.post { view.loadUrl("http://" + url.substring(8)) }
        return true
    }

    /** "Debouncing": skip redirect pages that only exist to track the click, open the destination directly. */
    private fun debounce(url: String): String? {
        val uri = try { Uri.parse(url) } catch (e: Exception) { return null }
        val host = uri.host?.lowercase() ?: return null
        val path = uri.path ?: ""
        fun q(name: String) = try { uri.getQueryParameter(name) } catch (e: Exception) { null }
        val dest = when {
            Regex("(^|\\.)google\\.[a-z.]+$").containsMatchIn(host) && path == "/url" -> q("q") ?: q("url")
            host == "l.facebook.com" || host == "lm.facebook.com" || host == "l.messenger.com" -> q("u")
            host == "l.instagram.com" || host == "l.threads.net" -> q("u")
            host.endsWith("youtube.com") && path == "/redirect" -> q("q")
            host == "out.reddit.com" -> q("url")
            host == "t.umblr.com" && path == "/redirect" -> q("z")
            host == "steamcommunity.com" && path.startsWith("/linkfilter") -> q("url") ?: q("u")
            host == "away.vk.com" -> q("to")
            host.endsWith("linkedin.com") && path.startsWith("/redir/redirect") -> q("url")
            host == "slack-redir.net" -> q("url")
            host == "href.li" -> uri.encodedQuery?.let { Uri.decode(it) }
            host == "click.linksynergy.com" -> q("murl")
            host.endsWith("awin1.com") && path.startsWith("/cread.php") -> q("ued")
            host == "go.skimresources.com" -> q("url")
            host == "disq.us" && path == "/url" -> q("url")?.substringBeforeLast(':')
            host == "exit.sc" -> q("url")
            host == "www.bing.com" && path == "/ck/a" -> q("u")?.takeIf { it.startsWith("a1") }?.let {
                try { String(android.util.Base64.decode(it.substring(2), android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING)) } catch (e: Exception) { null }
            }
            else -> null
        } ?: return null
        return if (dest.startsWith("http://") || dest.startsWith("https://")) dest else null
    }

    /** Google AMP viewer links -> the publisher's own page. */
    private fun deAmpUrl(url: String): String? {
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase() ?: return null
        val path = uri.path ?: return null
        if (Regex("(^|\\.)google\\.[a-z.]+$").containsMatchIn(host) && path.startsWith("/amp/")) {
            val rest = path.removePrefix("/amp/")
            return if (rest.startsWith("s/")) "https://" + rest.removePrefix("s/") else "http://$rest"
        }
        if (host.endsWith(".cdn.ampproject.org") && path.startsWith("/c/")) {
            val rest = path.removePrefix("/c/")
            return if (rest.startsWith("s/")) "https://" + rest.removePrefix("s/") else "http://$rest"
        }
        return null
    }

    // ---------- TV version of a site ----------

    /** Sites with a dedicated remote-control interface, opened at that address in TV mode. */
    private fun tvStartPage(url: String): String? {
        val h = Prefs.host(url)
        return when {
            h == "youtube.com" || h.endsWith(".youtube.com") -> "https://www.youtube.com/tv"
            else -> null
        }
    }

    private fun toggleTv() {
        val url = active.url ?: Prefs.getUrl(this) ?: return
        val home = Prefs.getUrl(this)
        val on = !Prefs.isTvSite(this, url)
        Prefs.setTvSite(this, url, on)
        if (on) {
            Prefs.setDesktop(this, url, false)
            // TV interfaces move their own focus with the remote's keys.
            if (Prefs.sameSite(url, home ?: "")) { Prefs.setSiteMode(this, home, NATIVE); mode = NATIVE; applyMode() }
        } else if (Prefs.sameSite(url, home ?: "") && mode == NATIVE) {
            Prefs.setSiteMode(this, home, SMART); mode = SMART; applyMode()
        }
        val target = if (on) tvStartPage(url) ?: url else url.replace(Regex("/tv(/?#.*|/?$)"), "/")
        applyUa(active, target)
        load(active, target)
        toast(if (on) "TV version of ${Prefs.host(url)} — the site's own remote controls are used" else "Normal version of ${Prefs.host(url)}")
    }

    private fun switchSite(home: String) {
        Prefs.setUrl(this, home)
        mode = Prefs.siteMode(this, home)
        applyMode()
        web.clearHistory()
        openSite(home, resume = true)
        web.postDelayed({ web.clearHistory() }, 1500)
    }

    private fun showSites() {
        val sites = Prefs.sites(this)
        val cur = Prefs.getUrl(this)
        val labels = sites.map { (if (it == cur) "▶  " else "     ") + Prefs.siteName(it) }.toMutableList()
        labels.add("+  Add a website")
        if (sites.size > 1) labels.add("−  Remove a website")
        AlertDialog.Builder(this)
            .setTitle("Websites")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < sites.size -> if (sites[which] != cur) switchSite(sites[which])
                    which == sites.size -> startActivity(Intent(this, SetupActivity::class.java).putExtra("add", true))
                    else -> {
                        val names = sites.map { Prefs.siteName(it) }.toTypedArray()
                        AlertDialog.Builder(this).setTitle("Remove which website?")
                            .setItems(names) { _, i ->
                                val wasCurrent = sites[i] == cur
                                Prefs.removeSite(this, sites[i])
                                toast("Removed ${names[i]}")
                                if (wasCurrent) Prefs.getUrl(this)?.let { switchSite(it) }
                            }
                            .setNegativeButton("Cancel", null).show()
                    }
                }
            }
            .show()
    }

    private fun showTextSize() {
        val sizes = intArrayOf(85, 100, 115, 130, 150, 175)
        val current = Prefs.textZoom(this)
        val labels = sizes.map { (if (it == current) "▶  " else "     ") + "$it%" + if (it == 100) "  (normal)" else "" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Text size")
            .setItems(labels) { _, i ->
                Prefs.setTextZoom(this, sizes[i])
                web.settings.textZoom = sizes[i]
                popup?.settings?.textZoom = sizes[i]
            }
            .show()
    }

    private fun toggleDesktop() {
        val url = active.url
        val on = !Prefs.isDesktop(this, url)
        Prefs.setDesktop(this, url, on)
        if (on) Prefs.setTvSite(this, url, false)
        applyUa(active, url)
        active.reload()
        toast(if (on) "Showing the desktop version of ${Prefs.host(url)}" else "Showing the TV/mobile version of ${Prefs.host(url)}")
    }

    /** Keep the TV awake only while a video is playing, so the screensaver can come on otherwise. */
    private fun checkPlaying() {
        if (customView != null) { setAwake(true); return }
        active.evaluateJavascript("window.__tv&&__tv.playing?__tv.playing():0") { r -> setAwake(r?.trim('"') == "1") }
    }

    private fun setAwake(on: Boolean) {
        if (on == screenAwake) return
        screenAwake = on
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun reloadPage() {
        if (popup != null) { active.reload(); return }
        if (errorShown) openSite(Prefs.getUrl(this), resume = false) else web.reload()
    }

    // ---------- Typing ----------

    private fun showTextDialog(value: String, hint: String, type: String, search: Boolean) {
        if (textDialog?.isShowing == true) return
        val pad = dp(20).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val input = EditText(this).apply {
            textSize = 24f
            this.hint = hint
            inputType = when (type) {
                "password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                "email" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                "url" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                "number" -> InputType.TYPE_CLASS_NUMBER
                "tel" -> InputType.TYPE_CLASS_PHONE
                "multiline" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT
            }
            if (type != "multiline") imeOptions = if (search) EditorInfo.IME_ACTION_SEARCH else EditorInfo.IME_ACTION_DONE
            setText(value)
            setSelection(text.length)
        }
        box.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (type == "password") {
            val show = CheckBox(this).apply {
                text = "Show password"
                setOnCheckedChangeListener { _, checked ->
                    input.inputType = InputType.TYPE_CLASS_TEXT or
                        (if (checked) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD)
                    input.setSelection(input.text.length)
                }
            }
            box.addView(show)
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (hint.isBlank()) "Type text" else hint)
            .setView(box)
            .setPositiveButton(if (search) "Search" else "Submit") { _, _ -> sendText(input.text.toString(), true) }
            .setNeutralButton("Done") { _, _ -> sendText(input.text.toString(), false) }
            .setNegativeButton("Cancel", null)
            .create()

        input.setOnEditorActionListener { _, actionId, _ ->
            when (actionId) {
                EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_GO -> {
                    sendText(input.text.toString(), true); dlg.dismiss(); true
                }
                EditorInfo.IME_ACTION_DONE -> {
                    sendText(input.text.toString(), false); dlg.dismiss(); true
                }
                else -> false
            }
        }
        dlg.setOnDismissListener { textDialog = null; active.requestFocus() }
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        textDialog = dlg
        dlg.show()
        input.requestFocus()
        input.post {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun sendText(text: String, submit: Boolean) {
        js("window.__tv&&__tv.setText(${JSONObject.quote(text)},$submit)")
    }

    private fun hideIme() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(active.windowToken, 0)
    }

    // ---------- Menu ----------

    private fun showMenu() {
        val url = active.url
        val shieldsLabel = if (!AdBlocker.isEnabled(this)) "Shields: OFF"
            else if (AdBlocker.isSiteAllowed(this, url)) "Shields: down for this site"
            else "Shields: ${AdBlocker.pageBlocked.get()} ads & trackers blocked here"
        val site = Prefs.siteName(Prefs.getUrl(this) ?: "")
        val items = listOf<Pair<String, () -> Unit>>(
            "Resume" to {},
            "Reload page" to { reloadPage() },
            "Go to home page" to { openSite(Prefs.getUrl(this), resume = false) },
            "Websites: $site  (switch / add)" to { showSites() },
            "$shieldsLabel  (select for options)" to { showShields() },
            "Navigation: ${modeName()}  (select to change)" to {
                mode = (mode + 1) % 3
                Prefs.setSiteMode(this, Prefs.getUrl(this), mode)
                applyMode()
                toast("Navigation for $site: ${modeName()}")
            },
            "TV version of this site: " + (if (Prefs.isTvSite(this, url)) "ON" else "OFF") to { toggleTv() },
            "Desktop version of this site: " + (if (Prefs.isDesktop(this, url)) "ON" else "OFF") to { toggleDesktop() },
            "Text size: ${Prefs.textZoom(this)}%" to { showTextSize() },
            "Saved passwords" to { showSavedLogins() },
            "Sign out of all websites" to { signOutEverywhere() },
            "Remote help" to { showHelp() },
            "Exit app" to {
                CookieManager.getInstance().flush()
                finishAffinity()
            }
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.app_name)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private fun showHelp() {
        AlertDialog.Builder(this)
            .setTitle("Remote help")
            .setMessage(
                "Arrow keys: jump between links and buttons\n" +
                "OK: select / open the typing box on a text field\n" +
                "Back: close a pop-up, otherwise previous page (menu on the first page)\n" +
                "MENU, or hold OK: open this menu (Shields, websites, settings)\n" +
                "Play/Pause: play or pause the video\n" +
                "Play/Pause twice quickly: switch between the pointer and jumping between buttons\n" +
                "CH up/down: jump a screen up or down\n" +
                "Pointer: hold an arrow to speed up; it snaps onto buttons; push against an edge to scroll\n" +
                "Fullscreen video: OK = play/pause, Left/Right = 10 s, Down = player buttons\n\n" +
                "You stay signed in to websites until you sign out on the site " +
                "(or use \"Sign out of all websites\" in this menu).\n\n" +
                "If a site doesn't respond well, change Navigation to Cursor from the menu (it's remembered per website). " +
                "If a site looks cramped, try \"Desktop version of this site\". " +
                "If a site breaks, turn Shields down for that site."
            )
            .setPositiveButton("Close", null)
            .show()
    }

    // ---------- Lifecycle ----------

    override fun onResume() {
        super.onResume()
        web.onResume()
        popup?.onResume()
        root.removeCallbacks(awakeCheck)
        root.postDelayed(awakeCheck, 3000)
    }

    override fun onPause() {
        root.removeCallbacks(awakeCheck)
        setAwake(false)
        popup?.onPause()
        web.onPause()
        // Write cookies (logins) to disk now: the TV may kill the app at any moment once it's in the background.
        CookieManager.getInstance().flush()
        AdBlocker.flushTotal(this)
        super.onPause()
    }

    override fun onStop() {
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        popup?.destroy()
        popup = null
        root.removeAllViews()
        web.destroy()
        super.onDestroy()
    }

    private fun dp(v: Int): Float = v * resources.displayMetrics.density
}

private class CursorView(context: Context) : View(context) {
    /** True when the pointer is over a link/button: drawn with a blue glow. */
    var clickable = false
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3f
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#AA4F8CFF") }
    private val path = android.graphics.Path()

    override fun onDraw(canvas: Canvas) {
        val s = width.toFloat()
        val tipX = s * 0.12f
        val tipY = s * 0.06f
        if (clickable) canvas.drawCircle(tipX, tipY, s * 0.26f, glow)
        path.reset()
        path.moveTo(tipX, tipY)
        path.lineTo(tipX, tipY + s * 0.78f)
        path.lineTo(tipX + s * 0.20f, tipY + s * 0.60f)
        path.lineTo(tipX + s * 0.34f, tipY + s * 0.90f)
        path.lineTo(tipX + s * 0.46f, tipY + s * 0.84f)
        path.lineTo(tipX + s * 0.32f, tipY + s * 0.55f)
        path.lineTo(tipX + s * 0.58f, tipY + s * 0.55f)
        path.close()
        fill.color = if (clickable) Color.parseColor("#DDE8FF") else Color.WHITE
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
    }
}
