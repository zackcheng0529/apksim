package dev.apksim;

import android.content.res.Resources;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.TextView;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The `ui tree` snapshot's model and its View half (docs/ui-inspection.md is the format's contract): every window,
 * every view, and inside each Compose host the layout nodes InspectCompose reads.
 *
 * <p>Two steps, so that a client following the screen costs the main thread as little as possible: {@link #capture}
 * runs there and only copies what it reads into plain {@link N} objects (numbers, strings the app will not change, and
 * names looked up once and cached); {@link #json} turns them into text on the caller's thread. Nothing here changes a
 * view: an id is a number kept beside it (WeakIds).
 */
final class InspectTree {
  private InspectTree() {}

  static final int CLICKABLE = 1, LONG_CLICKABLE = 1 << 1, ON_CLICK = 1 << 2, FOCUSABLE = 1 << 3, FOCUSED = 1 << 4,
      DISABLED = 1 << 5, SELECTED = 1 << 6, A11Y = 1 << 7, UNPLACED = 1 << 8, INTEROP = 1 << 9, PASSWORD = 1 << 10,
      WINDOW_FOCUS = 1 << 11, REPORTED = 1 << 12, A11Y_HOST = 1 << 13, DETACHED = 1 << 14,
      /** A view group that draws nothing itself and takes no click: the hit test looks through it. */
      BARE = 1 << 15;

  static final byte WINDOW = 0, VIEW = 1, COMPOSE = 2, VIRTUAL = 3;

  /** One node of a snapshot. Written on the main thread during capture, then never again. */
  static final class N {
    byte type;
    /** Window and view: the (root) view's number (InspectTree.id); Compose: the layout node's semantics id; virtual: its id with its view's provider. */
    int id;
    Class<?> cls;
    int l, t, r, b;
    int flags;
    int visibility;
    float alpha = 1, tx, ty, z, elevation, sx = 1, sy = 1, rot;
    String resId, layout, text, desc, hint;
    // A window.
    String title, activity, state;
    int windowType;
    // A Compose layout node.
    String[] mods;
    InspectCompose.Sem sem;
    int call;
    String name, src;
    /** On a Compose root node: its host view's id (the accessibility node it shares). On a virtual node: the view's that answers for it. */
    int hostId;
    /** On a view that hosts Compose: what was read there. */
    InspectCompose.HostInfo host;
    ArrayList<N> kids;

    void add(N kid) {
      if (kids == null) kids = new ArrayList<>(4);
      kids.add(kid);
    }

    String key() {
      return type == VIRTUAL ? "v" + hostId + ":" + id : (type == WINDOW ? "w" : type == VIEW ? "v" : "c") + id;
    }
  }

  /** A whole snapshot. */
  static final class Snapshot {
    long rev;
    long frame;
    int width, height;
    float density;
    String activity;
    final ArrayList<N> windows = new ArrayList<>();
    int nodes, composeNodes;
    /** Whether windows that are not shown have their views too. */
    boolean all;
    long captureNanos;
    String names, counts, namesReason, countsReason;
    boolean namesPending;
    /** What this snapshot could not read, each "what: why". */
    final ArrayList<String> unavailable = new ArrayList<>();
  }

  /** State of one capture. Main thread. */
  static final class Ctx {
    final Snapshot snap;
    final Rect rect = new Rect();
    final IdentityHashMap<View, Boolean> interop = new IdentityHashMap<>();
    /**
     * Whether the app is drawing frames: the slow parts (naming composables, a minified app's accessibility nodes) then
     * stop at their budget and go on in the next snapshot. A still screen has no frame to hold up, so they finish.
     */
    final boolean budgeted;
    private long deadline;

    Ctx(Snapshot snap, boolean budgeted) {
      this.snap = snap;
      this.budgeted = budgeted;
    }

    /** When the slow parts of this capture must stop: [budgetNanos] after the first of them began. */
    long deadline(long budgetNanos) {
      if (!budgeted) return Long.MAX_VALUE;
      if (deadline == 0) deadline = System.nanoTime() + budgetNanos;
      return deadline;
    }
  }

  /**
   * Views by number. Not the framework's accessibility view id, which would need no table: every window's root view
   * has the same one (ROOT_ITEM_ID). Main thread.
   */
  private static final WeakIds VIEW_IDS = new WeakIds();

  /** The number of a view in ids ("v12"; its window, when it is a root, is "w12"), the same for as long as it lives. */
  static int id(View v) {
    return VIEW_IDS.of(v);
  }

  // Resource names by id: the same for the life of the process (one app), read on the main thread on first sight.
  private static final ConcurrentHashMap<Integer, String> ID_NAMES = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> LAYOUT_NAMES = new ConcurrentHashMap<>();
  private static final String NONE = "";

  static String idName(View v) {
    int id = v.getId();
    if (id == View.NO_ID) return null;
    String n = ID_NAMES.get(id);
    if (n == null) {
      try {
        n = id > 0 ? v.getResources().getResourceName(id) : null;
      } catch (Resources.NotFoundException | NullPointerException e) {
        n = null;
      }
      if (n == null) n = "0x" + Integer.toHexString(id);  // a generated id (View.generateViewId) has no name
      ID_NAMES.put(id, n);
    }
    return n;
  }

  /** The layout resource a view was inflated from (View.getSourceLayoutResId, which the framework records), or null. */
  static String layoutName(View v, boolean full) {
    int id;
    try {
      id = v.getSourceLayoutResId();
    } catch (RuntimeException | LinkageError e) {
      return null;
    }
    if (id == 0) return null;
    if (full) {
      try {
        return v.getResources().getResourceName(id);
      } catch (Resources.NotFoundException | NullPointerException e) {
        return "0x" + Integer.toHexString(id);
      }
    }
    String n = LAYOUT_NAMES.get(id);
    if (n == null) {
      try {
        n = v.getResources().getResourceEntryName(id);
      } catch (Resources.NotFoundException | NullPointerException e) {
        n = "0x" + Integer.toHexString(id);
      }
      LAYOUT_NAMES.put(id, n);
    }
    return n;
  }

  // ---------------------------------------------------------------------------------------------- capture

  /** Every window, bottom to top, with its views. Main thread. */
  static void capture(List<View> roots, Ctx c) {
    List<View> reported = AccessibleWindows.reported(roots);
    for (View root : roots) {
      N w = new N();
      w.type = WINDOW;
      w.id = id(root);
      w.cls = root.getClass();
      int[] at = Host.screenPosition(root);
      w.l = at[0];
      w.t = at[1];
      w.r = at[0] + root.getWidth();
      w.b = at[1] + root.getHeight();
      w.visibility = root.getVisibility();
      if (root.hasWindowFocus()) w.flags |= WINDOW_FOCUS;
      if (reported.contains(root)) w.flags |= REPORTED;
      if (root.getLayoutParams() instanceof WindowManager.LayoutParams lp) {
        w.windowType = lp.type;
        CharSequence title = lp.getTitle();
        if (title != null && title.length() > 0) w.title = title.toString();
      }
      String owner = ViewTree.owner(root);  // "Name{resumed}"
      if (owner != null) {
        int brace = owner.indexOf('{');
        w.activity = brace < 0 ? owner : owner.substring(0, brace);
        w.state = brace < 0 ? null : owner.substring(brace + 1, owner.length() - 1);
      }
      c.snap.nodes++;
      // A window that is not shown (a stopped activity's) is listed without its views, unless asked for (`ui tree all`):
      // nothing in it is on the screen, and reading it would cost every snapshot as much as the screen itself.
      if (w.visibility == View.VISIBLE || c.snap.all) w.add(view(root, c, true));
      c.snap.windows.add(w);
    }
  }

  /**
   * What the tree says of one view; the flags. Apart from view(), so that a view whose own getters throw (an app's
   * getText, isEnabled...) is one node with what was read until then, not a failed snapshot.
   */
  private static int read(View v, N n, Ctx c, boolean a11y) {
    v.getBoundsOnScreen(c.rect);
    n.l = c.rect.left;
    n.t = c.rect.top;
    n.r = c.rect.right;
    n.b = c.rect.bottom;
    n.visibility = v.getVisibility();
    a11y &= n.visibility == View.VISIBLE;
    int f = a11y ? A11Y : 0;
    if (v.isClickable()) f |= CLICKABLE;
    else if (v instanceof ViewGroup && v.willNotDraw() && !v.isLongClickable() && v.getBackground() == null) f |= BARE;
    if (v.isLongClickable()) f |= LONG_CLICKABLE;
    if (v.hasOnClickListeners()) f |= ON_CLICK;
    if (v.isFocusable()) f |= FOCUSABLE;
    if (v.isFocused()) f |= FOCUSED;
    if (!v.isEnabled()) f |= DISABLED;
    if (v.isSelected()) f |= SELECTED;
    n.alpha = v.getAlpha();
    n.tx = v.getTranslationX();
    n.ty = v.getTranslationY();
    n.elevation = v.getElevation();
    n.z = n.elevation + v.getTranslationZ();
    n.sx = v.getScaleX();
    n.sy = v.getScaleY();
    n.rot = v.getRotation();
    n.resId = idName(v);
    n.layout = layoutName(v, false);
    CharSequence d = v.getContentDescription();
    if (d != null && d.length() > 0) n.desc = clip(d);
    if (v instanceof TextView tv) {
      CharSequence text = tv.getText();
      if (text != null && text.length() > 0) {
        if (tv.getTransformationMethod() instanceof android.text.method.PasswordTransformationMethod) {
          f |= PASSWORD;  // never the characters, as `nodes`
          n.text = "•••";
        } else {
          n.text = clip(text);
        }
      }
      CharSequence hint = tv.getHint();
      if (hint != null && hint.length() > 0) n.hint = clip(hint);
    }
    return f;
  }

  /** A view and everything under it. [a11y]: every ancestor is visible, so `nodes` reports it if it is visible too. */
  static N view(View v, Ctx c, boolean a11y) {
    N n = new N();
    n.type = VIEW;
    n.id = id(v);
    n.cls = v.getClass();
    c.snap.nodes++;
    int f;
    try {
      f = read(v, n, c, a11y);
    } catch (RuntimeException | LinkageError e) {
      f = n.flags;
      InspectCompose.note(c, "a view: " + v.getClass().getName() + " threw while it was read (" + e + ")");
    }
    a11y &= n.visibility == View.VISIBLE;
    n.flags = f;
    if (ViewTree.isCompose(v)) {
      InspectCompose.host(v, n, c, a11y);
      // What the host holds beside its nodes: the holders of its AndroidViews are under the nodes that own them; anything
      // else (a ripple container, a layer container on old APIs) follows as plain views.
      if (v instanceof ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) {
          View kid = g.getChildAt(i);
          if (c.interop.containsKey(kid) || holdsOnlyInterop(kid, c)) continue;
          n.add(view(kid, c, a11y));
        }
      }
    } else if (v instanceof ViewGroup g) {
      int count = g.getChildCount();
      if (count > 0) n.kids = new ArrayList<>(count);
      for (int i = 0; i < count; i++) n.kids.add(view(g.getChildAt(i), c, a11y));
    }
    if (a11y && !ViewTree.isCompose(v)) InspectCompose.provided(v, n, c);
    return n;
  }

  /** Compose's AndroidViewsHandler: a child of the host whose own children are all AndroidView holders already shown. */
  private static boolean holdsOnlyInterop(View v, Ctx c) {
    if (!(v instanceof ViewGroup g) || !v.getClass().getName().endsWith("AndroidViewsHandler")) return false;
    for (int i = 0; i < g.getChildCount(); i++) {
      if (!c.interop.containsKey(g.getChildAt(i))) return false;
    }
    return true;
  }

  static final int TEXT_LIMIT = 300;

  /** A node's text in the tree: at most TEXT_LIMIT characters (`ui node` has all of it). */
  static String clip(CharSequence s) {
    if (s.length() <= TEXT_LIMIT) return s.toString();
    return s.subSequence(0, TEXT_LIMIT) + "…";
  }

  // ---------------------------------------------------------------------------------------------- JSON

  private static final ClassValue<String> CLASS_NAMES = new ClassValue<>() {
    @Override
    protected String computeValue(Class<?> type) {
      return type.getName();
    }
  };

  /** The whole tree. [since]: the revision the asker has a tree for already, or -1 (HostInfo.json). */
  static String json(Snapshot s, long since) {
    JsonOut j = new JsonOut(Math.max(4096, s.nodes * 260));
    j.obj();
    head(j, s);
    j.key("windows").arr();
    for (N w : s.windows) node(j, w, true, since);
    j.endArr().endObj();
    return j.toString();
  }

  static void head(JsonOut j, Snapshot s) {
    j.kv("rev", s.rev).kv("frame", s.frame);
    j.key("display").obj().kv("width", s.width).kv("height", s.height).kv("density", s.density).endObj();
    if (s.activity != null) j.kv("activity", s.activity);
    j.kv("nodes", s.nodes);
    j.key("compose").obj().kv("names", s.names);
    if (s.namesReason != null) j.kv("namesNote", s.namesReason);
    if (s.namesPending) j.kv("namesPending", true);
    j.kv("recompositions", s.counts);
    if (s.countsReason != null) j.kv("recompositionsNote", s.countsReason);
    j.endObj();
    if (!s.unavailable.isEmpty()) {
      j.key("unavailable").arr();
      for (String u : s.unavailable) j.str(u);
      j.endArr();
    }
  }

  /** One node; with [deep], its children too. Only what differs from a plain, visible, enabled node is written. */
  static void node(JsonOut j, N n, boolean deep, long since) {
    j.obj();
    j.kv("id", n.key());
    j.kv("type", n.type == WINDOW ? "window" : n.type == VIEW ? "view" : n.type == COMPOSE ? "compose" : "virtual");
    if (n.cls != null) j.kv("class", CLASS_NAMES.get(n.cls));
    if (n.resId != null) j.kv("resId", n.resId);
    j.ints("bounds", n.l, n.t, n.r, n.b);
    if (n.type == COMPOSE) {
      if ((n.flags & UNPLACED) != 0) j.kv("placed", false);
      if ((n.flags & DETACHED) != 0) j.kv("attached", false);
    } else if (n.visibility != View.VISIBLE) {
      j.kv("visibility", n.visibility == View.INVISIBLE ? "invisible" : "gone");
    }
    if (n.type == WINDOW) {
      if ((n.flags & WINDOW_FOCUS) != 0) j.kv("focused", true);
      j.kv("windowType", n.windowType);
      if (n.title != null) j.kv("title", n.title);
      if (n.activity != null) j.kv("activity", n.activity);
      if (n.state != null) j.kv("state", n.state);
      if ((n.flags & REPORTED) != 0) j.kv("accessible", true);
    } else {
      if (n.alpha != 1f) j.kv("alpha", n.alpha);
      if (n.tx != 0f || n.ty != 0f) j.floats("translation", n.tx, n.ty);
      if (n.z != 0f) j.kv("z", n.z);
      if (n.elevation != 0f) j.kv("elevation", n.elevation);
      if (n.sx != 1f || n.sy != 1f) j.floats("scale", n.sx, n.sy);
      if (n.rot != 0f) j.kv("rotation", n.rot);
      int f = n.flags;
      if ((f & CLICKABLE) != 0) j.kv("clickable", true);
      if ((f & LONG_CLICKABLE) != 0) j.kv("longClickable", true);
      if ((f & ON_CLICK) != 0) j.kv("onClick", true);
      if ((f & FOCUSABLE) != 0) j.kv("focusable", true);
      if ((f & FOCUSED) != 0) j.kv("focused", true);
      if ((f & DISABLED) != 0) j.kv("enabled", false);
      if ((f & SELECTED) != 0) j.kv("selected", true);
      if ((f & PASSWORD) != 0) j.kv("password", true);
      if ((f & INTEROP) != 0) j.kv("interop", true);
      if (n.text != null) j.kv("text", n.text);
      if (n.hint != null) j.kv("hint", n.hint);
      if (n.desc != null) j.kv("desc", n.desc);
      if (n.layout != null) j.kv("layout", n.layout);
      if (n.type == COMPOSE) {
        if (n.name != null) j.kv("name", n.name);
        if (n.src != null) j.kv("src", n.src);
        if (n.call != 0) j.kv("call", "g" + n.call);
        if (n.mods != null && n.mods.length > 0) {
          j.key("modifiers").arr();
          for (String m : n.mods) j.str(m);
          j.endArr();
        }
      }
      if (n.sem != null) n.sem.json(j, false);
      if ((f & A11Y) != 0) j.kv("a11y", (f & A11Y_HOST) != 0 ? "v" + n.hostId : n.key());
      if (n.host != null && deep) n.host.json(j, since);
    }
    if (deep && n.kids != null) {
      j.key("children").arr();
      for (N k : n.kids) node(j, k, true, since);
      j.endArr();
    }
    j.endObj();
  }

  // ---------------------------------------------------------------------------------------------- hit test

  /** The deepest nodes of a snapshot at a screen point, the one drawn on top first; each with its ancestors' ids. */
  static String hit(Snapshot s, int x, int y, int limit) {
    ArrayList<N[]> hits = new ArrayList<>();
    ArrayList<N> path = new ArrayList<>();
    for (int i = s.windows.size() - 1; i >= 0; i--) {
      N w = s.windows.get(i);
      if (w.visibility != View.VISIBLE || !inside(w, x, y)) continue;
      path.add(w);
      int before = hits.size();
      for (N k : drawOrder(w.kids)) hit(k, x, y, path, hits, limit);
      path.remove(path.size() - 1);
      // A window that takes the point hides the ones under it; one with nothing there (a popup's empty margin) does not.
      if (hits.size() > before) break;
    }
    JsonOut j = new JsonOut(1024);
    j.obj().kv("rev", s.rev).ints("point", x, y);
    if (hits.isEmpty()) return j.key("id").str(null).endObj().toString();
    // The frontmost node there, looking through groups that draw nothing and take no click (a full-screen container
    // laid over the content, as Compose's holder of AndroidViews is, would otherwise answer for everything under it).
    int pick = 0;
    for (int i = 0; i < hits.size(); i++) {
      N[] h = hits.get(i);
      if ((h[h.length - 1].flags & BARE) == 0) {
        pick = i;
        break;
      }
    }
    N[] top = hits.remove(pick);
    hits.add(0, top);
    j.kv("id", top[top.length - 1].key());
    j.key("path").arr();
    for (N p : top) j.str(p.key());
    j.endArr();
    j.key("node");
    node(j, top[top.length - 1], false, -1);
    if (hits.size() > 1) {
      j.key("others").arr();
      for (int i = 1; i < hits.size(); i++) {
        N[] h = hits.get(i);
        j.obj().kv("id", h[h.length - 1].key());
        j.key("path").arr();
        for (N p : h) j.str(p.key());
        j.endArr().endObj();
      }
      j.endArr();
    }
    return j.endObj().toString();
  }

  private static boolean inside(N n, int x, int y) {
    return x >= n.l && x < n.r && y >= n.t && y < n.b;
  }

  /**
   * Depth first, front to back: a node is a hit when the point is inside it and inside none of its children. Children
   * outside their parent's box are not looked at (a list's rows scrolled out of it would otherwise be found under
   * whatever covers them).
   */
  private static void hit(N n, int x, int y, ArrayList<N> path, ArrayList<N[]> hits, int limit) {
    if (hits.size() >= limit) return;
    if (n.type == VIEW && n.visibility != View.VISIBLE) return;
    if (n.type == COMPOSE && (n.flags & (UNPLACED | DETACHED)) != 0) return;
    if (!inside(n, x, y)) return;
    path.add(n);
    int before = hits.size();
    for (N k : drawOrder(n.kids)) hit(k, x, y, path, hits, limit);
    if (hits.size() == before) hits.add(path.toArray(new N[0]));
    path.remove(path.size() - 1);
  }

  /** Children front to back: by z, then the later child on top. */
  private static List<N> drawOrder(ArrayList<N> kids) {
    if (kids == null) return List.of();
    ArrayList<N> out = new ArrayList<>(kids);
    java.util.Collections.reverse(out);
    boolean anyZ = false;
    for (N k : out) anyZ |= k.z != 0f;
    if (anyZ) out.sort((p, q) -> Float.compare(q.z, p.z));  // stable: equal z keeps the reversed order
    return out;
  }

  /** The node with this id in a snapshot, or null. */
  static N find(Snapshot s, String key) {
    for (N w : s.windows) {
      N n = find(w, key);
      if (n != null) return n;
    }
    return null;
  }

  private static N find(N n, String key) {
    if (n.key().equals(key)) return n;
    if (n.kids != null) {
      for (N k : n.kids) {
        N r = find(k, key);
        if (r != null) return r;
      }
    }
    return null;
  }

  // ---------------------------------------------------------------------------------------------- `ui node` for a view

  /** The view with this accessibility view id, or null. Main thread. */
  static View findView(List<View> roots, int id) {
    for (View r : roots) {
      View v = findView(r, id);
      if (v != null) return v;
    }
    return null;
  }

  private static View findView(View v, int id) {
    if (id(v) == id) return v;
    if (v instanceof ViewGroup g) {
      for (int i = 0; i < g.getChildCount(); i++) {
        View r = findView(g.getChildAt(i), id);
        if (r != null) return r;
      }
    }
    return null;
  }

  /** Everything `ui node vN` says about a view: what Layout Inspector's attributes panel shows. Main thread. */
  static void viewDetails(JsonOut j, View v) {
    Rect r = new Rect();
    v.getBoundsOnScreen(r);
    j.kv("id", "v" + id(v)).kv("type", "view").kv("class", v.getClass().getName());
    j.key("classes").arr();
    for (Class<?> k = v.getClass().getSuperclass(); k != null && k != Object.class; k = k.getSuperclass()) j.str(k.getName());
    j.endArr();
    String id = idName(v);
    if (id != null) j.kv("resId", id);
    String layout = layoutName(v, true);
    if (layout != null) j.kv("layout", layout);
    j.ints("bounds", r.left, r.top, r.right, r.bottom);
    j.ints("frame", v.getLeft(), v.getTop(), v.getRight(), v.getBottom());
    j.ints("measured", v.getMeasuredWidth(), v.getMeasuredHeight());
    j.ints("padding", v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), v.getPaddingBottom());
    j.ints("scroll", v.getScrollX(), v.getScrollY());
    j.ints("minimumSize", v.getMinimumWidth(), v.getMinimumHeight());
    j.kv("visibility", v.getVisibility() == View.VISIBLE ? "visible" : v.getVisibility() == View.INVISIBLE ? "invisible" : "gone");
    j.kv("shown", v.isShown());
    j.key("transform").obj().kv("alpha", v.getAlpha()).floats("translation", v.getTranslationX(), v.getTranslationY(), v.getTranslationZ())
        .floats("scale", v.getScaleX(), v.getScaleY()).floats("rotation", v.getRotationX(), v.getRotationY(), v.getRotation())
        .floats("pivot", v.getPivotX(), v.getPivotY()).kv("elevation", v.getElevation()).endObj();
    layoutParams(j, v.getLayoutParams(), v);
    j.key("background");
    drawable(j, v.getBackground(), v);
    j.key("foreground");
    drawable(j, v.getForeground(), v);
    j.key("flags").obj().kv("clickable", v.isClickable()).kv("longClickable", v.isLongClickable()).kv("onClick", v.hasOnClickListeners())
        .kv("contextClickable", v.isContextClickable()).kv("focusable", v.isFocusable()).kv("focusableInTouchMode", v.isFocusableInTouchMode())
        .kv("focused", v.isFocused()).kv("enabled", v.isEnabled()).kv("selected", v.isSelected()).kv("activated", v.isActivated())
        .kv("pressed", v.isPressed()).kv("hovered", v.isHovered()).kv("laidOut", v.isLaidOut()).kv("attached", v.isAttachedToWindow())
        .kv("layoutRequested", v.isLayoutRequested()).kv("dirty", v.isDirty()).kv("clipToOutline", v.getClipToOutline())
        .kv("fitsSystemWindows", v.getFitsSystemWindows()).kv("hasOverlappingRendering", v.hasOverlappingRendering())
        .kv("importantForAccessibility", v.isImportantForAccessibility()).kv("keepScreenOn", v.getKeepScreenOn())
        .kv("layoutDirection", v.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? "rtl" : "ltr")
        .kv("layerType", v.getLayerType() == View.LAYER_TYPE_NONE ? "none" : v.getLayerType() == View.LAYER_TYPE_SOFTWARE ? "software" : "hardware");
    if (v instanceof ViewGroup g) j.kv("clipChildren", g.getClipChildren()).kv("clipToPadding", g.getClipToPadding()).kv("childCount", g.getChildCount());
    j.endObj();
    CharSequence d = v.getContentDescription();
    if (d != null) j.kv("desc", d);
    CharSequence tip = v.getTooltipText();
    if (tip != null) j.kv("tooltip", tip);
    Object tag = v.getTag();
    if (tag != null) j.kv("tag", brief(tag));
    if (v instanceof TextView tv) text(j, tv);
    if (v instanceof android.widget.ImageView iv) {
      j.key("image").obj().kv("scaleType", String.valueOf(iv.getScaleType()));
      j.key("drawable");
      drawable(j, iv.getDrawable(), v);
      j.endObj();
    }
    attributes(j, v);
  }

  private static void layoutParams(JsonOut j, ViewGroup.LayoutParams lp, View v) {
    j.key("layoutParams");
    if (lp == null) {
      j.str(null);
      return;
    }
    j.obj().kv("class", lp.getClass().getName());
    j.key("width");
    dimension(j, lp.width);
    j.key("height");
    dimension(j, lp.height);
    if (lp instanceof ViewGroup.MarginLayoutParams m) j.ints("margins", m.leftMargin, m.topMargin, m.rightMargin, m.bottomMargin);
    // Whatever else the parent's own parameters class holds (weight, gravity, constraints, rules), as its public fields say.
    try {
      for (Class<?> k = lp.getClass(); k != null && k != ViewGroup.MarginLayoutParams.class && k != ViewGroup.LayoutParams.class
          && k != Object.class; k = k.getSuperclass()) {
        for (Field f : k.getDeclaredFields()) {
          if (Modifier.isStatic(f.getModifiers()) || !Modifier.isPublic(f.getModifiers()) || f.isSynthetic()) continue;
          Class<?> t = f.getType();
          Object value = f.get(lp);
          if (t == int.class) {
            int i = (Integer) value;
            String name = f.getName();
            if (name.toLowerCase(Locale.ROOT).contains("gravity")) j.kv(name, gravity(i));
            else if (i != 0 && i != -1 && i != Integer.MIN_VALUE) j.kv(name, isId(i) ? idOrNumber(v, i) : String.valueOf(i));
          } else if (t == float.class) {
            float x = (Float) value;
            if (x != 0f && x != -1f) j.kv(f.getName(), x);
          } else if (t == boolean.class) {
            if ((Boolean) value) j.kv(f.getName(), true);
          } else if (t == String.class && value != null) {
            j.kv(f.getName(), (String) value);
          }
        }
      }
    } catch (ReflectiveOperationException | RuntimeException e) {
      j.kv("fieldsUnavailable", String.valueOf(e));
    }
    j.endObj();
  }

  private static boolean isId(int i) {
    return (i >>> 24) >= 0x7f || (i >>> 24) == 0x01;
  }

  private static String idOrNumber(View v, int i) {
    try {
      return v.getResources().getResourceName(i);
    } catch (Resources.NotFoundException | NullPointerException e) {
      return String.valueOf(i);
    }
  }

  private static void dimension(JsonOut j, int d) {
    if (d == ViewGroup.LayoutParams.MATCH_PARENT) j.str("match_parent");
    else if (d == ViewGroup.LayoutParams.WRAP_CONTENT) j.str("wrap_content");
    else j.num(d);
  }

  private static String gravity(int g) {
    if (g == -1 || g == 0) return "none";
    StringBuilder b = new StringBuilder();
    int h = g & android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK;
    int ver = g & android.view.Gravity.VERTICAL_GRAVITY_MASK;
    if ((h & android.view.Gravity.FILL_HORIZONTAL) == android.view.Gravity.FILL_HORIZONTAL) b.append("fill_horizontal|");
    else if ((h & android.view.Gravity.START) == android.view.Gravity.START) b.append("start|");
    else if ((h & android.view.Gravity.END) == android.view.Gravity.END) b.append("end|");
    else if ((h & android.view.Gravity.LEFT) == android.view.Gravity.LEFT) b.append("left|");
    else if ((h & android.view.Gravity.RIGHT) == android.view.Gravity.RIGHT) b.append("right|");
    else if ((h & android.view.Gravity.CENTER_HORIZONTAL) != 0) b.append("center_horizontal|");
    if ((ver & android.view.Gravity.FILL_VERTICAL) == android.view.Gravity.FILL_VERTICAL) b.append("fill_vertical|");
    else if ((ver & android.view.Gravity.TOP) == android.view.Gravity.TOP) b.append("top|");
    else if ((ver & android.view.Gravity.BOTTOM) == android.view.Gravity.BOTTOM) b.append("bottom|");
    else if ((ver & android.view.Gravity.CENTER_VERTICAL) != 0) b.append("center_vertical|");
    if (b.length() == 0) return "0x" + Integer.toHexString(g);
    b.setLength(b.length() - 1);
    return b.toString();
  }

  static String color(int argb) {
    return String.format(Locale.ROOT, "#%08x", argb);
  }

  /** A drawable in a line or two: its class, and its colour, layers or current state where it has them. */
  private static void drawable(JsonOut j, Drawable d, View v) {
    if (d == null) {
      j.str(null);
      return;
    }
    j.obj().kv("class", d.getClass().getName());
    try {
      if (d instanceof ColorDrawable c) {
        j.kv("color", color(c.getColor()));
      } else if (d instanceof GradientDrawable g) {
        android.content.res.ColorStateList fill = g.getColor();
        if (fill != null) j.kv("color", color(fill.getColorForState(v.getDrawableState(), fill.getDefaultColor())));
        int[] colors = g.getColors();
        if (colors != null) {
          j.key("colors").arr();
          for (int c : colors) j.str(color(c));
          j.endArr();
        }
        int shape = g.getShape();  // the framework jar's constants are not compile-time ones
        j.kv("shape", shape == GradientDrawable.OVAL ? "oval" : shape == GradientDrawable.LINE ? "line" : shape == GradientDrawable.RING ? "ring" : "rectangle");
        if (g.getCornerRadius() != 0f) j.kv("cornerRadius", g.getCornerRadius());
      } else if (d instanceof LayerDrawable l) {
        j.key("layers").arr();
        for (int i = 0; i < Math.min(l.getNumberOfLayers(), 8); i++) drawable(j, l.getDrawable(i), v);
        j.endArr();
      } else if (d instanceof android.graphics.drawable.BitmapDrawable b && b.getBitmap() != null) {
        j.ints("bitmap", b.getBitmap().getWidth(), b.getBitmap().getHeight());
      }
      if (d.getIntrinsicWidth() > 0 || d.getIntrinsicHeight() > 0) j.ints("intrinsicSize", d.getIntrinsicWidth(), d.getIntrinsicHeight());
      if (d.getAlpha() != 255) j.kv("alpha", d.getAlpha());
    } catch (RuntimeException e) {
      j.kv("unavailable", String.valueOf(e));  // an app's own drawable class may throw from a getter
    }
    j.endObj();
  }

  private static void text(JsonOut j, TextView tv) {
    j.key("text").obj();
    boolean password = tv.getTransformationMethod() instanceof android.text.method.PasswordTransformationMethod;
    CharSequence text = tv.getText();
    j.kv("text", password ? "•••" : text == null ? "" : text.toString());
    if (password) j.kv("password", true);
    if (tv.getHint() != null) j.kv("hint", tv.getHint());
    j.kv("sizePx", tv.getTextSize());
    j.kv("sizeSp", tv.getTextSize() / tv.getResources().getDisplayMetrics().scaledDensity);
    j.kv("color", color(tv.getCurrentTextColor()));
    if (tv.getHint() != null) j.kv("hintColor", color(tv.getCurrentHintTextColor()));
    android.graphics.Typeface face = tv.getTypeface();
    if (face != null) {
      j.kv("style", face.isBold() && face.isItalic() ? "bold_italic" : face.isBold() ? "bold" : face.isItalic() ? "italic" : "normal");
      j.kv("weight", face.getWeight());
    }
    j.kv("gravity", gravity(tv.getGravity()));
    j.kv("lines", tv.getLineCount());
    if (tv.getMaxLines() != Integer.MAX_VALUE && tv.getMaxLines() > 0) j.kv("maxLines", tv.getMaxLines());
    if (tv.getEllipsize() != null) j.kv("ellipsize", tv.getEllipsize().name().toLowerCase(Locale.ROOT));
    j.kv("truncated", TextTruncation.view(tv));
    if (tv.getInputType() != 0) j.kv("inputType", "0x" + Integer.toHexString(tv.getInputType()));
    j.kv("lineSpacing", tv.getLineSpacingExtra()).kv("lineSpacingMultiplier", tv.getLineSpacingMultiplier());
    j.kv("letterSpacing", tv.getLetterSpacing()).kv("allCaps", tv.isAllCaps()).kv("selectable", tv.isTextSelectable());
    j.kv("editable", tv instanceof android.widget.EditText);
    j.endObj();
  }

  /**
   * The attributes the layout XML set on this view and where each value came from, which the framework records only
   * for views inflated while View.sDebugViewAttributes is on (`ui attributes on`, then `recreate`).
   */
  private static void attributes(JsonOut j, View v) {
    try {
      Field f = View.class.getDeclaredField("mAttributes");
      f.setAccessible(true);
      String[] pairs = (String[]) f.get(v);
      if (pairs == null) {
        if (!View.sDebugViewAttributes) j.kv("attributesNote", "not recorded: `ui attributes on`, then `recreate`");
        return;
      }
      // The framework records the XML's own attributes by name, and after them each resource a styled attribute
      // resolved to (theme and style values included) under the resource's name: two lists here.
      Resources res = v.getResources();
      java.util.LinkedHashMap<String, String> declared = new java.util.LinkedHashMap<>(), resolved = new java.util.LinkedHashMap<>();
      for (int i = 0; i + 1 < pairs.length; i += 2) {
        if (pairs[i] == null) continue;
        (pairs[i].indexOf('/') < 0 ? declared : resolved).putIfAbsent(pairs[i], attributeValue(res, pairs[i], pairs[i + 1]));
      }
      j.key("attributes").obj();
      for (Map.Entry<String, String> e : declared.entrySet()) j.kv(e.getKey(), e.getValue());
      j.endObj();
      if (!resolved.isEmpty()) {
        j.key("resolvedResources").obj();
        for (Map.Entry<String, String> e : resolved.entrySet()) j.kv(e.getKey(), e.getValue());
        j.endObj();
      }
      Map<Integer, Integer> sources = v.getAttributeSourceResourceMap();
      if (!sources.isEmpty()) {
        j.key("attributeSources").obj();
        for (Map.Entry<Integer, Integer> e : sources.entrySet()) {
          try {
            j.kv(res.getResourceName(e.getKey()).replace("\"", ""), res.getResourceName(e.getValue()));
          } catch (Resources.NotFoundException ex) {
            // an attribute or a source with no name: left out
          }
        }
        j.endObj();
      }
      int style = v.getExplicitStyle();
      if (style != 0) j.kv("style", idOrNumber(v, style));
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      j.kv("attributesNote", "unavailable: " + e);
    }
  }

  /** An attribute's value as the XML would say it: @2131362064 as the resource's name, -1 and -2 sizes by name. */
  private static String attributeValue(Resources res, String name, String value) {
    if (value == null) return null;
    if (value.length() > 1 && value.charAt(0) == '@') {
      try {
        int id = Integer.parseInt(value.substring(1));
        return id == 0 ? "@null" : "@" + res.getResourceName(id);
      } catch (NumberFormatException | Resources.NotFoundException e) {
        return value;
      }
    }
    if (name.equals("layout_width") || name.equals("layout_height")) {
      if (value.equals("-1")) return "match_parent";
      if (value.equals("-2")) return "wrap_content";
    }
    return value;
  }

  /** An object in a few words, for a value nobody can list the fields of: a string as it is, else its class and text. */
  static String brief(Object o) {
    if (o == null) return "null";
    if (o instanceof CharSequence || o instanceof Number || o instanceof Boolean) return clip(o.toString());
    String s;
    try {
      s = String.valueOf(o);
    } catch (RuntimeException e) {
      s = o.getClass().getName();
    }
    return clip(s);
  }
}
