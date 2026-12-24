package dev.apksim.web;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One WebView's page in the instance's browser ({@link Engine}): a tab of its own, sized as the view, drawn from the
 * pictures the browser sends, given the view's touches and keys, and reporting to the app's WebViewClient and
 * WebChromeClient as a device's WebView does. Everything here but {@link #event} runs on the main thread; the browser's
 * events arrive on the engine's thread and are posted to it.
 *
 * <p>Not as a device (docs/internals/web-engine.md): a JavaScript interface's method returns nothing to the page, the
 * view's own scroll position stays 0 (the page scrolls inside the browser), no file chooser, downloads, zoom, find or
 * printing, and the browser is Chromium for desktop told to behave as a phone's, not Android's WebView build.
 */
public final class WebPage {
  /** What the page needs of the view's shadow. */
  public interface Owner {
    WebViewClient client();

    WebChromeClient chrome();

    WebSettings settings();
  }

  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  /** The pages there are (weakly: an app may drop a WebView without destroying it). */
  private static final java.util.Set<WebPage> PAGES =
      java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
  private static final String HOST = "__apksimHost";
  /** In every document: tells which element has the focus (the keyboard's cue) and the title as it changes. */
  private static final String HOST_JS = """
      (() => {
        if (window.__apksimHooked) return; window.__apksimHooked = true;
        const send = m => { try { %s(JSON.stringify(m)); } catch (e) {} };
        const editable = e => !!e && (e.isContentEditable || e.tagName === 'TEXTAREA' || e.tagName === 'SELECT' && false
            || (e.tagName === 'INPUT' && !/^(button|checkbox|radio|submit|reset|file|image|range|color|hidden)$/i.test(e.type)));
        const focus = () => { const e = document.activeElement;
          send({t: 'focus', editable: editable(e), type: e && e.type || '', mode: e && e.inputMode || ''}); };
        addEventListener('focusin', focus, true);
        addEventListener('focusout', () => setTimeout(focus, 0), true);
        const title = () => send({t: 'title', v: document.title});
        addEventListener('DOMContentLoaded', () => { title();
          new MutationObserver(title).observe(document.head || document.documentElement, {subtree: true, childList: true, characterData: true});
        });
      })()""".formatted(HOST);

  private static ExecutorService bridge;

  private final WebView view;
  private final Owner owner;
  private final float density;
  private final Map<String, Object> interfaces = new LinkedHashMap<>();
  private final Map<String, String> interfaceScripts = new LinkedHashMap<>();
  private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final WebNodes nodes;
  private Engine engine;
  private String session;
  private String target;
  private boolean destroyed;
  private boolean failed;
  private Bitmap frame;
  private String url;
  private String originalUrl;
  private String title;
  private int progress = 100;
  private int historyIndex;
  private int historyLength;
  private long ownNavigationUntil;
  private String metricsSent;
  private Map<String, String> extraHeaders;
  private String mainRequest;
  private String failedUrl;
  private boolean editing;
  private String editType = "";
  private int composing;
  private int width;
  private int height;
  private int background = 0xFFFFFFFF;

  public WebPage(WebView view, Owner owner) {
    this.view = view;
    this.owner = owner;
    this.density = view.getResources().getDisplayMetrics().density;
    this.nodes = new WebNodes(view, this);
    view.setWillNotDraw(false);  // a view group draws nothing of its own; the device's provider says this too
    PAGES.add(this);
  }

  // ------------------------------------------------------------------ the tab

  /** The page's tab, made at the first use: null if the browser could not be started (said once). */
  private boolean ready() {
    if (destroyed || failed) return false;
    if (session != null && !engine.dead()) return true;
    try {
      engine = Engine.get(view.getContext().getDataDir());
      Map<String, Object> made = engine.call(null, "Target.createTarget", J.obj("url", "about:blank"))
          .get(10, java.util.concurrent.TimeUnit.SECONDS);
      target = J.str(made.get("targetId"));
      Map<String, Object> attached = engine.call(null, "Target.attachToTarget", J.obj("targetId", target, "flatten", true))
          .get(10, java.util.concurrent.TimeUnit.SECONDS);
      session = J.str(attached.get("sessionId"));
    } catch (Exception e) {
      failed = true;
      System.err.println("[apksim] web engine: no page for a WebView: " + e);
      return false;
    }
    metricsSent = null;
    engine.listen(session, this::event);
    send("Page.enable", J.obj());
    send("Runtime.enable", J.obj());
    send("Network.enable", J.obj());
    send("Accessibility.enable", J.obj());
    send("Runtime.addBinding", J.obj("name", HOST));
    send("Page.addScriptToEvaluateOnNewDocument", J.obj("source", HOST_JS));
    for (Map.Entry<String, Object> e : interfaces.entrySet()) installInterface(e.getKey(), e.getValue());
    send("Fetch.enable", J.obj("patterns", List.of(J.obj("urlPattern", "*", "resourceType", "Document", "requestStage", "Request"))));
    send("Emulation.setTouchEmulationEnabled", J.obj("enabled", true, "maxTouchPoints", 5));
    // (Not Emulation.setFocusEmulationEnabled: sent right after attaching it ends the page's process in this build,
    // and a headless page has the focus anyway.)
    String agent = owner.settings() == null ? null : owner.settings().getUserAgentString();
    // Robolectric's settings start with a phone of 2011's; an app that set its own has another.
    boolean own = agent != null && !agent.isEmpty() && !agent.contains("Android 4.0.3; ko-kr; LG-L160L");
    send("Emulation.setUserAgentOverride", J.obj("userAgent", own ? agent : defaultAgent(),
        "acceptLanguage", Locale.getDefault().toLanguageTag(), "platform", "Linux armv81"));
    metrics();
    // The page's own process answers only once it runs, and the browser would take a navigation before that: its
    // events (the frame navigated, the page loaded) would then go to nobody. So the last of these is waited for.
    engine.ask(session, "Runtime.evaluate", J.obj("expression", "1"), 10_000);
    send("Page.startScreencast", J.obj("format", "jpeg", "quality", 92, "everyNthFrame", 1));
    return true;
  }

