package dev.apksim.web;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * The browser behind android.webkit.WebView: one headless Chromium for the instance, a child process started at the
 * first page, so it is inside the instance's sandbox and has no more of the Mac than the app has. It is spoken to in the
 * DevTools protocol over a pipe (its descriptors 3 and 4), not a port another process could connect to. Its network is
 * the app's: under --network-allow the proxy outside the sandbox is the only way out, and the sandbox refuses a direct
 * connection whatever the browser is told. Its profile (cookies, storage, cache) is in the app's data folder, as a
 * device's app_webview is: it lasts as the app's data does and goes with it.
 *
 * <p>Where the browser is: {@code -Dapksim.web.engine} or APKSIM_WEB_ENGINE (the program, or the folder it is in), then
 * the runtime's own {@code web-engine} folder. Without one WebView stays Robolectric's blank stand-in.
 */
public final class Engine {
  private static final String PROGRAM = "chrome-headless-shell";
  /** -Dapksim.web.trace=true: every protocol message, shortened, on stderr. */
  private static final boolean TRACE = Boolean.getBoolean("apksim.web.trace");
  private static Engine running;
  private static Path found;
  private static boolean looked;

  private final Process process;
  private final OutputStream out;
  private final AtomicInteger ids = new AtomicInteger();
  private final Map<Integer, CompletableFuture<Map<String, Object>>> waiting = new ConcurrentHashMap<>();
  private final Map<String, BiConsumer<String, Map<String, Object>>> sessions = new ConcurrentHashMap<>();
  private volatile BiConsumer<String, Map<String, Object>> browser = (m, p) -> { };
  private volatile boolean dead;
  final String version;
  /** The browser's own pixels per CSS pixel: a layout snapshot's rectangles are in these. */
  final float scale = android.content.res.Resources.getSystem().getDisplayMetrics().density;

  /** The browser's program, or null where there is none. */
  public static synchronized Path program() {
    if (looked) return found;
    looked = true;
    List<Path> places = new ArrayList<>();
    String explicit = System.getProperty("apksim.web.engine", System.getenv("APKSIM_WEB_ENGINE"));
    if (explicit != null && !explicit.isEmpty()) places.add(Path.of(explicit));
    if (System.getProperty("apksim.runtime") != null) places.add(Path.of(System.getProperty("apksim.runtime"), "web-engine"));
    for (Path p : places) {
      Path file = Files.isDirectory(p) ? p.resolve(PROGRAM) : p;
      if (Files.isExecutable(file)) {
        found = file.toAbsolutePath();
        break;
      }
    }
    return found;
  }

  public static boolean available() {
    return program() != null;
  }

  /** The instance's browser, started if this is the first use (or the last one ended). */
  static synchronized Engine get(File dataDir) throws IOException {
    if (running != null && !running.dead) return running;
    running = new Engine(dataDir);
    return running;
  }

  /** The browser if one runs: what only changes its state (cookies, storage) has nothing to do otherwise. */
  static synchronized Engine ifRunning() {
    return running != null && !running.dead ? running : null;
  }

  /** The profile's folder in an app's data, which is where {@link #get} puts it. */
  static File profile(File dataDir) {
    return new File(dataDir, "app_webview/apksim-engine");
  }

