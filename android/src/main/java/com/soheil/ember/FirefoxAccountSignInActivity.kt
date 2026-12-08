package com.soheil.ember

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.soheil.ember.data.currentFirefoxBrowserUserAgent

/** Firefox Accounts sign-in hosted inside Ember; credentials stay on Mozilla's HTTPS pages. */
class FirefoxAccountSignInActivity : Activity() {
    private var callbackHandled = false
    private var pageProgress: ProgressBar? = null
    private var pageError: TextView? = null
    private var callbackPort = -1
    private var callbackPath = "/callback"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val startUrl = intent.getStringExtra(EXTRA_START_URL)
        val redirectUri = intent.getStringExtra(EXTRA_REDIRECT_URI)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val cancelLabel = intent.getStringExtra(EXTRA_CANCEL_LABEL).orEmpty()
        val errorLabel = intent.getStringExtra(EXTRA_ERROR_LABEL).orEmpty()
        val redirect = redirectUri?.let(Uri::parse)
        if (
            startUrl == null || redirect == null || redirect.scheme != "http" ||
                redirect.host != "127.0.0.1" || redirect.port !in 1..65535 ||
                redirect.path != "/callback" || redirect.query != null || redirect.fragment != null ||
                !isFirefoxAuthorizationUrl(startUrl)
        ) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        callbackPort = redirect.port
        callbackPath = redirect.path.orEmpty()
        buildPage(startUrl, title, cancelLabel, errorLabel)
    }

    @Suppress("SetJavaScriptEnabled")
    private fun buildPage(startUrl: String, title: String, cancelLabel: String, errorLabel: String) {
        val background = resolveThemeColor(android.R.attr.colorBackground, Color.WHITE)
        val foreground = resolveThemeColor(android.R.attr.textColorPrimary, Color.rgb(35, 33, 32))
        val accent = resolveThemeColor(android.R.attr.colorAccent, Color.rgb(0, 115, 93))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(background)
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
            minimumHeight = dp(56)
        }
        val cancel = TextView(this).apply {
            text = cancelLabel
            textSize = 14f
            setTextColor(accent)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(8), 0, dp(12), 0)
            isFocusable = true
            isClickable = true
            setOnClickListener { cancelSignIn() }
        }
        val heading = TextView(this).apply {
            text = title
            textSize = 18f
            setTextColor(foreground)
            maxLines = 1
        }
        toolbar.addView(cancel, LinearLayout.LayoutParams(-2, -2))
        toolbar.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        pageProgress = progress
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))

        val error = TextView(this).apply {
            text = errorLabel
            textSize = 14f
            setTextColor(foreground)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(16))
            visibility = View.GONE
        }
        pageError = error
        root.addView(error, LinearLayout.LayoutParams(-1, -2))

        val webView = WebView(this).apply {
            setBackgroundColor(background)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.userAgentString = currentFirefoxBrowserUserAgent()
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progress.isIndeterminate = false
                    progress.progress = newProgress
                    progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return false
                    return handleNavigation(request.url)
                }

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                    handleNavigation(Uri.parse(url))

                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    if (url != null && handleCallback(Uri.parse(url))) return
                    progress.isIndeterminate = true
                    progress.visibility = View.VISIBLE
                    error.visibility = View.GONE
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    failure: android.webkit.WebResourceError,
                ) {
                    if (request.isForMainFrame && !callbackHandled) {
                        progress.visibility = View.GONE
                        error.visibility = View.VISIBLE
                    }
                }

                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
                    handler.cancel()
                    progress.visibility = View.GONE
                    pageError?.visibility = View.VISIBLE
                }
            }
        }
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        webView.loadUrl(startUrl)
    }

    private fun handleNavigation(uri: Uri): Boolean {
        if (handleCallback(uri)) return true
        // Keep sign-in contained in Ember. Reject cleartext and non-web intents.
        return uri.scheme != "https"
    }

    private fun handleCallback(uri: Uri): Boolean {
        if (callbackHandled || uri.scheme != "http" || uri.host != "127.0.0.1") return false
        if (uri.port != callbackPort || uri.path != callbackPath) {
            setResult(RESULT_CANCELED)
            finish()
            return true
        }
        callbackHandled = true
        setResult(RESULT_OK, Intent().putExtra(EXTRA_CALLBACK_URL, uri.toString()))
        finish()
        return true
    }

    private fun cancelSignIn() {
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun isFirefoxAuthorizationUrl(value: String): Boolean = runCatching {
        val uri = Uri.parse(value)
        uri.scheme == "https" && uri.host == "accounts.firefox.com" &&
            uri.path == "/authorization" && uri.userInfo == null
    }.getOrDefault(false)

    private fun resolveThemeColor(attribute: Int, fallback: Int): Int {
        val attributes = obtainStyledAttributes(intArrayOf(attribute))
        return try {
            attributes.getColor(0, fallback)
        } finally {
            attributes.recycle()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_START_URL = "com.soheil.ember.firefox_signin.start_url"
        const val EXTRA_REDIRECT_URI = "com.soheil.ember.firefox_signin.redirect_uri"
        const val EXTRA_CALLBACK_URL = "com.soheil.ember.firefox_signin.callback_url"
        const val EXTRA_TITLE = "com.soheil.ember.firefox_signin.title"
        const val EXTRA_CANCEL_LABEL = "com.soheil.ember.firefox_signin.cancel"
        const val EXTRA_ERROR_LABEL = "com.soheil.ember.firefox_signin.error"
    }
}
