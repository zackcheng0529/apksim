package dev.apksim.web;

import android.graphics.Rect;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.webkit.WebView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A page as accessibility sees it on a device: the browser's accessibility tree, each node placed where its element is
 * drawn, with the classes, texts and flags Chromium's Android build gives them (a button is android.widget.Button, a
 * field android.widget.EditText with its value and hint, a heading a View marked as heading, text a TextView; a node
 * with a name and nothing to focus inside it stands for its whole content, as there). So a test tool finds a page's
 * headings, fields and buttons as on the emulator, and can tap, focus and fill them.
 *
 * <p>The tree is read from the browser when it is asked for and what is kept is older than a moment (two commands,
 * some milliseconds): a page changes by itself, and nothing says when.
 */
final class WebNodes extends AccessibilityNodeProvider {
  private static final Set<String> TEXT_FIELDS = Set.of("textbox", "searchbox", "combobox", "spinbutton", "textfield", "textfieldwithcombobox");
  private static final Set<String> CLICKABLE = Set.of("button", "link", "checkbox", "radio", "switch", "tab", "menuitem",
      "menuitemcheckbox", "menuitemradio", "option", "togglebutton", "popupbutton", "treeitem", "listboxoption", "disclosuretriangle");
  private static final Set<String> DROPPED = Set.of("inlinetextbox", "linebreak");

  private static final class Node {
    int id;
    int parent = HOST_VIEW_ID;
    String role = "";
    String name = "";
    String value = "";
    String hint = "";
    String kind = "";  // an input's type
    int level;
    long backend;
    boolean focusable;
    boolean focused;
    boolean editable;
    boolean disabled;
    boolean selected;
    boolean leaf;
    Boolean checked;
    double[] box;  // x, y, width, height in CSS pixels of the viewport
    List<Integer> children = new ArrayList<>();
  }

  private final WebView view;
  private final WebPage page;
  private Map<Integer, Node> nodes = new HashMap<>();
  private List<Integer> top = new ArrayList<>();
  private long readAt;
  private volatile boolean dirty = true;

