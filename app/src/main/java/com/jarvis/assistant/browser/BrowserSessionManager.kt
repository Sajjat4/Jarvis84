package com.jarvis.assistant.browser

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView

/**
 * Manages persistent cookies, DOM storage, and session continuity across Smart Browser runs.
 */
object BrowserSessionManager {

    fun configurePersistentSession(webView: WebView) {
        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)
            cookieManager.flush()
        }
    }

    fun flushCookies() {
        runCatching {
            CookieManager.getInstance().flush()
        }
    }

    fun clearPageCacheOnly(webView: WebView) {
        runCatching {
            webView.clearCache(false)
        }
    }

    fun clearAllSessionData(context: Context, webView: WebView? = null) {
        runCatching {
            webView?.clearCache(true)
            webView?.clearHistory()
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            context.deleteDatabase("webview.db")
            context.deleteDatabase("webviewCache.db")
        }
    }
}