  private String defaultAgent() {
    boolean tablet = view.getResources().getConfiguration().smallestScreenWidthDp >= 600;
    return "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + "; " + Build.MODEL + " Build/" + Build.ID
        + "; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/" + engine.version
        + (tablet ? "" : " Mobile") + " Safari/537.36";
  }

  private void metrics() {
    int w = width > 0 ? width : view.getWidth();
    int h = height > 0 ? height : view.getHeight();
    if (session == null || w <= 0 || h <= 0) return;
    // Without WebSettings.setUseWideViewPort a device lays every page out at the view's width and reads no viewport
    // tag: a desktop browser's rule, which is "mobile" off here.
    boolean wide = owner.settings() != null && owner.settings().getUseWideViewPort();
    String sent = w + "x" + h + (wide ? " wide" : "");
    if (sent.equals(metricsSent)) return;
    metricsSent = sent;
    send("Emulation.setDeviceMetricsOverride", J.obj("width", Math.round(w / density), "height", Math.round(h / density),
        "deviceScaleFactor", density, "mobile", wide));
  }

  private void send(String method, Map<String, Object> params) {
    if (session != null) engine.call(session, method, params);
  }

  Map<String, Object> ask(String method, Map<String, Object> params, long ms) {
    return ready() ? engine.ask(session, method, params, ms) : null;
  }

  /** What a layout snapshot's rectangles are divided by to be CSS pixels. */
  double snapshotScale() {
    return engine == null ? 1 : engine.scale;
  }

  float density() {
    return density;
  }

  // ------------------------------------------------------------------ loading

  public void loadUrl(String address, Map<String, String> headers) {
    if (address == null) return;
    if (address.startsWith("javascript:")) {
      evaluate(Uri.decode(address.substring("javascript:".length())), null);
      return;
    }
    if (address.regionMatches(true, 0, "file:", 0, 5)) {
      // A device's file addresses are the app's own folders and its APK's assets, neither of which the browser sees
      // under that name; and no page gets to read the Mac's files.
      System.err.println("[apksim] known gap: WebView.loadUrl of a file: address is refused (web-engine.md)");
      WebViewClient client = owner.client();
      if (client != null) {
        MAIN.post(() -> client.onReceivedError(view, request(address, "GET", Map.of(), true, false), error("net::ERR_ACCESS_DENIED")));
      }
      return;
    }
    if (!ready()) return;
    beforeNavigation();
    metrics();
    extraHeaders = headers == null || headers.isEmpty() ? null : new LinkedHashMap<>(headers);
    originalUrl = address;
    progress(10);
    send("Page.navigate", J.obj("url", address));
  }

  public void loadData(String data, String mime, String encoding, String baseUrl) {
    if (!ready()) return;
    beforeNavigation();
    String type = mime == null || mime.isEmpty() ? "text/html" : mime;
    byte[] bytes = "base64".equalsIgnoreCase(encoding) ? Base64.getMimeDecoder().decode(data == null ? "" : data)
        : (data == null ? "" : data).getBytes(StandardCharsets.UTF_8);
    String address = "data:" + type + ";charset=utf-8;base64," + Base64.getEncoder().encodeToString(bytes);
    originalUrl = baseUrl == null ? "about:blank" : baseUrl;
    progress(10);
    if (baseUrl != null && (baseUrl.startsWith("http:") || baseUrl.startsWith("https:")) && type.contains("html")) {
      // The base decides the page's origin and what its relative addresses mean: the document is put into a frame that
      // is at that address, as a device does.
      String html = new String(bytes, StandardCharsets.UTF_8);
      pendingHtml = html;
      pendingBase = baseUrl;
      send("Page.navigate", J.obj("url", baseUrl));
    } else {
      send("Page.navigate", J.obj("url", address));
    }
  }

  private String pendingHtml;
  private String pendingBase;

