# A browser engine behind `android.webkit.WebView`

Without an engine a WebView is Robolectric's stand-in: the view is there, no page loads, and the first load says so
(`known gap`, robolectric-overrides.md). With one, pages load, draw, take touches and typing, scroll, navigate, run
JavaScript, call the app's JavaScript interfaces and its `WebViewClient`/`WebChromeClient`, and a test tool reads the
page's headings, fields and buttons as it does on a device. The engine is optional: nothing changes for an app without
a WebView, and nothing is started until a WebView loads its first page.

## The engine
Headless Chromium (`chrome-headless-shell`, a Chrome for Testing build), run as a child process of the instance and
driven over the DevTools protocol on a pipe (`--remote-debugging-pipe`; no port is opened).

- **Where it is looked for** (`web/Engine.program`): `-Dapksim.web.engine=DIR` or `APKSIM_WEB_ENGINE=DIR`, else
  `work/runtime/web-engine/` (the folder that holds `chrome-headless-shell`). It is not downloaded by `scripts/setup.sh`:
  unpack a `chrome-headless-shell` archive for the Mac's architecture there. About 200 MB.
- **Why Chromium and not the Mac's WebKit:** a device's WebView is Chromium, so pages behave as they do there (the
  same engine, user agent family and accessibility tree). A child process inherits the instance's sandbox and can be
  pointed at its proxy, so what an app may reach is what its pages may reach. WKWebView's helper processes are the
  system's and run outside the instance's sandbox: `--no-network` and `--network-allow` would not hold for them.
- **One browser per instance**, one tab per WebView (`web/WebPage`). The profile is `app_webview/apksim-engine` in the
  app's data folder: cookies and storage are the instance's own, kept as a device keeps them, and gone with the data
  (`--fresh`, `pm clear`, a data slot's reset). When the instance ends or launches itself again the pipe closes and the
  browser quits; `scripts/check-web-engine.py` and a manual `pm clear` run showed one browser before, one after, none
  after `quit`.
- **Chromium's own sandbox is off** (`--no-sandbox`): it cannot be set up inside another sandbox. The instance's is
  what confines the browser and its helper processes, to the same files and network as the app.
- **Network:** under `--network-allow` (network.md) the browser gets the instance's proxy (`--proxy-server`, with
  `<-loopback>` so loopback addresses go through it too) and a host that is not listed is refused by the proxy, as for
  the app. A browser that ignored the setting would get no further: the sandbox refuses the connection.
  `check-web-engine.py` shows both (the second with `-Dapksim.web.direct=true`, which exists for that check).
  Under `--no-network` nothing loads but `data:` pages and `loadData`.

## What is wired (`ShadowSimWebView`, `web/WebPage`, `web/WebNodes`)
- **Loading:** `loadUrl` (with extra headers), `loadData`, `loadDataWithBaseURL` (a base makes the frame's address and
  origin), `postUrl`, `reload`, `stopLoading`, `goBack`/`goForward`/`canGoBack` (asked of the browser at the call; the
  tab's own first blank entry is not counted), `getUrl`, `getOriginalUrl`, `getTitle`, `getProgress`,
  `evaluateJavascript`, `loadUrl("javascript:...")`.
- **The app's clients:** `onPageStarted`, `doUpdateVisitedHistory`, `onPageFinished`, `onReceivedError`,
  `onReceivedHttpError`, `shouldOverrideUrlLoading` (every document request of the main frame is held until the client
  has answered; a load the app itself started is not asked about), `onProgressChanged`, `onReceivedTitle`,
  `onConsoleMessage`, the JavaScript dialogs.
- **JavaScript interfaces:** `addJavascriptInterface` puts an object with the annotated methods' names into every
  document; a call crosses as a message and runs on a thread of its own (`apksim-web-JavaBridge`), as on a device.
  Calls return nothing to the page (a device's return a value synchronously): not done.
- **Drawing:** the browser's pictures of the page (a screencast, JPEG) are decoded and drawn by the view's `onDraw`, at
  the display's density (`--force-device-scale-factor`). Inside a Flutter app the view is a platform view drawn into a
  texture: native.md "Hardware buffers as external textures". Scrolling is as smooth as the pictures come, not 120 fps.
- **Input:** touches go to the page as touch events (so taps, scrolls and flings are the page's own); keys and an
  `InputConnection` for the focused field (`type`, a keyboard, an IME's commits); the page says which element has the
  focus, so the keyboard shows for a field and not for a button.
- **Content for a test tool:** the view's `AccessibilityNodeProvider` is built from the browser's accessibility tree
  and a layout snapshot: Chromium-on-Android's class names (`android.widget.Button`, `EditText`, `CheckBox`, ...),
  headings (`isHeading` and the role description), hints, password fields, click, focus, set-text and scroll actions,
  bounds on the screen. `nodes`, `tap-text`, UiAutomator and an accessibility-based test tool see a page as they see
  the app's own views, also inside a Flutter app, whose semantics tree has the platform view as a child.
- **Cookies and storage:** `CookieManager.setCookie/getCookie/removeAllCookies` reach the browser's cookies;
  `WebStorage.deleteAllData` empties the open pages' origins at once and any other origin before its next document
  (the protocol empties one origin at a time), and the files at the next start for what the run never visits.
- **Settings read:** `getJavaScriptEnabled`, `getUserAgentString` (Robolectric's default, a phone of 2011, is replaced
  by an Android WebView one for the instance's device), `getUseWideViewPort` (off: every page is laid out at the view's
  width and its viewport tag is not read, as on a device).

## Not done
- `file:` addresses, `file:///android_asset/` among them, are refused (the client hears an error, and a `known gap`
  line): a device's file addresses are the app's folders and its APK's assets, which the browser does not see under
  those names, and a page must not read the Mac's files.
- `shouldInterceptRequest`, `WebViewAssetLoader`, downloads, file choosers, permission requests (camera, location),
  `WebMessagePort`, `WebView.saveState`, printing, zoom controls, find-in-page, `onScaleChanged`, safe browsing.
- A JavaScript interface method's return value; `evaluateJavascript` before the first page.
- Linux: the engine is looked for and started the same way, but nothing was run there.
- It is a desktop Chromium build with a mobile page's emulation, not Android's WebView build: features that exist only
  in one of them differ (`check-web-engine.py` covers what the list above names, nothing else was compared).

## Checks
`scripts/check-web-engine.py` (the test app's `apksim://web` screen, pages from a server of its own; skipped with a
line where no engine is installed): content, taps, typing, a JavaScript interface, the navigation callbacks, history,
cookies and storage and their clearing, fresh data, a `file:` address, the allow-list from inside a page and the
sandbox behind it. `scripts/flutter-check.py --only webview,platformview`: the same inside a Flutter app, drawn.
