package dev.apksim;

import android.app.Application;
import android.provider.Settings;

/**
 * What a device has before an app's process starts, set up just before Application.onCreate
 * (ShadowSimInstrumentation.callApplicationOnCreate) in test runs and running instances alike, warm or cold: an app
 * reads it from its first line of startup. Running instances got none of it before onCreate (the host's networks only
 * after it, from Host.run), and one app's onCreate died on a normal permission's check (BLUETOOTH).
 */
final class InstallState {
  private InstallState() {}

  static void beforeApplicationOnCreate(Application app) {
    SimKeyStore.install();
    // --setting, at each test's setup (Robolectric resets the settings between tests); a running instance applied them
    // with its slot's settings already (SlotDevice.take, just before this). Before the ANDROID_ID, so a seeded one wins
    // in both, as one the slot kept does.
    if (TestActivities.testRun()) SlotDevice.applySeeds(app, false);
    seedAndroidId(app);
    // The install time apps show (PackageInfo.firstInstallTime/lastUpdateTime): the launch (the app's clock, so --clock moves it), as apksim installs at launch.
    try {
      dev.apksim.health.ShadowSimPackageManager.stampInstallTime(app, SimClock.currentTimeMillis());
      dev.apksim.health.ShadowSimPackageManager.shareStorage(app);
    } catch (Exception | Error e) {
      System.err.println("[apksim] install time: " + e);
    }
    grantInstallPermissions(app);
    nameRunningProcess(app);
    launchPeers(app);
    if (TestActivities.testRun() || dev.apksim.net.Net.offline() || Radios.custom()) hostNetworks(app);
    else HostNetworks.arm(app);
    standInBrowser(app);  // before the providers: AndroidX Startup initializers may look for a browser
    standInPicker(app);
    standInWebView(app);  // and for the WebView's version (crash reporters, device info)
    MediaStoreProvider.install(app);  // a system provider: there before the app's own start
    installProviders(app);
  }

  /**
   * ActivityManager.getRunningAppProcesses() names the app's process; Robolectric's entry has the package's name, which
   * is right but for an application with an {@code android:process} of its own. Only for one: asking makes the service.
   */
  private static void nameRunningProcess(Application app) {
    String process = app.getApplicationInfo().processName;
    if (process == null || process.equals(app.getPackageName())) return;
    java.util.List<android.app.ActivityManager.RunningAppProcessInfo> running =
        app.getSystemService(android.app.ActivityManager.class).getRunningAppProcesses();
    if (running == null) return;
    for (android.app.ActivityManager.RunningAppProcessInfo p : running) {
      if (p.pid == android.os.Process.myPid()) p.processName = process;
    }
  }

  /**
   * {@code --peer OTHER.apk} (repeatable, -Dapksim.peer.N): the other apps of the device this one is on, in its
   * PackageManager as its {@code <queries>} allow before its first line runs, as installed apps are on a device. The
   * system's `system peer` says the same once the instance takes commands, which is after Application.onCreate and
   * the first activity's: an app that looked for a companion app or bound its service at startup found nothing
   * (getPackageInfo threw NameNotFoundException, bindService answered false). A running instance's only: a test run
   * has no system beside it. One that cannot be read is said and left out.
   */
  private static void launchPeers(Application app) {
    if (TestActivities.testRun()) return;
    for (int i = 0; ; i++) {
      String apk = System.getProperty("apksim.peer." + i);
      if (apk == null) return;
      try {
        SystemLink.addPeer(app, apk);
      } catch (Exception | Error e) {
        System.err.println("[apksim] --peer " + apk + ": " + e);
      }
    }
  }

