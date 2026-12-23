package dev.apksim;

import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The screen as accessibility services see it: every view and every virtual node (Compose publishes its
 * semantics this way), with text, hint, state and actions. Framework API only, so it works on minified apps.
 */
final class Nodes {
  private Nodes() {}

  private static final String TEST_TAG = "androidx.compose.ui.semantics.testTag";

  /** One node and how to act on it. */
  static final class Node {
    final View host;
    final int virtualId;  // AccessibilityNodeProvider.HOST_VIEW_ID for the view itself.
    final AccessibilityNodeInfo info;

    Node(View host, int virtualId, AccessibilityNodeInfo info) {
      this.host = host;
      this.virtualId = virtualId;
      this.info = info;
    }

    String text() {
      return info.getText() == null ? "" : info.getText().toString();
    }

    String hint() {
      CharSequence h = info.getHintText();
      return h == null ? "" : h.toString();
    }

    String description() {
      return info.getContentDescription() == null ? "" : info.getContentDescription().toString();
    }

    /**
     * A Compose node's testTag, which Compose hands out as extra data on request even with testTagsAsResourceId off
     * (then the node has no resource id); "" for a view or an untagged node.
     */
    String testTag() {
      if (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID || !info.getAvailableExtraData().contains(TEST_TAG)) return "";
      host.getAccessibilityNodeProvider().addExtraDataToAccessibilityNodeInfo(virtualId, info, TEST_TAG, new Bundle());  // Compose answers nothing for null
      CharSequence t = info.getExtras().getCharSequence(TEST_TAG);
      return t == null ? "" : t.toString();
    }

    /** The role a screen reader says: the role description (Compose's Tab) if any, else the class's simple name. */
    String role() {
      CharSequence d = info.getExtras().getCharSequence("AccessibilityNodeInfo.roleDescription");
      if (d != null && d.length() > 0) return d.toString();
      String c = info.getClassName() == null ? "" : info.getClassName().toString();
      return c.substring(c.lastIndexOf('.') + 1);
    }

    /** What the node offers to do, of click, long-click, set-text and scroll (any direction), in its own order. */
    List<String> actions() {
      List<String> out = new ArrayList<>(4);
      for (AccessibilityNodeInfo.AccessibilityAction a : info.getActionList()) {
        int id = a.getId();
        String name = id == AccessibilityNodeInfo.ACTION_CLICK ? "click"
            : id == AccessibilityNodeInfo.ACTION_LONG_CLICK ? "long-click"
            : id == AccessibilityNodeInfo.ACTION_SET_TEXT ? "set-text"
            : id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                || id == android.R.id.accessibilityActionScrollUp || id == android.R.id.accessibilityActionScrollDown
                || id == android.R.id.accessibilityActionScrollLeft || id == android.R.id.accessibilityActionScrollRight ? "scroll"
            : null;
        if (name != null && !out.contains(name)) out.add(name);
      }
      return out;
    }

    /** The node's id in `ui tree`: v12 for a view's own node, c345 for a Compose node, v12:7 for another provider's. */
    String uiId() {
      if (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) return "v" + InspectTree.id(host);
      return ViewTree.isCompose(host) ? "c" + virtualId : "v" + InspectTree.id(host) + ":" + virtualId;
    }

    /** The same node read again, or null if it is gone. */
    Node refresh() {
      AccessibilityNodeProvider p = host.getAccessibilityNodeProvider();
      AccessibilityNodeInfo i = p != null && virtualId != AccessibilityNodeProvider.HOST_VIEW_ID
          ? p.createAccessibilityNodeInfo(virtualId) : host.createAccessibilityNodeInfo();
      if (i != null && virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) listItem(host, i);
      return i == null ? null : new Node(host, virtualId, i);
    }

    boolean perform(int action, Bundle args) {
      AccessibilityNodeProvider p = host.getAccessibilityNodeProvider();
      if (p != null && virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) return p.performAction(virtualId, action, args);
      return host.performAccessibilityAction(action, args);
    }

