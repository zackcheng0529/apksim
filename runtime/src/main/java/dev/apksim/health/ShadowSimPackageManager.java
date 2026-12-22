package dev.apksim.health;

import android.app.ApplicationPackageManager;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.content.pm.SigningInfo;
import android.os.Process;
import dev.apksim.serve.ApkSigners;
import java.nio.file.Path;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowApplicationPackageManager;

/**
 * The app's own PackageInfo says which of its permissions are granted (REQUESTED_PERMISSION_GRANTED), as the
 * granted set the app's checkSelfPermission reads. Robolectric keeps the two apart: grants (ShadowApplication's, which
 * the permission prompt, {@code permission grant}, {@code pm grant} and {@code --permissions grant} change) never
 * reached the PackageInfo flags, and AndroidX's HealthConnectClient reads exactly those for
 * {@code getGrantedPermissions()} on API 34+, so an app that had been granted everything still saw nothing granted.
 * {@code PackageManager.checkPermission} of the app's own package answers from that set too (Robolectric: granted,
 * whatever the manifest asks for). It also stamps the app's install
 * times ({@link #stampInstallTime}) and populates the app's own signing certificates lazily from its APK for
 * {@code GET_SIGNATURES}, {@code GET_SIGNING_CERTIFICATES} and {@code hasSigningCertificate} (issue 800).
 * The manifest's {@code <property>} elements are {@link dev.apksim.ManifestProperties}'s.
 */
@Implements(value = ApplicationPackageManager.class, isInAndroidSdk = false)
public class ShadowSimPackageManager extends ShadowApplicationPackageManager {
  private record CachedSigners(String apkPath, SigningDetails details) {}
  private static volatile CachedSigners cachedSigners;

  @Implementation
  @Override
  protected android.content.pm.InstrumentationInfo getInstrumentationInfo(android.content.ComponentName name, int flags)
      throws PackageManager.NameNotFoundException {
    var info = dev.apksim.Packages.instrumentationInfo(name);
    return info != null ? info : super.getInstrumentationInfo(name, flags);
  }

  @Implementation
  @Override
  protected PackageInfo getPackageInfo(String packageName, int flags) throws PackageManager.NameNotFoundException {
    syncPackageInfo(packageName);
    PackageInfo pi = super.getPackageInfo(packageName, flags);
    applySignatures(packageName, Integer.toUnsignedLong(flags), pi);
    return pi;
  }

  @Implementation
  @Override
  protected int checkPermission(String permission, String packageName) {
    android.app.Application app = RuntimeEnvironment.getApplication();
    if (app != null && app.getPackageName().equals(packageName)) return app.checkPermission(permission, Process.myPid(), Process.myUid());
    return super.checkPermission(permission, packageName);
  }

  @Implementation(minSdk = 33)
  @Override
  protected PackageInfo getPackageInfo(
      String packageName,
      @org.robolectric.annotation.ClassName("android.content.pm.PackageManager$PackageInfoFlags") Object flags)
      throws PackageManager.NameNotFoundException {
    syncPackageInfo(packageName);
    PackageInfo pi = super.getPackageInfo(packageName, flags);
    long flagBits = flags instanceof PackageManager.PackageInfoFlags pif ? pif.getValue() : 0L;
    applySignatures(packageName, flagBits, pi);
    return pi;
  }

  /**
   * The package that runs ads SDKs apart from their app, as Google's images name it: ActivityThread asks for it when it
   * launches an activity itself (a tab's, inside a TabActivity), and Robolectric's IPackageManager answers no such call.
   */
  @Implementation(minSdk = 33)
  protected String getSdkSandboxPackageName() {
    return "com.google.android.sdksandbox";
  }

  /**
   * Who installed a package nothing was said about: adb did, so the shell started it and no installer is named, as
   * `adb install` leaves it (Robolectric: NameNotFoundException, "not installed", the app's own package too). One given
   * by setInstallerPackageName is named. What a test set (ShadowPackageManager.setInstallSourceInfo) wins, and a
   * package that is not installed still throws.
   */
  @Implementation(minSdk = 30)
  @Override
  protected @org.robolectric.annotation.ClassName("android.content.pm.InstallSourceInfo") Object getInstallSourceInfo(
      String packageName) throws PackageManager.NameNotFoundException {
    java.util.Map<String, Object> set = org.robolectric.util.ReflectionHelpers.getStaticField(
        org.robolectric.shadows.ShadowPackageManager.class, "packageInstallSourceInfoMap");
    if (set.containsKey(packageName) || getInternalMutablePackageInfo(packageName) == null) {
      return super.getInstallSourceInfo(packageName);
    }
    return new android.content.pm.InstallSourceInfo("com.android.shell", null, null, installer(packageName), null,
        android.content.pm.PackageInstaller.PACKAGE_SOURCE_OTHER);
  }