  /**
   * A standby's warm-up (StandbyWarmup, an app with no APK): the same steps on its application, so a launch finds their
   * classes loaded and the framework's permission levels read (~15 ms of a warm launch). Robolectric resets what they
   * set before the launch.
   */
  static void warm(Application app) {
    seedAndroidId(app);
    android.content.pm.PackageManager pm = app.getPackageManager();
    try {
      pm.getPackageInfo(app.getPackageName(), android.content.pm.PackageManager.GET_PERMISSIONS);
      pm.getPackageInfo(app.getPackageName(), android.content.pm.PackageManager.GET_PROVIDERS);
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      // nothing to warm
    }
    for (String p : new String[] {"android.permission.INTERNET", "android.permission.CAMERA", "dev.apksim.warm.PERMISSION"}) {
      eligible(pm, app.getPackageName(), p, false);
    }
    // Replaces org.robolectric.Shadows.shadowOf(app) so waiting standbys do not eagerly initialize Shadows.<clinit>.
    ((org.robolectric.shadows.ShadowApplication) org.robolectric.shadow.api.Shadow.extract(app))
        .grantPermissions("android.permission.INTERNET");
    MediaStoreProvider.install(app);  // attaching a provider starts AppOpsManager (~9 ms); reset before the launch
    standInWebView(app);  // loads ShadowWebView and the addPackage path before the hand-off; reset before the launch
  }

  /** The stand-in browser's package: what resolves a web link, as a device with Chrome does. */
  static final String BROWSER = "com.android.chrome";

  /**
   * A browser, as an emulator image has one: a package whose activity answers the VIEW probes browser-detecting code sends (a
   * web link, with or without BROWSABLE), so `queryIntentActivities` and `resolveActivity` find it. OAuth SDKs (Auth0's
   * WebAuthProvider, AppAuth) ask for one before they start and stop with "no compatible browser" otherwise (issue
   * 236). A launch for it leaves the app, so Host hands it to the Mac's browser (DeviceControls.openOnHost). It has no
   * CustomTabsService, so those SDKs fall back to a plain VIEW launch. Not for an app that is itself a browser
   * (its own filters resolve first).
   */
  private static void standInBrowser(Application app) {
    try {
      android.content.pm.PackageManager pm = app.getPackageManager();
      try {
        pm.getPackageInfo(BROWSER, 0);
        return;
      } catch (android.content.pm.PackageManager.NameNotFoundException e) {
        // not there yet
      }
      android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
      pi.packageName = BROWSER;
      pi.versionName = "130.0.0.0";
      pi.signatures = new android.content.pm.Signature[0];  // AppAuth iterates them (GET_SIGNATURES)
      pi.applicationInfo = new android.content.pm.ApplicationInfo();
      pi.applicationInfo.packageName = BROWSER;
      pi.applicationInfo.name = "Chrome";
      pi.applicationInfo.enabled = true;
      pi.applicationInfo.flags = android.content.pm.ApplicationInfo.FLAG_SYSTEM;
      android.content.pm.ActivityInfo ai = new android.content.pm.ActivityInfo();
      ai.packageName = BROWSER;
      ai.name = "com.google.android.apps.chrome.Main";
      ai.exported = true;
      ai.enabled = true;
      ai.applicationInfo = pi.applicationInfo;
      pi.activities = new android.content.pm.ActivityInfo[] {ai};
      org.robolectric.shadows.ShadowPackageManager spm = org.robolectric.Shadows.shadowOf(pm);
      spm.addPackage(pi);
      android.content.ComponentName cn = new android.content.ComponentName(BROWSER, ai.name);
      android.content.IntentFilter f = new android.content.IntentFilter(android.content.Intent.ACTION_VIEW);
      f.addCategory(android.content.Intent.CATEGORY_DEFAULT);
      f.addCategory(android.content.Intent.CATEGORY_BROWSABLE);
      f.addDataScheme("http");
      f.addDataScheme("https");
      spm.addActivityIfNotPresent(cn);
      // Robolectric cannot attach intent filters to an activity added this way, so the probes browser-detecting code
      // sends are answered by intent: AppAuth's BrowserSelector (VIEW + BROWSABLE on `http:` and example.com), Auth0's
      // (the same without the category), https for either.
      android.net.Uri[] urls = {android.net.Uri.parse("http://www.example.com"), android.net.Uri.parse("https://www.example.com"),
          android.net.Uri.parse("http://example.com"), android.net.Uri.parse("https://example.com"),
          android.net.Uri.fromParts("http", "", null), android.net.Uri.fromParts("https", "", null)};  // AppAuth's "http:"
      for (android.net.Uri url : urls) {
        for (boolean browsable : new boolean[] {false, true}) {
          android.content.Intent probe = new android.content.Intent(android.content.Intent.ACTION_VIEW, url);
          if (browsable) probe.addCategory(android.content.Intent.CATEGORY_BROWSABLE);
          android.content.pm.ResolveInfo ri = new android.content.pm.ResolveInfo();
          ri.activityInfo = ai;
          ri.priority = 0;
          ri.isDefault = true;
          ri.filter = f;  // AppAuth asks for GET_RESOLVED_FILTER and skips a result without one
          ri.match = 0x108000;
          spm.addResolveInfoForIntentNoDefaults(probe, ri);
        }
      }
    } catch (Exception | Error e) {
      System.err.println("[apksim] stand-in browser: " + e);
    }
  }

