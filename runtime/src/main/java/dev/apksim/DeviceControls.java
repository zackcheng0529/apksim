package dev.apksim;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentCallbacks2;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.provider.Settings;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;

/**
 * What a simulator's hardware menu does: appearance, locale, text size, animation speed, memory warnings, the Home
 * and Lock buttons, and opening URLs. Each is a control command (see {@link #run}) and, on a Mac, a menu item.
 */
final class DeviceControls {
  private final Application app;
  private final ArrayDeque<ActivityController<? extends Activity>> stack;
  private int w;
  private int h;
  private int rotation;  // quarter turns clockwise from the device's natural orientation
  private final Resizer resizer;

  /** Gives the renderer and the window a new display size; actualSize puts the window back at actual size. */
  interface Resizer {
    void resize(int w, int h, boolean actualSize);
  }
  private String hiddenBy;
  private final Permissions permissions;
  private final ActivityResults results = new ActivityResults();
  private final SoftKeyboard keyboard;
  private long keyboardCheckNanos;
  private long barsCheckNanos;
  // Created on first use, or a second after launch: making the system services they need costs startup time.
  private Notifications notifications;
  private LocationSim location;
  private final long createdNanos = System.nanoTime();
  private String recording;
  private ClipboardManager clipboard;
  private long clipboardSeen = -1;
  private String clipboardLast;
  private long slowTickNanos;
  // A window resize by the user waiting to be applied (device pixels), and when the last one was.
  private int resizeW;
  private int resizeH;
  private boolean resizeDone;
  private long resizedNanos;
  /** At most this often while the user drags the window's edge: each step is a configuration change. */
  private static final long RESIZE_INTERVAL_NANOS = 100_000_000L;

  // Tags of the Mac menu items (native/simwindow.m), as control commands. "{text}" is what the item asked for.
  private static final String[] MENU = {
    null, "screenshot", "record toggle", "reveal", "home", "lock", "rotate left", "rotate right", "appearance toggle",
    "fontscale +", "fontscale -", "fontscale 1", "animscale toggle", "memory", "open {text}", "key VOLUME_UP",
    "key VOLUME_DOWN", "back", "locale {text}", "notifications open last", "location {text}", "location run",
    "location bike", "location drive", "location none", "biometrics toggle", "biometrics match", "biometrics nomatch",
    "debug layout toggle", "a11y show", "keyboard soft", "device phone", "device foldable", "device tablet",
    "device desktop", "device tv", "network online", "network offline", "network 3g", "network lossy",
    "bars status toggle", "bars nav toggle", "rec save", "camera off", "camera pattern", "camera image {file}",
    "screenshot skin", "device pixel-10-pro-fold", "fold toggle", "network wifi toggle", "network cellular toggle",
    "device galaxy-s25", "device galaxy-s25-plus", "device galaxy-s25-ultra", "device galaxy-a56", "device galaxy-z-fold7",
    "device galaxy-z-flip7", "device galaxy-z-trifold",
  };
  private static final int TAG_WIFI = 49;
  private static final int TAG_CELLULAR = 50;
  /** Device > Skin's skins, by menu position (SimWindow.TAG_SKIN_FIRST + 1 + index); None is TAG_SKIN_FIRST. */
  private static volatile List<String> skinMenu = List.of();
  private static final int TAG_DEVICE_FIRST = 31;
  private static final String[] DEVICE_MENU = {"phone", "foldable", "tablet", "desktop", "tv"};
  private static final int TAG_DEVICE_PIXEL_FOLD = 47;
  /** Device Type's named devices after the Pixel fold (the tags after TAG_CELLULAR), by device name. */
  private static final int TAG_DEVICE_NAMED_FIRST = 51;
  /**
   * How long the Mac window's fold animation runs once the new display has drawn, by Fold.Hinge: a book's one swing; a
   * clamshell's fold and the turn that shows its cover display; a tri-fold's two panels one after the other.
   */
  private static final int[] FOLD_ANIMATION_MS = {1000, 1500, 1700};
  /** The next reshape puts the window at actual size though the device is the same: a fold's other display. */
  private boolean actualSizeNext;
  private static final int TAG_SOFT_KEYBOARD = 30;
  private static final int TAG_STATUS_BAR = 40;
  private static final int TAG_NAV_BAR = 41;
  private static final int TAG_LAYOUT_BOUNDS = 28;
  private boolean layoutBounds;
  private static final int TAG_BIOMETRICS_ENROLLED = 25;
  private static final int TAG_APPEARANCE = 8;
  private static final int TAG_SLOW_ANIMATIONS = 12;
  private static final int TAG_RECORD = 2;
  /** Android's text size steps (Settings > Display > Font size). */
  private static final float[] FONT_STEPS = {0.85f, 1f, 1.15f, 1.3f, 1.5f, 1.8f, 2f};

  DeviceControls(Application app, ArrayDeque<ActivityController<? extends Activity>> stack, int w, int h,
      Resizer resizer) {
    this.app = app;
    this.resizer = resizer;
    this.stack = stack;
    this.w = w;
    this.h = h;
    this.permissions = new Permissions(app);
    this.keyboard = new SoftKeyboard(app);
    if (System.getProperty("apksim.location") != null) location();  // --location: the fix is there before the first activity reads it
  }

  /** Launch options (--appearance, --locale, --font-scale), applied before the first activity starts. */
  static void applyLaunchOptions() {
    String appearance = System.getProperty("apksim.appearance");
    if (appearance != null) overlayQualifiers(nightQualifier(appearance));
    String locale = System.getProperty("apksim.locale");
    if (locale != null) applyLocale(locale);
    Device.configured = true;
    // --font-scale, else the last --setting system:font_scale (set before onCreate too, and reset since by setQualifiers).
    SlotDevice.applyFontScale();
    SystemBars.launchOptions();
  }

  /** True while the app is behind the home screen or the lock screen: nothing to draw, a tap brings it back. */
  boolean hidden() {
    return hiddenBy != null;
  }