  /** The same for the deprecated getter: null for an installed package nobody named an installer of. */
  @Implementation
  @Override
  protected String getInstallerPackageName(String packageName) {
    if (installer(packageName) == null && getInternalMutablePackageInfo(packageName) != null) return null;
    return super.getInstallerPackageName(packageName);
  }

  private static String installer(String packageName) {
    java.util.Map<String, String> set = org.robolectric.util.ReflectionHelpers.getStaticField(
        org.robolectric.shadows.ShadowPackageManager.class, "packageInstallerMap");
    return set.get(packageName);
  }

  /**
   * An app's icon, its own drawable or the system's default one, unless a test set one (setApplicationIcon).
   * Robolectric answers only what was set: NameNotFoundException or null for every other package, the app's own too,
   * so an app that shows its icon, or lists the installed ones, got none.
   */
  @Implementation
  @Override
  protected android.graphics.drawable.Drawable getApplicationIcon(android.content.pm.ApplicationInfo info)
      throws PackageManager.NameNotFoundException {
    java.util.Map<String, android.graphics.drawable.Drawable> set = org.robolectric.util.ReflectionHelpers.getStaticField(
        org.robolectric.shadows.ShadowPackageManager.class, "applicationIcons");
    android.graphics.drawable.Drawable icon = set.get(info.packageName);
    return icon != null ? icon : info.loadIcon(RuntimeEnvironment.getApplication().getPackageManager());
  }

  @Implementation
  @Override
  protected android.graphics.drawable.Drawable getApplicationIcon(String packageName) throws PackageManager.NameNotFoundException {
    return getApplicationIcon(getApplicationInfo(packageName, 0));
  }

  /** No instant app: no cookie (Robolectric's IPackageManager throws for the question). */
  @Implementation
  protected byte[] getInstantAppCookie() {
    return new byte[0];
  }

  /** Null unless a test suspended the app with extras (setPackagesSuspended); Robolectric's IPackageManager throws here too. */
  @Implementation(minSdk = 28)
  protected android.os.Bundle getSuspendedPackageAppExtras() {
    android.app.Application app = RuntimeEnvironment.getApplication();
    PackageSetting self = app == null ? null : getPackageSetting(app.getPackageName());
    android.os.PersistableBundle extras = self == null ? null : self.getSuspendedAppExtras();
    return extras == null ? null : new android.os.Bundle(extras);
  }

  @Implementation(minSdk = 28)
  protected boolean hasSigningCertificate(String packageName, byte[] certificate, int type) {
    if (type != PackageManager.CERT_INPUT_RAW_X509 && type != PackageManager.CERT_INPUT_SHA256) {
      throw new IllegalArgumentException("Unknown certificate type " + type);
    }
    if (packageName == null || certificate == null) return false;
    android.app.Application app = RuntimeEnvironment.getApplication();
    if (app != null && packageName.equals(app.getPackageName())) {
      SigningDetails details = ownSigningDetails(app);
      if (details != null) return matchesCertificate(details, certificate, type);
    }
    PackageInfo info = getInternalMutablePackageInfo(packageName);
    if (info == null) return false;
    if (info.signingInfo != null && info.signingInfo.getSigningDetails() != null) {
      return matchesCertificate(info.signingInfo.getSigningDetails(), certificate, type);
    }
    return false;
  }

  @Implementation(minSdk = 28)
  protected boolean hasSigningCertificate(int uid, byte[] certificate, int type) {
    if (type != PackageManager.CERT_INPUT_RAW_X509 && type != PackageManager.CERT_INPUT_SHA256) {
      throw new IllegalArgumentException("Unknown certificate type " + type);
    }
    android.app.Application app = RuntimeEnvironment.getApplication();
    if (app == null || certificate == null) return false;
    int ownUid = app.getApplicationInfo() != null ? app.getApplicationInfo().uid : Process.myUid();
    if (uid == ownUid || uid == Process.myUid()) {
      return hasSigningCertificate(app.getPackageName(), certificate, type);
    }
    return false;
  }