  /** The system's documents app: the stand-in's package, as Google's images name it. */
  private static final String DOCUMENTS = "com.google.android.documentsui";

  /**
   * The system's documents app: what resolves a request for a file, and here for a photo too (a device's gallery). Apps
   * and libraries ask before they start one (Flutter's file_picker: "Can't find a valid activity to handle the
   * request", and nothing is picked). A start for a result is answered as before, by ActivityResults (the Mac's file
   * panel, `pick`). It says nothing of what ActivityResults cannot answer: ACTION_CREATE_DOCUMENT and
   * ACTION_OPEN_DOCUMENT_TREE.
   *
   * <p>It stands behind every other activity (priority -1), as the app's own picker or another app's is what opens for a
   * request it has a filter for; Host asks for the apps this one cannot see first ({@link #isPicker}). On a device
   * the documents app comes first (priority 100) and offers those as places to pick from, which the Mac's panel cannot.
   */
  private static void standInPicker(Application app) {
    try {
      android.content.pm.PackageManager pm = app.getPackageManager();
      try {
        pm.getPackageInfo(DOCUMENTS, 0);
        return;
      } catch (android.content.pm.PackageManager.NameNotFoundException e) {
        // not there yet
      }
      android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
      pi.packageName = DOCUMENTS;
      pi.versionName = "17";
      pi.signatures = new android.content.pm.Signature[0];
      pi.applicationInfo = new android.content.pm.ApplicationInfo();
      pi.applicationInfo.packageName = DOCUMENTS;
      pi.applicationInfo.nonLocalizedLabel = "Files";
      pi.applicationInfo.enabled = true;
      pi.applicationInfo.flags = android.content.pm.ApplicationInfo.FLAG_SYSTEM | android.content.pm.ApplicationInfo.FLAG_INSTALLED;
      org.robolectric.shadows.ShadowPackageManager spm = org.robolectric.Shadows.shadowOf(pm);
      spm.addPackage(pi);
      android.content.ComponentName cn = new android.content.ComponentName(DOCUMENTS, "com.android.documentsui.picker.PickActivity");
      spm.addActivityIfNotPresent(cn).exported = true;  // (an activity the package came with could take no filters)
      android.content.IntentFilter files = new android.content.IntentFilter(android.content.Intent.ACTION_OPEN_DOCUMENT);
      files.addAction(android.content.Intent.ACTION_GET_CONTENT);
      files.addCategory(android.content.Intent.CATEGORY_DEFAULT);
      files.addCategory(android.content.Intent.CATEGORY_OPENABLE);
      files.addDataType("*/*");
      files.setPriority(-1);
      spm.addIntentFilterForActivity(cn, files);
      android.content.IntentFilter media = new android.content.IntentFilter(android.content.Intent.ACTION_PICK);
      media.addAction(android.provider.MediaStore.ACTION_PICK_IMAGES);
      media.addCategory(android.content.Intent.CATEGORY_DEFAULT);
      media.addDataType("image/*");
      media.addDataType("video/*");
      media.addDataType(android.provider.MediaStore.Images.Media.CONTENT_TYPE);
      media.addDataType(android.provider.MediaStore.Video.Media.CONTENT_TYPE);
      media.setPriority(-1);
      spm.addIntentFilterForActivity(cn, media);
      // A pick from the images with no type: a device asks the provider for it, Robolectric's PackageManager does not.
      android.content.IntentFilter collection = new android.content.IntentFilter(android.content.Intent.ACTION_PICK);
      collection.addCategory(android.content.Intent.CATEGORY_DEFAULT);
      collection.addDataScheme("content");
      collection.addDataAuthority(android.provider.MediaStore.AUTHORITY, null);
      collection.addDataPath("/.*/images/media", android.os.PatternMatcher.PATTERN_SIMPLE_GLOB);
      collection.addDataPath("/.*/video/media", android.os.PatternMatcher.PATTERN_SIMPLE_GLOB);
      collection.setPriority(-1);
      spm.addIntentFilterForActivity(cn, collection);
      android.content.IntentFilter photos = new android.content.IntentFilter(android.provider.MediaStore.ACTION_PICK_IMAGES);
      photos.addCategory(android.content.Intent.CATEGORY_DEFAULT);
      photos.setPriority(-1);
      spm.addIntentFilterForActivity(cn, photos);
    } catch (Exception | Error e) {
      System.err.println("[apksim] stand-in documents app: " + e);
    }
  }

