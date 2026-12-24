package dev.apksim.flutterfixture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.android.RenderMode
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.common.StandardMethodCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import io.flutter.view.TextureRegistry

private const val TAG = "fixture"

/** Kotlin's half of lib/native.dart. What it does it logs as "fixture-kt ...". */
open class MainActivity : FlutterActivity() {
    private val main = Handler(Looper.getMainLooper())
    private var picture: Picture? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        val calls = MethodChannel(messenger, "fixture/calls")
        calls.setMethodCallHandler { call, result -> onCall(flutterEngine, calls, call, result) }
        val queue = messenger.makeBackgroundTaskQueue()
        MethodChannel(messenger, "fixture/background", StandardMethodCodec.INSTANCE, queue).setMethodCallHandler { _, r ->
            r.success(if (Looper.myLooper() == Looper.getMainLooper()) "main thread" else "off the main thread")
        }
        EventChannel(messenger, "fixture/ticks").setStreamHandler(Ticks(main))
        flutterEngine.platformViewsController.registry.registerViewFactory("fixture/textview", TextViews)
        flutterEngine.platformViewsController.registry.registerViewFactory("fixture/webview", WebViews)
    }

    private fun onCall(engine: FlutterEngine, calls: MethodChannel, call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "echo" -> result.success(call.arguments)
            "types" -> result.success((call.arguments as Map<*, *>).values.map { it?.javaClass?.simpleName ?: "null" }.sorted().joinToString(" "))
            "fail" -> result.error("E42", "on purpose", mapOf("why" to "a test"))
            "callBack" -> calls.invokeMethod("ping", 7, object : MethodChannel.Result {
                override fun success(r: Any?) = result.success(r)
                override fun error(code: String, message: String?, details: Any?) = result.error(code, message, details)
                override fun notImplemented() = result.notImplemented()
            })
            "acceptingText" -> result.success(getSystemService(InputMethodManager::class.java).isAcceptingText)
            "filesDir" -> result.success(filesDir.path)
            "openTexture" -> {
                picture?.close()
                val p = if (call.arguments == "producer") Picture.producer(engine.renderer) else Picture.surfaceTexture(engine.renderer)
                picture = p
                p.start()
                result.success(p.id)
            }
            "closeTexture" -> { picture?.close(); picture = null; result.success(null) }
            else -> result.notImplemented()
        }
    }

    override fun onDestroy() {
        picture?.close()
        picture = null
        super.onDestroy()
    }
}

/** The same app in a TextureView. */
class TextureModeActivity : MainActivity() {
    override fun getRenderMode() = RenderMode.texture
}

/** 0, 1, ... up to the count asked for, 50 ms apart, then the end of the stream. */
private class Ticks(private val main: Handler) : EventChannel.StreamHandler {
    private var next: Runnable? = null

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        val count = arguments as Int
        var i = 0
        next = object : Runnable {
            override fun run() {
                if (i == count) return events.endOfStream()
                events.success(i++)
                main.postDelayed(this, 50)
            }
        }.also { main.post(it) }
    }

    override fun onCancel(arguments: Any?) {
        next?.let(main::removeCallbacks)
        next = null
    }
}

private object TextViews : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        val params = args as Map<*, *>
        var taps = 0
        val text = TextView(context).apply {
            setBackgroundColor((params["color"] as Number).toInt())
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            text = "native text, 0 taps"
            setOnClickListener {
                text = "native text, ${++taps} taps"
                Log.i(TAG, "fixture-kt ${params["route"]} taps=$taps")
            }
        }
        return object : PlatformView {
            override fun getView(): View = text
            override fun dispose() { Log.i(TAG, "fixture-kt ${params["route"]} disposed") }
        }
    }
}

/** A WebView with a page of its own: a heading, a button that calls the app, a field, a checkbox and a link. */
private object WebViews : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    private const val PAGE = """<!doctype html><html><head><title>Fixture page</title>
<meta name="viewport" content="width=device-width, initial-scale=1"></head>
<body style="background:#FFE082;margin:0;padding:16px;font:16px sans-serif">
<h1>Web heading</h1>
<button aria-label="Web button" style="font-size:20px;padding:12px"
  onclick="document.getElementById('out').textContent='clicked'; Host.say('button')">Press</button>
<p><input id="code" placeholder="Web field" style="font-size:20px"></p>
<p><input type="password" id="pw" placeholder="Web password" style="font-size:20px"></p>
<p><label><input type="checkbox" id="box" onchange="Host.say('box ' + this.checked)"> Web box</label></p>
<p><a href="https://fixture.invalid/taken">Web link</a></p>
<div id="out">idle</div>
<script>document.getElementById('code').addEventListener('input', e => Host.say('typed ' + e.target.value));</script>
</body></html>"""

    @SuppressLint("SetJavaScriptEnabled")
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        val web = WebView(context)
        web.settings.javaScriptEnabled = true
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun say(what: String) { Log.i(TAG, "fixture-kt webview said=$what") }
        }, "Host")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) { Log.i(TAG, "fixture-kt webview finished=${view.title}") }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                Log.i(TAG, "fixture-kt webview asked=${request.url}")
                return true
            }
        }
        web.loadDataWithBaseURL(null, PAGE, "text/html", "utf-8", null)
        return object : PlatformView {
            override fun getView(): View = web
            override fun dispose() {
                web.destroy()
                Log.i(TAG, "fixture-kt webview disposed")
            }
        }
    }
}

/** An external texture drawn with Surface.lockCanvas, about 30 times a second: two flat halves and a bar that moves. */
private class Picture(val id: Long, private val surface: () -> Surface, private val release: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val paint = Paint()
    private var frames = 0
    private var closed = false

    fun start() = draw()

    private fun draw() {
        if (closed) return
        try {
            val s = surface()
            val c = s.lockCanvas(null)
            c.drawColor(LEFT)
            paint.color = RIGHT
            c.drawRect(WIDTH / 2f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), paint)
            paint.color = Color.BLACK
            val x = (frames * 6 % WIDTH).toFloat()
            c.drawRect(x, 0f, x + 6f, HEIGHT.toFloat(), paint)
            s.unlockCanvasAndPost(c)
            if (++frames % 30 == 0) Log.i(TAG, "fixture-kt texture frames=$frames")
        } catch (e: Exception) {
            Log.i(TAG, "fixture-kt texture failed: $e")
            return
        }
        main.postDelayed(::draw, 33)
    }

    fun close() {
        closed = true
        release()
    }

    companion object {
        const val WIDTH = 300
        const val HEIGHT = 200
        const val LEFT = 0xFF00BFA5.toInt()
        const val RIGHT = 0xFFFF4081.toInt()

        fun surfaceTexture(textures: TextureRegistry): Picture {
            val entry = textures.createSurfaceTexture()
            entry.surfaceTexture().setDefaultBufferSize(WIDTH, HEIGHT)
            val surface = Surface(entry.surfaceTexture())
            return Picture(entry.id(), { surface }, { surface.release(); entry.release() })
        }

        fun producer(textures: TextureRegistry): Picture {
            val producer = textures.createSurfaceProducer()
            producer.setSize(WIDTH, HEIGHT)
            return Picture(producer.id(), { producer.surface }, { producer.release() })
        }
    }
}
