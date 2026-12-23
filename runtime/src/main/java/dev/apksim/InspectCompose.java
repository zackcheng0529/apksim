package dev.apksim;

import android.graphics.Rect;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The Compose half of `ui tree` (InspectTree, docs/ui-inspection.md): the layout nodes under an AndroidComposeView,
 * read by reflection, since the runtime has no Compose to compile against and each app brings its own version.
 *
 * <p>What is read by name: the host's root LayoutNode, each node's children, size, place in its window, z index,
 * modifier elements, semantics configuration and AndroidView holder. Fields are read directly (their names carry no
 * module suffix, unlike `getChildren$ui`), through method handles made once per Compose. A minified app has renamed all
 * of it: the first lookup fails, the host says so (`compose.source` = "accessibility") and its nodes are the ones Compose
 * publishes to accessibility, which is framework API. Every reflective call is inside a try: a miss marks the feature
 * unavailable for that Compose and is never thrown at the app.
 */
final class InspectCompose {
  private InspectCompose() {}

  static final int MERGE = 1, CLEAR = 1 << 1, CLICK = 1 << 2, LONG_CLICK = 1 << 3, SEM_DISABLED = 1 << 4, SEM_FOCUSED = 1 << 5,
      SEM_PASSWORD = 1 << 6, HEADING = 1 << 7, EDITABLE = 1 << 8, SCROLL = 1 << 9, SEL_TRUE = 1 << 10, SEL_FALSE = 1 << 11,
      HIDDEN = 1 << 12;

  /** A layout node's semantics, as the tree gives them. */
  static final class Sem {
    String testTag, role, text, desc, state, toggle, pane;
    int flags;

    void json(JsonOut j, boolean inner) {
      if (!inner) j.key("semantics");
      j.obj();
      if (testTag != null) j.kv("testTag", testTag);
      if (role != null) j.kv("role", role);
      if (text != null) j.kv("text", text);
      if (desc != null) j.kv("desc", desc);
      if (state != null) j.kv("stateDesc", state);
      if (toggle != null) j.kv("toggle", toggle);
      if (pane != null) j.kv("paneTitle", pane);
      if ((flags & SEL_TRUE) != 0) j.kv("selected", true);
      if ((flags & SEL_FALSE) != 0) j.kv("selected", false);
      if ((flags & CLICK) != 0) j.kv("clickable", true);
      if ((flags & LONG_CLICK) != 0) j.kv("longClickable", true);
      if ((flags & SEM_DISABLED) != 0) j.kv("enabled", false);
      if ((flags & SEM_FOCUSED) != 0) j.kv("focused", true);
      if ((flags & EDITABLE) != 0) j.kv("editable", true);
      if ((flags & SEM_PASSWORD) != 0) j.kv("password", true);
      if ((flags & HEADING) != 0) j.kv("heading", true);
      if ((flags & SCROLL) != 0) j.kv("scrollable", true);
      if ((flags & HIDDEN) != 0) j.kv("hidden", true);
      if ((flags & MERGE) != 0) j.kv("merges", true);
      if ((flags & CLEAR) != 0) j.kv("clears", true);
      j.endObj();
    }
  }

  /** What a snapshot says about one Compose host: where its nodes came from, and its composables. */
  static final class HostInfo {
    /** "layout": the layout nodes; "accessibility": only the nodes Compose publishes to accessibility; "none". */
    String source;
    String reason;
    /** The calls table (InspectCalls), or null; and the revision it last changed at. */
    InspectCalls.CallsTable calls;
    long callsRev;
    /** Call id, compositions, skips, for each call that composed or was skipped since counting began. */
    int[] counts;
    boolean stale;

    /** [since]: the revision the asker already has a tree for (-1: none): a calls table no newer is not sent again. */
    void json(JsonOut j, long since) {
      j.key("compose").obj().kv("source", source);
      if (reason != null) j.kv("note", reason);
      if (stale) j.kv("stale", true);
      if (calls != null) {
        j.kv("callsRev", callsRev);
        if (since < callsRev) j.key("calls").raw(calls.json());
      }
      if (counts != null) {
        j.key("counts").obj();
        for (int i = 0; i + 2 < counts.length; i += 3) j.ints("g" + counts[i], counts[i + 1], counts[i + 2]);
        j.endObj();
      }
      j.endObj();
    }
  }

  /** What is remembered about a layout node between snapshots, so an unchanged node costs a field read or two. */
  static final class Memo {
    int id;
    Object modifier;
    String[] mods;
    /** The semantics configuration [sem] was read from: Compose makes a new one whenever the node's semantics change. */
    Object config;
    Sem sem;
    long seen;
  }

  /** Layout node id -> Memo, without boxing the ids. */
  static final class Memos {
    private Memo[] table = new Memo[512];
    private int size;

    Memo of(int id) {
      int mask = table.length - 1;
      for (int i = (id * 0x9E3779B1) >>> 7 & mask; ; i = (i + 1) & mask) {
        Memo m = table[i];
        if (m == null) {
          m = new Memo();
          m.id = id;
          table[i] = m;
          if (++size > table.length / 2) rehash(table.length * 2, Long.MIN_VALUE);
          return m;
        }
        if (m.id == id) return m;
      }
    }

    int size() {
      return size;
    }

    /** Forgets the nodes not seen since [frame]. */
    void sweep(long frame) {
      rehash(table.length, frame);
    }

    private void rehash(int capacity, long keepSeenFrom) {
      Memo[] old = table;
      table = new Memo[capacity];
      size = 0;
      int mask = capacity - 1;
      for (Memo m : old) {
        if (m == null || m.seen < keepSeenFrom) continue;
        int i = (m.id * 0x9E3779B1) >>> 7 & mask;
        while (table[i] != null) i = (i + 1) & mask;
        table[i] = m;
        size++;
      }
    }
  }