  private String push(String spec) {
    // Play Services hands a message to the app's FCM receiver (FirebaseInstanceIdReceiver) as this broadcast; FCM
    // then queues it for the app's FirebaseMessagingService, which BackgroundWork starts.
    Intent intent = new Intent("com.google.android.c2dm.intent.RECEIVE").setPackage(app.getPackageName());
    java.util.Map<String, String> data = new java.util.LinkedHashMap<>();
    try {
      if (spec.trim().startsWith("{")) {
        org.json.JSONObject json = new org.json.JSONObject(spec);
        org.json.JSONObject d = json.optJSONObject("data");
        org.json.JSONObject n = json.optJSONObject("notification");
        if (d == null && n == null) d = json;
        if (d != null) for (java.util.Iterator<String> k = d.keys(); k.hasNext(); ) {
          String key = k.next();
          data.put(key, d.getString(key));
        }
        if (n != null) {
          // How FCM carries a notification message to the app.
          intent.putExtra("gcm.n.e", "1");
          for (java.util.Iterator<String> k = n.keys(); k.hasNext(); ) {
            String key = k.next();
            intent.putExtra("gcm.notification." + key, n.getString(key));
          }
        }
      } else {
        for (String pair : spec.trim().split("\\s+(?=[\\w.-]+=)")) {
          int eq = pair.indexOf('=');
          if (eq > 0) data.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
      }
    } catch (org.json.JSONException e) {
      return "bad JSON: " + e.getMessage();
    }
    if (data.isEmpty() && !intent.hasExtra("gcm.n.e")) return "usage: push key=value... | push {json}";
    data.forEach(intent::putExtra);
    intent.putExtra("google.message_id", "apksim-" + System.nanoTime());
    intent.putExtra("google.sent_time", System.currentTimeMillis());
    intent.putExtra("from", "apksim");
    List<android.content.pm.ResolveInfo> handlers = app.getPackageManager().queryBroadcastReceivers(intent, 0);
    if (handlers.isEmpty()) return "the app has no FCM receiver (com.google.android.c2dm.intent.RECEIVE)";
    intent.setClassName(app.getPackageName(), handlers.get(0).activityInfo.name);
    // FCM passes the message on by binding to the app's messaging service with this intent.
    Intent bind = new Intent("com.google.firebase.MESSAGING_EVENT").setPackage(app.getPackageName());
    List<android.content.pm.ResolveInfo> service = app.getPackageManager().queryIntentServices(bind, 0);
    if (!service.isEmpty()) background().bindable(bind, new android.content.ComponentName(app.getPackageName(), service.get(0).serviceInfo.name));
    app.sendBroadcast(intent);
    return "pushed through " + handlers.get(0).activityInfo.name + ": " + data;
  }

  private BackgroundWork background() {
    return BackgroundWork.of(app);
  }

  /** Back closes the software keyboard first, as on a device; true if it did. */
  boolean backClosesKeyboard() {
    if (!keyboard.shown()) return false;
    keyboard.dismiss(rootViews());
    return true;
  }

  ActivityResults results() {
    return results;
  }

  private Notifications notifications() {
    if (notifications == null) notifications = new Notifications(app);
    return notifications;
  }

  private LocationSim location() {
    if (location == null) location = new LocationSim(app);
    return location;
  }

  /** The control command a menu item stands for, or null. */
  static String menuCommand(int tag) {
    if (tag >= SimWindow.TAG_SKIN_FIRST) {
      int i = tag - SimWindow.TAG_SKIN_FIRST - 1;
      List<String> names = skinMenu;
      return i < 0 ? "skin off" : i < names.size() ? "skin " + names.get(i) : null;
    }
    if (tag <= 0 || tag >= MENU.length) return null;
    String c = MENU[tag];
    if (c.contains("{file}")) {
      Cameras.pickImage();  // runs `camera image PATH` itself once a file is chosen
      return null;
    }
    if (c.contains("{text}")) {
      String text = SimWindow.takeText();
      if (text == null || text.isBlank()) return null;
      c = c.replace("{text}", text.trim());
    }
    if (c.equals("screenshot") || c.equals("screenshot skin")) {
      try {
        c = (c.equals("screenshot") ? "shot " : "shot --skin ") + newMediaFile("png");
      } catch (java.io.IOException e) {
        return null;
      }
    }
    return c;
  }

  /** Where Save Screen and Record Screen put their files: work/screenshots. */
  static Path mediaDir() throws java.io.IOException {
    Path dir = Path.of(System.getProperty("apksim.cacheRoot")).getParent().resolve("screenshots");
    Files.createDirectories(dir);
    return dir;
  }

  static Path newMediaFile(String extension) throws java.io.IOException {
    return mediaDir().resolve("apksim-" + new SimpleDateFormat("yyyy-MM-dd-HHmmss").format(new Date()) + "." + extension);
  }

  /**
   * A link the app opens outside itself: web and mail links go to the Mac's browser and mail app, as the iOS
   * Simulator hands them to Safari. Other schemes stay ignored (they could launch arbitrary Mac apps).
   */
  static boolean openOnHost(Intent intent) {
    if (Intent.ACTION_CHOOSER.equals(intent.getAction())) {
      Intent inner = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
      return inner != null && openOnHost(inner);
    }
    if (Intent.ACTION_SEND.equals(intent.getAction())) return share(intent);
    Uri uri = intent.getData();
    if (!Intent.ACTION_VIEW.equals(intent.getAction()) || uri == null) return false;
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    boolean web = scheme.equals("http") || scheme.equals("https");
    if (!web && !scheme.equals("mailto")) return false;
    boolean window = HostOs.MAC && !SimWindow.isHeadless();
    Uri redirect = web ? signInRedirect(uri) : null;
    if (redirect != null && window && signIn(uri, redirect)) return true;
    // No window to open a browser from (apksim serve), or a sign-in this Mac cannot wait for: the tab watching this
    // instance shows the link, and its user pastes the final address back as `open URL` (HostLinks).
    if (web && (!window || redirect != null) && HostLinks.offer(uri.toString(), redirect == null ? null : redirect.toString())) {
      System.err.println("[apksim] link handed to the watching tab: " + uri.getScheme() + "://" + uri.getAuthority()
          + (redirect != null ? " (a sign-in, back to " + redirect.getScheme() + "://)" : ""));
      return true;
    }
    if (!window) return false;
    if (redirect != null) {
      System.err.println("[apksim] sign-in redirect to " + redirect.getScheme() + "://" + (redirect.getAuthority() == null ? "" : redirect.getAuthority())
          + " cannot come back by itself on this Mac (an https redirect needs an Associated Domains entitlement apksim cannot hold): opening the link; paste the final address into Features > Open URL... when the page ends");
    }
    try {
      new ProcessBuilder("/usr/bin/open", uri.toString()).start();
      System.err.println("[apksim] opened on the Mac: " + uri);
      return true;
    } catch (java.io.IOException e) {
      return false;
    }
  }

  /**
   * A browser sign-in's way back (issue 336): the link's `redirect_uri` (or `redirect_url`) when one of the app's own
   * VIEW/BROWSABLE filters takes it (a custom scheme, or an https App Link), else null.
   */
  private static Uri signInRedirect(Uri uri) {
    try {
      if (!uri.isHierarchical()) return null;
      for (String key : new String[] {"redirect_uri", "redirect_url"}) {
        String v = uri.getQueryParameter(key);
        if (v == null || v.isEmpty()) continue;
        Uri redirect = Uri.parse(v);
        String rs = redirect.getScheme() == null ? null : redirect.getScheme().toLowerCase(Locale.ROOT);
        if (rs == null || rs.equals("http") || (rs.equals("https") && redirect.getHost() == null)) return null;
        android.app.Application app = RuntimeEnvironment.getApplication();
        Intent probe = new Intent(Intent.ACTION_VIEW, redirect).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(app.getPackageName());
        return app.getPackageManager().queryIntentActivities(probe, 0).isEmpty() ? null : redirect;
      }
    } catch (RuntimeException e) {
      // not a link with a query we can read
    }
    return null;
  }

  /**
   * Runs a sign-in link in the system browser's authentication session; the URL it ends at goes back to the app as
   * `open URL` would deliver it ({@link #tick}). Cancelled: nothing is delivered. False when this Mac cannot wait for
   * the redirect (an https one never can: it needs an Associated Domains entitlement for the app's own domain).
   */
  private static boolean signIn(Uri uri, Uri redirect) {
    boolean https = "https".equalsIgnoreCase(redirect.getScheme());
    // An https callback needs the calling app to hold an Associated Domains entitlement for the redirect's host
    // (webcredentials:HOST), which apksim cannot have for an arbitrary app's domain: the session fails at once with
    // "Application with identifier (null) is not associated with domain" and the app is left waiting (issue 436).
    // Only a custom scheme can come back by itself; https goes the way of a Mac that cannot wait.
    if (https) return false;
    String path = redirect.getPath() == null || redirect.getPath().isEmpty() ? "/" : redirect.getPath();
    if (!SimWindow.webAuth(uri.toString(), https ? null : redirect.getScheme().toLowerCase(Locale.ROOT), https ? redirect.getHost() : null, https ? path : null)) {
      return false;
    }
    System.err.println("[apksim] sign-in in the Mac's browser, waiting for a redirect to "
        + (https ? redirect.getHost() + path : redirect.getScheme() + "://"));
    signingIn = true;
    return true;
  }

  /** A sign-in session is open, so {@link #tick} polls for its result. */
  private static volatile boolean signingIn;

  /** ACTION_SEND: text (and a subject) or one file to the Mac's share menu; logged either way. */
  private static boolean share(Intent intent) {
    CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
    String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
    String body = text == null ? null : (subject != null ? subject + "\n" : "") + text;
    String path = null;
    Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
    if (stream != null) {
      try (java.io.InputStream in = RuntimeEnvironment.getApplication().getContentResolver().openInputStream(stream)) {
        String name = stream.getLastPathSegment() == null ? "shared" : stream.getLastPathSegment();
        Path out = Path.of(System.getProperty("java.io.tmpdir"), "shared", name.replace('/', '_'));
        Files.createDirectories(out.getParent());
        Files.copy(in, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        path = out.toString();
      } catch (java.io.IOException | RuntimeException e) {
        System.err.println("[apksim] cannot read the shared file " + stream + ": " + e);
      }
    }
    System.err.println("[apksim] shared: " + (body != null ? body.replace('\n', ' ') : "") + (path != null ? " " + path : ""));
    if (body == null && path == null) return false;
    SimWindow.share(body, path);
    return true;
  }

  /** Called every loop turn: keeps the app's clipboard and the Mac's in step, and the system bars' colours. */
  /** True while a permission, biometric, file-picker or web sign-in prompt needs timely polling. */
  boolean busy() {
    Activity top = hiddenBy == null && !stack.isEmpty() ? stack.peek().get() : null;
    return signingIn || permissions.isPending(top) || Biometrics.isPending() || results.isPending();
  }

  void tick() {
    applyWindowResize();
    if (hiddenBy == null && !stack.isEmpty()) permissions.tick(stack.peek().get());
    Biometrics.tick();
    results.tick();
    if (signingIn) {
      String back = SimWindow.webAuthResult();
      if (back != null) {
        signingIn = false;
        if (back.isEmpty()) {
          System.err.println("[apksim] sign-in cancelled");
        } else {
          String[] r = new String[1];
          Crashes.app((Runnable) () -> r[0] = open(back, browserLink(app, back)));
          System.err.println("[apksim] sign-in redirect delivered: " + r[0]);
        }
      }
    }
    long now = System.nanoTime();
    if (now - keyboardCheckNanos > 50_000_000L && hiddenBy == null) {
      keyboardCheckNanos = now;
      keyboard.tick(rootViews(), w, h);
    }
    // Every 50 ms, so bars the app hides or shows go with it (and transient ones go away on time).
    if (now - barsCheckNanos > 50_000_000L && now - createdNanos > 1_000_000_000L
        && (!SimWindow.isHeadless() || FrameStream.drawsBars())) {
      barsCheckNanos = now;
      updateSystemBars();
    }
    if (now - slowTickNanos < 300_000_000L || now - createdNanos < 1_000_000_000L) return;
    slowTickNanos = now;
    if (location != null) location.tick();
    if (notifications != null || LazySystemServices.isLoaded("notification")) notifications().tick();
    if (BackgroundWork.used(app) || LazySystemServices.isLoaded("jobscheduler")) background().tick();
    if (SimWindow.isHeadless()) return;
    if (clipboard == null) {
      clipboard = (ClipboardManager) app.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
      clipboard.addPrimaryClipChangedListener(this::appCopied);
    }
    long count = SimWindow.clipboardChangeCount();
    if (count == clipboardSeen) return;
    boolean first = clipboardSeen == -1;
    clipboardSeen = count;
    if (first) return;  // what was on the Mac clipboard before launch stays there
    String text = SimWindow.clipboardText();
    if (text == null || text.equals(clipboardLast)) return;
    clipboardLast = text;
    clipboard.setPrimaryClip(ClipData.newPlainText("Mac", text));
  }

  /** The bars the device has, less those the app hid; dark icons and handle for light bars. */
  private void updateSystemBars() {
    int[] bars = SystemBars.drawn(hiddenBy != null);
    boolean none = bars[0] == 0 && bars[1] == 0;
    boolean[] dark = none ? new boolean[2] : darkBars();
    boolean buttons = !none && SystemBars.navButtons(Device.current());
    Skinning.Layout layout = bars[0] > 0 ? SkinShape.layout() : null;
    int[] bounds = layout == null ? null : layout.cutout();
    boolean inBar = bounds != null && bounds[1] < bars[0];
    int left = inBar ? bounds[0] : 0;
    int right = inBar ? bounds[2] : 0;
    SimWindow.setSystemBars(bars[0], bars[1], dark[0], dark[1], buttons, left, right);
    if (FrameStream.drawsBars()) {
      StreamBars.update(bars[0], bars[1], dark[0], dark[1], buttons, w, h, Device.current().density(), left, right);
    }
  }

  /** Whether the top activity asks for dark status bar icons and a dark navigation handle (light bars). */
  private boolean[] darkBars() {
    ActivityController<? extends Activity> top = stack.peek();
    if (hiddenBy != null || top == null) return new boolean[2];
    android.view.WindowInsetsController c = top.get().getWindow().getDecorView().getWindowInsetsController();
    int appearance = c == null ? 0 : c.getSystemBarsAppearance();
    return new boolean[] {(appearance & android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS) != 0,
        (appearance & android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS) != 0};
  }

  private void appCopied() {
    ClipData clip = clipboard.getPrimaryClip();
    if (clip == null || clip.getItemCount() == 0) return;
    CharSequence text = clip.getItemAt(0).coerceToText(app);
    if (text == null || text.toString().equals(clipboardLast)) return;
    clipboardLast = text.toString();
    clipboardSeen = SimWindow.setClipboardText(clipboardLast);
  }

  /**
   * --anim-scale N: the animator duration scale from the start (0: animations jump to their end, so they draw no
   * frames). Host runs it before the first activity, and test runs at each test's setup (Robolectric resets the scale
   * and the settings between tests).
   */
  static void applyAnimScaleOption(Application app) {
    String v = System.getProperty("apksim.animScale");
    if (v == null || v.isEmpty()) return;
    float scale;
    try {
      scale = Float.parseFloat(v);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("anim scale: " + v + " (a number: 0 off, 1 normal, 10 slow)");
    }
    if (scale < 0) throw new IllegalArgumentException("anim scale: " + v + " (0 or more)");
    setAnimatorScale(app, scale);
  }

  /** The animator duration scale, as the system sets it: ValueAnimator's for Views, the global setting for Compose. */
  static void setAnimatorScale(Application app, float scale) {
    ValueAnimator.setDurationScale(scale);
    Settings.Global.putFloat(app.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, scale);
    app.getContentResolver().notifyChange(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), null);
  }

  /** The font scale as `fontscale` sets it: the configuration, Settings.System.FONT_SCALE and its observers. */
  static void setFontScale(android.app.Application app, float scale) {
    RuntimeEnvironment.setFontScale(scale);
    SlotDevice.putFontScaleSetting(scale);  // Settings.System.FONT_SCALE follows, as on a device
    app.getContentResolver().notifyChange(Settings.System.getUriFor(Settings.System.FONT_SCALE), null);
  }

  /** Handles a control command, or returns null if it is not one of these. */
  String run(String[] a) {
    Configuration before = new Configuration(app.getResources().getConfiguration());
    switch (a[0]) {
      case "appearance" -> {
        // appearance dark|light|toggle
        String mode = a.length > 1 ? a[1] : "toggle";
        if (mode.equals("toggle")) mode = isNight() ? "light" : "dark";
        overlayQualifiers(nightQualifier(mode));
        SimWindow.setMenuState(TAG_APPEARANCE, isNight());
        DeviceSettings.nightMode(app, isNight());
        return configurationChanged(before) + " (" + mode + ")";
      }
      case "config" -> {
        // config: the configuration the app and its top activity see.
        Activity top = stack.isEmpty() ? null : stack.peek().get();
        return "app " + app.getResources().getConfiguration() + " [isScreenRound=" + app.getResources().getConfiguration().isScreenRound()
            + "]" + (top == null ? "" : " | activity " + top.getResources().getConfiguration());
      }
      case "clock" -> {
        // clock [ISO|epoch-ms|real]: the wall clock the app sees starts at that instant and runs on (SimClock)
        return SimClock.command(a);
      }
      case "timezone" -> {
        // timezone [ZONE]: the zone the app sees (set at launch with --timezone ZONE); a new one is broadcast
        return a.length < 2 ? TimeZones.describe() : TimeZones.change(app, a[1]);
      }
      case "locale" -> {
        // locale fr-FR
        if (a.length < 2) return app.getResources().getConfiguration().getLocales().toLanguageTags();
        applyLocale(a[1]);
        return configurationChanged(before);
      }
      case "fontscale" -> {
        // fontscale 1.3 (1 is the default; Android offers 0.85 to 2), or + and - for the next step
        float current = app.getResources().getConfiguration().fontScale;
        if (a.length < 2) return String.valueOf(current);
        float scale = switch (a[1]) {
          case "+" -> step(current, 1);
          case "-" -> step(current, -1);
          default -> Float.parseFloat(a[1]);
        };
        setFontScale(app, scale);
        return configurationChanged(before);
      }
      case "animscale" -> {
        // animscale 10 slows animations tenfold, 0 turns them off, 1 is normal. Views read ValueAnimator's scale;
        // Compose reads the global setting and watches it.
        // toggle goes by the scale in force, which --anim-scale or `settings put` may have set as well.
        float scale = a.length < 2 ? 1f : a[1].equals("toggle") ? (ValueAnimator.getDurationScale() > 1f ? 1f : 10f)
            : Float.parseFloat(a[1]);
        SimWindow.setMenuState(TAG_SLOW_ANIMATIONS, scale > 1f);
        setAnimatorScale(app, scale);
        return "ok";
      }
      case "memory" -> {
        // memory [moderate|low|critical]: what the system sends when the device runs short.
        String level = a.length > 1 ? a[1] : "critical";
        int trim = switch (level) {
          case "moderate" -> ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE;
          case "low" -> ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW;
          default -> ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL;
        };
        Crashes.app(() -> {
          app.onTrimMemory(trim);
          for (ActivityController<? extends Activity> c : stack) c.get().onTrimMemory(trim);
          if (trim == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            app.onLowMemory();
            for (ActivityController<? extends Activity> c : stack) c.get().onLowMemory();
          }
        });
        return "ok";
      }
      case "home", "lock" -> {
        return hide(a[0]);
      }
      case "resume", "unlock" -> {
        return show();
      }
      case "sysbars" -> {
        // sysbars: the system bars as a window that draws them must (the system shell, native/shell.m, draws them over
        // a headless instance's frames): their heights in display pixels, and whether their icons are dark.
        int[] bars = SystemBars.drawn(hiddenBy != null);
        boolean[] dark = darkBars();
        // hidden: home when the app went to the background (`home`, or Back on its root activity), lock, or none.
        return "status=" + bars[0] + " nav=" + bars[1] + " darkStatus=" + (dark[0] ? 1 : 0) + " darkNav=" + (dark[1] ? 1 : 0)
            + " hidden=" + (hiddenBy == null ? "none" : hiddenBy);
      }
      case "appicon" -> {
        // appicon FILE.png [SIZE]: the app's launcher icon, SIZE px square (default 192), and its label in the answer
        // ("ok LABEL"). The system shell (`apksim os`, native/shell.m) caches it for its home screen.
        if (a.length < 2) return "error: appicon FILE.png [SIZE]";
        return appIcon(Storage.absolute(a[1]).toString(), a.length > 2 ? Integer.parseInt(a[2]) : 192);
      }
      case "record" -> {
        // record start [FILE.mov|FILE.mp4] | stop | toggle: the screen as a movie (Mac window only). Default file: work/screenshots.
        String op = a.length > 1 ? a[1] : "toggle";
        if (op.equals("toggle")) op = recording == null ? "start" : "stop";
        try {
          if (op.equals("start")) {
            // On a Mac window: H.264 QuickTime through AVFoundation. Headless or on Linux: Motion-JPEG AVI, or H.264 for a .mp4.
            boolean avi = SimWindow.isHeadless() || (a.length > 2 && a[2].endsWith(".avi"));
            String path = a.length > 2 ? Storage.absolute(a[2]).toString() : newMediaFile(avi ? "avi" : "mov").toString();
            if (recording != null) return "already recording";
            // The sandbox may deny the folder (AVFoundation then fails silently): open the file here, where it says so.
            boolean made = false;
            if (!avi) {
              try {
                java.nio.file.Path pp = java.nio.file.Path.of(path);
                made = !java.nio.file.Files.exists(pp);
                java.nio.file.Files.newOutputStream(pp, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).close();
              } catch (java.io.IOException e) {
                return "error: cannot write the recording: " + e + " (the sandbox denies writes under your home folder except its state folder)";
              }
            }
            // Without a window, a file named .mp4 (what `adb shell screenrecord` is asked for) is H.264 where an
            // encoder opens: a minute of Motion-JPEG is hundreds of megabytes, which a harness then pulls and uploads.
            boolean mp4 = avi && path.endsWith(".mp4") && Mp4Recorder.start(path, w, h, 30) == null;
            SimWindow.screenMp4 = mp4;
            String err = mp4 ? null : avi ? MjpegRecorder.start(path, w, h) : SimWindow.recordStart(path);
            if (err != null && made) java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(path));
            // Frames reach the AVI only as they are drawn: draw one now, so a still screen is recorded too.
            if (avi && err == null) for (android.view.View root : rootViews()) root.invalidate();
            if (err != null) return err;
            recording = path;
            SimWindow.setMenuState(TAG_RECORD, true);
            return "recording to " + path;
          }
          boolean mp4 = SimWindow.screenMp4;
          SimWindow.screenMp4 = false;
          long ms = mp4 ? Mp4Recorder.stop()
              : MjpegRecorder.recording() ? MjpegRecorder.stop() : SimWindow.recordStop();
          String path = recording;
          recording = null;
          SimWindow.setMenuState(TAG_RECORD, false);
          if (ms < 0) return "not recording";
          java.nio.file.Path pp = path == null ? null : java.nio.file.Path.of(path);
          if (pp != null && (!java.nio.file.Files.isRegularFile(pp) || java.nio.file.Files.size(pp) == 0)) {
            return "error: the recording was not written to " + path;
          }
          return "saved " + path + " (" + ms / 1000.0 + " s)";
        } catch (java.io.IOException e) {
          return e.toString();
        }
      }
      case "clipboard" -> {
        // clipboard: the app's clipboard text; clipboard set TEXT: copies TEXT in the app (and so to the Mac).
        ClipboardManager cm = (ClipboardManager) app.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
        if (a.length > 2 && a[1].equals("set")) {
          cm.setPrimaryClip(ClipData.newPlainText("apksim", String.join(" ", java.util.Arrays.copyOfRange(a, 2, a.length))));
          return "ok";
        }
        ClipData clip = cm.getPrimaryClip();
        return clip == null || clip.getItemCount() == 0 ? "(empty)" : String.valueOf(clip.getItemAt(0).coerceToText(app));
      }
      case "push" -> {
        // push key=value... | push {"data":{...},"notification":{"title":..,"body":..}}: an FCM message, delivered to
        // the app's FirebaseMessagingService as Play Services would (`simctl push` for Android).
        return push(String.join(" ", java.util.Arrays.copyOfRange(a, 1, a.length)));
      }
      case "jobs", "services", "alarms" -> {
        // jobs [run ID] | services | alarms: background work the app scheduled (BackgroundWork).
        return background().run(a);
      }
      case "keyboard" -> {
        // keyboard soft on|off: a software keyboard for text fields (off: a hardware keyboard is connected);
        // keyboard show|hide: raise or dismiss it now.
        String r = keyboard.run(a, rootViews());
        SimWindow.setMenuState(TAG_SOFT_KEYBOARD, SoftKeyboard.enabled);
        return r;
      }
      case "bars" -> {
        // bars [status on|off|toggle] [nav gesture|buttons|off|toggle]: which system bars the device has (SystemBars).
        String r = SystemBars.command(a);
        showTitle();
        updateSystemBars();
        return r;
      }
      case "devpush" -> {
        // devpush DEVICE_PATH BASE64: sent by serve/beam for a tab's upload (TabFiles); never a tab's own command.
        return a.length == 3 || a.length == 2 ? TabFiles.push(a[1], a.length == 3 ? a[2] : "") : "error: usage: devpush DEVICE_PATH BASE64";
      }
      case "system" -> {
        // system peer APK | deliver TOKEN INTENT | result ID CODE DATA: the system process running several apps
        // (SystemLink, docs/multi-app.md).
        return system(a);
      }
      case "pick" -> {
        // pick FILE... | pick cancel: answers a document or photo picker the app opened.
        return results.pick(a);
      }
      case "biometrics" -> {
        if (a.length > 1 && a[1].equals("toggle")) a = new String[] {"biometrics", Biometrics.enrolled ? "unenroll" : "enroll"};
        String r = Biometrics.run(a);
        SimWindow.setMenuState(TAG_BIOMETRICS_ENROLLED, Biometrics.enrolled);
        return r;
      }
      case "camera" -> {
        // camera [pattern|image PATH|off]: what the fake camera sees (--camera fake), or its state.
        return Cameras.command(a);
      }
      case "sysfs" -> {
        // sysfs [PATH [VALUE...]|clear PATH|all]: files under /sys the app reads (SysFiles), e.g. a hardware state node.
        return SysFiles.command(a);
      }
      case "bluetooth" -> {
        // bluetooth [on|off|toggle]: the adapter's state, with ACTION_STATE_CHANGED broadcasts (Bluetooth).
        return Bluetooth.command(a);
      }
      case "ble" -> {
        // ble [add|remove|rssi|notify|set|disconnect ...]: scripted BLE peripherals (dev.apksim.ble.Ble, docs/ble.md).
        return dev.apksim.ble.Ble.command(a);
      }
      case "health" -> {
        // health [add FILE|PRESET|JSON | clear [TYPE] | types]: Health Connect's records (dev.apksim.health.Health).
        return dev.apksim.health.Health.command(a);
      }
      case "ambient" -> {
        // ambient [on [burnin] [lowbit]|off]: Wear OS ambient mode (the stand-in com.google.android.wearable library): the activities that
        // enabled it get onEnterAmbient/onExitAmbient, with what the display asks of an ambient screen. Never entered otherwise.
        if (a.length < 2) {
          return com.google.android.wearable.compat.WearableActivityController.ambient()
              ? "ambient on" + com.google.android.wearable.compat.WearableActivityController.displayFlags() : "ambient off";
        }
        boolean on = a[1].equals("on");
        List<String> flags = List.of(a).subList(2, a.length);
        if (!on && (!a[1].equals("off") || !flags.isEmpty()) || !List.of("burnin", "lowbit").containsAll(flags)) {
          return "usage: ambient [on [burnin] [lowbit]|off]";
        }
        if (on && com.google.android.wearable.compat.WearableActivityController.ambient()
            && !com.google.android.wearable.compat.WearableActivityController.displayFlags()
                .equals((flags.contains("burnin") ? " burnin" : "") + (flags.contains("lowbit") ? " lowbit" : ""))) {
          return "error: already ambient: ambient off first, a screen is told its display's flags as it enters";
        }
        boolean[] told = new boolean[1];
        Crashes.app(() -> {
          told[0] = com.google.android.wearable.compat.WearableActivityController.setAmbient(
              on, flags.contains("burnin"), flags.contains("lowbit"));
        });
        return told[0] ? "ok" : "ok (no activity has ambient mode enabled)";
      }
      case "sensor" -> {
        // sensor [list|accel X Y Z|gyro X Y Z|tilt P R|shake|light LUX|proximity near|far|steps N|heart-rate BPM|NAME off|on]: Sensors.
        // Events are posted to each listener's own looper, so a listener's exception is that looper's, not this command's.
        return Sensors.command(a);
      }
      case "thermal" -> {
        // thermal [none|light|moderate|severe|critical|emergency|shutdown]: PowerManager's thermal status (Thermal).
        // A listener's exception is the app's crash (Crashes), not a command error; bad arguments answer error: as usual.
        String[] args = a, reply = new String[1];
        Crashes.app(() -> {
          reply[0] = Thermal.command(args);
        });
        return reply[0];
      }
      case "compat" -> {
        // compat [all]: the compat changes this process asked about, each with its answer for the app's targetSdk and
        // its count (CompatTable); `all` adds the table's size and the target in use.
        return CompatTable.report(a.length > 1 && a[1].equals("all"));
      }
      case "deps" -> {
        // deps [reset|read|mark]: app classes whose code ran since the last reset (dex.Probes; -Dapksim.deps=true).
        return dev.apksim.dex.Probes.command(a);
      }
      case "profile" -> {
        // profile [save|startup|counts FILE]: the Baseline Profile being recorded (ProfileRecorder; --record-profile).
        return ProfileRecorder.command(a);
      }
      case "gaps" -> {
        // gaps: framework natives with no shadow that this process called (Gaps), most called first.
        return Gaps.command(a);
      }
      case "location" -> {
        return location().run(a);
      }
      case "network" -> {
        // network [online|offline|3g|lossy|latency MS|bandwidth KBPS|unmatched [clear]|save] (docs/network.md), and
        // the radios: network wifi [on|off|toggle|signal DBM|signal level N], network cellular [on|off|toggle] (Radios).
        String r = Radios.networkCommand(a);
        showRadios();
        return r;
      }
      case "notifications" -> {
        return notifications().run(a);
      }
      case "permission" -> {
        return permissions.run(a);
      }
      case "reveal" -> {
        // reveal: shows the screenshots and recordings folder in the Finder.
        try {
          new ProcessBuilder("/usr/bin/open", mediaDir().toString()).start();
          return "ok";
        } catch (java.io.IOException e) {
          return e.toString();
        }
      }
      case "recreate" -> {
        // recreate: what a configuration change does (ViewModels survive, saved state is restored). Robolectric's
        // recreate() needs window focus before the new window exists, so go through its configuration change, with a
        // change no activity handles itself (assets paths).
        changeConfiguration(new Configuration(app.getResources().getConfiguration()), 0x80000000);
        return "ok";
      }
      case "process-death" -> {
        return processDeath();
      }
      case "debug" -> {
        // debug layout on|off: Developer options' "Show layout bounds" (views and Compose).
        if (a.length < 3 || !a[1].equals("layout")) return "usage: debug layout on|off|toggle";
        boolean on = a[2].equals("toggle") ? !layoutBounds : a[2].equals("on");
        layoutBounds = on;
        SimWindow.setMenuState(TAG_LAYOUT_BOUNDS, on);
        org.robolectric.shadows.ShadowSystemProperties.override("debug.layout", String.valueOf(on));
        int compose = 0;
        int missed = 0;
        for (android.view.View root : rootViews()) {
          android.view.ViewRootImpl vri = root.getViewRootImpl();
          if (vri != null) vri.loadSystemProperties();  // re-reads it and redraws every view
          // Compose reads it once, when its view is attached: tell each AndroidComposeView and redraw its nodes.
          java.util.ArrayDeque<android.view.View> todo = new java.util.ArrayDeque<>(List.of(root));
          while (!todo.isEmpty()) {
            android.view.View v = todo.pop();
            if (v instanceof android.view.ViewGroup g) for (int i = 0; i < g.getChildCount(); i++) todo.push(g.getChildAt(i));
            if (!v.getClass().getName().endsWith("AndroidComposeView")) continue;
            try {
              v.getClass().getMethod("setShowLayoutBounds", boolean.class).invoke(v, on);
              v.getClass().getMethod("invalidateDescendants").invoke(v);
              compose++;
            } catch (ReflectiveOperationException e) {
              missed++;  // minified: names differ
            }
          }
        }
        return missed > 0 ? "ok for views; Compose in this (minified) app shows them after `recreate`"
            : "ok" + (compose > 0 ? " (" + compose + " Compose view" + (compose == 1 ? "" : "s") + ")" : "");
      }
      case "a11y" -> {
        // a11y: unlabeled controls, small touch targets, undescribed focusable images. "a11y show": in a sheet too.
        String r = A11yAudit.run(AccessibleWindows.reported(rootViews()), app.getResources().getDisplayMetrics().density);  // the windows accessibility reaches, as `nodes`
        if (a.length > 1 && a[1].equals("show")) SimWindow.ask("Accessibility audit", r.replace(" ; ", "\n"), new String[] {"OK"});
        return r;
      }
      case "zoom" -> {
        // zoom actual|fit|in|out: the window's size (Window menu, Cmd+1/3/=/-); the app sees no change.
        int how = java.util.List.of("actual", "fit", "in", "out").indexOf(a.length > 1 ? a[1] : "");
        if (how < 0) return "usage: zoom actual|fit|in|out";
        if (SimWindow.isHeadless()) return "no window";
        SimWindow.zoom(how);
        return "ok";
      }
      case "device" -> {
        // device: what the app runs on; device phone|foldable|tablet|desktop|tv|watch|watch-small|watch-large|WxH[@density]: switch to another.
        if (a.length < 2) return Device.current().describe() + " (" + w + "x" + h + " px); presets: " + Device.names();
        Device to = Device.named(a[1]);
        Fold.Spec folds = Fold.spec(to);
        if (folds != null) to = folds.display(Fold.state());  // in the posture it is in: closed, the cover display
        return reshape(to, to.widthPx(), to.heightPx(), true, before);
      }
      case "skin" -> {
        // skin: the skin drawn now and where it falls; skin NAME|off: another, or none (docs/skins.md "Drawing").
        // A skin with another device switches to it, as `device` does.
        if (a.length < 2) return Skinning.describe(w, h, rotation) + "; stored: " + String.join(", ", Skinning.names());
        if (a[1].equals("off")) {
          Skinning.off();
          skinChanged();
          return "off";
        }
        dev.apksim.skin.Skin s;
        // A replayed `skin NAME --shape TOKEN`: the recorded shape is what the app saw. A stored skin of that name is
        // used (its images drawn) only when it still has that shape; otherwise the recorded one, without images.
        java.util.Map<String, Object> recorded = a.length > 3 && a[2].equals("--shape") ? Skinning.decodeShape(a[3]) : null;
        if (recorded != null && !Skinning.sameShape(recorded, Skinning.shapeOf(a[1]))) {
          Skinning.restoreShape(recorded);
          s = Skinning.current();
          if (s == null) return "error: the recorded shape of " + a[1] + " is not usable";
        } else try {
          s = Skinning.use(a[1]);
        } catch (java.io.IOException e) {
          // A replayed `skin NAME --shape TOKEN` (FlightRecorder journals the shape with it): the recorded shape when
          // this machine does not have the skin, so the app gets the same device, cutout and corners.
          java.util.Map<String, Object> shape = a.length > 3 && a[2].equals("--shape") ? Skinning.decodeShape(a[3]) : null;
          if (shape == null) return "error: " + e.getMessage();
          Skinning.restoreShape(shape);
          s = Skinning.current();
          if (s == null) return "error: " + e.getMessage();
        }
        Device to = Skinning.deviceOf(s);
        // A folding device's skin: the display of the posture it is in, as `device` switches to it.
        if (Fold.spec(to) != null) to = Fold.spec(to).display(Fold.state());
        Device now = Device.current();
        if (!now.name().equals(to.name()) || !now.kind().equals(to.kind()) || !Skinning.fits(s, to, w, h)) {
          String r = reshape(to, to.widthPx(), to.heightPx(), true, before);
          return "skin " + s.name + ": " + r;
        }
        skinChanged();
        return "skin " + Skinning.describe(w, h, rotation);
      }
      case "fold" -> {
        // fold: the posture and where the fold is; fold open|half|closed|toggle|angle DEGREES: another (a folding
        // device only). An angle is a posture by the emulator's ranges (under 30 closed, under 150 half, else open).
        // Closed, the app has the cover display; open or half, the inner one: the switch is a display size change.
        if (a.length < 2) return Fold.describe(w, h, rotation);
        Fold.Spec spec = Fold.spec(Device.current());
        if (spec == null) return "error: " + Fold.describe(w, h, rotation);
        Fold.State was = Fold.state();
        Object[] target = Fold.target(a, was);
        if (target == null) return "usage: fold [open|half|closed|toggle|angle 0-180]";
        Fold.State to = (Fold.State) target[0];
        Float degrees = (Float) target[1];
        if (to == was && (degrees == null ? Fold.angle() == (to == Fold.State.OPEN ? 180f : to == Fold.State.HALF ? 90f : 0f)
            : degrees == Fold.angle())) return "unchanged: " + Fold.describe(w, h, rotation);
        Fold.set(to, degrees);
        String r = "";
        if ((to == Fold.State.CLOSED) != (was == Fold.State.CLOSED)) {
          // The other display, turned as this one is: a device keeps its rotation through a fold.
          // The Mac window plays the fold over the switch (simwindow.m "fold animation"); the app sees only the switch.
          Device d = spec.display(to);
          boolean turned = rotation % 2 == 1;
          boolean closing = to == Fold.State.CLOSED;
          boolean animate = !turned && SimWindow.foldBegin(spec.hinge().ordinal(), spec.panelMm() / spec.openHeightMm());
          // The device keeps its size on the Mac's screen: the other display at its own panel's pixel density, against
          // this one's at the window's zoom (fitted to the screen if need be).
          SimWindow.foldZoom(spec.ppi(closing) / spec.ppi(!closing));
          actualSizeNext = true;
          try {
            r = reshape(d, turned ? d.heightPx() : d.widthPx(), turned ? d.widthPx() : d.heightPx(), false, before) + "; ";
          } finally {
            actualSizeNext = false;
            SimWindow.foldZoom(0);
            if (animate) SimWindow.foldRun(closing, Integer.getInteger("apksim.foldAnimationMs", FOLD_ANIMATION_MS[spec.hinge().ordinal()]));
          }
        } else {
          Fold.changed();
        }
        return r + Fold.describe(w, h, rotation);
      }
      case "size" -> {
        // size WxH: the display's size in dp, keeping the device's kind (as dragging the window's edge does).
        if (a.length < 2) return Device.current().describe() + " (" + w + "x" + h + " px)";
        String[] wh = a[1].split("x");
        if (wh.length != 2) return "usage: size WxH (dp)";
        float d = Device.current().density();
        return reshape(Device.current(), Math.round(Integer.parseInt(wh[0]) * d), Math.round(Integer.parseInt(wh[1]) * d), false, before);
      }
      case "window" -> {
        // window WxH [MS]: sets the Mac window's content size in points as a drag of its corner would (checks that
        // path); with MS as a live drag over that much real time.
        // window front|show|background|minimize|hide: how the window shows itself (--window); window: its state;
        // window float on|off|toggle: Window > Float on Top (--float-on-top).
        // window close: as its close button (while a stream viewer is attached it only hides: apksim beam).
        if (a.length == 1) return SimWindow.windowState();
        if (a[1].equals("close")) return SimWindow.close() ? "ok" : "no window";
        if (a[1].equals("click") && a.length == 4) {
          // window click X Y: a click at a point of the window's content (points, top left), through the window.
          return SimWindow.click(Float.parseFloat(a[2]), Float.parseFloat(a[3])) ? "ok" : "no window";
        }
        if (a[1].equals("float")) {
          int on = a.length != 3 ? -2 : switch (a[2]) {
            case "on" -> 1;
            case "off" -> 0;
            case "toggle" -> -1;
            default -> -2;
          };
          if (on == -2) return "usage: window float on|off|toggle";
          return SimWindow.setFloat(on) ? "ok" : "no window";
        }
        int mode = SimWindow.mode(a[1]);
        if (mode >= 0) return SimWindow.setMode(mode) ? "ok" : "no window";
        String[] wh = a[1].split("x");
        if (wh.length != 2) return "usage: window [WxH (points) [MS]|front|show|background|minimize|hide|float on|off|toggle]";
        int ms = a.length > 2 ? Integer.parseInt(a[2]) : 0;
        return SimWindow.dragResize(Integer.parseInt(wh[0]), Integer.parseInt(wh[1]), ms);
      }
      case "rotate" -> {
        // rotate left|right (a quarter turn), or rotate portrait|landscape
        String to = a.length > 1 ? a[1] : "right";
        boolean landscapeNow = w > h;
        int turn = switch (to) {
          case "left" -> 3;
          case "right" -> 1;
          case "portrait" -> landscapeNow ? (rotation == 1 ? 3 : 1) : 0;
          case "landscape" -> landscapeNow ? 0 : 1;
          default -> -1;
        };
        if (turn < 0) return "usage: rotate left|right|portrait|landscape";
        if (turn == 0) return "unchanged";
        return rotate(turn, before);
      }
      case "open" -> {
        // open URL: a deep link into the app, as a link tapped elsewhere or `am start -a VIEW -d URL` would deliver it.
        if (a.length < 2) return "usage: open URL";
        return open(a[1], link(app, a[1]));
      }
      default -> {
        return null;
      }
    }
  }