  /** javac does not see the accessor Robolectric adds to framework classes. */
  public Object $$robo$getData() {
    try {
      java.lang.reflect.Field f = AccessibilityNodeProvider.class.getDeclaredField("__robo_data__");
      f.setAccessible(true);
      return f.get(this);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  WebNodes(WebView view, WebPage page) {
    this.view = view;
    this.page = page;
  }

  /** Something happened that may have changed the page: the next question reads the tree again. */
  void changed() {
    dirty = true;
  }

  private synchronized void fresh() {
    long now = System.nanoTime();
    long age = (now - readAt) / 1_000_000;
    if (readAt != 0 && (dirty ? age < 120 : age < 700)) return;
    dirty = false;
    Map<String, Object> ax = page.ask("Accessibility.getFullAXTree", J.obj(), 4000);
    Map<String, Object> dom = page.ask("DOMSnapshot.captureSnapshot", J.obj("computedStyles", List.of()), 4000);
    readAt = System.nanoTime();
    if (ax == null || dom == null) return;  // what was read before stays
    build(J.list(ax.get("nodes")), dom);
  }

  /** The label's box of an input inside a label, by the input's DOM node id: filled by build, read while it adds nodes. */
  private final Map<Long, double[]> labels = new HashMap<>();

  private void build(List<Object> ax, Map<String, Object> dom) {
    labels.clear();
    // Where each element is, and an input's attributes, by the DOM node's id.
    Map<Long, double[]> boxes = new HashMap<>();
    Map<Long, Map<String, String>> attributes = new HashMap<>();
    List<Object> strings = J.list(dom.get("strings"));
    List<Object> documents = J.list(dom.get("documents"));
    if (!documents.isEmpty()) {
      Map<String, Object> d = J.map(documents.get(0));
      double sx = J.num(d.get("scrollOffsetX"));
      double sy = J.num(d.get("scrollOffsetY"));
      double zoom = page.snapshotScale();  // the rectangles are in the browser's pixels, the scroll offset in CSS pixels
      List<Object> backend = J.list(J.at(d, "nodes", "backendNodeId"));
      List<Object> attrs = J.list(J.at(d, "nodes", "attributes"));
      List<Object> index = J.list(J.at(d, "layout", "nodeIndex"));
      List<Object> bounds = J.list(J.at(d, "layout", "bounds"));
      for (int i = 0; i < index.size() && i < bounds.size(); i++) {
        int n = J.integer(index.get(i));
        if (n < 0 || n >= backend.size()) continue;
        List<Object> b = J.list(bounds.get(i));
        if (b.size() < 4) continue;
        boxes.putIfAbsent((long) J.num(backend.get(n)),
            new double[] {J.num(b.get(0)) / zoom - sx, J.num(b.get(1)) / zoom - sy, J.num(b.get(2)) / zoom, J.num(b.get(3)) / zoom});
      }
      // A checkbox or radio button's place includes its label's, as the browser's own tree has it: a page that draws
      // its own tick hides the input itself, at no size, inside the label.
      List<Object> parents = J.list(J.at(d, "nodes", "parentIndex"));
      List<Object> names = J.list(J.at(d, "nodes", "nodeName"));
      Map<Integer, double[]> byIndex = new HashMap<>();
      for (int i = 0; i < index.size() && i < bounds.size(); i++) {
        int n = J.integer(index.get(i));
        if (n >= 0 && n < backend.size()) byIndex.putIfAbsent(n, boxes.get((long) J.num(backend.get(n))));
      }
      for (int n = 0; n < backend.size() && n < names.size() && n < parents.size(); n++) {
        int name = J.integer(names.get(n));
        if (name < 0 || name >= strings.size() || !"INPUT".equalsIgnoreCase(J.str(strings.get(name)))) continue;
        int up = J.integer(parents.get(n));
        for (int steps = 0; up >= 0 && up < names.size() && steps < 6; steps++, up = J.integer(parents.get(up))) {
          int upName = J.integer(names.get(up));
          if (upName < 0 || upName >= strings.size() || !"LABEL".equalsIgnoreCase(J.str(strings.get(upName)))) continue;
          double[] label = byIndex.get(up);
          if (label != null && label[2] > 0 && label[3] > 0) labels.put((long) J.num(backend.get(n)), label);
          break;
        }
      }
      for (int n = 0; n < attrs.size() && n < backend.size(); n++) {
        List<Object> a = J.list(attrs.get(n));
        if (a.isEmpty()) continue;
        Map<String, String> m = new HashMap<>();
        for (int k = 0; k + 1 < a.size(); k += 2) {
          int name = J.integer(a.get(k));
          int value = J.integer(a.get(k + 1));
          if (name >= 0 && name < strings.size()) m.put(J.str(strings.get(name)), value >= 0 && value < strings.size() ? J.str(strings.get(value)) : "");
        }
        attributes.put((long) J.num(backend.get(n)), m);
      }
    }
    Map<String, Map<String, Object>> raw = new HashMap<>();
    String root = null;
    for (Object o : ax) {
      Map<String, Object> n = J.map(o);
      raw.put(J.str(n.get("nodeId")), n);
      if (root == null && n.get("parentId") == null) root = J.str(n.get("nodeId"));
    }
    Map<Integer, Node> made = new HashMap<>();
    List<Integer> first = new ArrayList<>();
    if (root != null) {
      for (Object c : J.list(raw.get(root).get("childIds"))) add(J.str(c), HOST_VIEW_ID, first, raw, made, boxes, attributes, 0);
    }
    nodes = made;
    top = first;
  }

  /** Adds a node under {@code parent}, or its children in its place when accessibility does not see the node itself. */
  private void add(String rawId, int parent, List<Integer> into, Map<String, Map<String, Object>> raw, Map<Integer, Node> made,
      Map<Long, double[]> boxes, Map<Long, Map<String, String>> attributes, int depth) {
    Map<String, Object> n = raw.get(rawId);
    if (n == null || depth > 200) return;
    String role = J.str(J.at(n, "role", "value")).toLowerCase(Locale.ROOT).replace(" ", "");
    if (DROPPED.contains(role)) return;
    String name = J.str(J.at(n, "name", "value")).trim();
    boolean ignored = Boolean.TRUE.equals(n.get("ignored"));
    boolean through = ignored || role.equals("none") || role.equals("presentation") || (role.equals("generic") && name.isEmpty());
    if (through) {
      for (Object c : J.list(n.get("childIds"))) add(J.str(c), parent, into, raw, made, boxes, attributes, depth + 1);
      return;
    }
    Node node = new Node();
    node.id = J.integer(n.get("nodeId"));
    if (node.id <= 0 || made.containsKey(node.id)) return;
    node.parent = parent;
    node.role = role;
    node.name = name;
    node.value = J.str(J.at(n, "value", "value"));
    node.backend = (long) J.num(n.get("backendDOMNodeId"));
    for (Object p : J.list(n.get("properties"))) {
      Map<String, Object> prop = J.map(p);
      Object v = J.at(prop, "value", "value");
      switch (J.str(prop.get("name"))) {
        case "focusable" -> node.focusable = Boolean.TRUE.equals(v);
        case "focused" -> node.focused = Boolean.TRUE.equals(v);
        case "editable" -> node.editable = v != null && !"".equals(v);
        case "disabled" -> node.disabled = Boolean.TRUE.equals(v);
        case "selected" -> node.selected = Boolean.TRUE.equals(v);
        case "checked", "pressed" -> node.checked = Boolean.TRUE.equals(v) || "true".equals(v) || "mixed".equals(v);
        case "level" -> node.level = J.integer(v);
        default -> { }
      }
    }
    Map<String, String> attrs = attributes.getOrDefault(node.backend, Map.of());
    node.kind = attrs.getOrDefault("type", "");
    node.hint = attrs.getOrDefault("placeholder", "");
    node.box = boxes.get(node.backend);
    double[] label = role.equals("checkbox") || role.equals("radio") || role.equals("switch") ? labels.get(node.backend) : null;
    if (label != null) {
      if (node.box == null || node.box[2] <= 0 || node.box[3] <= 0) {
        node.box = label;
      } else {
        double l = Math.min(node.box[0], label[0]), t = Math.min(node.box[1], label[1]);
        double r = Math.max(node.box[0] + node.box[2], label[0] + label[2]), bt = Math.max(node.box[1] + node.box[3], label[1] + label[3]);
        node.box = new double[] {l, t, r - l, bt - t};
      }
    }
    made.put(node.id, node);
    into.add(node.id);
    boolean field = TEXT_FIELDS.contains(role) && (node.editable || !role.equals("combobox"));
    if (field) {
      node.leaf = true;
      return;
    }
    for (Object c : J.list(n.get("childIds"))) add(J.str(c), node.id, node.children, raw, made, boxes, attributes, depth + 1);
    // As Chromium's Android tree: a heading or something to focus that has a name stands for its content unless
    // something inside takes the focus too, and so does what holds nothing but text.
    boolean onlyText = !node.children.isEmpty();
    boolean focusInside = false;
    for (int c : node.children) {
      Node child = made.get(c);
      if (!child.role.equals("statictext")) onlyText = false;
      if (focusableWithin(child, made)) focusInside = true;
    }
    boolean named = !name.isEmpty() && (role.equals("heading") || node.focusable || CLICKABLE.contains(role));
    if ((named && !focusInside) || onlyText) {
      if (node.name.isEmpty()) {
        StringBuilder text = new StringBuilder();
        for (int c : node.children) {
          if (text.length() > 0) text.append(' ');
          text.append(made.get(c).name);
        }
        node.name = text.toString();
      }
      if (node.box == null && !node.children.isEmpty()) node.box = made.get(node.children.get(0)).box;
      remove(node.children, made);
      node.children = new ArrayList<>();
      node.leaf = true;
    }
    if (node.box == null) node.box = around(node, made);
  }

  private static boolean focusableWithin(Node n, Map<Integer, Node> made) {
    if (n.focusable || CLICKABLE.contains(n.role) || TEXT_FIELDS.contains(n.role)) return true;
    for (int c : n.children) {
      if (focusableWithin(made.get(c), made)) return true;
    }
    return false;
  }

  private static void remove(List<Integer> ids, Map<Integer, Node> made) {
    for (int id : ids) {
      Node n = made.remove(id);
      if (n != null) remove(n.children, made);
    }
  }

  /** A node without a box of its own (no layout object): what its children cover. */
  private static double[] around(Node n, Map<Integer, Node> made) {
    double[] r = null;
    for (int c : n.children) {
      double[] b = made.get(c).box;
      if (b == null) continue;
      if (r == null) {
        r = b.clone();
      } else {
        double right = Math.max(r[0] + r[2], b[0] + b[2]);
        double bottom = Math.max(r[1] + r[3], b[1] + b[3]);
        r[0] = Math.min(r[0], b[0]);
        r[1] = Math.min(r[1], b[1]);
        r[2] = right - r[0];
        r[3] = bottom - r[1];
      }
    }
    return r;
  }

  private Rect onScreen(Node n) {
    int[] at = new int[2];
    view.getLocationOnScreen(at);
    float d = page.density();
    if (n.box == null) return new Rect(at[0], at[1], at[0], at[1]);
    return new Rect(at[0] + Math.round((float) n.box[0] * d), at[1] + Math.round((float) n.box[1] * d),
        at[0] + Math.round((float) (n.box[0] + n.box[2]) * d), at[1] + Math.round((float) (n.box[1] + n.box[3]) * d));
  }

  @Override
  public AccessibilityNodeInfo createAccessibilityNodeInfo(int id) {
    fresh();
    if (id == HOST_VIEW_ID) {
      AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(view);
      view.onInitializeAccessibilityNodeInfo(info);
      info.setClassName("android.webkit.WebView");
      info.setScrollable(true);
      for (int c : top) info.addChild(view, c);
      return info;
    }
    Node n = nodes.get(id);
    if (n == null) return null;
    AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(view, id);
    if (n.parent == HOST_VIEW_ID) info.setParent(view);
    else info.setParent(view, n.parent);
    info.setPackageName(view.getContext().getPackageName());
    boolean field = TEXT_FIELDS.contains(n.role) && n.leaf;
    boolean password = n.kind.equalsIgnoreCase("password");
    info.setClassName(className(n, field));
    if (field) {
      String shown = password ? "\u2022".repeat(n.value.length()) : n.value;
      String hint = !n.hint.isEmpty() ? n.hint : n.name;
      info.setText(shown.isEmpty() ? hint : shown);
      info.setHintText(hint);
      info.setShowingHintText(shown.isEmpty() && !hint.isEmpty());
      info.setEditable(true);
      info.setPassword(password);
      info.addAction(AccessibilityNodeInfo.ACTION_SET_TEXT);
    } else {
      info.setText(n.name.isEmpty() && !n.value.isEmpty() ? n.value : n.name);
    }
    if (n.role.equals("heading")) {
      info.setHeading(true);
      info.getExtras().putCharSequence("AccessibilityNodeInfo.roleDescription", "heading " + Math.max(1, n.level));
    }
    Rect screen = onScreen(n);
    info.setBoundsInScreen(screen);
    Rect own = new Rect();
    Rect host = new Rect();
    view.getGlobalVisibleRect(host);
    int[] at = new int[2];
    view.getLocationOnScreen(at);
    host.offsetTo(at[0], at[1]);
    own.set(screen);
    info.setBoundsInParent(new Rect(screen.left - at[0], screen.top - at[1], screen.right - at[0], screen.bottom - at[1]));
    info.setVisibleToUser(view.isShown() && !screen.isEmpty() && Rect.intersects(host, own));
    info.setEnabled(!n.disabled);
    boolean clickable = n.focusable || CLICKABLE.contains(n.role) || field;
    info.setClickable(clickable);
    info.setFocusable(n.focusable || field);
    info.setFocused(n.focused);
    info.setSelected(n.selected);
    if (n.checked != null) {
      info.setCheckable(true);
      info.setChecked(n.checked);
    }
    info.setImportantForAccessibility(true);
    if (clickable) info.addAction(AccessibilityNodeInfo.ACTION_CLICK);
    info.addAction(AccessibilityNodeInfo.ACTION_FOCUS);
    for (int c : n.children) info.addChild(view, c);
    return info;
  }

  private static String className(Node n, boolean field) {
    if (field) return "android.widget.EditText";
    return switch (n.role) {
      case "button", "popupbutton", "menubutton" -> "android.widget.Button";
      case "togglebutton" -> "android.widget.ToggleButton";
      case "checkbox", "menuitemcheckbox" -> "android.widget.CheckBox";
      case "switch" -> "android.widget.Switch";
      case "radio", "menuitemradio" -> "android.widget.RadioButton";
      case "statictext" -> "android.widget.TextView";
      case "image", "img", "canvas", "svgroot" -> "android.widget.ImageView";
      case "slider" -> "android.widget.SeekBar";
      case "progressbar", "progressindicator", "meter" -> "android.widget.ProgressBar";
      case "combobox", "listbox" -> "android.widget.Spinner";
      case "list", "descriptionlist" -> "android.widget.ListView";
      case "grid", "table", "treegrid" -> "android.widget.GridView";
      case "tablist" -> "android.widget.TabWidget";
      case "dialog", "alertdialog" -> "android.app.Dialog";
      case "menuitem" -> "android.view.MenuItem";
      default -> "android.view.View";
    };
  }

  @Override
  public boolean performAction(int id, int action, Bundle arguments) {
    if (id == HOST_VIEW_ID) return false;
    Node n = nodes.get(id);
    if (n == null) return false;
    double x = n.box == null ? 0 : n.box[0] + n.box[2] / 2;
    double y = n.box == null ? 0 : n.box[1] + n.box[3] / 2;
    if (action == AccessibilityNodeInfo.ACTION_CLICK) {
      if (n.box == null) return false;
      page.tap(x, y);
      return true;
    }
    if (action == AccessibilityNodeInfo.ACTION_FOCUS || action == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) {
      if (action == AccessibilityNodeInfo.ACTION_FOCUS && n.backend != 0) page.ask("DOM.focus", J.obj("backendNodeId", n.backend), 1000);
      changed();
      return true;
    }
    if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
      if (n.backend == 0) return false;
      page.ask("DOM.focus", J.obj("backendNodeId", n.backend), 1000);
      CharSequence text = arguments == null ? null : arguments.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE);
      page.replaceText(text == null ? "" : text.toString());
      return true;
    }
    if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
      page.wheel(x, y, action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 300 : -300);
      return true;
    }
    return false;
  }

  @Override
  public List<AccessibilityNodeInfo> findAccessibilityNodeInfosByText(String text, int id) {
    fresh();
    List<AccessibilityNodeInfo> found = new ArrayList<>();
    if (text == null) return found;
    String want = text.toLowerCase(Locale.ROOT);
    for (Node n : new ArrayList<>(nodes.values())) {
      if (n.name.toLowerCase(Locale.ROOT).contains(want) || n.value.toLowerCase(Locale.ROOT).contains(want)) {
        AccessibilityNodeInfo info = createAccessibilityNodeInfo(n.id);
        if (info != null) found.add(info);
      }
    }
    return found;
  }

  @Override
  public AccessibilityNodeInfo findFocus(int focus) {
    fresh();
    for (Node n : new ArrayList<>(nodes.values())) {
      if (n.focused && focus == AccessibilityNodeInfo.FOCUS_INPUT) return createAccessibilityNodeInfo(n.id);
    }
    return null;
  }
}