  /** Whether an activity is the stand-in documents app's: nothing that opens, only a yes to who asks. */
  static boolean isPicker(android.content.ComponentName c) {
    return DOCUMENTS.equals(c.getPackageName());
  }

  /** The stand-in WebView provider's package. */
  static final String WEBVIEW = "com.google.android.webview";

  /**
   * The WebView provider's package, as a Google APIs emulator image has one (com.google.android.webview; the AOSP-only
   * images have com.android.webview instead). The comparison AVDs are Google APIs images and the stand-in browser is
   * Chrome, so the provider is Google's. Apps read its version at startup for diagnostics and crash reports, from
   * WebView.getCurrentWebViewPackage() (Robolectric's ShadowWebView answers null until told) and then from
   * getPackageInfo; both had nothing, and an app whose startup did not catch the NameNotFoundException stopped there
   * (issue 874). The update service advertises this package. Page loads still use Robolectric's WebView.
   */
  private static void standInWebView(Application app) {
    try {
      android.content.pm.PackageManager pm = app.getPackageManager();
      android.content.pm.PackageInfo pi;
      try {
        pi = pm.getPackageInfo(WEBVIEW, 0);
      } catch (android.content.pm.PackageManager.NameNotFoundException e) {
        pi = new android.content.pm.PackageInfo();
        pi.packageName = WEBVIEW;
        pi.versionName = "130.0.6723.102";
        pi.setLongVersionCode(672310233L);
        pi.applicationInfo = new android.content.pm.ApplicationInfo();
        pi.applicationInfo.packageName = WEBVIEW;
        pi.applicationInfo.name = "Android System WebView";
        pi.applicationInfo.enabled = true;
        pi.applicationInfo.metaData = new android.os.Bundle();
        pi.applicationInfo.metaData.putString("com.android.webview.WebViewLibrary", "libwebviewchromium.so");
        pi.applicationInfo.flags = android.content.pm.ApplicationInfo.FLAG_SYSTEM
            | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
        org.robolectric.Shadows.shadowOf(pm).addPackage(pi);
        pi = pm.getPackageInfo(WEBVIEW, 0);
      }
      org.robolectric.shadows.ShadowWebView.setCurrentWebViewPackage(pi);
      org.robolectric.shadows.ShadowServiceManager.addBinderService("webviewupdate",
          android.webkit.IWebViewUpdateService.class, new WebViewUpdateService(pi));
    } catch (Exception | Error e) {
      System.err.println("[apksim] stand-in WebView: " + e);
    }
  }