  private static boolean matchesCertificate(SigningDetails details, byte[] certificate, int type) {
    return type == PackageManager.CERT_INPUT_RAW_X509
        ? details.hasCertificate(certificate)
        : details.hasSha256Certificate(certificate);
  }

  private static void applySignatures(String packageName, long flags, PackageInfo pi) {
    if (pi == null || packageName == null) return;
    boolean wantLegacy = (flags & PackageManager.GET_SIGNATURES) != 0;
    boolean wantInfo = (flags & PackageManager.GET_SIGNING_CERTIFICATES) != 0;
    if (!wantLegacy && !wantInfo) return;
    android.app.Application app = RuntimeEnvironment.getApplication();
    if (app == null || !packageName.equals(app.getPackageName())) return;
    SigningDetails details = ownSigningDetails(app);
    if (details == null) return;
    if (wantLegacy && pi.signatures == null) {
      Signature[] sigs = details.getSignatures();
      if (sigs != null) pi.signatures = sigs.clone();
    }
    if (wantInfo && pi.signingInfo == null) pi.signingInfo = new SigningInfo(details);
  }

  private static SigningDetails ownSigningDetails(android.app.Application app) {
    String apk = System.getProperty("apksim.apk");
    if ((apk == null || apk.isEmpty()) && app.getApplicationInfo() != null) {
      apk = app.getApplicationInfo().sourceDir;
    }
    if (apk == null || apk.isEmpty()) return null;
    CachedSigners c = cachedSigners;
    if (c != null && apk.equals(c.apkPath())) return c.details();
    SigningDetails loaded = loadSigningDetails(apk);
    cachedSigners = new CachedSigners(apk, loaded);
    return loaded;
  }

  private static SigningDetails loadSigningDetails(String apkPath) {
    try {
      ApkSigners.Certificates parsed = ApkSigners.certificatesOf(Path.of(apkPath));
      if (parsed == null || parsed.certs().isEmpty()) return null;
      Signature[] sigs = new Signature[parsed.certs().size()];
      for (int i = 0; i < sigs.length; i++) sigs[i] = new Signature(parsed.certs().get(i));
      int version = switch (parsed.scheme()) {
        case "v3" -> SigningInfo.VERSION_SIGNING_BLOCK_V3;
        case "v2" -> SigningInfo.VERSION_SIGNING_BLOCK_V2;
        default -> SigningInfo.VERSION_JAR;
      };
      return new SigningDetails(sigs, version);
    } catch (Exception e) {
      System.err.println("[apksim] APK signing certificates: " + e);
      return null;
    }
  }

  /**
   * As after `adb install`: the app's own PackageInfo gets [millis] as firstInstallTime and lastUpdateTime where they are
   * 0 (Robolectric builds it from the manifest with both 0, so an About screen showed 12/31/69; issue 505). Set once, in
   * InstallState, so getInstalledPackages and the other copies of the internal PackageInfo see it too.
   */
  public static void stampInstallTime(android.app.Application app, long millis) {
    PackageInfo info = ((ShadowSimPackageManager) org.robolectric.shadow.api.Shadow.extract(app.getPackageManager()))
        .getInternalMutablePackageInfo(app.getPackageName());
    if (info == null) return;
    // An app updated by `adb install` keeps the time it was first installed (Updates).
    if (info.firstInstallTime == 0) info.firstInstallTime = Long.getLong("apksim.firstInstallTime", millis);
    if (info.lastUpdateTime == 0) info.lastUpdateTime = millis;
  }

  /**
   * The storage folders the package manager answers are the ones the app has. A copy of the ApplicationInfo (an
   * application with {@code <meta-data>}) gets a device's own paths from ApplicationInfo.initForUser, and Robolectric
   * puts only dataDir right: its deviceProtectedDataDir was /data/user_de/0/PACKAGE, which is nowhere on the host.
   */
  public static void shareStorage(android.app.Application app) {
    PackageInfo info = ((ShadowSimPackageManager) org.robolectric.shadow.api.Shadow.extract(app.getPackageManager()))
        .getInternalMutablePackageInfo(app.getPackageName());
    android.content.pm.ApplicationInfo own = app.getApplicationInfo();
    if (info == null || info.applicationInfo == null || info.applicationInfo == own) return;
    info.applicationInfo.dataDir = own.dataDir;
    info.applicationInfo.deviceProtectedDataDir = own.deviceProtectedDataDir;
    info.applicationInfo.credentialProtectedDataDir = own.credentialProtectedDataDir;
  }