    boolean setText(String value) {
      Bundle args = new Bundle();
      args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
      return perform(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    boolean click() {
      return perform(AccessibilityNodeInfo.ACTION_CLICK, null);
    }
  }

  /**
   * A ListView or GridView row as a device describes it: clickable when enabled and holding no focusable of its own
   * (AbsListView.onInitializeAccessibilityNodeInfoForItem). On a device the list puts that on each row through an
   * accessibility delegate it sets only while accessibility is on, which it normally never is in a running instance, so a
   * popup menu's rows (PopupMenu, a toolbar's overflow, a ListPopupWindow sheet) had no clickable flag, and the
   * crawler found nothing to tap in them. Only nodes read here change: the app's views are left as they are.
   */
  static void listItem(View v, AccessibilityNodeInfo info) {
    if (info.isClickable() || !(v.getParent() instanceof android.widget.AbsListView list)) return;
    try {
      int position = list.getPositionForView(v);
      if (position != android.widget.AdapterView.INVALID_POSITION) list.onInitializeAccessibilityNodeInfoForItem(v, position, info);
    } catch (RuntimeException e) {
      // an adapter that cannot answer for this row: left as the view reported it
    }
  }

  /** Visits every node under [roots], depth first. */
  static void walk(List<View> roots, Consumer<Node> visit) {
    walkDepth(roots, (n, depth) -> visit.accept(n));
  }

  /** Visits every node under [roots], depth first, with its depth (a window's root view is 0). */
  static void walkDepth(List<View> roots, BiConsumer<Node, Integer> visit) {
    for (View root : roots) walkView(root, 0, visit);
  }

  private static void walkView(View v, int depth, BiConsumer<Node, Integer> visit) {
    if (v.getVisibility() != View.VISIBLE) return;
    AccessibilityNodeProvider p = v.getAccessibilityNodeProvider();
    if (p != null) {
      walkVirtual(v, p, AccessibilityNodeProvider.HOST_VIEW_ID, depth, visit);
      // Views the provider's owner hosts (Compose's AndroidView interop: AndroidViewsHandler and its holders) are
      // children of the host view, not virtual nodes: the platform's tree continues into them, so this does too.
      if (v instanceof android.view.ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) walkView(g.getChildAt(i), depth + 1, visit);
      }
      return;
    }
    AccessibilityNodeInfo info = v.createAccessibilityNodeInfo();
    listItem(v, info);
    // A View reports its id only to a service that asked for ids (FLAG_REPORT_VIEW_IDS): given here, as UiAutomator
    // would get it, so `nodes` and journeys can find an unlabelled button by its id.
    if (info.getViewIdResourceName() == null && v.getId() != View.NO_ID && v.getId() > 0) {
      try {
        info.setViewIdResourceName(v.getResources().getResourceName(v.getId()));
      } catch (RuntimeException e) {
        // a generated id with no resource name
      }
    }
    visit.accept(new Node(v, AccessibilityNodeProvider.HOST_VIEW_ID, info), depth);
    if (v instanceof android.view.ViewGroup g) {
      for (int i = 0; i < g.getChildCount(); i++) walkView(g.getChildAt(i), depth + 1, visit);
    }
  }

  private static void walkVirtual(View host, AccessibilityNodeProvider p, int root, int depth0, BiConsumer<Node, Integer> visit) {
    // Depth first, each virtual id once (issue 114): a provider may list a node under several parents or an ancestor
    // as a child. The visited set bounds the walk, so no depth cap (which could hide a node a shorter path reaches).
    java.util.Set<Integer> seen = new java.util.HashSet<>();
    java.util.ArrayDeque<int[]> todo = new java.util.ArrayDeque<>();
    todo.push(new int[] {root, depth0});
    while (!todo.isEmpty()) {
      int[] top = todo.pop();
      int id = top[0];
      if (!seen.add(id)) continue;
      AccessibilityNodeInfo info = p.createAccessibilityNodeInfo(id);
      if (info == null) continue;
      visit.accept(new Node(host, id, info), top[1]);
      for (int i = info.getChildCount() - 1; i >= 0; i--) {
        long child = info.getChildId(i);  // Hidden API: the child's id within the provider.
        todo.push(new int[] {AccessibilityNodeInfo.getVirtualDescendantId(child), top[1] + 1});
      }
    }
  }

  /**
   * For the `tap-text` control command: the screen centre of the first node called [text] (case-insensitive), or null.
   * One whose whole text or description it is comes first, wherever it is on the screen; then one with a line that is
   * [text] (a Flutter bottom tab is described as "Send", line break, "Tab 2 of 3"); then one whose hint it is (an empty
   * field of Flutter's has nothing else). Tapping there behaves as a finger would, whichever element handles it.
   */
  static int[] centreOf(List<View> roots, String text) {
    String want = named(text);
    int[][] hits = new int[3][];
    Rect r = new Rect();
    walk(roots, n -> {
      if (hits[0] != null) return;
      int rank = named(n.text()).equals(want) || named(n.description()).equals(want) ? 0
          : hits[1] == null && (hasLine(n.text(), want) || hasLine(n.description(), want)) ? 1
          : hits[2] == null && named(n.hint()).equals(want) ? 2 : -1;
      if (rank < 0) return;
      n.info.getBoundsInScreen(r);
      if (r.width() > 0 && r.height() > 0) hits[rank] = new int[] {r.centerX(), r.centerY()};
    });
    return hits[0] != null ? hits[0] : hits[1] != null ? hits[1] : hits[2];
  }

  private static String named(String s) {
    return s.trim().toLowerCase(java.util.Locale.ROOT);
  }

