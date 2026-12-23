package dev.apksim;

import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.ResultReceiver;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowInputMethodManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Reflector;

/**
 * Provides a default system input method (en_US keyboard subtype) on first query so InputMethodManager does not look
 * like a device with no keyboard installed, answers getShortcutInputMethodsAndSubtypes() with a map instead of
 * throwing. Honors explicit ShadowInputMethodManager overrides set by tests.
 *
 * <p>The client's half of an input method's session is the framework's own: the focused view is the served one, and
 * startInputInner asks it for an InputConnection, which stays open until the next one (a focus change, restartInput) or
 * until its window goes. Robolectric's startInputInner and restartInput do nothing, so no view was ever asked for one:
 * isAcceptingText() was false, and Flutter's TextInputPlugin, which gives a key to its text field only while that is true
 * and it made a connection, dropped every typed letter. No input method is bound: the text comes from Host's keyboard.
 */
@Implements(InputMethodManager.class)
public class ShadowSimInputMethodManager extends ShadowInputMethodManager {
  @RealObject private InputMethodManager realManager;
  private static InputMethodSubtype defaultSubtype;
  private static InputMethodInfo defaultIme;

  private static synchronized InputMethodSubtype defaultSubtype() {
    if (defaultSubtype == null) {
      defaultSubtype = new InputMethodSubtype.InputMethodSubtypeBuilder()
          .setSubtypeId(1)
          .setSubtypeLocale("en_US")
          .setLanguageTag("en-US")
          .setSubtypeMode("keyboard")
          .setIsAsciiCapable(true)
          .build();
    }
    return defaultSubtype;
  }

  private static synchronized InputMethodInfo defaultIme() {
    if (defaultIme == null) {
      ApplicationInfo appInfo = new ApplicationInfo();
      appInfo.packageName = "dev.apksim.inputmethod";
      appInfo.flags = ApplicationInfo.FLAG_SYSTEM;
      ServiceInfo serviceInfo = new ServiceInfo();
      serviceInfo.packageName = appInfo.packageName;
      serviceInfo.name = "dev.apksim.inputmethod.SimInputMethodService";
      serviceInfo.applicationInfo = appInfo;
      ResolveInfo resolveInfo = new ResolveInfo();
      resolveInfo.serviceInfo = serviceInfo;
      defaultIme = new InputMethodInfo(resolveInfo, false, "dev.apksim.inputmethod.SettingsActivity",
          List.of(defaultSubtype()), 0, false);
    }
    return defaultIme;
  }

  @Implementation
  @Override
  protected List<InputMethodInfo> getInputMethodList() {
    List<InputMethodInfo> list = super.getInputMethodList();
    return list != null && !list.isEmpty() ? list : List.of(defaultIme());
  }

  @Implementation
  @Override
  protected List<InputMethodInfo> getEnabledInputMethodList() {
    List<InputMethodInfo> list = super.getEnabledInputMethodList();
    return list != null && !list.isEmpty() ? list : List.of(defaultIme());
  }

  @Implementation
  protected List<InputMethodSubtype> getEnabledInputMethodSubtypeList(
      InputMethodInfo imi, boolean allowsImplicitlySelectedSubtypes) {
    if (imi == null || imi.equals(defaultIme())) return List.of(defaultSubtype());
    int count = imi.getSubtypeCount();
    if (count == 0) return Collections.emptyList();
    java.util.ArrayList<InputMethodSubtype> out = new java.util.ArrayList<>(count);
    for (int i = 0; i < count; i++) out.add(imi.getSubtypeAt(i));
    return out;
  }

  @Implementation
  protected InputMethodInfo getCurrentInputMethodInfo() {
    return defaultIme();
  }

  @Implementation
  @Override
  protected InputMethodSubtype getCurrentInputMethodSubtype() {
    InputMethodSubtype sub = super.getCurrentInputMethodSubtype();
    return sub != null ? sub : defaultSubtype();
  }

  @Implementation
  protected Map<InputMethodInfo, List<InputMethodSubtype>> getShortcutInputMethodsAndSubtypes() {
    return Map.of(defaultIme(), List.of(defaultSubtype()));
  }

  /** The framework's: true while a view is served, which one is whenever a window that may use an input method has focus. */
  @Implementation
  @Override
  protected boolean isActive() {
    return super.isActive() || framework().isActive();
  }

  @Implementation
  @Override
  protected boolean isActive(View view) {
    return super.isActive(view) || framework().isActive(view);
  }

  /** The framework's: asks the served view for its connection and closes the one before. The service it reports to is a stub. */
  @Implementation
  @Override
  protected boolean startInputInner(int reason, IBinder windowGainingFocus, int flags, int softInputMode, int windowFlags) {
    return framework().startInputInner(reason, windowGainingFocus, flags, softInputMode, windowFlags);
  }

  @Implementation
  @Override
  protected void restartInput(View view) {
    framework().restartInput(view);
  }

  /** Every other showSoftInput comes here. A focus change not looked at yet is, first, as on a device. */
  @Implementation
  @Override
  protected boolean showSoftInput(View view, int flags, ResultReceiver resultReceiver) {
    realManager.checkFocus();
    return super.showSoftInput(view, flags, resultReceiver);
  }

  /** Whether {@code view} is the one an input method would type into now. A focus change not looked at yet is, first. */
  static boolean serves(View view) {
    InputMethodManager imm = of(view);
    if (imm != null) imm.checkFocus();
    return served(imm) == view;
  }

  /** The connection an input method would hold to {@code view}; null when it is not served or has none (no text editor). */
  static InputConnection connectionTo(View view) {
    if (!serves(view)) return null;
    Object connection = ReflectionHelpers.getField(of(view), "mServedInputConnection");
    return connection == null ? null : ReflectionHelpers.callInstanceMethod(connection, "getInputConnection");
  }

  /** What {@code view} said of its text when its connection was made; null when it has none. Only looks (the flight recorder asks). */
  static EditorInfo editorInfo(View view) {
    InputMethodManager imm = of(view);
    if (served(imm) != view || ReflectionHelpers.getField(imm, "mServedInputConnection") == null) return null;
    return ReflectionHelpers.getField(imm, "mCurrentEditorInfo");
  }

  private static View served(InputMethodManager imm) {
    if (imm == null || ReflectionHelpers.getField(imm, "mCurRootView") == null) return null;
    return ReflectionHelpers.getField(imm, "mServedView");
  }

  private static InputMethodManager of(View view) {
    return view.getContext().getSystemService(InputMethodManager.class);
  }

  private Framework framework() {
    return Reflector.reflector(Framework.class, realManager);
  }

  @ForType(InputMethodManager.class)
  interface Framework {
    @Direct
    boolean isActive();

    @Direct
    boolean isActive(View view);

    @Direct
    void restartInput(View view);

    @Direct
    boolean startInputInner(int reason, IBinder windowGainingFocus, int flags, int softInputMode, int windowFlags);
  }
}