  /**
   * The host's network, as a device's connected one: HostNetworks shows its interfaces as Android networks with
   * INTERNET and VALIDATED. Robolectric's default network has neither, so an app
   * that checks NET_CAPABILITY_VALIDATED before a request decided it was offline and refused its own requests
   * (NoNetworkConnectionException from its OkHttp interceptor) while the host's network worked.
   */
  private static void hostNetworks(Application app) {
    try {
      HostNetworks.install(app);
      // With --network-profile offline the test environment took the networks away before this; keep them away (and
      // keep these as the ones `network online` brings back), as Host does.
      NetConnectivity.networksReplaced();
    } catch (Exception e) {
      System.err.println("[apksim] host networks: " + e);
    }
  }

  /**
   * What installing the APK grants: every requested permission of protection level normal (INTERNET, VIBRATE,
   * BLUETOOTH...), and with --permissions grant the runtime ones too, as `adb install -g` does. Robolectric grants
   * none, so a framework check of a normal permission (BluetoothAdapter.getProfileProxy's, in one app's startup) threw
   * in every test. Runtime permissions still wait for a grant, as on a device. Signature, privileged and internal
   * permissions (WRITE_SECURE_SETTINGS) stay denied, as for an ordinary APK on a device, except a signature
   * permission the app defines itself, which its own signature satisfies. A permission the package manager does not
   * know: a framework one (android.permission.*) is denied unless it is a known runtime one; one another app defines
   * (Play services' c2dm RECEIVE, Play's install referrer) is granted as install-time, since other apps are not
   * modelled here and those are normal on a device. Robolectric's package manager has no PermissionInfo for the
   * framework's permissions, so their levels come from the framework's own manifest (frameworkProtection).
   */
  private static void grantInstallPermissions(Application app) {
    var permissions = granted(app, "grant".equals(System.getProperty("apksim.permissions")));
    // The Maestro device survives its worker. Apply pm grant/revoke to requested runtime
    // permissions before Application.onCreate, keeping normal and signature permissions intact.
    String changes = System.getProperty("apksim.maestroPermissions", "");
    if (!changes.isEmpty()) {
      var runtime = granted(app, true);
      runtime.removeAll(granted(app, false));
      for (String change : changes.split(",")) {
        if (change.equals("+*")) permissions.addAll(runtime);  // an update's `adb install -g` (Updates)
        if (change.length() < 2 || !runtime.contains(change.substring(1))) continue;
        if (change.startsWith("+")) permissions.add(change.substring(1));
        else if (change.startsWith("-")) permissions.remove(change.substring(1));
      }
    }
    org.robolectric.Shadows.shadowOf(app).grantPermissions(permissions.toArray(new String[0]));
    // Robolectric resets the telephony flags to granted between tests. Re-apply once a shadow has loaded; a no-op
    // before that, so an app that never touches telephony does not initialize those classes.
    PermissionGuards.syncTelephony();
  }

  /** The permissions the app asks for that an install grants: the normal ones, and with [runtime] (`adb install -g`) the runtime ones. */
  static java.util.List<String> granted(Application app, boolean runtime) {
    java.util.List<String> grant = new java.util.ArrayList<>();
    for (String p : requested(app)) {
      if (eligible(app.getPackageManager(), app.getPackageName(), p, runtime)) grant.add(p);
    }
    return grant;
  }

  private static java.util.List<String> requested(android.content.Context context) {
    try {
      String[] r = context.getPackageManager().getPackageInfo(context.getPackageName(), android.content.pm.PackageManager.GET_PERMISSIONS)
          .requestedPermissions;
      return r == null ? java.util.List.of() : java.util.List.of(r);
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return java.util.List.of();
    }
  }