  /**
   * Back on the task's root launcher activity (Android 12+): the system moves the task to the back instead of
   * finishing it (ActivityClientController.onBackPressed -> moveTaskToBack). The activity is stopped, the process
   * stays, and `resume` (or a click on the window) brings it back. False when {@code a} is not that activity: a
   * non-root one, one not started from the launcher intent, or while the app is already hidden.
   */
  boolean backToHome(Activity a) {
    ActivityController<? extends Activity> top = stack.peek();
    if (hiddenBy != null || top == null || top.get() != a || stack.size() != 1) return false;
    Intent in = a.getIntent();
    if (in == null || !Intent.ACTION_MAIN.equals(in.getAction()) || !in.hasCategory(Intent.CATEGORY_LAUNCHER)) return false;
    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
      // Re-checked: the activity may have started another or finished since (super.onBackPressed(); startActivity(...)).
      if (stack.size() == 1 && stack.peek().get() == a && !a.isFinishing()) hide("home", false);
    });  // out of the key's dispatch
    return true;
  }

  private String hide(String why) {
    return hide(why, true);
  }

  private String hide(String why, boolean leaving) {
    if (hiddenBy != null) return "already " + hiddenBy;
    ActivityController<? extends Activity> top = stack.peek();
    if (top == null) return "no activity";
    Crashes.app(() -> {
      if (why.equals("home") && leaving) top.userLeaving();
      Host.arrange(new java.util.ArrayList<>(stack), true);  // every visible one stopped and hidden
      if (why.equals("home")) app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
    });
    hiddenBy = why;
    AgentEvents.note("screen", why);
    ByteBuffer screen = placeholder(why);
    // A tab that has the bars' Home button sees where it went (a touch there brings the app back, as in the window).
    if (FrameStream.drawsBars()) FrameStream.frame(screen, w, h);
    SimWindow.present(screen);
    return "ok";
  }

  /**
   * The app brought its own task to the front (AppTasks). Under `apksim os` it is the shell that says which app is in
   * front, and it is not told (docs/multi-app.md).
   */
  void taskToFront() {
    if (!"home".equals(hiddenBy)) return;
    if (SystemLink.linked()) System.err.println("[apksim] AppTask.moveToFront: not done under apksim os");
    else show();
  }

  /** Brings the app back from the home or lock screen. */
  String show() {
    if (hiddenBy == null) return "not hidden";
    hiddenBy = null;
    AgentEvents.note("screen", "resume");
    ActivityController<? extends Activity> top = stack.peek();
    if (top != null) {
      Host.arrange(new java.util.ArrayList<>(stack), false);
      top.get().getWindow().getDecorView().invalidate();
    }
    return "ok";
  }

  /**
   * The app's own launcher icon, from its resources, in its theme (which PackageManager.getApplicationIcon does not use).
   */
  private Drawable launcherIcon() {
    android.content.pm.ApplicationInfo info = app.getApplicationInfo();
    if (info.icon != 0) {
      try {
        Drawable d = app.getResources().getDrawable(info.icon, app.getTheme());
        if (d != null) return d;
      } catch (RuntimeException e) {
        // A resource the framework cannot load here: the PackageManager's answer.
      }
    }
    return app.getPackageManager().getApplicationIcon(info);
  }

  private String appIcon(String path, int size) {
    if (size < 16 || size > 1024) return "error: SIZE is 16 to 1024";
    Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
    try {
      try {
        Drawable icon = launcherIcon();
        icon.setBounds(0, 0, size, size);
        icon.draw(new Canvas(b));
      } catch (RuntimeException e) {
        // No usable icon: a transparent square, and the shell draws the label's first letter.
      }
      try (java.io.FileOutputStream out = new java.io.FileOutputStream(path)) {
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
      } catch (java.io.IOException e) {
        return "error: " + e.getMessage();
      }
    } finally {
      b.recycle();
    }
    // One line: a label with a line break would end the answer early.
    return "ok " + String.valueOf(app.getApplicationInfo().loadLabel(app.getPackageManager())).replaceAll("\\s+", " ").trim();
  }

  /** The home screen (the app's icon and name; tap to return) or a dark lock screen. */
  private ByteBuffer placeholder(String why) {
    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    Canvas c = new Canvas(b);
    c.drawColor(why.equals("lock") ? Color.BLACK : Color.rgb(28, 32, 38));
    float d = app.getResources().getDisplayMetrics().density;
    Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    text.setColor(Color.WHITE);
    text.setTextAlign(Paint.Align.CENTER);
    if (why.equals("home")) {
      int size = (int) (64 * d);
      try {
        Drawable icon = launcherIcon();
        icon.setBounds(w / 2 - size / 2, h / 3 - size / 2, w / 2 + size / 2, h / 3 + size / 2);
        icon.draw(c);
      } catch (RuntimeException e) {
        // No usable icon: the name is enough.
      }
      text.setTextSize(14 * d);
      c.drawText(String.valueOf(app.getApplicationInfo().loadLabel(app.getPackageManager())), w / 2f, h / 3f + size / 2f + 24 * d, text);
      text.setColor(Color.argb(150, 255, 255, 255));
      text.setTextSize(12 * d);
      c.drawText("Click to return to the app", w / 2f, h - 64 * d, text);
    } else {
      text.setTextSize(48 * d);
      c.drawText(String.format(Locale.ROOT, "%tR", System.currentTimeMillis()), w / 2f, h / 4f, text);
      text.setTextSize(12 * d);
      text.setColor(Color.argb(150, 255, 255, 255));
      c.drawText("Click to unlock", w / 2f, h - 64 * d, text);
    }
    ByteBuffer out = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
    b.copyPixelsToBuffer(out);
    out.rewind();
    b.recycle();
    return out;
  }

  private String system(String[] a) {
    try {
      return systemCommand(a);
    } catch (Exception e) {
      return "error: " + e;
    }
  }

  private String systemCommand(String[] a) throws Exception {
    String sub = a.length > 1 ? a[1] : "";
    switch (sub) {
      case "peer" -> {
        if (a.length < 3) return "usage: system peer APK";
        return SystemLink.addPeer(app, String.join(" ", java.util.Arrays.copyOfRange(a, 2, a.length)));
      }
      case "deliver" -> {
        // An intent another app started for one of this app's activities: it starts here as a new task would,
        // bringing the app forward, and a token marks it for the result.
        if (a.length != 4) return "usage: system deliver TOKEN INTENT";
        int token = Integer.parseInt(a[2]);
        Intent intent;
        String refused = null;
        try {
          intent = SystemLink.decode(a[3]);
          // The sender's intent may carry a token of its own (one it was started with): only the system's counts here.
          intent.removeExtra(SystemLink.TOKEN_EXTRA);  // (unparcels the extras: a class it lacks throws here)
          if (token != 0) intent.putExtra(SystemLink.TOKEN_EXTRA, token);
          android.content.ComponentName c = intent.getComponent();
          // This app's own manifest decides, not the sender's check: an app can print any line on its output.
          if (c == null || !app.getPackageName().equals(c.getPackageName())) refused = "not an intent for " + app.getPackageName();
          else if (!app.getPackageManager().getActivityInfo(c, 0).exported) refused = c.getClassName() + " is not exported";
        } catch (Exception e) {
          intent = null;
          refused = e.toString();
        }
        if (refused != null) {
          if (token != 0) SystemLink.result(token, Activity.RESULT_CANCELED, null);
          return "error: " + refused;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        RemoteProviders.received(intent);  // the URIs it grants this app (an app it cannot see otherwise)
        if (hiddenBy != null) show();
        ActivityController<? extends Activity> top = stack.peek();
        if (top != null) top.get().startActivity(intent);
        else app.startActivity(intent);
        return "ok";
      }
      case "bind" -> {
        // Another app binds one of this app's exported services (RemoteServices).
        if (a.length != 4) return "usage: system bind TOKEN INTENT";
        return RemoteServices.serve(app, Integer.parseInt(a[2]), SystemLink.decode(a[3]));
      }
      case "broadcast" -> {
        // Another app's broadcast, for this app's receivers it may reach (RemoteBroadcasts).
        if (a.length != 3) return "usage: system broadcast INTENT";
        return RemoteBroadcasts.receive(app, a[2]);
      }
      case "unbind" -> {
        if (a.length != 3) return "usage: system unbind TOKEN";
        return RemoteServices.unserve(Integer.parseInt(a[2]));
      }
      case "bound" -> {
        // This app's bind to another app's service: its binder, at that app's binder endpoint (port:key).
        if (a.length != 5) return "usage: system bound ID ENDPOINT HANDLE";
        return RemoteServices.bound(Integer.parseInt(a[2]), a[3], Integer.parseInt(a[4]));
      }
      case "unbound" -> {
        if (a.length != 3) return "usage: system unbound ID";
        return RemoteServices.ended(Integer.parseInt(a[2]));
      }
      case "result" -> {
        if (a.length != 5) return "usage: system result ID CODE DATA";
        Intent data;
        int code = Integer.parseInt(a[3]);
        try {
          data = SystemLink.decode(a[4]);
        } catch (RuntimeException e) {  // unreadable data: the requester still hears, cancelled, rather than waiting for good
          data = null;
          code = Activity.RESULT_CANCELED;
        }
        return results.fromElsewhere(Integer.parseInt(a[2]), code, data);
      }
      default -> {
        return "usage: system peer APK | deliver TOKEN INTENT | result ID CODE DATA | bind TOKEN INTENT | unbind TOKEN | bound ID ENDPOINT HANDLE | unbound ID | broadcast INTENT";
      }
    }
  }

  /**
   * The intent that opens `url` in the app, its component set (an alias stays the alias), or null when no activity's
   * filter takes the link. As a browser sends it first ({@link #browserLink}); a link no BROWSABLE filter takes is
   * then the plain VIEW intent of `am start -a VIEW -d URL`, for one a filter keeps from web pages (test automation's
   * and other apps' links: issue 1046). For that one the filter must have DEFAULT, without which a device starts no
   * implicit intent; the browser's is not held to it, so that a link opens as it did before.
   */
  static Intent link(Application app, String url) {
    Intent browser = browserLink(app, url);
    if (browser != null) return browser;
    Intent plain = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(app.getPackageName());
    // Asked with the category, not MATCH_DEFAULT_ONLY: Robolectric tests that flag on an activity's first matching
    // filter alone, and a later one of the same activity may have it.
    return resolved(app, plain, new Intent(plain).addCategory(Intent.CATEGORY_DEFAULT));
  }

  /** The intent of a link clicked in a browser (VIEW, BROWSABLE), or null when no activity of the app takes it. */
  private static Intent browserLink(Application app, String url) {
    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(app.getPackageName());
    return resolved(app, intent, intent);
  }

  /** `intent` for the activity that takes `query`, or null. */
  private static Intent resolved(Application app, Intent intent, Intent query) {
    ResolveInfo r = app.getPackageManager().resolveActivity(query, 0);
    if (r == null || r.activityInfo == null) return null;
    return intent.setComponent(new android.content.ComponentName(app.getPackageName(), r.activityInfo.name));
  }

  private String open(String url, Intent intent) {
    if (intent == null) return "no activity in " + app.getPackageName() + " handles " + url;
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    ActivityController<? extends Activity> top = stack.peek();
    if (hiddenBy != null) show();
    if (top != null) top.get().startActivity(intent);
    else app.startActivity(intent);
    return "opening in " + intent.getComponent().getClassName();
  }

  /**
   * A quarter turn changes the display's size, orientation and rotation: the qualifiers swap width and height, the
   * renderer and window resize, and activities get the configuration change (recreated unless they handle it).
   */
  private String rotate(int turn, Configuration before) {
    if (recording != null) run(new String[] {"record", "stop"});  // a movie keeps one frame size
    rotation = (rotation + turn) % 4;
    int nw = h;
    int nh = w;
    float d = app.getResources().getDisplayMetrics().density;
    RuntimeEnvironment.setQualifiers("+w" + Math.round(nw / d) + "dp-h" + Math.round(nh / d) + "dp-" + (nw > nh ? "land" : "port"));
    org.robolectric.shadows.ShadowDisplay display = org.robolectric.Shadows.shadowOf(
        app.getSystemService(android.view.WindowManager.class).getDefaultDisplay());
    display.setRotation(rotation);
    w = nw;
    h = nh;
    resizer.resize(nw, nh, false);
    Device.setCurrent(Device.current().withSize(Math.round(nw / d), Math.round(nh / d)));
    SkinShape.rotation = rotation;
    if (Skinning.current() != null) skinChanged();  // the frame turns with the display, and the cutout with it
    String r = configurationChanged(before);
    windowsResized();
    showTitle();
    Fold.changed();
    return r + " (" + (nw > nh ? "landscape" : "portrait") + ", rotation " + rotation * 90 + ")";
  }

  /** Activities that handle a size change themselves keep their window: give it the new size. */
  private void windowsResized() {
    for (ActivityController<? extends Activity> c : stack) {
      android.view.ViewRootImpl root = c.get().getWindow().getDecorView().getViewRootImpl();
      if (root == null) continue;
      Object shadow = org.robolectric.shadow.api.Shadow.extract(root);
      org.robolectric.util.ReflectionHelpers.callInstanceMethod(shadow, "callDispatchResized");
      c.get().getWindow().getDecorView().requestLayout();
    }
  }

  /** The user dragged the window's edge: the display follows, at most every 100 ms while dragging. */
  void windowResized(int pxW, int pxH, boolean done) {
    resizeW = pxW;
    resizeH = pxH;
    resizeDone |= done;
    applyWindowResize();
  }

  private void applyWindowResize() {
    if (resizeW == 0) return;
    long now = System.nanoTime();
    if (!resizeDone && now - resizedNanos < RESIZE_INTERVAL_NANOS) return;
    int pw = resizeW;
    int ph = resizeH;
    boolean done = resizeDone;
    resizeW = resizeH = 0;
    resizeDone = false;
    resizedNanos = now;
    Configuration before = new Configuration(app.getResources().getConfiguration());
    String r = reshape(Device.current(), pw, ph, false, before);
    if (done) System.err.println("[apksim] window resized: " + r);
  }

  /**
   * A new display: another device (kind, density, system bars), or the same one at another size. The qualifiers
   * are rewritten whole (Device.withQualifiers), the renderer and window take the new size, and activities get the
   * configuration change, as on a resizable emulator or a device in a freeform window.
   */
  private String reshape(Device to, int pxW, int pxH, boolean newDevice, Configuration before) {
    float d = to.density();
    int wDp = Math.max(160, Math.round(pxW / d));
    int hDp = Math.max(160, Math.round(pxH / d));
    Device was = Device.current();
    Device now = to.withSize(wDp, hDp);
    if (!newDevice && now.equals(was) && pxW == w && pxH == h) {
      // The window snaps back to the display's size in whole dp, and the frame is drawn again into the new surfaces.
      resizer.resize(w, h, false);
      for (android.view.View root : rootViews()) root.invalidate();
      return "unchanged";
    }
    if (recording != null) run(new String[] {"record", "stop"});  // a movie keeps one frame size
    float fontScale = app.getResources().getConfiguration().fontScale;
    RuntimeEnvironment.setQualifiers(now.withQualifiers(RuntimeEnvironment.getQualifiers()));
    if (fontScale != 1f) RuntimeEnvironment.setFontScale(fontScale);  // not a qualifier: a full string resets it
    if (newDevice) {
      rotation = 0;
      org.robolectric.Shadows.shadowOf(app.getSystemService(android.view.WindowManager.class).getDefaultDisplay()).setRotation(0);
    }
    Device.setCurrent(now);
    String skinOff = "";
    dev.apksim.skin.Skin skin = Skinning.current();
    if (skin != null && !Skinning.fits(skin, now, now.widthPx(), now.heightPx())) {
      // Another shape (Device Type, `size`, `device`): the skin no longer frames it.
      Skinning.off();
      skinOff = "; skin " + skin.name + " off: it does not frame " + now.widthPx() + "x" + now.heightPx() + " px";
    }
    // A folding device has a hinge-angle sensor: to or from one is another set of sensors and features too.
    if (!now.kind().equals(was.kind()) || Fold.spec(now) != Fold.spec(was)) SystemFeatures.deviceChanged(app, now);  // a TV has no touchscreen, has leanback...
    if (now.tv() != was.tv()) TouchMode.deviceChanged(now);
    applySystemUi(now);
    android.util.DisplayMetrics m = app.getResources().getDisplayMetrics();
    w = m.widthPixels;
    h = m.heightPixels;
    resizer.resize(w, h, newDevice || actualSizeNext);
    if (skin != null || Skinning.current() != null) skinChanged();
    String r = configurationChanged(before);
    windowsResized();
    showTitle();
    updateSystemBars();
    Fold.changed();
    return r + " (" + now.describe() + ", " + w + "x" + h + " px)" + skinOff;
  }

  /**
   * Status bar and gesture navigation for phones, foldables and tablets, none on desktop and TV, unless the launch
   * options or the `bars` command say otherwise (SystemBars).
   */
  static void applySystemUi(Device d) {
    SystemBars.apply(d);
  }

  /** Features > Network's Wi-Fi and Mobile Data check marks. */
  static void showRadios() {
    SimWindow.setMenuState(TAG_WIFI, Radios.wifi);
    SimWindow.setMenuState(TAG_CELLULAR, Radios.cellular);
  }

  /** The window's title: the APK and the device it runs on, with the display's size while it is being resized. */
  void showTitle() {
    Device d = Device.current();
    SimWindow.setTitle(System.getProperty("apksim.windowTitle", "apksim") + " - " + d.name()
        + " " + d.widthDp() + "\u00d7" + d.heightDp() + " dp");
    for (int i = 0; i < DEVICE_MENU.length; i++) SimWindow.setMenuState(TAG_DEVICE_FIRST + i, DEVICE_MENU[i].equals(d.name()));
    SimWindow.setMenuState(TAG_DEVICE_PIXEL_FOLD, d.name().equals("pixel-10-pro-fold"));
    if (Fold.spec(d) != null) SimWindow.foldWarm();  // the fold animation's shaders, once a process
    for (int t = TAG_DEVICE_NAMED_FIRST; t < MENU.length; t++) SimWindow.setMenuState(t, MENU[t].equals("device " + d.name()));
    SimWindow.setMenuState(TAG_STATUS_BAR, SystemBars.statusBar(d));
    SimWindow.setMenuState(TAG_NAV_BAR, SystemBars.navBar(d));
    SimWindow.setMenuState(TAG_SLOW_ANIMATIONS, ValueAnimator.getDurationScale() > 1f);  // --anim-scale 10
    showRadios();
    String skin = Skinning.name();
    SimWindow.setMenuState(SimWindow.TAG_SKIN_FIRST, skin == null);
    List<String> names = skinMenu;
    for (int i = 0; i < names.size(); i++) SimWindow.setMenuState(SimWindow.TAG_SKIN_FIRST + 1 + i, names.get(i).equals(skin));
  }

  /** Device > Skin: the stored skins, read again (a skin added while running shows after a `skin` command). */
  static synchronized void fillSkinMenu() {  // the launch's fill and a later one, in order: names and menu stay paired
    if (SimWindow.isHeadless()) return;
    List<String> names = Skinning.names();
    skinMenu = names;
    SimWindow.setSkinMenu(Skinning.titles(names));
  }

  /**
   * The skin, or the display under it, changed: the window draws the frame as it now falls (or none), and every
   * window gets its insets again with the skin's cutout and corners (SkinShape).
   */
  private void skinChanged() {
    SkinShape.rotation = rotation;
    SimWindow.setSkin(Skinning.layout(w, h, rotation));
    SkinShape.changed();
    if (Skinning.current() != null) fillSkinMenu();
    showTitle();
    updateSystemBars();
  }

  /**
   * The system killing the app in the background and the user returning: every activity saves its state, is destroyed
   * (ViewModels cleared) and is rebuilt from that state. The JVM lives on, so statics and the Application object
   * survive, which a real process death would reset; what this catches is state that is not saved and restored.
   */
  private String processDeath() {
    try {
      return Crashes.app((Crashes.AppCode<String>) this::rebuildFromSavedState);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private String rebuildFromSavedState() {
    results.cancelForOthers();  // the activities other apps are waiting on are replaced: their requests are cancelled
    java.util.List<ActivityController<? extends Activity>> old = new java.util.ArrayList<>(stack);
    java.util.Collections.reverse(old);  // bottom first
    java.util.List<android.os.Bundle> states = new java.util.ArrayList<>();
    for (ActivityController<? extends Activity> c : old) {
      android.os.Bundle b = new android.os.Bundle();
      c.saveInstanceState(b);
      states.add(b);
    }
    ActivityController<? extends Activity> top = stack.peek();
    if (top != null && hiddenBy == null) top.pause().stop();
    for (ActivityController<? extends Activity> c : old) Host.destroyActivity(c);
    stack.clear();
    // The system keeps the task through its process's death: the new activities are in it, with its id (AppTasks).
    AppTasks.rebuild(() -> {
      for (int i = 0; i < old.size(); i++) {
        Activity was = old.get(i).get();
        android.os.Bundle b = states.get(i);
        ActivityController<? extends Activity> c = org.robolectric.Robolectric.buildActivity(was.getClass(), was.getIntent());
        c.create(b).start().restoreInstanceState(b).postCreate(b);
        if (i == old.size() - 1 && hiddenBy == null) {
          c.resume().visible();
        } else {
          c.stop();
        }
        stack.push(c);
      }
    });
    Host.arrange(new java.util.ArrayList<>(stack), hiddenBy != null);  // those a see-through top shows, too
    return "ok, " + old.size() + " activit" + (old.size() == 1 ? "y" : "ies") + " rebuilt from saved state";
  }

  private static List<android.view.View> rootViews() {
    return Host.rootViews();
  }

  private static float step(float current, int direction) {
    int i = 0;
    while (i < FONT_STEPS.length - 1 && FONT_STEPS[i] < current - 0.01f) i++;
    if (direction > 0 && FONT_STEPS[i] <= current + 0.01f) i++;
    if (direction < 0) i--;
    return FONT_STEPS[Math.max(0, Math.min(FONT_STEPS.length - 1, i))];
  }

  private boolean isNight() {
    return (app.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
  }

  private static String nightQualifier(String mode) {
    return switch (mode) {
      case "dark", "night" -> "+night";
      case "light", "day", "notnight" -> "+notnight";
      default -> throw new IllegalArgumentException("appearance is dark or light, not " + mode);
    };
  }

  /** "fr-FR" or "fr": sets the resource qualifier and the JVM default the app's formatting uses. */
  private static void applyLocale(String tag) {
    Locale locale = Locale.forLanguageTag(tag);
    String q = locale.getLanguage() + (locale.getCountry().isEmpty() ? "" : "-r" + locale.getCountry());
    overlayQualifiers("+" + q);
    Locale.setDefault(locale);
  }

  /**
   * RuntimeEnvironment.setQualifiers("+night") (or a locale), keeping the display as it is. Robolectric first rebuilds
   * the default display from the overlay alone (ShadowDisplayManager.changeDisplay), which turned a landscape display
   * portrait: on a tablet, dark mode left the configuration at 2560x1600 and gave new windows 1600x2560. So the
   * display is set again from the full qualifiers the overlay produced.
   */
  private static void overlayQualifiers(String q) {
    int rotation = app().getSystemService(android.view.WindowManager.class).getDefaultDisplay().getRotation();
    RuntimeEnvironment.setQualifiers(q);
    org.robolectric.shadows.ShadowDisplayManager.changeDisplay(android.view.Display.DEFAULT_DISPLAY, RuntimeEnvironment.getQualifiers());
    org.robolectric.Shadows.shadowOf(app().getSystemService(android.view.WindowManager.class).getDefaultDisplay()).setRotation(rotation);
  }

  private static Application app() {
    return RuntimeEnvironment.getApplication();
  }

  /**
   * One activity relaunched as a configuration change relaunches it (Activity.recreate(), Host.recreate): saved state
   * and non-configuration instances kept, the window attached and the stack arranged again. Main thread.
   */
  boolean recreate(ActivityController<?> c) {
    if (!stack.contains(c)) return false;
    Activity a = c.get();
    c.configurationChange(new Configuration(a.getResources().getConfiguration()),
        a.getResources().getDisplayMetrics(), 0x80000000);
    Host.arrange(new java.util.ArrayList<>(stack), hiddenBy != null);
    return true;
  }

  /**
   * Every activity of the stack gets the change, then the stack is arranged again (Host.arrange): Robolectric
   * recreates an activity into the resumed state whatever it was, and leaves the new window detached.
   */
  private int changeConfiguration(Configuration config, int changed) {
    int[] n = {0};
    Crashes.app(() -> {
      for (ActivityController<? extends Activity> c : stack) {
        c.configurationChange(config, app.getResources().getDisplayMetrics(), changed);
        n[0]++;
      }
      Host.arrange(new java.util.ArrayList<>(stack), hiddenBy != null);
    });
    return n[0];
  }

  /**
   * Delivers the new configuration to every activity: recreated, or onConfigurationChanged if it handles it.
   * setQualifiers has already updated the shared resources, so Robolectric would see no difference: say what changed.
   */
  private String configurationChanged(Configuration before) {
    Configuration config = new Configuration(app.getResources().getConfiguration());
    int changed = before.diff(config);
    if (changed == 0) return "unchanged";
    int n = changeConfiguration(config, changed);
    return "ok, " + n + " activit" + (n == 1 ? "y" : "ies") + " updated";
  }
}