  public void postUrl(String address, byte[] body) {
    if (!ready()) return;
    beforeNavigation();
    originalUrl = address;
    String form = "(() => { const f = document.createElement('form'); f.method = 'POST'; f.action = " + J.quote(address) + ";"
        + "for (const [k, v] of new URLSearchParams(" + J.quote(new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8))
        + ")) { const i = document.createElement('input'); i.type = 'hidden'; i.name = k; i.value = v; f.appendChild(i); }"
        + "document.documentElement.appendChild(f); f.submit(); })()";
    send("Runtime.evaluate", J.obj("expression", form));
  }

  private void beforeNavigation() {
    ownNavigationUntil = SystemClock.uptimeMillis() + 5000;
    WebSettings s = owner.settings();
    send("Emulation.setScriptExecutionDisabled", J.obj("value", s != null && !s.getJavaScriptEnabled()));
    pendingHtml = null;
    pendingBase = null;
  }

  public void reload() {
    if (!ready()) return;
    beforeNavigation();
    send("Page.reload", J.obj());
  }

  public void stopLoading() {
    if (session != null) send("Page.stopLoading", J.obj());
  }

  public boolean canGoBack() {
    return historyNow()[0] > 0;
  }

  public boolean canGoForward() {
    int[] h = historyNow();
    return h[0] < h[1] - 1;
  }

  /**
   * Where the page is in its history and how long that is, asked now (an app asks in onPageFinished, or as Back is
   * pressed); the tab's own first entry, the blank page it was made with, is not the app's and is not counted.
   */
  private int[] historyNow() {
    if (session == null || engine == null || engine.dead()) return new int[] {0, 0};
    Map<String, Object> h = engine.ask(session, "Page.getNavigationHistory", J.obj(), 2000);
    if (h == null) return new int[] {historyIndex, historyLength};
    List<Object> entries = J.list(h.get("entries"));
    int base = !entries.isEmpty() && "about:blank".equals(J.str(J.map(entries.get(0)).get("url"))) ? 1 : 0;
    historyIndex = Math.max(0, J.integer(h.get("currentIndex")) - base);
    historyLength = Math.max(0, entries.size() - base);
    return new int[] {historyIndex, historyLength};
  }

  public void goBackOrForward(int steps) {
    if (session == null) return;
    Map<String, Object> h = engine.ask(session, "Page.getNavigationHistory", J.obj(), 2000);
    if (h == null) return;
    List<Object> entries = J.list(h.get("entries"));
    int to = J.integer(h.get("currentIndex")) + steps;
    int base = !entries.isEmpty() && "about:blank".equals(J.str(J.map(entries.get(0)).get("url"))) ? 1 : 0;
    if (to < base || to >= entries.size()) return;
    ownNavigationUntil = SystemClock.uptimeMillis() + 5000;
    send("Page.navigateToHistoryEntry", J.obj("entryId", J.map(entries.get(to)).get("id")));
  }

  private void history() {
    if (session == null) return;
    // (Kept for callers that only mark a change: the numbers are asked for when an app wants them, historyNow.)
  }

  public String url() {
    return url;
  }

  public String originalUrl() {
    return originalUrl != null ? originalUrl : url;
  }

  public String title() {
    return title;
  }

  public int progress() {
    return progress;
  }

  public void clearHistory() {
    if (session != null) send("Page.resetNavigationHistory", J.obj());
    historyIndex = 0;
    historyLength = Math.min(historyLength, 1);
  }

  public void clearCache() {
    if (session != null) send("Network.clearBrowserCache", J.obj());
  }

  public void background(int colour) {
    background = colour;
  }

  // ------------------------------------------------------------------ JavaScript

  public void evaluate(String script, ValueCallback<String> result) {
    if (!ready()) {
      if (result != null) MAIN.post(() -> result.onReceiveValue("null"));
      return;
    }
    engine.call(session, "Runtime.evaluate", J.obj("expression", script, "returnByValue", true, "userGesture", true))
        .whenComplete((r, e) -> {
          if (result == null) return;
          Map<String, Object> value = r == null ? Map.of() : J.map(r.get("result"));
          boolean threw = r == null || r.get("exceptionDetails") != null;
          String json = threw || !value.containsKey("value") ? "null" : J.write(value.get("value"));
          MAIN.post(() -> result.onReceiveValue(json));
        });
  }

  public void addInterface(Object object, String name) {
    if (object == null || name == null) return;
    interfaces.put(name, object);
    if (session != null) installInterface(name, object);
  }

  public void removeInterface(String name) {
    interfaces.remove(name);
    String id = interfaceScripts.remove(name);
    if (id != null && session != null) send("Page.removeScriptToEvaluateOnNewDocument", J.obj("identifier", id));
  }

  /** In documents loaded from now on, as on a device: {@code window.NAME} with the object's annotated methods. */
  private void installInterface(String name, Object object) {
    List<String> methods = new ArrayList<>();
    for (Method m : object.getClass().getMethods()) {
      if (m.isAnnotationPresent(JavascriptInterface.class) && !methods.contains(m.getName())) methods.add(m.getName());
    }
    String script = "(() => { const o = {}; for (const m of " + J.write(methods) + ") o[m] = (...a) => { " + HOST
        + "(JSON.stringify({t: 'call', o: " + J.quote(name) + ", m: m, a: a.map(x => x === undefined ? null : x)})); };"
        + " Object.defineProperty(window, " + J.quote(name) + ", {value: o, configurable: true, writable: true}); })()";
    engine.call(session, "Page.addScriptToEvaluateOnNewDocument", J.obj("source", script))
        .thenAccept(r -> MAIN.post(() -> interfaceScripts.put(name, J.str(r.get("identifier")))));
  }

  /** A page's call of an interface method, on the thread a device has for them (not the main one). */
  private void interfaceCall(Map<String, Object> m) {
    Object object = interfaces.get(J.str(m.get("o")));
    if (object == null) return;
    List<Object> args = J.list(m.get("a"));
    for (Method method : object.getClass().getMethods()) {
      if (!method.getName().equals(J.str(m.get("m"))) || !method.isAnnotationPresent(JavascriptInterface.class)
          || method.getParameterCount() != args.size()) {
        continue;
      }
      Object[] values = new Object[args.size()];
      Class<?>[] types = method.getParameterTypes();
      for (int i = 0; i < values.length; i++) values[i] = convert(args.get(i), types[i]);
      synchronized (WebPage.class) {
        if (bridge == null) {
          bridge = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "apksim-web-JavaBridge");
            t.setDaemon(true);
            return t;
          });
        }
      }
      bridge.execute(() -> {
        try {
          method.setAccessible(true);
          method.invoke(object, values);
        } catch (ReflectiveOperationException | RuntimeException e) {
          Throwable cause = e.getCause() != null ? e.getCause() : e;
          System.err.println("[apksim] web engine: " + m.get("o") + "." + m.get("m") + " threw " + cause);
        }
      });
      return;
    }
  }

  private static Object convert(Object v, Class<?> type) {
    if (type == String.class) return v == null ? null : v instanceof String ? v : J.write(v);
    if (type == boolean.class || type == Boolean.class) return v instanceof Boolean b ? b : J.num(v) != 0;
    if (type == int.class || type == Integer.class) return (int) J.num(v);
    if (type == long.class || type == Long.class) return (long) J.num(v);
    if (type == float.class || type == Float.class) return (float) J.num(v);
    if (type == double.class || type == Double.class) return J.num(v);
    if (type == short.class) return (short) J.num(v);
    if (type == byte.class) return (byte) J.num(v);
    if (type == char.class) return (char) J.num(v);
    return null;
  }

  // ------------------------------------------------------------------ the browser's events

  private void event(String method, Map<String, Object> p) {
    switch (method) {
      case "Page.screencastFrame" -> {
        engine.call(session, "Page.screencastFrameAck", J.obj("sessionId", p.get("sessionId")));
        byte[] bytes = Base64.getDecoder().decode(J.str(p.get("data")));
        Bitmap b = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (b != null) MAIN.post(() -> picture(b));
      }
      case "Fetch.requestPaused" -> {
        boolean main = target.equals(J.str(p.get("frameId")));
        Runnable go = main ? () -> MAIN.post(() -> paused(p))
            : () -> engine.call(session, "Fetch.continueRequest", J.obj("requestId", p.get("requestId")));
        // WebStorage.deleteAllData: an origin's storage goes before the first document from it since then.
        String origin = origin(J.str(J.at(p, "request", "url")));
        java.util.Set<String> emptied = emptiedSince;
        if (emptied != null && origin != null && emptied.add(origin)) {
          engine.call(session, "Storage.clearDataForOrigin", J.obj("origin", origin, "storageTypes", STORAGE)).whenComplete((r, e) -> go.run());
        } else {
          go.run();
        }
      }
      case "Page.frameNavigated", "Page.navigatedWithinDocument", "Page.domContentEventFired", "Page.loadEventFired",
          "Network.requestWillBeSent", "Network.loadingFailed", "Network.responseReceived", "Runtime.bindingCalled",
          "Runtime.consoleAPICalled", "Page.javascriptDialogOpening", "apksim.engineEnded" -> MAIN.post(() -> onMain(method, p));
      default -> { }
    }
  }

  private void onMain(String method, Map<String, Object> p) {
    if (destroyed) return;
    WebViewClient client = owner.client();
    WebChromeClient chrome = owner.chrome();
    switch (method) {
      case "Page.frameNavigated" -> {
        Map<String, Object> f = J.map(p.get("frame"));
        if (f.get("parentId") != null) return;
        ownNavigationUntil = 0;  // a data: page pauses for nobody, and a link in it is not the app's own navigation
        String unreachable = J.str(f.get("unreachableUrl"));
        if (pendingHtml != null && unreachable.isEmpty()) {
          // loadDataWithBaseURL: the frame is at the base now; its document becomes the app's.
          String html = pendingHtml;
          pendingHtml = null;
          send("Page.setDocumentContent", J.obj("frameId", target, "html", html));
        }
        url = !unreachable.isEmpty() ? unreachable : J.str(f.get("url")) + J.str(f.get("urlFragment"));
        failedUrl = unreachable.isEmpty() ? null : unreachable;
        title = null;
        history();
        nodes.changed();
        if (client != null) {
          client.onPageStarted(view, url, null);
          client.doUpdateVisitedHistory(view, url, false);
        }
        progress(Math.max(progress, 30));
      }
      case "Page.navigatedWithinDocument" -> {
        if (!target.equals(J.str(p.get("frameId")))) return;
        url = J.str(p.get("url"));
        history();
        nodes.changed();
        if (client != null) client.doUpdateVisitedHistory(view, url, false);
      }
      case "Page.domContentEventFired" -> progress(Math.max(progress, 80));
      case "Page.loadEventFired" -> {
        progress(100);
        nodes.changed();
        if (client != null) client.onPageFinished(view, url);
      }
      case "Network.requestWillBeSent" -> {
        if ("Document".equals(J.str(p.get("type"))) && target.equals(J.str(p.get("frameId")))) {
          mainRequest = J.str(p.get("requestId"));
        }
      }
      case "Network.responseReceived" -> {
        int status = J.integer(J.at(p, "response", "status"));
        if (client != null && status >= 400 && J.str(p.get("requestId")).equals(mainRequest)) {
          Map<String, String> headers = new LinkedHashMap<>();
          for (Map.Entry<String, Object> e : J.map(J.at(p, "response", "headers")).entrySet()) headers.put(e.getKey(), J.str(e.getValue()));
          String reason = J.str(J.at(p, "response", "statusText"));
          client.onReceivedHttpError(view, request(J.str(J.at(p, "response", "url")), "GET", Map.of(), true, false),
              new WebResourceResponse(J.str(J.at(p, "response", "mimeType")), "utf-8", status, reason.isEmpty() ? "Error" : reason, headers, null));
        }
      }
      case "Network.loadingFailed" -> {
        if (!J.str(p.get("requestId")).equals(mainRequest) || Boolean.TRUE.equals(p.get("canceled"))) return;
        mainRequest = null;
        String text = J.str(p.get("errorText"));
        if (text.contains("ERR_ABORTED")) return;
        String failing = failedUrl != null ? failedUrl : originalUrl != null ? originalUrl : url;
        if (client != null) client.onReceivedError(view, request(failing, "GET", Map.of(), true, false), error(text));
      }
      case "Runtime.bindingCalled" -> {
        if (!HOST.equals(J.str(p.get("name")))) return;
        Map<String, Object> m;
        try {
          m = J.map(J.parse(J.str(p.get("payload"))));
        } catch (RuntimeException e) {
          return;
        }
        switch (J.str(m.get("t"))) {
          case "call" -> interfaceCall(m);
          case "focus" -> focused(Boolean.TRUE.equals(m.get("editable")), J.str(m.get("type")), J.str(m.get("mode")));
          case "title" -> {
            String t = J.str(m.get("v"));
            if (!t.equals(title)) {
              title = t;
              if (chrome != null) chrome.onReceivedTitle(view, t);
            }
          }
          default -> { }
        }
        nodes.changed();
      }
      case "Runtime.consoleAPICalled" -> {
        if (chrome == null) return;
        StringBuilder text = new StringBuilder();
        for (Object a : J.list(p.get("args"))) {
          Map<String, Object> arg = J.map(a);
          if (text.length() > 0) text.append(' ');
          text.append(arg.containsKey("value") ? J.str(arg.get("value")) : J.str(arg.get("description")));
        }
        Map<String, Object> top = J.map(J.list(J.at(p, "stackTrace", "callFrames")).stream().findFirst().orElse(null));
        ConsoleMessage.MessageLevel level = switch (J.str(p.get("type"))) {
          case "error", "assert" -> ConsoleMessage.MessageLevel.ERROR;
          case "warning" -> ConsoleMessage.MessageLevel.WARNING;
          case "debug" -> ConsoleMessage.MessageLevel.DEBUG;
          case "info" -> ConsoleMessage.MessageLevel.TIP;
          default -> ConsoleMessage.MessageLevel.LOG;
        };
        chrome.onConsoleMessage(new ConsoleMessage(text.toString(), J.str(top.get("url")), J.integer(top.get("lineNumber")) + 1, level));
      }
      case "Page.javascriptDialogOpening" -> dialog(p, chrome);
      case "apksim.engineEnded" -> {
        session = null;
        System.err.println("[apksim] web engine: the browser ended; a WebView's page is gone until it loads again");
      }
      default -> { }
    }
  }

  private void progress(int value) {
    if (value == progress && value != 10) return;
    progress = value;
    WebChromeClient chrome = owner.chrome();
    if (chrome != null) chrome.onProgressChanged(view, value);
  }

  /** A document request of the main frame, held until the app's client has had its say (shouldOverrideUrlLoading). */
  private void paused(Map<String, Object> p) {
    if (destroyed || session == null) return;
    Map<String, Object> r = J.map(p.get("request"));
    String address = J.str(r.get("url")) + J.str(r.get("urlFragment"));
    boolean own = SystemClock.uptimeMillis() < ownNavigationUntil && p.get("redirectedRequestId") == null;
    WebViewClient client = owner.client();
    if (own) {
      ownNavigationUntil = 0;
      Map<String, Object> cont = J.obj("requestId", p.get("requestId"));
      if (extraHeaders != null) {
        List<Object> headers = new ArrayList<>();
        for (Map.Entry<String, Object> e : J.map(r.get("headers")).entrySet()) headers.add(J.obj("name", e.getKey(), "value", J.str(e.getValue())));
        for (Map.Entry<String, String> e : extraHeaders.entrySet()) headers.add(J.obj("name", e.getKey(), "value", e.getValue()));
        cont.put("headers", headers);
        extraHeaders = null;
      }
      send("Fetch.continueRequest", cont);
      return;
    }
    Map<String, String> headers = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : J.map(r.get("headers")).entrySet()) headers.put(e.getKey(), J.str(e.getValue()));
    boolean redirect = p.get("redirectedRequestId") != null;
    boolean taken = client != null && "GET".equals(J.str(r.get("method")))
        && client.shouldOverrideUrlLoading(view, request(address, J.str(r.get("method")), headers, true, redirect));
    if (taken) send("Fetch.failRequest", J.obj("requestId", p.get("requestId"), "errorReason", "Aborted"));
    else send("Fetch.continueRequest", J.obj("requestId", p.get("requestId")));
    if (!taken) originalUrl = redirect ? originalUrl : address;
  }

  private static WebResourceRequest request(String address, String method, Map<String, String> headers, boolean main, boolean redirect) {
    Uri uri = Uri.parse(address == null ? "" : address);
    return new WebResourceRequest() {
      @Override
      public Uri getUrl() {
        return uri;
      }

      @Override
      public boolean isForMainFrame() {
        return main;
      }

      @Override
      public boolean isRedirect() {
        return redirect;
      }

      @Override
      public boolean hasGesture() {
        return !redirect;
      }

      @Override
      public String getMethod() {
        return method;
      }

      @Override
      public Map<String, String> getRequestHeaders() {
        return headers;
      }
    };
  }

  private static WebResourceError error(String text) {
    int code = text.contains("NAME_NOT_RESOLVED") ? WebViewClient.ERROR_HOST_LOOKUP
        : text.contains("TIMED_OUT") ? WebViewClient.ERROR_TIMEOUT
        : text.contains("TOO_MANY_REDIRECTS") ? WebViewClient.ERROR_REDIRECT_LOOP
        : text.contains("SSL") || text.contains("CERT") ? WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
        : text.contains("UNKNOWN_URL_SCHEME") ? WebViewClient.ERROR_UNSUPPORTED_SCHEME
        : text.contains("CONNECTION") || text.contains("TUNNEL") || text.contains("INTERNET_DISCONNECTED")
            || text.contains("ADDRESS_UNREACHABLE") || text.contains("PROXY") ? WebViewClient.ERROR_CONNECT
        : WebViewClient.ERROR_UNKNOWN;
    return new WebResourceError() {
      /** javac does not see the accessor Robolectric adds to framework classes. */
      public Object $$robo$getData() {
        try {
          java.lang.reflect.Field f = WebResourceError.class.getDeclaredField("__robo_data__");
          f.setAccessible(true);
          return f.get(this);
        } catch (ReflectiveOperationException e) {
          return null;
        }
      }

      @Override
      public int getErrorCode() {
        return code;
      }

      @Override
      public CharSequence getDescription() {
        return text;
      }
    };
  }

  private void dialog(Map<String, Object> p, WebChromeClient chrome) {
    String message = J.str(p.get("message"));
    String type = J.str(p.get("type"));
    String at = J.str(p.get("url"));
    boolean[] answered = {false};
    JsPromptResult result = new JsPromptResult((JsResult r) -> {
      if (answered[0]) return;
      answered[0] = true;
      Map<String, Object> answer = J.obj("accept", r.getResult());
      if (r instanceof JsPromptResult pr && pr.getStringResult() != null) answer.put("promptText", pr.getStringResult());
      send("Page.handleJavaScriptDialog", answer);
    });
    boolean handled = chrome != null && switch (type) {
      case "confirm" -> chrome.onJsConfirm(view, at, message, result);
      case "prompt" -> chrome.onJsPrompt(view, at, message, J.str(p.get("defaultPrompt")), result);
      case "beforeunload" -> chrome.onJsBeforeUnload(view, at, message, result);
      default -> chrome.onJsAlert(view, at, message, result);
    };
    // No client took it: a device shows its own dialog; here it is answered as its first button would.
    if (!handled && !answered[0]) result.confirm();
  }

  // ------------------------------------------------------------------ pictures, touches, keys

  private void picture(Bitmap b) {
    if (destroyed) {
      b.recycle();
      return;
    }
    Bitmap old = frame;
    frame = b;
    if (old != null) old.recycle();
    view.invalidate();
  }

  public void draw(Canvas canvas) {
    canvas.drawColor(background);
    if (frame != null && !frame.isRecycled()) {
      canvas.drawBitmap(frame, null, new Rect(0, 0, view.getWidth(), view.getHeight()), paint);
    }
  }

  public void resize(int w, int h) {
    width = w;
    height = h;
    metrics();
    nodes.changed();
  }

  public boolean touch(MotionEvent e) {
    if (session == null) return false;
    int action = e.getActionMasked();
    // (The framework's constants are not compile-time ones in the instrumented jar: no switch over them.)
    String type = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN ? "touchStart"
        : action == MotionEvent.ACTION_MOVE ? "touchMove"
        : action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP ? "touchEnd"
        : action == MotionEvent.ACTION_CANCEL ? "touchCancel" : null;
    if (type == null) return false;
    if (action == MotionEvent.ACTION_DOWN && !view.isFocused()) view.requestFocus();
    List<Object> points = new ArrayList<>();
    boolean lifts = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL;
    for (int i = 0; i < e.getPointerCount(); i++) {
      if (lifts && (action != MotionEvent.ACTION_POINTER_UP || i == e.getActionIndex())) continue;
      points.add(J.obj("x", e.getX(i) / density, "y", e.getY(i) / density, "id", e.getPointerId(i)));
    }
    if (action == MotionEvent.ACTION_POINTER_UP) type = "touchMove";  // the others stay down
    send("Input.dispatchTouchEvent", J.obj("type", type, "touchPoints", points));
    nodes.changed();
    return true;
  }

  /** A tap in the middle of a rectangle of the page (CSS pixels): what an accessibility click does. */
  void tap(double x, double y) {
    send("Input.dispatchTouchEvent", J.obj("type", "touchStart", "touchPoints", List.of(J.obj("x", x, "y", y, "id", 0))));
    send("Input.dispatchTouchEvent", J.obj("type", "touchEnd", "touchPoints", List.of()));
    nodes.changed();
  }

  void wheel(double x, double y, double dy) {
    send("Input.dispatchMouseEvent", J.obj("type", "mouseWheel", "x", x, "y", y, "deltaX", 0, "deltaY", dy));
    nodes.changed();
  }

  public boolean key(KeyEvent e) {
    if (session == null) return false;
    boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
    if (e.getAction() != KeyEvent.ACTION_DOWN && e.getAction() != KeyEvent.ACTION_UP) {
      if (e.getAction() == KeyEvent.ACTION_MULTIPLE && e.getCharacters() != null) insert(e.getCharacters());
      return true;
    }
    String name;
    int vk;
    String text = null;
    int code = e.getKeyCode();
    if (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
      name = "Enter";
      vk = 13;
      text = "\r";
    } else if (code == KeyEvent.KEYCODE_DEL) {
      name = "Backspace";
      vk = 8;
    } else if (code == KeyEvent.KEYCODE_FORWARD_DEL) {
      name = "Delete";
      vk = 46;
    } else if (code == KeyEvent.KEYCODE_TAB) {
      name = "Tab";
      vk = 9;
    } else if (code == KeyEvent.KEYCODE_ESCAPE) {
      name = "Escape";
      vk = 27;
    } else if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
      name = "ArrowLeft";
      vk = 37;
    } else if (code == KeyEvent.KEYCODE_DPAD_UP) {
      name = "ArrowUp";
      vk = 38;
    } else if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
      name = "ArrowRight";
      vk = 39;
    } else if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
      name = "ArrowDown";
      vk = 40;
    } else if (code == KeyEvent.KEYCODE_MOVE_HOME) {
      name = "Home";
      vk = 36;
    } else if (code == KeyEvent.KEYCODE_MOVE_END) {
      name = "End";
      vk = 35;
    } else {
      int c = e.getUnicodeChar();
      if (c < 32) return false;
      text = new String(Character.toChars(c));
      name = text;
      vk = Character.toUpperCase(c) < 128 ? Character.toUpperCase(c) : 0;
    }
    Map<String, Object> m = J.obj("type", down ? (text == null ? "rawKeyDown" : "keyDown") : "keyUp", "key", name,
        "code", name.length() == 1 ? "" : name, "windowsVirtualKeyCode", vk, "nativeVirtualKeyCode", vk);
    if (down && text != null) {
      m.put("text", text);
      m.put("unmodifiedText", text);
    }
    int modifiers = (e.isAltPressed() ? 1 : 0) | (e.isCtrlPressed() ? 2 : 0) | (e.isMetaPressed() ? 4 : 0) | (e.isShiftPressed() ? 8 : 0);
    if (modifiers != 0) m.put("modifiers", modifiers);
    send("Input.dispatchKeyEvent", m);
    nodes.changed();
    return true;
  }

  private void insert(CharSequence text) {
    if (session == null || text == null || text.length() == 0) return;
    send("Input.insertText", J.obj("text", text.toString()));
    nodes.changed();
  }

  private void press(String name, int vk, int times) {
    for (int i = 0; i < times; i++) {
      send("Input.dispatchKeyEvent", J.obj("type", "rawKeyDown", "key", name, "code", name, "windowsVirtualKeyCode", vk, "nativeVirtualKeyCode", vk));
      send("Input.dispatchKeyEvent", J.obj("type", "keyUp", "key", name, "code", name, "windowsVirtualKeyCode", vk, "nativeVirtualKeyCode", vk));
    }
    nodes.changed();
  }

  /** The page's focus moved: a field that takes text is what the keyboard serves, as a device's WebView asks for. */
  private void focused(boolean editable, String type, String mode) {
    boolean was = editing;
    editing = editable;
    editType = editable ? (type + " " + mode).trim() : "";
    composing = 0;
    InputMethodManager imm = view.getContext().getSystemService(InputMethodManager.class);
    if (imm == null) return;
    if (editable) {
      if (!view.isFocused()) view.requestFocus();
      imm.restartInput(view);
      imm.showSoftInput(view, 0);
    } else if (was) {
      imm.restartInput(view);
      imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
    }
  }

  public boolean editing() {
    return editing;
  }

  public InputConnection input(EditorInfo info) {
    if (!editing) return null;
    info.inputType = editType.contains("password") ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        : editType.contains("number") || editType.contains("numeric") || editType.contains("decimal")
            ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
        : editType.contains("tel") ? InputType.TYPE_CLASS_PHONE
        : editType.contains("email") ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        : editType.contains("url") ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
        : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
    info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN
        | (editType.startsWith("textarea") ? EditorInfo.IME_ACTION_NONE : EditorInfo.IME_ACTION_GO);
    return new BaseInputConnection(view, false) {
      @Override
      public boolean commitText(CharSequence text, int newCursorPosition) {
        if (composing > 0) press("Backspace", 8, composing);
        composing = 0;
        insert(text);
        return true;
      }

      @Override
      public boolean setComposingText(CharSequence text, int newCursorPosition) {
        if (composing > 0) press("Backspace", 8, composing);
        insert(text);
        composing = text == null ? 0 : Character.codePointCount(text, 0, text.length());
        return true;
      }

      @Override
      public boolean finishComposingText() {
        composing = 0;
        return true;
      }

      @Override
      public boolean deleteSurroundingText(int before, int after) {
        press("Backspace", 8, before);
        press("Delete", 46, after);
        return true;
      }

      @Override
      public boolean sendKeyEvent(KeyEvent event) {
        return key(event);
      }

      @Override
      public boolean performEditorAction(int action) {
        send("Input.dispatchKeyEvent", J.obj("type", "keyDown", "key", "Enter", "code", "Enter", "windowsVirtualKeyCode", 13,
            "nativeVirtualKeyCode", 13, "text", "\r", "unmodifiedText", "\r"));
        send("Input.dispatchKeyEvent", J.obj("type", "keyUp", "key", "Enter", "code", "Enter", "windowsVirtualKeyCode", 13,
            "nativeVirtualKeyCode", 13));
        return true;
      }
    };
  }

  /** Puts text into the focused field in place of what it has: accessibility's ACTION_SET_TEXT. */
  void replaceText(String text) {
    send("Runtime.evaluate", J.obj("expression", "(() => { const e = document.activeElement; if (e && e.select) e.select();"
        + " else document.execCommand('selectAll'); })()"));
    if (text == null || text.isEmpty()) press("Backspace", 8, 1);
    else insert(text);
  }

  public AccessibilityNodeProvider nodes() {
    return session == null ? null : nodes;
  }

  public void visible(boolean shown) {
    if (session != null) send("Emulation.setIdleOverride", J.obj("isUserActive", shown, "isScreenUnlocked", true));
  }

  public void destroy() {
    if (destroyed) return;
    destroyed = true;
    PAGES.remove(this);
    if (session != null && engine != null) {
      engine.forget(session);
      engine.call(null, "Target.closeTarget", J.obj("targetId", target));
    }
    session = null;
    if (frame != null) frame.recycle();
    frame = null;
  }

  // ------------------------------------------------------------------ the profile: cookies and storage

  /** Removes the browser's cookies: the running browser's, or its files when none runs. */
  public static void clearCookies(java.io.File dataDir) {
    Engine e = Engine.ifRunning();
    if (e != null) {
      e.call(null, "Storage.clearCookies", J.obj());
      return;
    }
    java.io.File profile = new java.io.File(Engine.profile(dataDir), "Default");
    for (String name : new String[] {"Cookies", "Cookies-journal", "Network/Cookies", "Network/Cookies-journal"}) {
      new java.io.File(profile, name).delete();
    }
  }

  /** Removes what pages stored (local and session storage, databases, caches), for every site. */
  private static final String STORAGE = "local_storage,session_storage,indexeddb,websql,service_workers,cache_storage,file_systems";
  /** The origins emptied since the last WebStorage.deleteAllData of this run; null before the first. */
  private static volatile java.util.Set<String> emptiedSince;

  private static String origin(String address) {
    if (address == null || !address.startsWith("http")) return null;
    Uri u = Uri.parse(address);
    return u.getAuthority() == null ? null : u.getScheme() + "://" + u.getAuthority();
  }

  public static void clearStorage(java.io.File dataDir) {
    Engine e = Engine.ifRunning();
    if (e != null) {
      // The protocol empties one origin at a time, through a page: the open pages' origins now, any other before its
      // next document is asked for (Fetch.requestPaused), and what this run never visits from the files at the next
      // start of the browser (the mark).
      java.util.Set<String> emptied = java.util.concurrent.ConcurrentHashMap.newKeySet();
      emptiedSince = emptied;
      try {
        new java.io.File(Engine.profile(dataDir), "empty-storage").createNewFile();
      } catch (java.io.IOException ignored) {
        // the profile's folder is gone: so is the storage
      }
      List<WebPage> pages;
      synchronized (PAGES) {
        pages = new ArrayList<>(PAGES);
      }
      for (WebPage page : pages) {
        String origin = origin(page.url);
        if (page.session != null && origin != null && emptied.add(origin)) {
          e.call(page.session, "Storage.clearDataForOrigin", J.obj("origin", origin, "storageTypes", STORAGE));
        }
      }
      return;
    }
    emptyStorageFiles(dataDir);
  }

  /** The profile's storage folders, with no browser running. */
  static void emptyStorageFiles(java.io.File dataDir) {
    java.io.File profile = new java.io.File(Engine.profile(dataDir), "Default");
    for (String name : new String[] {"Local Storage", "Session Storage", "IndexedDB", "Service Worker", "databases", "File System"}) {
      deleteTree(new java.io.File(profile, name));
    }
  }

  private static void deleteTree(java.io.File f) {
    java.io.File[] inside = f.listFiles();
    if (inside != null) {
      for (java.io.File c : inside) deleteTree(c);
    }
    f.delete();
  }

  /** A site's cookies as a Cookie header's value, from the running browser: null when none runs (the caller's store has them). */
  public static String cookies(String address) {
    Engine e = Engine.ifRunning();
    if (e == null) return null;
    Map<String, Object> r = e.ask(null, "Storage.getCookies", J.obj(), 1500);
    if (r == null) return null;
    Uri u = Uri.parse(address.contains("://") ? address : "https://" + address);
    String host = u.getHost() == null ? "" : u.getHost();
    String path = u.getPath() == null || u.getPath().isEmpty() ? "/" : u.getPath();
    StringBuilder b = new StringBuilder();
    for (Object o : J.list(r.get("cookies"))) {
      Map<String, Object> c = J.map(o);
      String domain = J.str(c.get("domain"));
      boolean match = domain.startsWith(".") ? host.equals(domain.substring(1)) || host.endsWith(domain) : host.equals(domain);
      if (!match || !path.startsWith(J.str(c.get("path")))) continue;
      if (Boolean.TRUE.equals(c.get("secure")) && "http".equals(u.getScheme())) continue;
      if (b.length() > 0) b.append("; ");
      b.append(J.str(c.get("name"))).append('=').append(J.str(c.get("value")));
    }
    return b.length() == 0 ? null : b.toString();
  }

  /** A cookie the app sets (a Set-Cookie value for an address), given to the running browser as well. */
  public static void setCookie(String address, String value) {
    Engine e = Engine.ifRunning();
    if (e == null || value == null) return;
    String[] parts = value.split(";");
    int eq = parts[0].indexOf('=');
    if (eq <= 0) return;
    Map<String, Object> c = J.obj("name", parts[0].substring(0, eq).trim(), "value", parts[0].substring(eq + 1).trim(),
        "url", address.contains("://") ? address : "https://" + address);
    for (int i = 1; i < parts.length; i++) {
      String p = parts[i].trim();
      String low = p.toLowerCase(Locale.ROOT);
      if (low.startsWith("domain=")) c.put("domain", p.substring(7));
      else if (low.startsWith("path=")) c.put("path", p.substring(5));
      else if (low.equals("secure")) c.put("secure", true);
      else if (low.equals("httponly")) c.put("httpOnly", true);
      else if (low.startsWith("max-age=")) {
        try {
          c.put("expires", System.currentTimeMillis() / 1000.0 + Long.parseLong(p.substring(8).trim()));
        } catch (NumberFormatException ex) {
          // a session cookie then
        }
      }
    }
    e.call(null, "Storage.setCookies", J.obj("cookies", List.of(c)));
  }
}