  /** Where a host's nodes are measured from in one capture. */
  static final class Origin {
    /** The root node's coordinates and the host view's place on the screen: a node's box is found inside the root's. */
    Object rootCoords;
    int hx, hy;
    /** The window's place on the screen, for a Compose without localBoundingBoxOf. */
    int wx, wy;
  }

  static Origin origin(Api api, View host, Object root) throws Throwable {
    Origin o = new Origin();
    int[] screen = new int[2];
    int[] window = new int[2];
    host.getLocationOnScreen(screen);
    host.getLocationInWindow(window);
    o.hx = screen[0];
    o.hy = screen[1];
    o.wx = screen[0] - window[0];
    o.wy = screen[1] - window[1];
    if (api.boundingBox != null && api.innerCoordinates != null) o.rootCoords = api.innerCoordinates.invokeExact(root);
    return o;
  }

  /** Per host view, between snapshots. Main thread. */
  static final class HostState {
    final Memos memo = new Memos();
    final InspectCalls calls = new InspectCalls();
    long sweptAt;
    // The accessibility fallback's last walk.
    ArrayList<InspectTree.N> a11yNodes;
    A11yWalk a11yWalk;
    long a11yFrame = -1;
  }

  /**
   * Kept in a tag of the host view, not in a weak map by view: what it remembers (modifier chains, semantics) holds
   * the app's lambdas, which reach the view again, and a weak map's value that reaches its key is never let go.
   * The key is one no app resource has (package 0x7e), which View.setTag asks of a key.
   */
  static final int STATE_TAG = 0x7e0a5101;

  static HostState state(View host) {
    Object tag = host.getTag(STATE_TAG);
    if (tag instanceof HostState s) return s;
    HostState s = new HostState();
    host.setTag(STATE_TAG, s);
    return s;
  }

  // ---------------------------------------------------------------------------------------------- reflection