  private void syncPackageInfo(String packageName) {
    android.app.Application app = RuntimeEnvironment.getApplication();
    if (app == null || packageName == null || !packageName.equals(app.getPackageName())) return;
    PackageInfo info = getInternalMutablePackageInfo(packageName);
    if (info == null || info.requestedPermissions == null) return;
    if (info.requestedPermissionsFlags == null || info.requestedPermissionsFlags.length != info.requestedPermissions.length) {
      int[] f = new int[info.requestedPermissions.length];
      if (info.requestedPermissionsFlags != null) {
        System.arraycopy(info.requestedPermissionsFlags, 0, f, 0, Math.min(f.length, info.requestedPermissionsFlags.length));
      }
      info.requestedPermissionsFlags = f;
    }
    for (int i = 0; i < info.requestedPermissions.length; i++) {
      String p = info.requestedPermissions[i];
      if (p == null) continue;
      boolean granted = app.checkPermission(p, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
      info.requestedPermissionsFlags[i] = granted
          ? info.requestedPermissionsFlags[i] | PackageInfo.REQUESTED_PERMISSION_GRANTED
          : info.requestedPermissionsFlags[i] & ~PackageInfo.REQUESTED_PERMISSION_GRANTED;
    }
  }

  @Implementation
  @Override
  protected java.util.List<android.content.pm.ResolveInfo> queryIntentServices(android.content.Intent intent, int flags) {
    java.util.List<android.content.pm.ResolveInfo> base = super.queryIntentServices(intent, flags);
    if (!dev.apksim.ExternalBinders.hasEntries()) return base;
    return mergeExternalServices(base, dev.apksim.ExternalBinders.queryIntentServices(intent));
  }

  private static java.util.List<android.content.pm.ResolveInfo> mergeExternalServices(
      java.util.List<android.content.pm.ResolveInfo> base,
      java.util.List<android.content.pm.ResolveInfo> extra) {
    if (extra.isEmpty()) return base;
    java.util.List<android.content.pm.ResolveInfo> merged = new java.util.ArrayList<>(
        (base != null ? base.size() : 0) + extra.size());
    java.util.Set<String> seen = new java.util.LinkedHashSet<>();
    if (base != null) {
      for (android.content.pm.ResolveInfo ri : base) {
        merged.add(ri);
        if (ri != null && ri.serviceInfo != null) {
          seen.add(ri.serviceInfo.packageName + "/" + ri.serviceInfo.name);
        }
      }
    }
    for (android.content.pm.ResolveInfo ri : extra) {
      if (ri != null && ri.serviceInfo != null
          && seen.add(ri.serviceInfo.packageName + "/" + ri.serviceInfo.name)) {
        merged.add(ri);
      }
    }
    return merged;
  }

  @Implementation
  @Override
  protected PackageManager.Property getProperty(String name, String packageName) throws PackageManager.NameNotFoundException {
    return dev.apksim.ManifestProperties.get(manager(), name, packageName, null);
  }

  @Implementation
  @Override
  protected PackageManager.Property getProperty(String name, android.content.ComponentName component)
      throws PackageManager.NameNotFoundException {
    return dev.apksim.ManifestProperties.get(manager(), name, component.getPackageName(), component.getClassName());
  }

  @Implementation
  protected PackageManager.Property getPropertyAsUser(String name, String packageName, String className, int user)
      throws PackageManager.NameNotFoundException {
    return dev.apksim.ManifestProperties.get(manager(), name, packageName, className);
  }

  @Implementation
  protected java.util.List<PackageManager.Property> queryApplicationProperty(String name) {
    return queryProperty("application", name);
  }

  @Implementation
  protected java.util.List<PackageManager.Property> queryActivityProperty(String name) {
    return queryProperty("activity", name);
  }

  @Implementation
  protected java.util.List<PackageManager.Property> queryProviderProperty(String name) {
    return queryProperty("provider", name);
  }

  @Implementation
  protected java.util.List<PackageManager.Property> queryReceiverProperty(String name) {
    return queryProperty("receiver", name);
  }

  @Implementation
  protected java.util.List<PackageManager.Property> queryServiceProperty(String name) {
    return queryProperty("service", name);
  }

  /** Of the app's own package, the one an app can see here. */
  private static java.util.List<PackageManager.Property> queryProperty(String kind, String name) {
    return dev.apksim.ManifestProperties.query(manager(), kind, name, RuntimeEnvironment.getApplication().getPackageName());
  }

  private static PackageManager manager() {
    return RuntimeEnvironment.getApplication().getPackageManager();
  }
}
