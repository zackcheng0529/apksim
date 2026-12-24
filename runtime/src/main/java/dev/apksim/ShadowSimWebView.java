package dev.apksim;

import android.graphics.Canvas;
import android.graphics.Rect;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import dev.apksim.web.Engine;
import dev.apksim.web.WebPage;
import java.util.Map;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowWebStorage;
import org.robolectric.shadows.ShadowWebView;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Reflector;

/**
 * android.webkit.WebView with a browser behind it where the runtime has one ({@link Engine}): pages load, draw, take
 * touches and text, run JavaScript and report to the app's clients ({@link WebPage}). Without one it is Robolectric's
 * stand-in, which keeps what it is told and does nothing, with one line the first time an app really loads a page
 * ({@link KnownGaps#used}): the view stays blank, and there was no cause to find. Lazy (SimRunner.BASE_SHADOWS): an
 * app that only refers to WebView loads none of this.
 */
@Implements(WebView.class)
public class ShadowSimWebView extends ShadowWebView implements WebPage.Owner {
  @RealObject private WebView real;
  private WebPage page;

  /** The view's page in the browser, or null where there is no browser. */
  private WebPage page() {
    if (page == null && Engine.available()) page = new WebPage(real, this);
    return page;
  }

  @Override
  public WebViewClient client() {
    return getWebViewClient();
  }

  @Override
  public WebChromeClient chrome() {
    return getWebChromeClient();
  }

  @Override
  public WebSettings settings() {
    return getSettings();
  }

  // ---------------------------------------------------------------- loading

  @Implementation
  @Override
  protected void loadUrl(String url) {
    loadUrl(url, null);
  }

  @Implementation
  @Override
  protected void loadUrl(String url, Map<String, String> headers) {
    WebPage p = page();
    if (p == null) {
      announce(url, "loadUrl");
      if (headers == null) super.loadUrl(url);
      else super.loadUrl(url, headers);
      return;
    }
    p.loadUrl(url, headers);
  }

  @Implementation
  @Override
  protected void loadData(String data, String mimeType, String encoding) {
    WebPage p = page();
    if (p == null) {
      announce(data, "loadData");
      super.loadData(data, mimeType, encoding);
      return;
    }
    p.loadData(data, mimeType, encoding, null);
  }

  @Implementation
  @Override
  protected void loadDataWithBaseURL(String baseUrl, String data, String mimeType, String encoding, String historyUrl) {
    WebPage p = page();
    if (p == null) {
      announce(data, "loadDataWithBaseURL");
      super.loadDataWithBaseURL(baseUrl, data, mimeType, encoding, historyUrl);
      return;
    }
    p.loadData(data, mimeType, encoding, baseUrl);
  }

  /** Robolectric has none: the framework's own goes on to its provider, a proxy that does nothing. */
  @Implementation
  protected void postUrl(String url, byte[] postData) {
    WebPage p = page();
    if (p == null) {
      announce(url, "postUrl");
      Reflector.reflector(WebViewReflector.class, real).postUrl(url, postData);
      return;
    }
    p.postUrl(url, postData);
  }

  private static void announce(String what, String call) {
    if (what == null || what.isEmpty() || what.startsWith("about:") || what.startsWith("javascript:")) return;
    KnownGaps.used("webview", "WebView." + call);
  }

  @Implementation
  @Override
  protected void reload() {
    super.reload();
    if (page() != null) page.reload();
  }

  @Implementation
  protected void stopLoading() {
    if (page != null) page.stopLoading();
  }

  @Implementation
  @Override
  protected boolean canGoBack() {
    return page != null ? page.canGoBack() : super.canGoBack();
  }

  @Implementation
  @Override
  protected boolean canGoForward() {
    return page != null ? page.canGoForward() : super.canGoForward();
  }

  @Implementation
  @Override
  protected void goBack() {
    if (page != null) page.goBackOrForward(-1);
    else super.goBack();
  }

  @Implementation
  @Override
  protected void goForward() {
    if (page != null) page.goBackOrForward(1);
    else super.goForward();
  }

  @Implementation
  @Override
  protected void goBackOrForward(int steps) {
    if (page != null) page.goBackOrForward(steps);
    else super.goBackOrForward(steps);
  }

  @Implementation
  @Override
  protected String getUrl() {
    return page != null ? page.url() : super.getUrl();
  }

  @Implementation
  @Override
  protected String getOriginalUrl() {
    return page != null ? page.originalUrl() : super.getOriginalUrl();
  }

  @Implementation
  @Override
  protected String getTitle() {
    return page != null ? page.title() : super.getTitle();
  }

  @Implementation
  protected int getProgress() {
    return page != null ? page.progress() : 100;
  }

  @Implementation
  @Override
  protected void clearHistory() {
    super.clearHistory();
    if (page != null) page.clearHistory();
  }

  @Implementation
  @Override
  protected void clearCache(boolean includeDiskFiles) {
    super.clearCache(includeDiskFiles);
    if (page != null) page.clearCache();
  }

  @Implementation
  @Override
  protected void setBackgroundColor(int colour) {
    super.setBackgroundColor(colour);
    if (page() != null) page.background(colour);
  }

  // ---------------------------------------------------------------- JavaScript

  @Implementation
  @Override
  protected void evaluateJavascript(String script, ValueCallback<String> callback) {
    WebPage p = page();
    if (p == null) super.evaluateJavascript(script, callback);
    else p.evaluate(script, callback);
  }

