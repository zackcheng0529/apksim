package dev.apksim.composeapp

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView

/**
 * apksim://web?url=ADDRESS: a WebView with JavaScript on, and above it what its clients heard, one line each, so a
 * check reads it from the view tree: the page's start and end, its title, a refused load, a link the app took for
 * itself (an address that ends in #taken), and what the page sent through the "Host" JavaScript interface.
 */
class WebPageActivity : Activity() {
    private val heard = ArrayList<String>()
    private lateinit var status: TextView
    private lateinit var web: WebView

    private fun say(line: String) {
        heard += line
        android.util.Log.i("webpage", line)
        status.text = heard.takeLast(12).joinToString("\n")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val main = Handler(Looper.getMainLooper())
        status = TextView(this).apply { textSize = 11f; contentDescription = null }
        if (intent?.data?.getQueryParameter("clear") != null) {
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            android.webkit.WebStorage.getInstance().deleteAllData()
            say("cleared")
        }
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) = say("started $url")
            override fun onPageFinished(view: WebView, url: String) =
                say("finished $url cookie=${android.webkit.CookieManager.getInstance().getCookie(url)} back=${view.canGoBack()}")
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) =
                say("error ${error.errorCode} main=${request.isForMainFrame} ${request.url}")
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val taken = request.url.toString().endsWith("#taken")
                say((if (taken) "took " else "let ") + request.url)
                return taken
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String) = say("title $title")
            override fun onProgressChanged(view: WebView, progress: Int) {
                if (progress == 100) say("progress 100")
            }
        }
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun postMessage(message: String) {
                main.post { say("message $message") }
            }
        }, "Host")
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(status, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 420))
        column.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(column)
        val url = intent?.data?.getQueryParameter("url")
        if (url != null) web.loadUrl(url) else say("no url")
        if (intent?.data?.getQueryParameter("eval") != null) {
            main.postDelayed({ web.evaluateJavascript(intent.data!!.getQueryParameter("eval")!!) { say("evaluated $it") } }, 2500)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) {
            say("going back")
            web.goBack()
        } else {
            super.onBackPressed()
        }
    }
}