  static Field field(Class<?> c, String name) {
    for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
      try {
        Field f = k.getDeclaredField(name);
        f.setAccessible(true);
        return f;
      } catch (NoSuchFieldException | RuntimeException e) {
        // the next superclass
      }
    }
    return null;
  }

  /**
   * A no-argument method by its Kotlin name: the name itself, or with the suffix Kotlin gives an internal function
   * (`getChildren$ui`, `$ui_release` before Compose 1.12) or one whose signature has a value class (`getSize-YbymL2g`).
   */
  static Method method(Class<?> c, String name, Class<?>... params) {
    Method loose = null;
    for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
      for (Method m : k.getDeclaredMethods()) {
        if (m.getParameterCount() != params.length || m.isSynthetic() && m.isBridge()) continue;
        if (!java.util.Arrays.equals(m.getParameterTypes(), params)) continue;
        String n = m.getName();
        if (n.equals(name)) return open(m);
        if (loose == null && n.length() > name.length() && n.startsWith(name) && (n.charAt(name.length()) == '$' || n.charAt(name.length()) == '-')
            && !n.endsWith("$annotations")) loose = m;
      }
    }
    if (loose != null) return open(loose);
    for (Class<?> i : allInterfaces(c)) {
      for (Method m : i.getDeclaredMethods()) {
        if (m.getName().equals(name) && java.util.Arrays.equals(m.getParameterTypes(), params)) return open(m);
      }
    }
    return null;
  }

  private static Method open(Method m) {
    try {
      m.setAccessible(true);
    } catch (RuntimeException e) {
      return null;
    }
    return m;
  }

  private static java.util.Set<Class<?>> allInterfaces(Class<?> c) {
    java.util.LinkedHashSet<Class<?>> out = new java.util.LinkedHashSet<>();
    for (Class<?> k = c; k != null; k = k.getSuperclass()) collect(k, out);
    return out;
  }

  private static void collect(Class<?> c, java.util.Set<Class<?>> out) {
    for (Class<?> i : c.getInterfaces()) if (out.add(i)) collect(i, out);
  }

  private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

  /** (Object) -> returns: a getter for a field, or null. */
  static MethodHandle getter(Field f, Class<?> returns) {
    if (f == null) return null;
    try {
      return LOOKUP.unreflectGetter(f).asType(MethodType.methodType(returns, Object.class));
    } catch (IllegalAccessException | RuntimeException e) {
      return null;
    }
  }

  /** (Object) -> returns for a no-argument method (static with one parameter, or virtual), or null. */
  static MethodHandle call(Method m, Class<?> returns) {
    if (m == null) return null;
    try {
      return LOOKUP.unreflect(m).asType(MethodType.methodType(returns, Object.class));
    } catch (IllegalAccessException | RuntimeException e) {
      return null;
    }
  }

  /** The handles for one Compose: made from the first host view seen of each AndroidComposeView class. */
  static final class Api {
    /** Why layout nodes cannot be read, or null when they can. */
    String missing;
    /** Snapshots in a row in which reading this Compose threw. */
    int failures;
    final ArrayList<String> partial = new ArrayList<>();
    ClassLoader loader;
    Class<?> layoutNode;
    MethodHandle root, kidsOuter, kidsVector, vecContent, vecSize, isVirtual, semanticsId, width, height, placed, attached,
        coordinates, innerCoordinates, boundingBox, rectLeft, rectTop, rectRight, rectBottom, infoCoordinates, coordsSize, positionInWindow, localToWindow, zIndex, modifierField, modifierInfo, infoModifier, semanticsConfig,
        interopHolder, isDeactivated;
    // SemanticsConfiguration and its keys.
    MethodHandle keyName, cfgMerging, cfgClearing, actionLabel;
    // InspectableValue, for `ui node`.
    Method nameFallback, valueOverride, inspectableElements, elementName, elementValue;
    Class<?> inspectable;
    final WeakIds fallbackIds = new WeakIds();

    Api(View host) {
      try {
        build(host);
      } catch (Throwable e) {
        missing = "Compose's classes could not be read: " + e;
      }
    }

    private void build(View host) throws Throwable {
      loader = host.getClass().getClassLoader();
      Method getRoot = method(host.getClass(), "getRoot");
      if (getRoot == null || getRoot.getReturnType().isPrimitive()) {
        missing = "Compose's classes are renamed (a minified build): layout nodes, modifiers and composable names cannot be read";
        return;
      }
      layoutNode = getRoot.getReturnType();
      if (!layoutNode.getName().equals("androidx.compose.ui.node.LayoutNode")) {
        missing = "Compose's classes are renamed (a minified build): layout nodes, modifiers and composable names cannot be read";
        return;
      }
      root = call(getRoot, Object.class);
      Field folded = field(layoutNode, "_foldedChildren");
      Class<?> vector = folded == null ? null : folded.getType();
      if (vector != null && field(vector, "content") == null) {
        // Compose 1.5+: MutableVectorWithMutationTracking around the MutableVector.
        Field inner = field(vector, "vector");
        kidsOuter = getter(folded, Object.class);
        kidsVector = getter(inner, Object.class);
        vector = inner == null ? null : inner.getType();
      } else {
        kidsVector = getter(folded, Object.class);
      }
      vecContent = vector == null ? null : getter(field(vector, "content"), Object[].class);
      vecSize = vector == null ? null : getter(field(vector, "size"), int.class);
      if (kidsVector == null || vecContent == null || vecSize == null) {
        missing = "this Compose keeps a layout node's children in a way apksim does not know";
        return;
      }
      isVirtual = getter(field(layoutNode, "isVirtual"), boolean.class);
      semanticsId = getter(field(layoutNode, "semanticsId"), int.class);
      if (semanticsId == null) partial.add("compose ids: this Compose has no LayoutNode.semanticsId, so ids are apksim's own and nodes cannot be joined to `nodes`");
      width = call(method(layoutNode, "getWidth"), int.class);
      height = call(method(layoutNode, "getHeight"), int.class);
      // The node as its parent places it, every modifier included (a view's bounds include its padding too). Compose's
      // public `coordinates` is the innermost box, inside the padding and after any offset.
      coordinates = call(method(layoutNode, "getOuterCoordinator"), Object.class);
      if (coordinates == null) {
        coordinates = call(method(layoutNode, "getCoordinates"), Object.class);
        partial.add("compose bounds: this Compose's LayoutNode has no outer coordinator apksim can read, so a node's bounds are its content's, inside its padding");
      }
      innerCoordinates = call(method(layoutNode, "getCoordinates"), Object.class);
      placed = call(method(layoutNode, "isPlaced"), boolean.class);
      attached = call(method(layoutNode, "isAttached"), boolean.class);
      isDeactivated = getter(field(layoutNode, "isDeactivated"), boolean.class);
      Class<?> coords = Class.forName("androidx.compose.ui.layout.LayoutCoordinates", false, loader);
      Class<?> coordsKt = Class.forName("androidx.compose.ui.layout.LayoutCoordinatesKt", false, loader);
      positionInWindow = LOOKUP.unreflect(coordsKt.getMethod("positionInWindow", coords)).asType(MethodType.methodType(long.class, Object.class));
      try {
        // One walk up to the root maps the whole box, rotation included.
        Method bb = coords.getMethod("localBoundingBoxOf", coords, boolean.class);
        Class<?> rect = bb.getReturnType();
        MethodHandle l = call(rect.getMethod("getLeft"), float.class), t = call(rect.getMethod("getTop"), float.class);
        MethodHandle r = call(rect.getMethod("getRight"), float.class), b = call(rect.getMethod("getBottom"), float.class);
        if (l != null && t != null && r != null && b != null) {
          boundingBox = LOOKUP.unreflect(bb).asType(MethodType.methodType(Object.class, Object.class, Object.class, boolean.class));
          rectLeft = l;
          rectTop = t;
          rectRight = r;
          rectBottom = b;
        }
      } catch (ReflectiveOperationException e) {
        boundingBox = null;  // the two-corner way below
      }
      for (Method m : coords.getMethods()) {
        if (m.getName().startsWith("getSize") && m.getParameterCount() == 0 && m.getReturnType() == long.class) {
          coordsSize = LOOKUP.unreflect(m).asType(MethodType.methodType(long.class, Object.class));
        }
        if (m.getName().startsWith("localToWindow-") && m.getParameterCount() == 1 && m.getParameterTypes()[0] == long.class
            && m.getReturnType() == long.class) {
          localToWindow = LOOKUP.unreflect(m).asType(MethodType.methodType(long.class, Object.class, long.class));
        }
      }
      if (width == null || height == null || coordinates == null) {
        missing = "this Compose's LayoutNode has no size or coordinates apksim can read";
        return;
      }
      zIndex = call(method(layoutNode, "getZIndex"), float.class);
      if (zIndex == null) partial.add("compose z: this Compose's LayoutNode has no getZIndex");
      modifierField = getter(field(layoutNode, "_modifier"), Object.class);
      if (modifierField == null) modifierField = getter(field(layoutNode, "modifier"), Object.class);
      Method info = method(layoutNode, "getModifierInfo");
      modifierInfo = call(info, Object.class);
      if (info != null) {
        Class<?> mi = Class.forName("androidx.compose.ui.layout.ModifierInfo", false, loader);
        infoModifier = call(method(mi, "getModifier"), Object.class);
        infoCoordinates = call(method(mi, "getCoordinates"), Object.class);
      }
      if (modifierInfo == null || infoModifier == null) partial.add("compose modifiers: this Compose's LayoutNode has no getModifierInfo");
      Method cfg = method(layoutNode, "getSemanticsConfiguration");
      if (cfg == null) cfg = method(layoutNode, "getCollapsedSemantics");  // before Compose 1.8
      semanticsConfig = call(cfg, Object.class);
      if (cfg != null) {
        Class<?> sc = cfg.getReturnType();
        cfgMerging = call(method(sc, "isMergingSemanticsOfDescendants"), boolean.class);
        cfgClearing = call(method(sc, "isClearingSemantics"), boolean.class);
        Class<?> key = Class.forName("androidx.compose.ui.semantics.SemanticsPropertyKey", false, loader);
        keyName = call(method(key, "getName"), Object.class);
        Class<?> action = Class.forName("androidx.compose.ui.semantics.AccessibilityAction", false, loader);
        actionLabel = call(method(action, "getLabel"), Object.class);
      }
      if (semanticsConfig == null || keyName == null) partial.add("compose semantics: this Compose's LayoutNode has no semantics configuration apksim can read");
      interopHolder = getter(field(layoutNode, "interopViewFactoryHolder"), Object.class);
      try {
        inspectable = Class.forName("androidx.compose.ui.platform.InspectableValue", false, loader);
        nameFallback = inspectable.getMethod("getNameFallback");
        valueOverride = inspectable.getMethod("getValueOverride");
        inspectableElements = inspectable.getMethod("getInspectableElements");
        Class<?> element = Class.forName("androidx.compose.ui.platform.ValueElement", false, loader);
        elementName = element.getMethod("getName");
        elementValue = element.getMethod("getValue");
      } catch (ReflectiveOperationException | LinkageError e) {
        inspectable = null;
      }
    }

    int id(Object node) throws Throwable {
      return semanticsId != null ? (int) semanticsId.invokeExact(node) : fallbackIds.of(node);
    }
  }

  private static final ClassValue<Api[]> APIS = new ClassValue<>() {
    @Override
    protected Api[] computeValue(Class<?> type) {
      return new Api[1];
    }
  };

  static Api api(View host) {
    Api[] slot = APIS.get(host.getClass());
    if (slot[0] == null) slot[0] = new Api(host);
    return slot[0];
  }

  private static final ClassValue<String> SIMPLE_NAMES = new ClassValue<>() {
    @Override
    protected String computeValue(Class<?> type) {
      String n = type.getSimpleName();
      if (!n.isEmpty()) return n;
      n = type.getName();  // an anonymous class: without its package
      return n.substring(n.lastIndexOf('.') + 1);
    }
  };

  // ---------------------------------------------------------------------------------------------- capture

  /** Fills a host view's node [n] with its Compose content. Main thread; never throws. */
  static void host(View host, InspectTree.N n, InspectTree.Ctx c, boolean a11y) {
    HostInfo info = new HostInfo();
    n.host = info;
    Api api = api(host);
    HostState state = state(host);
    if (api.missing == null) {
      try {
        Object root = api.root.invokeExact((Object) host);
        if (root != null) {
          InspectTree.N r = node(api, state, root, origin(api, host, root), c, a11y, false);
          r.hostId = n.id;
          if ((r.flags & InspectTree.A11Y) != 0) r.flags |= InspectTree.A11Y_HOST;
          n.add(r);
          info.source = "layout";
          for (String p : api.partial) note(c, p);
          state.calls.attach(host, api, r, info, c);
          sweep(state, c.snap.frame);
          api.failures = 0;
          return;
        }
        info.reason = "the host has no root layout node";
      } catch (Throwable e) {
        // This snapshot has the host's accessibility nodes instead. A Compose whose members are named as expected and
        // behave otherwise fails every time: after a few in a row it is not tried again.
        info.reason = "reading Compose's layout nodes failed: " + e;
        if (++api.failures >= 5) api.missing = info.reason;
        n.kids = null;
      }
    }
    info.reason = info.reason != null ? info.reason : api.missing;
    note(c, "compose layout nodes: " + info.reason);
    fallback(host, n, info, state, c, a11y);
  }

  static void note(InspectTree.Ctx c, String what) {
    if (!c.snap.unavailable.contains(what)) c.snap.unavailable.add(what);
  }

  private static InspectTree.N node(Api api, HostState state, Object ln, Origin o, InspectTree.Ctx c, boolean a11y, boolean dead)
      throws Throwable {
    InspectTree.N n = new InspectTree.N();
    n.type = InspectTree.COMPOSE;
    n.id = api.id(ln);
    c.snap.nodes++;
    c.snap.composeNodes++;
    int w = (int) api.width.invokeExact(ln);
    int h = (int) api.height.invokeExact(ln);
    boolean attached = !dead && (api.attached == null || (boolean) api.attached.invokeExact(ln));
    boolean placed = api.placed == null || (boolean) api.placed.invokeExact(ln);
    // A node a lazy list keeps for reuse (and everything under it): still in the tree, its modifiers reset and its
    // coordinates no longer valid to ask anything of.
    if (attached && api.isDeactivated != null && (boolean) api.isDeactivated.invokeExact(ln)) attached = false;
    int f = 0;
    if (attached && !box(api, api.coordinates.invokeExact(ln), w, h, o, n)) attached = false;
    dead = !attached;
    if (!attached) {
      f |= InspectTree.DETACHED;
      placed = false;
    }
    if (!placed) f |= InspectTree.UNPLACED;
    if (api.zIndex != null) n.z = (float) api.zIndex.invokeExact(ln);
    Memo memo = state.memo.of(n.id);
    memo.seen = c.snap.frame;
    if (api.modifierInfo != null && api.infoModifier != null && api.modifierField != null) {
      Object modifier = api.modifierField.invokeExact(ln);
      if (!dead && (memo.mods == null || memo.modifier != modifier)) {
        memo.modifier = modifier;
        memo.mods = modifierNames(api, ln);
      }
      n.mods = memo.mods;
    }
    if (api.semanticsConfig != null && attached) {
      Object cfg = api.semanticsConfig.invokeExact(ln);
      if (cfg != null) {
        if (memo.config != cfg) {
          memo.config = cfg;
          memo.sem = semantics(api, cfg);
        }
        n.sem = memo.sem;
        if (a11y && placed) f |= InspectTree.A11Y;
      } else {
        memo.config = null;
      }
    }
    n.flags = f;
    Object holder = api.interopHolder == null ? null : api.interopHolder.invokeExact(ln);
    if (holder instanceof View hv) {
      c.interop.put(hv, Boolean.TRUE);
      InspectTree.N v = InspectTree.view(hv, c, a11y);
      v.flags |= InspectTree.INTEROP;
      n.add(v);
    }
    kids(api, state, ln, n, o, c, a11y, dead);
    return n;
  }

  /**
   * The screen box of [coords] with size w x h, through every transform between it and the root (a node inside a
   * scaled or turned layer reports the box it covers): its bounding box in the root's coordinates, or where a Compose
   * has no such call, its origin in the window and its far corner.
   */
  static boolean box(Api api, Object coords, int w, int h, Origin o, InspectTree.N n) throws Throwable {
    try {
      return boxOf(api, coords, w, h, o, n);
    } catch (IllegalStateException e) {
      return false;  // Compose's "not attached": the node left the layout between two of its own flags
    }
  }

  private static boolean boxOf(Api api, Object coords, int w, int h, Origin o, InspectTree.N n) throws Throwable {
    if (coords == null) return false;
    if (o.rootCoords != null) {
      Object rect = api.boundingBox.invokeExact(o.rootCoords, coords, false);
      n.l = o.hx + Math.round((float) api.rectLeft.invokeExact(rect));
      n.t = o.hy + Math.round((float) api.rectTop.invokeExact(rect));
      n.r = o.hx + Math.round((float) api.rectRight.invokeExact(rect));
      n.b = o.hy + Math.round((float) api.rectBottom.invokeExact(rect));
      return true;
    }
    int wx = o.wx, wy = o.wy;
    long at = (long) api.positionInWindow.invokeExact(coords);
    float x = Float.intBitsToFloat((int) (at >> 32)), y = Float.intBitsToFloat((int) at);
    float x2 = x + w, y2 = y + h;
    if (api.localToWindow != null && (w | h) != 0) {
      long far = (long) api.localToWindow.invokeExact(coords, ((long) Float.floatToRawIntBits((float) w) << 32) | (Float.floatToRawIntBits((float) h) & 0xffffffffL));
      x2 = Float.intBitsToFloat((int) (far >> 32));
      y2 = Float.intBitsToFloat((int) far);
    }
    n.l = wx + Math.round(Math.min(x, x2));
    n.t = wy + Math.round(Math.min(y, y2));
    n.r = wx + Math.round(Math.max(x, x2));
    n.b = wy + Math.round(Math.max(y, y2));
    return true;
  }

  /** A node's children in composition order; a virtual node (movable content, a multi-measure layout) stands for its own. */
  private static void kids(Api api, HostState state, Object ln, InspectTree.N into, Origin o, InspectTree.Ctx c, boolean a11y,
      boolean dead) throws Throwable {
    Object vec = api.kidsOuter == null ? api.kidsVector.invokeExact(ln) : api.kidsVector.invokeExact(api.kidsOuter.invokeExact(ln));
    if (vec == null) return;
    int size = (int) api.vecSize.invokeExact(vec);
    if (size == 0) return;
    Object[] content = (Object[]) api.vecContent.invokeExact(vec);
    for (int i = 0; i < size && i < content.length; i++) {
      Object kid = content[i];
      if (kid == null) continue;
      if (api.isVirtual != null && (boolean) api.isVirtual.invokeExact(kid)) kids(api, state, kid, into, o, c, a11y, dead);
      else into.add(node(api, state, kid, o, c, a11y, dead));
    }
  }

  private static String[] modifierNames(Api api, Object ln) throws Throwable {
    Object list = api.modifierInfo.invokeExact(ln);
    if (!(list instanceof List<?> infos) || infos.isEmpty()) return NO_MODS;
    String[] out = new String[infos.size()];
    for (int i = 0; i < out.length; i++) {
      Object m = api.infoModifier.invokeExact((Object) infos.get(i));
      out[i] = m == null ? "?" : SIMPLE_NAMES.get(m.getClass());
    }
    return out;
  }

  private static final String[] NO_MODS = new String[0];

  private static Sem semantics(Api api, Object cfg) throws Throwable {
    Sem s = new Sem();
    if (api.cfgMerging != null && (boolean) api.cfgMerging.invokeExact(cfg)) s.flags |= MERGE;
    if (api.cfgClearing != null && (boolean) api.cfgClearing.invokeExact(cfg)) s.flags |= CLEAR;
    for (Object entry : (Iterable<?>) cfg) {
      Map.Entry<?, ?> e = (Map.Entry<?, ?>) entry;
      Object name = api.keyName.invokeExact((Object) e.getKey());
      String key = String.valueOf(name);
      Object v = e.getValue();
      switch (key) {
        case "TestTag" -> s.testTag = String.valueOf(v);
        case "Role" -> s.role = String.valueOf(v);
        case "Text" -> {
          if (s.text == null) s.text = InspectTree.clip(joined(v));
        }
        case "EditableText" -> {
          s.text = InspectTree.clip(String.valueOf(v));
          s.flags |= EDITABLE;
        }
        case "ContentDescription" -> s.desc = InspectTree.clip(joined(v));
        case "StateDescription" -> s.state = String.valueOf(v);
        case "ToggleableState" -> s.toggle = String.valueOf(v);
        case "PaneTitle" -> s.pane = String.valueOf(v);
        case "Selected" -> s.flags |= Boolean.TRUE.equals(v) ? SEL_TRUE : SEL_FALSE;
        case "Disabled" -> s.flags |= SEM_DISABLED;
        case "Focused" -> {
          if (Boolean.TRUE.equals(v)) s.flags |= SEM_FOCUSED;
        }
        case "Password" -> s.flags |= SEM_PASSWORD;
        case "Heading" -> s.flags |= HEADING;
        case "InvisibleToUser", "HideFromAccessibility" -> s.flags |= HIDDEN;
        case "OnClick" -> s.flags |= CLICK;
        case "OnLongClick" -> s.flags |= LONG_CLICK;
        case "ScrollBy", "VerticalScrollAxisRange", "HorizontalScrollAxisRange" -> s.flags |= SCROLL;
        default -> {
          // in `ui node`
        }
      }
    }
    if ((s.flags & SEM_PASSWORD) != 0 && s.text != null) s.text = "•••";
    return s;
  }

  /** A list value (Text, ContentDescription) as one string, its items joined by a line break. */
  private static String joined(Object v) {
    if (v instanceof List<?> l) {
      if (l.size() == 1) return String.valueOf(l.get(0));
      StringBuilder b = new StringBuilder();
      for (Object o : l) b.append(b.length() == 0 ? "" : "\n").append(o);
      return b.toString();
    }
    return String.valueOf(v);
  }

  /** Forgets nodes that were in no snapshot for a while, so the memo follows the screen. */
  private static void sweep(HostState state, long frame) {
    if (state.memo.size() < 256 || frame - state.sweptAt < 240) return;
    state.sweptAt = frame;
    state.memo.sweep(frame - 240);
  }

  // ---------------------------------------------------------------------------------------------- accessibility fallback

  /** At most this long per snapshot of a screen that is drawing goes into reading a minified app's accessibility nodes. */
  private static final long FALLBACK_BUDGET_NANOS = 1_500_000L;

  /** A read of a host's accessibility nodes under way: it goes on in the next snapshot where the last one stopped. */
  static final class A11yWalk {
    final ArrayList<InspectTree.N> out = new ArrayList<>();
    final java.util.ArrayDeque<A11yLevel> stack = new java.util.ArrayDeque<>();
    final java.util.HashSet<Integer> seen = new java.util.HashSet<>();
    int steps;
  }

  /** One node of a walk whose children are being read: [node] is null for the host itself. */
  private static final class A11yLevel {
    final InspectTree.N node;
    final AccessibilityNodeInfo info;
    int next;

    A11yLevel(InspectTree.N node, AccessibilityNodeInfo info) {
      this.node = node;
      this.info = info;
    }
  }

  /**
   * A host whose layout nodes cannot be read: the nodes Compose publishes to accessibility, which is framework API and
   * so the same in a minified app. Each is an AccessibilityNodeInfo made on request (some microseconds each, a
   * thousand of them several milliseconds), so while the app is drawing a read takes FALLBACK_BUDGET_NANOS a snapshot
   * and goes on in the next one; the tree has the last complete read meanwhile, marked stale. A host's first read, and
   * any read of a still screen, is done in one go.
   */
  private static void fallback(View host, InspectTree.N n, HostInfo info, HostState state, InspectTree.Ctx c, boolean a11y) {
    AccessibilityNodeProvider p;
    try {
      p = host.getAccessibilityNodeProvider();
    } catch (RuntimeException e) {
      p = null;
    }
    if (p == null) {
      info.source = "none";
      return;
    }
    info.source = "accessibility";
    if (state.a11yFrame != c.snap.frame || state.a11yNodes == null) {
      try {
        if (state.a11yWalk == null) {
          A11yWalk w = new A11yWalk();
          AccessibilityNodeInfo root = p.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
          if (root != null) w.stack.push(new A11yLevel(null, root));
          state.a11yWalk = w;
        }
        long deadline = state.a11yNodes == null ? Long.MAX_VALUE : c.deadline(FALLBACK_BUDGET_NANOS);
        if (virtual(p, state.a11yWalk, deadline, a11y)) {
          state.a11yNodes = state.a11yWalk.out;
          state.a11yFrame = c.snap.frame;
          state.a11yWalk = null;
        }
      } catch (RuntimeException e) {
        state.a11yWalk = null;
        if (state.a11yNodes == null) state.a11yNodes = new ArrayList<>();
        info.reason = info.reason + "; its accessibility nodes threw " + e;
      }
      if (state.a11yWalk != null) {
        info.stale = true;
        c.snap.namesPending = true;  // so the next snapshot is a new capture, which goes on
      }
    }
    for (InspectTree.N k : state.a11yNodes) {
      n.add(k);
      c.snap.nodes += count(k);
    }
  }

  /**
   * The nodes a view that is not Compose's answers for itself (a chart's bars, a Flutter app's whole screen), over its
   * child views, under the ids `nodes tree ids` gives them. A box that says and does nothing is looked through by `ui at`.
   */
  static void provided(View v, InspectTree.N n, InspectTree.Ctx c) {
    try {
      AccessibilityNodeProvider p = v.getAccessibilityNodeProvider();
      AccessibilityNodeInfo root = p == null ? null : p.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
      if (root == null) return;
      A11yWalk w = new A11yWalk();
      w.stack.push(new A11yLevel(null, root));
      virtual(p, w, Long.MAX_VALUE, true);
      for (InspectTree.N k : w.out) {
        asVirtual(k, n.id);
        n.add(k);
        c.snap.nodes += count(k);
      }
    } catch (RuntimeException | LinkageError e) {
      note(c, "a view: " + v.getClass().getName() + " threw as its accessibility nodes were read (" + e + ")");
    }
  }

  private static void asVirtual(InspectTree.N n, int hostId) {
    n.type = InspectTree.VIRTUAL;
    n.hostId = hostId;
    if (n.sem.text == null && n.sem.desc == null && (n.sem.flags & (CLICK | LONG_CLICK | EDITABLE | SCROLL)) == 0) n.flags |= InspectTree.BARE;
    if (n.kids != null) for (InspectTree.N k : n.kids) asVirtual(k, hostId);
  }

  private static int count(InspectTree.N n) {
    int total = 1;
    if (n.kids != null) for (InspectTree.N k : n.kids) total += count(k);
    return total;
  }

  /** Goes on with a read of the provider's nodes; false when the deadline came first. */
  private static boolean virtual(AccessibilityNodeProvider p, A11yWalk w, long deadline, boolean a11y) {
    Rect r = new Rect();
    while (!w.stack.isEmpty()) {
      A11yLevel level = w.stack.peek();
      if (level.next >= level.info.getChildCount()) {
        w.stack.pop();
        continue;
      }
      if ((++w.steps & 7) == 0 && System.nanoTime() > deadline) return false;
      int id = AccessibilityNodeInfo.getVirtualDescendantId(level.info.getChildId(level.next++));
      // A child that is a view of its own (an AndroidView's holder) has no virtual id: the host's views follow the nodes.
      if (id == AccessibilityNodeProvider.HOST_VIEW_ID || !w.seen.add(id)) continue;
      AccessibilityNodeInfo i = p.createAccessibilityNodeInfo(id);
      if (i == null) continue;
      InspectTree.N n = virtualNode(i, id, r, a11y);
      if (level.node == null) w.out.add(n);
      else level.node.add(n);
      w.stack.push(new A11yLevel(n, i));
    }
    return true;
  }

  private static InspectTree.N virtualNode(AccessibilityNodeInfo i, int id, Rect r, boolean a11y) {
    InspectTree.N n = new InspectTree.N();
    n.type = InspectTree.COMPOSE;
    n.id = id;
    i.getBoundsInScreen(r);
    n.l = r.left;
    n.t = r.top;
    n.r = r.right;
    n.b = r.bottom;
    if (a11y) n.flags |= InspectTree.A11Y;
    Sem s = new Sem();
    n.sem = s;
    CharSequence cls = i.getClassName();
    if (cls != null && !"android.view.View".contentEquals(cls)) s.role = cls.toString();  // what Compose makes of a Role
    if (i.getText() != null && i.getText().length() > 0) s.text = i.isPassword() ? "•••" : InspectTree.clip(i.getText());
    if (i.getContentDescription() != null && i.getContentDescription().length() > 0) s.desc = InspectTree.clip(i.getContentDescription());
    if (i.getStateDescription() != null) s.state = i.getStateDescription().toString();
    String res = i.getViewIdResourceName();
    if (res != null && !res.isEmpty()) s.testTag = res;  // with testTagsAsResourceId only
    if (i.isClickable()) s.flags |= CLICK;
    if (i.isLongClickable()) s.flags |= LONG_CLICK;
    if (!i.isEnabled()) s.flags |= SEM_DISABLED;
    if (i.isFocused()) s.flags |= SEM_FOCUSED;
    if (i.isEditable()) s.flags |= EDITABLE;
    if (i.isPassword()) s.flags |= SEM_PASSWORD;
    if (i.isHeading()) s.flags |= HEADING;
    if (i.isScrollable()) s.flags |= SCROLL;
    if (i.isSelected()) s.flags |= SEL_TRUE;
    if (i.isCheckable()) s.toggle = i.isChecked() ? "On" : "Off";
    return n;
  }

  // ---------------------------------------------------------------------------------------------- `ui node` for a layout node

  /** The layout node with this id under [roots], with its host view; null when there is none. Main thread. */
  static Object[] find(List<View> roots, int id) {
    for (View r : roots) {
      Object[] hit = find(r, id);
      if (hit != null) return hit;
    }
    return null;
  }

  private static Object[] find(View v, int id) {
    if (ViewTree.isCompose(v)) {
      Api api = api(v);
      if (api.missing == null) {
        try {
          Object ln = find(api, api.root.invokeExact((Object) v), id);
          if (ln != null) return new Object[] {v, ln};
        } catch (Throwable e) {
          // not readable: not found here
        }
      }
    }
    if (v instanceof android.view.ViewGroup g) {
      for (int i = 0; i < g.getChildCount(); i++) {
        Object[] hit = find(g.getChildAt(i), id);
        if (hit != null) return hit;
      }
    }
    return null;
  }

  private static Object find(Api api, Object ln, int id) throws Throwable {
    if (ln == null) return null;
    if (api.id(ln) == id) return ln;
    Object vec = api.kidsOuter == null ? api.kidsVector.invokeExact(ln) : api.kidsVector.invokeExact(api.kidsOuter.invokeExact(ln));
    if (vec == null) return null;
    int size = (int) api.vecSize.invokeExact(vec);
    Object[] content = (Object[]) api.vecContent.invokeExact(vec);
    for (int i = 0; i < size && i < content.length; i++) {
      Object hit = find(api, content[i], id);
      if (hit != null) return hit;
    }
    return null;
  }

  /** Everything `ui node cN` says about a layout node. Main thread. */
  static void details(JsonOut j, View host, Object ln, InspectTree.Ctx c) throws Throwable {
    Api api = api(host);
    HostState state = state(host);
    Origin o = origin(api, host, api.root.invokeExact((Object) host));
    // The light attributes, as the tree has them (the node alone: its children are in the tree).
    InspectTree.N light = shallow(api, state, ln, o, c);
    j.kv("id", light.key()).kv("type", "compose");
    j.ints("bounds", light.l, light.t, light.r, light.b);
    j.ints("size", (int) api.width.invokeExact(ln), (int) api.height.invokeExact(ln));
    j.kv("placed", (light.flags & InspectTree.UNPLACED) == 0).kv("attached", (light.flags & InspectTree.DETACHED) == 0);
    if (light.z != 0f) j.kv("z", light.z);
    j.kv("host", "v" + InspectTree.id(host));
    Field policy = field(api.layoutNode, "measurePolicy");
    if (policy != null) {
      Object p = policy.get(ln);
      if (p != null) j.kv("measurePolicy", p.getClass().getName());
    }
    j.key("modifiers").arr();
    if (api.modifierInfo != null && api.infoModifier != null) {
      Object list = api.modifierInfo.invokeExact(ln);
      if (list instanceof List<?> infos) {
        for (Object info : infos) {
          Object m = api.infoModifier.invokeExact((Object) info);
          int[] at = null;
          if (api.infoCoordinates != null && api.coordsSize != null && (light.flags & InspectTree.DETACHED) == 0) {
            // Where this modifier's own box is: the chain from here on (what it wraps) is laid out inside it.
            Object coords = api.infoCoordinates.invokeExact((Object) info);
            if (coords != null) {
              long size = (long) api.coordsSize.invokeExact(coords);
              InspectTree.N box = new InspectTree.N();
              box(api, coords, (int) (size >> 32), (int) size, o, box);
              at = new int[] {box.l, box.t, box.r, box.b};
            }
          }
          modifier(j, api, m, at);
        }
      }
    }
    j.endArr();
    if (api.semanticsConfig != null && (light.flags & InspectTree.DETACHED) == 0) {
      Object cfg = api.semanticsConfig.invokeExact(ln);
      if (cfg != null) {
        j.key("semantics");
        semantics(api, cfg).json(j, true);
        j.key("semanticsProperties").obj();
        for (Object entry : (Iterable<?>) cfg) {
          Map.Entry<?, ?> e = (Map.Entry<?, ?>) entry;
          Object name = api.keyName.invokeExact((Object) e.getKey());
          String key = String.valueOf(name).replace("\"", "'");
          Object v = e.getValue();
          if (key.equals("Password") || (light.sem != null && (light.sem.flags & SEM_PASSWORD) != 0 && (key.equals("Text") || key.equals("EditableText") || key.equals("InputText")))) {
            j.kv(key, "•••");
          } else if (v != null && api.actionLabel != null && v.getClass().getName().endsWith("AccessibilityAction")) {
            Object label = api.actionLabel.invokeExact(v);
            j.kv(key, label == null ? "action" : "action: " + label);
          } else {
            j.kv(key, InspectTree.brief(v));
          }
        }
        j.endObj();
      }
    }
    state.calls.details(j, host, api, light.id);
  }

  private static InspectTree.N shallow(Api api, HostState state, Object ln, Origin o, InspectTree.Ctx c) throws Throwable {
    // node() with no children: the same reads, so the same numbers as the tree's.
    InspectTree.N n = new InspectTree.N();
    n.type = InspectTree.COMPOSE;
    n.id = api.id(ln);
    int w = (int) api.width.invokeExact(ln), h = (int) api.height.invokeExact(ln);
    boolean attached = api.attached == null || (boolean) api.attached.invokeExact(ln);
    boolean placed = api.placed == null || (boolean) api.placed.invokeExact(ln);
    if (!attached) n.flags |= InspectTree.DETACHED;
    if (!placed) n.flags |= InspectTree.UNPLACED;
    if (attached) {
      box(api, api.coordinates.invokeExact(ln), w, h, o, n);
      if (api.semanticsConfig != null) {
        Object cfg = api.semanticsConfig.invokeExact(ln);
        if (cfg != null) n.sem = semantics(api, cfg);
      }
    }
    if (api.zIndex != null) n.z = (float) api.zIndex.invokeExact(ln);
    return n;
  }

  /** A modifier element with the values Compose's own inspector interface gives (InspectableValue), when it has them. */
  private static void modifier(JsonOut j, Api api, Object m, int[] bounds) {
    j.obj();
    if (m == null) {
      j.kv("name", "?").endObj();
      return;
    }
    j.kv("name", SIMPLE_NAMES.get(m.getClass())).kv("class", m.getClass().getName());
    if (bounds != null) j.ints("bounds", bounds);
    if (api.inspectable != null && api.inspectable.isInstance(m)) {
      try {
        Object fallback = api.nameFallback.invoke(m);
        if (fallback != null) j.kv("inspectorName", String.valueOf(fallback));
        Object value = api.valueOverride.invoke(m);
        if (value != null) j.kv("value", value(value));
        Object elements = api.inspectableElements.invoke(m);
        java.util.Iterator<?> it = (java.util.Iterator<?>) elements.getClass().getMethod("iterator").invoke(elements);
        boolean any = false;
        while (it.hasNext()) {
          Object el = it.next();
          if (!any) j.key("values").obj();
          any = true;
          j.kv(String.valueOf(api.elementName.invoke(el)).replace("\"", "'"), value(api.elementValue.invoke(el)));
        }
        if (any) j.endObj();
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        j.kv("valuesNote", "unavailable: " + (e.getCause() != null ? e.getCause() : e));
      }
    } else {
      j.kv("valuesNote", "this modifier does not describe itself (InspectableValue)");
    }
    j.endObj();
  }

  /** A value as a short string: a lambda by its class, anything else by its own toString. */
  static String value(Object v) {
    if (v == null) return "null";
    Class<?> c = v.getClass();
    if (c.isSynthetic() || c.getName().contains("$$Lambda") || c.getName().contains("$lambda") || c.getName().contains("ExternalSyntheticLambda")
        || isFunction(v)) {
      return "λ " + c.getName();
    }
    if (v instanceof Object[] a) return InspectTree.clip(java.util.Arrays.toString(a));
    return InspectTree.brief(v);
  }

  private static boolean isFunction(Object v) {
    for (Class<?> i : v.getClass().getInterfaces()) {
      if (i.getName().startsWith("kotlin.jvm.functions.Function")) return true;
    }
    return false;
  }
}