  private Engine(File dataDir) throws IOException {
    Path program = program();
    if (program == null) throw new IOException("no web engine");
    File profile = profile(dataDir);
    Files.createDirectories(profile.toPath());
    File mark = new File(profile, "empty-storage");  // WebStorage.deleteAllData of the run before (WebPage.clearStorage)
    if (mark.exists()) {
      WebPage.emptyStorageFiles(dataDir);
      mark.delete();
    }
    List<String> cmd = new ArrayList<>(List.of("/bin/sh", "-c",
        // The pipe is the browser's descriptors 3 and 4; its own output goes nowhere, or a line of it would be read
        // as protocol.
        "exec \"$0\" \"$@\" 3<&0 4>&1 0</dev/null 1>/dev/null", program.toString(),
        "--headless", "--remote-debugging-pipe", "--user-data-dir=" + profile,
        // The instance's sandbox is the browser's too: its own needs rights (its helpers' profiles, a bootstrap port)
        // that sandbox does not give, and would not make a helper narrower than the app.
        "--no-sandbox", "--disable-gpu", "--no-first-run", "--no-default-browser-check", "--disable-background-networking",
        "--disable-component-update", "--disable-sync", "--disable-default-apps", "--disable-breakpad", "--disable-crash-reporter",
        "--mute-audio", "--hide-scrollbars", "--use-mock-keychain", "--password-store=basic",
        "--disable-features=Translate,MediaRouter,OptimizationHints,AutofillServerCommunication,CertificateTransparencyComponentUpdater",
        "--disk-cache-size=52428800",
        // The pictures of a page come in the browser's own pixels, whatever a page's emulated density says: the
        // display's density, so that a frame has the view's pixels.
        "--force-device-scale-factor=" + scale));
    String proxyHost = System.getProperty("http.proxyHost", "");
    String proxyPort = System.getProperty("http.proxyPort", "");
    // (apksim.web.direct is for scripts/check-web-engine.py: a browser told of no proxy, to show that under
    // --network-allow the sandbox is what refuses, not the browser's own setting.)
    if (!proxyHost.isEmpty() && !proxyPort.isEmpty() && !Boolean.getBoolean("apksim.web.direct")) {
      // Loopback through it as well: a page gets to a port of the Mac only if the list names it.
      cmd.add("--proxy-server=http://" + proxyHost + ":" + proxyPort);
      cmd.add("--proxy-bypass-list=<-loopback>");
    }
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectError(Boolean.getBoolean("apksim.web.log") ? ProcessBuilder.Redirect.INHERIT : ProcessBuilder.Redirect.DISCARD);
    pb.environment().remove("DYLD_INSERT_LIBRARIES");  // the instance's own preloads are not the browser's
    // From a thread of its own: a child keeps the signal mask of the thread that starts it, and the main thread's is
    // not a plain one here.
    Process[] started = new Process[1];
    IOException[] failed = new IOException[1];
    Thread starter = new Thread(() -> {
      try {
        started[0] = pb.start();
      } catch (IOException e) {
        failed[0] = e;
      }
    }, "apksim-web-engine-start");
    starter.start();
    try {
      starter.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (started[0] == null) throw failed[0] != null ? failed[0] : new IOException("the web engine did not start");
    process = started[0];
    out = process.getOutputStream();
    Thread reader = new Thread(this::read, "apksim-web-engine");
    reader.setDaemon(true);
    reader.start();
    Runtime.getRuntime().addShutdownHook(new Thread(process::destroy, "apksim-web-engine-end"));
    String v;
    try {
      v = J.str(call(null, "Browser.getVersion", Map.of()).get(15, TimeUnit.SECONDS).get("product"));
    } catch (Exception e) {
      process.destroy();
      dead = true;
      throw new IOException("the web engine did not answer: " + e, e);
    }
    version = v.contains("/") ? v.substring(v.indexOf('/') + 1) : v;
    if (!Boolean.getBoolean("apksim.quiet")) {
      System.err.println("[apksim] web engine: Chromium " + version + ", pid " + process.pid()
          + (proxyPort.isEmpty() || Boolean.getBoolean("apksim.web.direct") ? "" : ", through the allow-list proxy"));
    }
  }

  boolean dead() {
    return dead;
  }

  void onBrowserEvent(BiConsumer<String, Map<String, Object>> l) {
    browser = l;
  }

  void listen(String session, BiConsumer<String, Map<String, Object>> l) {
    sessions.put(session, l);
  }

  void forget(String session) {
    sessions.remove(session);
  }

  /** Sends a command; the future gets its result, or fails with the browser's error. */
  CompletableFuture<Map<String, Object>> call(String session, String method, Map<String, Object> params) {
    CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
    if (dead) {
      f.completeExceptionally(new IOException("the web engine has ended"));
      return f;
    }
    int id = ids.incrementAndGet();
    Map<String, Object> m = J.obj("id", id, "method", method, "params", params);
    if (session != null) m.put("sessionId", session);
    waiting.put(id, f);
    String text = J.write(m);
    if (TRACE) System.err.println("[apksim] web > " + (text.length() > 300 ? text.substring(0, 300) + "..." : text));
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    try {
      synchronized (out) {
        out.write(bytes);
        out.write(0);
        out.flush();
      }
    } catch (IOException e) {
      waiting.remove(id);
      f.completeExceptionally(e);
    }
    return f;
  }

  /** A command whose answer is waited for, at most {@code ms}: null if it failed or took longer. */
  Map<String, Object> ask(String session, String method, Map<String, Object> params, long ms) {
    try {
      return call(session, method, params).get(ms, TimeUnit.MILLISECONDS);
    } catch (Exception e) {
      return null;
    }
  }

  private void read() {
    try (InputStream in = process.getInputStream()) {
      ByteArrayOutputStream message = new ByteArrayOutputStream(1 << 16);
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) >= 0) {
        int from = 0;
        for (int k = 0; k < n; k++) {
          if (buf[k] != 0) continue;
          message.write(buf, from, k - from);
          from = k + 1;
          String text = message.toString(StandardCharsets.UTF_8);
          message.reset();
          if (TRACE) System.err.println("[apksim] web < " + (text.length() > 300 ? text.substring(0, 300) + "..." : text));
          try {
            dispatch(J.map(J.parse(text)));
          } catch (RuntimeException e) {
            System.err.println("[apksim] web engine: a message was not handled: " + e);
          }
        }
        message.write(buf, from, n - from);
      }
    } catch (IOException e) {
      // the pipe closed: the browser ended
    }
    dead = true;
    IOException gone = new IOException("the web engine has ended");
    for (CompletableFuture<Map<String, Object>> f : waiting.values()) f.completeExceptionally(gone);
    waiting.clear();
    for (BiConsumer<String, Map<String, Object>> l : sessions.values()) l.accept("apksim.engineEnded", Map.of());
  }

  private void dispatch(Map<String, Object> m) {
    Object id = m.get("id");
    if (id != null) {
      CompletableFuture<Map<String, Object>> f = waiting.remove(J.integer(id));
      if (f == null) return;
      if (m.get("error") != null) f.completeExceptionally(new IOException(J.str(J.at(m, "error", "message"))));
      else f.complete(J.map(m.get("result")));
      return;
    }
    String method = J.str(m.get("method"));
    Map<String, Object> params = J.map(m.get("params"));
    Object session = m.get("sessionId");
    BiConsumer<String, Map<String, Object>> l = session == null ? browser : sessions.get(J.str(session));
    if (l != null) l.accept(method, params);
  }
}