  /** What a permission request gets with no dialog shown (ShadowSimActivity.requestPermissions), or null when one would be. */
  static int[] answerWithoutDialog(android.app.Activity a, String[] permissions) {
    java.util.List<String> requested = requested(a);
    boolean deny = "deny".equals(System.getProperty("apksim.permissions"));
    int[] results = new int[permissions.length];
    for (int i = 0; i < permissions.length; i++) {
      String p = permissions[i];
      if (p != null && a.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
        results[i] = android.content.pm.PackageManager.PERMISSION_GRANTED;
      } else if (p == null || deny || !requested.contains(p)) {
        results[i] = android.content.pm.PackageManager.PERMISSION_DENIED;
      } else {
        return null;
      }
    }
    return results;
  }

  /** Whether installing grants [permission] (with [runtime]: --permissions grant, runtime ones as well). */
  private static boolean eligible(android.content.pm.PackageManager pm, String pkg, String permission, boolean runtime) {
    android.content.pm.PermissionInfo info;
    try {
      info = pm.getPermissionInfo(permission, 0);
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      Integer level = frameworkProtection().get(permission);
      if (level != null) return grantedAt(level & android.content.pm.PermissionInfo.PROTECTION_MASK_BASE, runtime, false);
      if (RUNTIME_PERMISSIONS.contains(permission)) return runtime;
      // Health Connect's (READ_STEPS, WRITE_HEART_RATE...): runtime permissions its controller app defines on a device.
      if (permission.startsWith("android.permission.health.")) return runtime;
      return !permission.startsWith("android.permission.");
    }
    return grantedAt(info.getProtection(), runtime, pkg.equals(info.packageName));
  }

  /** Granted at install at base protection level [protection]: normal always, dangerous with [runtime], signature if [own]. */
  private static boolean grantedAt(int protection, boolean runtime, boolean own) {
    if (protection == android.content.pm.PermissionInfo.PROTECTION_NORMAL) return true;
    if (protection == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS) return runtime;
    if (protection == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE) return own;
    return false;  // signatureOrSystem, internal, or a level this does not know
  }

  private static java.util.Map<String, Integer> frameworkProtection;

  /** Drops the cached framework permission table (~1,000 entries) on idle trim; re-parsed lazily if needed. */
  static synchronized void trimIdle() {
    if (!TestActivities.testRun()) frameworkProtection = null;
  }

