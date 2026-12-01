package com.musiky.player

import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import androidx.activity.ComponentActivity

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()

        setContentView(webView)

        webView.loadUrl("file:///android_asset/index.html")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        webView.evaluateJavascript(
            """
            (function() {
                if (document.getElementById('srch').classList.contains('on')) {
                    closeSearch();
                    return 'search';
                }

                if (document.getElementById('sheet').classList.contains('open')) {
                    document.getElementById('sheet').classList.remove('open');
                    return 'player';
                }

                if (document.getElementById('addm').classList.contains('on')) {
                    document.getElementById('addm').classList.remove('on');
                    return 'modal';
                }

                return 'exit';
            })();
            """.trimIndent()
        ) { result ->
            if (result == "\"exit\"") {
                super.onBackPressed()
            }
        }
    }
}