  @Implementation
  @Override
  protected void addJavascriptInterface(Object object, String name) {
    super.addJavascriptInterface(object, name);
    if (page() != null) page.addInterface(object, name);
  }

  @Implementation
  @Override
  protected void removeJavascriptInterface(String name) {
    super.removeJavascriptInterface(name);
    if (page != null) page.removeInterface(name);
  }

  // ---------------------------------------------------------------- the view

  @Implementation
  protected void onDraw(Canvas canvas) {
    if (page != null) page.draw(canvas);
    else Reflector.reflector(WebViewReflector.class, real).onDraw(canvas);
  }

  /**
   * The framework's leaves the size to its provider, which here is a proxy that sets none: the view was 0 by 0
   * wherever its parent did not fix its size. As large as it may be, which is a page's size in all but wrap_content.
   */
  @Implementation
  protected void onMeasure(int widthSpec, int heightSpec) {
    int w = android.view.View.getDefaultSize(0, widthSpec);
    int h = android.view.View.getDefaultSize(0, heightSpec);
    org.robolectric.util.ReflectionHelpers.callInstanceMethod(android.view.View.class, real, "setMeasuredDimension",
        org.robolectric.util.ReflectionHelpers.ClassParameter.from(int.class, w),
        org.robolectric.util.ReflectionHelpers.ClassParameter.from(int.class, h));
  }

  /** The framework's asks its provider, which answers false and places nothing: the view kept the frame 0,0,0,0. */
  @Implementation
  protected boolean setFrame(int left, int top, int right, int bottom) {
    return Reflector.reflector(ViewReflector.class, real).setFrame(left, top, right, bottom);
  }

  /** The same for the focus: without it the view never had it, and so no keyboard. */
  @Implementation
  protected boolean requestFocus(int direction, Rect previous) {
    return Reflector.reflector(GroupReflector.class, real).requestFocus(direction, previous);
  }

  @Implementation
  protected void onSizeChanged(int w, int h, int ow, int oh) {
    Reflector.reflector(WebViewReflector.class, real).onSizeChanged(w, h, ow, oh);
    if (page() != null) page.resize(w, h);
  }

  @Implementation(methodName = "onTouchEvent")  // ShadowView has a void method of this name
  protected boolean touch(MotionEvent event) {
    if (page != null) return page.touch(event);
    return Reflector.reflector(WebViewReflector.class, real).onTouchEvent(event);
  }

  @Implementation
  protected boolean onKeyDown(int code, KeyEvent event) {
    if (page != null && page.key(event)) return true;
    return Reflector.reflector(WebViewReflector.class, real).onKeyDown(code, event);
  }

  @Implementation
  protected boolean onKeyUp(int code, KeyEvent event) {
    if (page != null && page.key(event)) return true;
    return Reflector.reflector(WebViewReflector.class, real).onKeyUp(code, event);
  }

  @Implementation
  protected boolean onKeyMultiple(int code, int count, KeyEvent event) {
    if (page != null && page.key(event)) return true;
    return Reflector.reflector(WebViewReflector.class, real).onKeyMultiple(code, count, event);
  }

  @Implementation
  protected boolean dispatchKeyEvent(KeyEvent event) {
    // The framework's goes to the provider first, which here answers false: on to View's, and so to onKeyDown/Up.
    return event.dispatch(real, real.getKeyDispatcherState(), real);
  }

  @Implementation
  protected InputConnection onCreateInputConnection(EditorInfo info) {
    return page != null ? page.input(info) : null;
  }

  @Implementation
  protected boolean onCheckIsTextEditor() {
    return page != null && page.editing();
  }

  @Implementation
  protected AccessibilityNodeProvider getAccessibilityNodeProvider() {
    return page != null ? page.nodes() : null;
  }

  @Implementation
  protected void onWindowVisibilityChanged(int visibility) {
    Reflector.reflector(WebViewReflector.class, real).onWindowVisibilityChanged(visibility);
    if (page != null) page.visible(visibility == 0);
  }

  @Implementation
  @Override
  protected void destroy() {
    super.destroy();
    if (page != null) page.destroy();
  }

  @ForType(WebView.class)
  interface WebViewReflector {
    @Direct
    void postUrl(String url, byte[] postData);

    @Direct
    void onDraw(Canvas canvas);

    @Direct
    void onSizeChanged(int w, int h, int ow, int oh);

    @Direct
    boolean onTouchEvent(MotionEvent event);

    @Direct
    boolean onKeyDown(int code, KeyEvent event);

    @Direct
    boolean onKeyUp(int code, KeyEvent event);

    @Direct
    boolean onKeyMultiple(int code, int count, KeyEvent event);

    @Direct
    void onWindowVisibilityChanged(int visibility);
  }

  @ForType(android.view.View.class)
  interface ViewReflector {
    @Direct
    boolean setFrame(int left, int top, int right, int bottom);
  }

  @ForType(android.view.ViewGroup.class)
  interface GroupReflector {
    @Direct
    boolean requestFocus(int direction, Rect previous);
  }

  /** WebStorage.deleteAllData and deleteOrigin reach the browser's profile; the rest is the framework's own (nothing). */
  @Implements(WebStorage.class)
  public static class ShadowSimWebStorage extends ShadowWebStorage {
    @Implementation
    protected void deleteAllData() {
      if (Engine.available()) WebPage.clearStorage(RuntimeEnvironment.getApplication().getDataDir());
    }

    @Implementation
    protected void deleteOrigin(String origin) {
      if (Engine.available()) WebPage.clearStorage(RuntimeEnvironment.getApplication().getDataDir());
    }
  }
}