  private static boolean hasLine(String s, String want) {
    return !want.isEmpty() && s.indexOf('\n') >= 0 && s.lines().anyMatch(l -> named(l).equals(want));
  }

  /**
   * A value as `nodes` prints it: a backslash, quote or line break escaped (\\, \", \n), so a label with quotes or a
   * semicolon reads back whole and the reply stays one line. Most labels have none and print unchanged.
   */
  static String quote(String v) {
    if (v.indexOf('\\') < 0 && v.indexOf('"') < 0 && v.indexOf('\n') < 0 && v.indexOf('\r') < 0) return v;
    return v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
  }

  /** A text dump for the `nodes` control command: one line per node with something to say or do. */
  static String dump(List<View> roots) {
    StringBuilder b = new StringBuilder();
    List<Node> all = new ArrayList<>();
    walk(roots, all::add);
    Rect r = new Rect();
    for (Node n : all) {
      AccessibilityNodeInfo i = n.info;
      boolean useful = !n.text().isEmpty() || !n.hint().isEmpty() || !n.description().isEmpty() || i.isEditable()
          || i.isClickable();
      if (!useful) continue;
      i.getBoundsInScreen(r);
      b.append('[').append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom).append("] ");
      if (i.isEditable()) b.append(i.isPassword() ? "password-field " : "field ");
      if (i.isClickable()) b.append("clickable ");
      if (!i.isVisibleToUser()) b.append("offscreen ");  // in the tree, not on screen (a list item scrolled away)
      if (!n.text().isEmpty()) b.append("text=\"").append(i.isPassword() ? "•••" : quote(n.text())).append("\" ");
      if (!n.hint().isEmpty()) b.append("hint=\"").append(quote(n.hint())).append("\" ");
      if (!n.description().isEmpty()) b.append("desc=\"").append(quote(n.description())).append("\" ");
      CharSequence id = i.getViewIdResourceName();  // a View's id, or Compose's testTag with testTagsAsResourceId
      if (id != null && id.length() > 0) b.append("id=\"").append(quote(id.toString())).append("\" ");
      b.append("role=\"").append(quote(n.role())).append("\" ");
      List<String> actions = n.actions();
      if (!actions.isEmpty()) b.append("actions=\"").append(String.join(",", actions)).append("\" ");
      b.append("; ");
    }
    return b.toString();
  }

  /**
   * `nodes tree`: every node, with its depth, class, view id name, state flags and bounds, whether or not it has
   * anything to say (scripts/crawl.py hashes the structure and finds what to tap). Records are separated by \u001e,
   * fields by a tab: depth, class, id, flags (c clickable, l long-clickable, e editable, k checkable, K checked,
   * s scrollable, f focusable, p password, d disabled, v visible to the user, t text cut off: TextTruncation), l,t,r,b, text, description, hint
   * (tabs and line breaks in them become spaces). With [ids] (`nodes tree ids`) a ninth field: the node's id in
   * `ui tree` (Inspect), where the node is there as `a11y`: v12 for a view's own node, c345 for a node Compose publishes
   * (its layout node's semantics id), v12:7 for another provider's virtual node 7 under view v12.
   */
  static String tree(List<View> roots) {
    return tree(roots, true, false);
  }

  static String tree(List<View> roots, boolean checkTruncation) {
    return tree(roots, checkTruncation, false);
  }

  static String tree(List<View> roots, boolean checkTruncation, boolean ids) {
    StringBuilder b = new StringBuilder();
    Rect r = new Rect();
    TextTruncation.Cache cut = checkTruncation ? new TextTruncation.Cache() : null;
    walkDepth(roots, (n, depth) -> {
      AccessibilityNodeInfo i = n.info;
      i.getBoundsInScreen(r);
      StringBuilder f = new StringBuilder();
      if (i.isClickable()) f.append('c');
      if (i.isLongClickable()) f.append('l');
      if (i.isEditable()) f.append('e');
      if (i.isCheckable()) f.append('k');
      if (i.isChecked()) f.append('K');
      if (i.isScrollable()) f.append('s');
      if (i.isFocusable()) f.append('f');
      if (i.isPassword()) f.append('p');
      if (!i.isEnabled()) f.append('d');
      if (i.isVisibleToUser()) f.append('v');
      if (cut != null && !n.text().isEmpty() && cut.cutOff(n)) f.append('t');
      b.append(depth).append('\t').append(i.getClassName()).append('\t')
          .append(i.getViewIdResourceName() == null ? "" : i.getViewIdResourceName()).append('\t').append(f).append('\t')
          .append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom).append('\t')
          .append(flat(i.isPassword() ? "" : n.text())).append('\t').append(flat(n.description())).append('\t')
          .append(flat(n.hint()));
      if (ids) b.append('\t').append(n.uiId());
      b.append('\u001e');
    });
    return b.toString();
  }

  private static String flat(String s) {
    return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').replace('\u001e', ' ');
  }
}