  /**
   * The framework's permissions and their android:protectionLevel, from the framework's own AndroidManifest.xml (in
   * the jar that holds android.view.View), read once per process (~1,000 permissions).
   */
  static synchronized java.util.Map<String, Integer> frameworkProtection() {
    if (frameworkProtection != null) return frameworkProtection;
    java.util.Map<String, Integer> out = new java.util.HashMap<>();
    try {
      java.net.URL jar = android.view.View.class.getProtectionDomain().getCodeSource().getLocation();
      byte[] raw;
      try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(new java.io.File(jar.toURI()));
           java.io.InputStream in = zip.getInputStream(zip.getEntry("AndroidManifest.xml"))) {
        raw = in.readAllBytes();
      }
      Axml.parse(raw, Integer.MAX_VALUE, false, (tag, attrs) -> {
        if (!"permission".equals(tag)) return;
        String n = attrs.get("android:name");
        if (n == null) return;
        String l = attrs.get("android:protectionLevel");
        int v = 0;
        if (l != null && !l.isEmpty()) {
          try {
            v = l.startsWith("0x") ? (int) Long.parseLong(l.substring(2), 16) : Integer.parseInt(l);
          } catch (NumberFormatException ignored) {
            v = 0;
          }
        }
        out.put(n, v);
      });
    } catch (Exception e) {
      System.err.println("[apksim] framework permissions: " + e);
    }
    frameworkProtection = out;
    return out;
  }

  /** API 36's runtime permissions, for when the package manager has no PermissionInfo for one. */
  private static final java.util.Set<String> RUNTIME_PERMISSIONS = java.util.Set.of(
      "android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR", "android.permission.CAMERA",
      "android.permission.READ_CONTACTS", "android.permission.WRITE_CONTACTS", "android.permission.GET_ACCOUNTS",
      "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION",
      "android.permission.ACCESS_BACKGROUND_LOCATION", "android.permission.RECORD_AUDIO",
      "android.permission.READ_PHONE_STATE", "android.permission.READ_PHONE_NUMBERS", "android.permission.CALL_PHONE",
      "android.permission.ANSWER_PHONE_CALLS", "android.permission.READ_CALL_LOG", "android.permission.WRITE_CALL_LOG",
      "android.permission.ADD_VOICEMAIL", "android.permission.USE_SIP", "android.permission.BODY_SENSORS",
      "android.permission.BODY_SENSORS_BACKGROUND", "android.permission.ACTIVITY_RECOGNITION",
      "android.permission.SEND_SMS", "android.permission.RECEIVE_SMS", "android.permission.READ_SMS",
      "android.permission.RECEIVE_WAP_PUSH", "android.permission.RECEIVE_MMS",
      "android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE",
      "android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO",
      "android.permission.READ_MEDIA_VISUAL_USER_SELECTED", "android.permission.ACCESS_MEDIA_LOCATION",
      "android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT", "android.permission.BLUETOOTH_ADVERTISE",
      "android.permission.UWB_RANGING", "android.permission.NEARBY_WIFI_DEVICES", "android.permission.POST_NOTIFICATIONS");

  /**
   * A device always has Settings.Secure.ANDROID_ID (16 hex digits, one per app signing key since API 26); Robolectric
   * leaves it null. An app that reads it as its device id, into a non-null Kotlin String, threw in every test. In test
   * runs a fixed value, as one device would have; a test that sets its own keeps it. A running instance's comes from
   * its data slot, as its serial does (DeviceIdentity): the same each launch of a slot, another for another slot, so
   * two instances side by side are two devices to a backend.
   */
  private static void seedAndroidId(Application app) {
    android.content.ContentResolver cr = app.getContentResolver();
    if (Settings.Secure.getString(cr, Settings.Secure.ANDROID_ID) == null) {
      Settings.Secure.putString(cr, Settings.Secure.ANDROID_ID, TestActivities.testRun() ? "a75e5101d0c0ffee" : slotAndroidId());
    }
  }

  private static String slotAndroidId() {
    String slot = Storage.heldSlot();
    try {
      byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(
          ("apksim-android-id:" + (slot == null ? "default" : slot)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(h, 0, 8);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * A provider made by the app's AppComponentFactory, as ActivityThread.installProvider makes it (the framework's own
   * factory calls the no-argument constructor): a factory that injects one has no such constructor to call. What the
   * constructor throws comes wrapped, so that installProviders can tell it from an onCreate that refuses a second install.
   */
  private static android.content.ContentProvider newProvider(Application app, String name) throws ReflectiveOperationException {
    android.app.LoadedApk apk = ((android.app.ActivityThread) org.robolectric.RuntimeEnvironment.getActivityThread())
        .getPackageInfo(app.getApplicationInfo(), null, android.content.Context.CONTEXT_INCLUDE_CODE);
    try {
      return apk.getAppFactory().instantiateProvider(app.getClassLoader(), name);
    } catch (ReflectiveOperationException | LinkageError e) {
      throw e;
    } catch (Throwable e) {  // Class.newInstance does not wrap it, as Constructor.newInstance does
      throw new java.lang.reflect.InvocationTargetException(e);
    }
  }

  /** Provider classes whose onCreate succeeded in this process, and how many installs it has made. */
  private static final java.util.Set<String> cameUp = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private static final java.util.Set<String> refusalsLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private static final java.util.concurrent.atomic.AtomicInteger installs = new java.util.concurrent.atomic.AtomicInteger();

  /**
   * The app's content providers, as ActivityThread installs them before Application.onCreate: each one in the app's
   * process, highest initOrder first, created, attached (its onCreate runs) and registered for its authorities.
   * Robolectric creates a provider only when it is first used, so a provider's startup work never ran: AndroidX
   * Startup's InitializationProvider runs the app's initializers (lifecycle, emoji, an HTTP client's that hands it the
   * application Context), and without it the HTTP client could not read the public suffix list from the app's assets
   * and canceled its requests. A provider that cannot be made or whose onCreate throws fails the test's setup, as it
   * crashes the app's start on a device; `-Dapksim.providerFailures=log` only logs it and goes on (the earlier
   * behaviour, for a suite that must run past a provider apksim cannot start). A running instance logs by default
   * (`-Dapksim.providerFailures=fail` to stop there): before, its providers were made only when first used, and an
   * app that ran then keeps running, its failing provider left to Robolectric's on-first-use creation.
   * A test process creates the app's providers again for every test, which a device's process never does: a provider
   * that came up earlier in this process and refuses a second onCreate (LeakCanary's installer checks a static) is
   * logged (once per class) and the run goes on, for a RuntimeException of onCreate only (not its constructor's); a provider's first failure in the process
   * fails, as does any with an explicit `-Dapksim.providerFailures=fail` (issue 353). That provider is not registered
   * for its authorities in such a test.
   */
  private static void installProviders(Application app) {
    installs.incrementAndGet();
    android.content.pm.ProviderInfo[] providers;
    try {
      providers = app.getPackageManager()
          .getPackageInfo(app.getPackageName(), android.content.pm.PackageManager.GET_PROVIDERS).providers;
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return;
    }
    if (providers == null) return;
    String named = app.getApplicationInfo().processName;
    String process = named != null ? named : app.getPackageName();
    java.util.List<android.content.pm.ProviderInfo> ordered = new java.util.ArrayList<>(java.util.Arrays.asList(providers));
    ordered.sort((a, b) -> Integer.compare(b.initOrder, a.initOrder));
    for (android.content.pm.ProviderInfo info : ordered) {
      if (info.authority == null) continue;
      if (info.processName != null && !info.processName.equals(process)) {
        // Reserve each authority with null so Robolectric's ShadowContentResolver.getProvider does not lazily
        // instantiate and run this other-process provider in the app's main process on first use (issue 799).
        for (String authority : info.authority.split(";")) {
          org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, null);
        }
        continue;
      }
      try {
        android.content.ContentProvider provider = newProvider(app, info.name);
        provider.attachInfo(app, info);
        for (String authority : info.authority.split(";")) {
          org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider);
        }
        cameUp.add(info.name);
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        String failures = System.getProperty("apksim.providerFailures", TestActivities.testRun() ? "fail" : "log");
        // Only what a guard against a second install throws: a RuntimeException from the provider's own code, not a
        // class that no longer loads; and not when the run asked for failures by name.
        boolean again = installs.get() > 1 && cameUp.contains(info.name) && e instanceof RuntimeException
            && !"fail".equals(System.getProperty("apksim.providerFailures"));
        if (again) {
          if (refusalsLogged.add(info.name)) {
            System.err.println("[apksim] content provider " + info.name + " came up in an earlier install of this process and"
                + " refused install " + installs.get() + " (a device creates providers once); going on, here and in later"
                + " installs (-Dapksim.providerFailures=fail to fail): " + e);
          }
          continue;
        }
        Throwable cause = e instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : e;
        if ("log".equals(failures)) {
          System.err.println("[apksim] content provider " + info.name + ": " + cause);
        } else {
          throw new IllegalStateException("content provider " + info.name + " failed at the app's start (install " + installs.get()
              + " in this process), as it would crash it on a device (-Dapksim.providerFailures=log to go on)", cause);
        }
      }
    }
  }
}
