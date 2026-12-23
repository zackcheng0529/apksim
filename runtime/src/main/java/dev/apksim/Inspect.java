package dev.apksim;

import android.view.View;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The `ui` control commands: the whole UI hierarchy for an inspector or an agent (docs/ui-inspection.md is the
 * contract; docs/internals/control-commands.md says how it works and what was measured).
 *
 * <pre>
 * ui                           what is on, the revision, what captures cost
 * ui rev                       {"rev":N}: changes when a frame is drawn or a setting here changes
 * ui tree [all] [since=REV] [FILE]   windows, views and Compose layout nodes as one JSON tree
 * ui node ID                   everything about one node (v12 a view, c345 a Compose layout node)
 * ui at X Y                    the deepest node at a screen point, with its ancestors
 * ui names on|off              Compose's composable names and call sites (source information)
 * ui recompositions on|off|reset   how often each composable composed and was skipped
 * ui attributes on|off         record the XML attributes of views inflated from now on
 * </pre>
 *
 * <p>Cost. Nothing here runs until a `ui` command arrives, apart from one volatile write a frame (the revision). A
 * snapshot is two steps: the main thread copies the tree into plain objects (InspectTree.capture, about a microsecond
 * a node), and the thread that asked writes the JSON. From the control channel the first step is not run when the
 * command arrives but right after the frame the loop is about to draw, where the main thread has the most time before
 * the next one, so a client that follows an animating screen does not push a frame past its vsync; `rev`, an unchanged
 * `tree since=` and `at` on a tree already captured never reach the main thread at all.
 */
final class Inspect {
  private Inspect() {}

  /** Whether Compose's inspector switch is on (`ui names on`): compositions made from then on keep source information. */
  static volatile boolean names;
  private static String namesNote;

  /** Whether `ui names on` found no Compose to switch on (none, or a minified one): then nothing can be counted either. */
  static boolean namesUnavailable() {
    return namesNote != null;
  }
  /** Compose's call groups by number (InspectCalls). Main thread. */
  static final WeakIds CALL_IDS = new WeakIds(true);

  // ---------------------------------------------------------------------------------------------- revision

  /** Frames drawn (Host.render). */
  private static volatile long frames;
  /** Everything else that changes what a snapshot says: settings here, a recomposition counted. */
  private static final AtomicLong CHANGES = new AtomicLong();

  /** Host, after each frame it drew. */
  static void frame(long count, List<View> roots) {
    frames = count;
    // While recompositions are counted, a Compose host that has appeared since (a new screen, the first one of a
    // launch with --ui-inspect) is counted from its first frames on, whether or not a client has asked for a tree yet.
    if (InspectCounts.on() && (count - observedAt >= 16 || roots.size() != observedRoots)) {
      observedAt = count;
      observedRoots = roots.size();
      for (View root : roots) observeAll(root, null);
    }
  }

  private static long observedAt;
  private static int observedRoots;

  static void bump() {
    CHANGES.incrementAndGet();
  }

  /** Grows whenever a frame is drawn or something a snapshot reports changes without one; never the same for two states. */
  static long rev() {
    return frames + CHANGES.get();
  }

  // ---------------------------------------------------------------------------------------------- snapshots

  private static volatile InspectTree.Snapshot last;
  private static String lastJson;
  private static InspectTree.Snapshot lastJsonOf;
  private static long lastJsonSince = -1;

  // Capture costs, for `ui` and for the measurements in the docs.
  private static long captures, captureNanos, maxCaptureNanos, lastCaptureNanos, jsonNanos, lastJsonNanos, deferred, waitedNanos;

  /** A snapshot wanted by another thread. */
  private static final class Request {
    final CountDownLatch done = new CountDownLatch(1);
    final long asked = System.nanoTime();
    final boolean all;
    /** How many frames this request let pass because they had taken long (serve). Main thread. */
    int putOff;

    Request(boolean all) {
      this.all = all;
    }

    volatile InspectTree.Snapshot snapshot;
    volatile String error;
  }

  private static final ConcurrentLinkedQueue<Request> PENDING = new ConcurrentLinkedQueue<>();
  /** A loop turn (messages and the frame) of more than this leaves a snapshot too little of the 8.3 ms interval. */
  private static final long LONG_TURN_NANOS = 3_500_000L;
  private static long putOffs;

  /** Whether the loop has a snapshot to take (it does not go to sleep with one waiting). */
  static boolean wanted() {
    return !PENDING.isEmpty();
  }

  /**
   * Host's loop, each turn after the frame (if any) was drawn. A snapshot asked for while a frame is on its way waits
   * for it (at most 25 ms), so the capture runs in the time the frame left over, not in front of it.
   */
  static void serve(List<View> roots, boolean drew, boolean frameComing, long turnNanos, int width, int height, String activity) {
    Request first = PENDING.peek();
    if (first == null || LateTrees.waking(roots)) return;
    long now = System.nanoTime();
    if (!drew && frameComing && now - first.asked < 25_000_000L) return;
    // A frame that took long itself (a screen being composed, a heavy list) has left no time before the next one:
    // the snapshot goes after a later frame, three frames on at most.
    if (drew && frameComing && turnNanos > LONG_TURN_NANOS && first.putOff < 3) {
      first.putOff++;
      putOffs++;
      return;
    }
    InspectTree.Snapshot s = null;
    String error = null;
    // One capture answers every request of the first one's kind (with or without the windows that are not shown);
    // one of the other kind waits for the next turn, so that nobody is handed more or less than it asked for.
    boolean all = first.all;
    try {
      s = capture(roots, width, height, activity, drew || frameComing, all);
    } catch (Throwable e) {
      error = "error: the snapshot failed: " + e;
    }
    if (drew) deferred++;
    for (Request r : PENDING) {
      if (r.all != all || !PENDING.remove(r)) continue;
      waitedNanos += now - r.asked;
      r.snapshot = s;
      r.error = error;
      r.done.countDown();
    }
  }

  /** The tree now. Main thread. [budgeted]: the app is drawing, so the slow parts keep to their budgets (Ctx). */
  static InspectTree.Snapshot capture(List<View> roots, int width, int height, String activity, boolean budgeted, boolean all) {
    long start = System.nanoTime();
    InspectTree.Snapshot s = new InspectTree.Snapshot();
    s.rev = rev();
    s.frame = frames;
    s.width = width;
    s.height = height;
    s.activity = activity;
    s.all = all;
    s.names = names ? "on" : namesNote != null ? "unavailable" : "off";
    s.namesReason = names ? null : namesNote != null ? namesNote : "`ui names on`, then `recreate`";
    InspectTree.Ctx c = new InspectTree.Ctx(s, budgeted);
    if (!roots.isEmpty()) s.density = roots.get(0).getResources().getDisplayMetrics().density;
    InspectTree.capture(roots, c);
    s.counts = InspectCounts.state();
    s.countsReason = InspectCounts.note();
    s.captureNanos = System.nanoTime() - start;
    captures++;
    captureNanos += s.captureNanos;
    lastCaptureNanos = s.captureNanos;
    maxCaptureNanos = Math.max(maxCaptureNanos, s.captureNanos);
    last = s;
    // Unfinished: the revision moves on, so whoever asks again gets a new capture, which continues.
    if (s.namesPending) bump();
    return s;
  }

  /** The snapshot for the current revision from a thread that is not the main one: the last one, or a new capture. */
  private static InspectTree.Snapshot current(boolean all) throws InterruptedException {
    InspectTree.Snapshot s = last;
    if (s != null && s.rev == rev() && s.all == all) return s;
    Request r = new Request(all);
    PENDING.add(r);
    Host.wake();
    if (!r.done.await(10, TimeUnit.SECONDS)) {
      PENDING.remove(r);
      throw new IllegalStateException("the app's main thread did not answer within 10 s");
    }
    if (r.error != null) throw new IllegalStateException(r.error);
    return r.snapshot;
  }

  private static synchronized String json(InspectTree.Snapshot s, long since) {
    if (since > s.rev) since = -1;  // a revision of another run (the instance was restarted): everything, as with none
    if (lastJsonOf == s && lastJsonSince == since && lastJson != null) return lastJson;
    long start = System.nanoTime();
    String j = InspectTree.json(s, since);
    lastJsonNanos = System.nanoTime() - start;
    jsonNanos += lastJsonNanos;
    lastJson = j;
    lastJsonOf = s;
    lastJsonSince = since;
    return j;
  }

  // ---------------------------------------------------------------------------------------------- commands

  /**
   * A `ui` command from a control connection's own thread: answered here when it needs the main thread for a capture
   * at most (`rev`, `tree`, `at`); null for the rest, which run in Host's loop like any command.
   */
  static String fromControl(String[] a) {
    String op = a.length > 1 ? a[1] : "";
    try {
      switch (op) {
        case "rev" -> {
          return "{\"rev\":" + rev() + "}";
        }
        case "tree" -> {
          Tree t = Tree.parse(a);
          if (t.error != null) return t.error;
          if (t.since == rev()) return "{\"rev\":" + t.since + ",\"unchanged\":true}";
          if (TestActivities.testRun()) return NOT_IN_TEST_RUNS;
          InspectTree.Snapshot s = current(t.all);
          return t.reply(s, json(s, t.since));
        }
        case "at" -> {
          if (a.length < 4) return "error: usage: ui at X Y";
          int x = Math.round(Float.parseFloat(a[2])), y = Math.round(Float.parseFloat(a[3]));
          if (TestActivities.testRun()) return NOT_IN_TEST_RUNS;
          return InspectTree.hit(current(false), x, y, 16);
        }
        default -> {
          return null;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "error: interrupted";
    } catch (RuntimeException | java.io.IOException e) {
      return "error: " + (e instanceof IllegalStateException && e.getMessage() != null ? e.getMessage().replaceFirst("^error: ", "") : e.toString());
    }
  }

  /** A test run (--instrument) has no Host loop to take a snapshot in: said at once, not after the 10 s wait. */
  private static final String NOT_IN_TEST_RUNS = "error: ui: not in a test run (there is no frame loop to take a snapshot in)";

  /** `ui tree`'s arguments. */
  private static final class Tree {
    long since = -1;
    boolean all;
    String file;
    String error;

    static final String USAGE = "error: usage: ui tree [all] [since=REV] [FILE]";

    static Tree parse(String[] a) {
      Tree t = new Tree();
      for (int i = 2; i < a.length; i++) {
        if (a[i].startsWith("since=")) {
          try {
            t.since = Long.parseLong(a[i].substring(6));
          } catch (NumberFormatException e) {
            t.error = USAGE;
          }
        } else if (a[i].equals("all")) {
          t.all = true;
        } else if (t.file == null) {
          t.file = a[i];
        } else {
          t.error = USAGE;
        }
      }
      return t;
    }

    String reply(InspectTree.Snapshot s, String json) throws java.io.IOException {
      if (file == null) return json;
      Path to = Storage.absolute(file);
      byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
      // Beside the file and renamed over it: a client that polls the file never reads half a tree.
      Path part = to.resolveSibling(to.getFileName() + ".part");
      Files.write(part, bytes);
      try {
        Files.move(part, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      } catch (java.nio.file.AtomicMoveNotSupportedException e) {
        Files.move(part, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      }
      return "{\"rev\":" + s.rev + ",\"nodes\":" + s.nodes + ",\"bytes\":" + bytes.length + ",\"file\":" + JsonOut.quote(to.toString()) + "}";
    }
  }

  /** Any `ui` command, on the main thread (Host.runCommand: adb shell, the MCP server, a test's shell command). */
  static String command(String[] a, List<View> roots, int width, int height, String activity, ClassLoader app) throws Exception {
    String op = a.length > 1 ? a[1] : "";
    switch (op) {
      case "" -> {
        return status();
      }
      case "stats" -> {
        if (a.length > 2 && a[2].equals("reset")) captures = captureNanos = maxCaptureNanos = lastCaptureNanos = jsonNanos = lastJsonNanos = deferred = waitedNanos = putOffs = 0;
        return status();
      }
      case "rev" -> {
        return "{\"rev\":" + rev() + "}";
      }
      case "tree" -> {
        Tree t = Tree.parse(a);
        if (t.error != null) return t.error;
        if (t.since == rev()) return "{\"rev\":" + t.since + ",\"unchanged\":true}";
        InspectTree.Snapshot s = fresh(roots, width, height, activity, t.all);
        return t.reply(s, json(s, t.since));
      }
      case "at" -> {
        if (a.length < 4) return "error: usage: ui at X Y";
        return InspectTree.hit(fresh(roots, width, height, activity, false), Math.round(Float.parseFloat(a[2])), Math.round(Float.parseFloat(a[3])), 16);
      }
      case "find" -> {
        try {
          Selector s = Selector.parse(a, 2);
          return s.json(s.find(AccessibleWindows.reported(roots)));
        } catch (IllegalArgumentException e) {
          return e.getMessage();
        }
      }
      case "node" -> {
        if (a.length < 3) return "error: usage: ui node ID (an id from ui tree: v12, c345)";
        return node(a[2], roots, width, height, activity);
      }
      case "names" -> {
        if (a.length < 3 || !(a[2].equals("on") || a[2].equals("off"))) return "error: usage: ui names on|off";
        return names(a[2].equals("on"), app, false);
      }
      case "recompositions" -> {
        String arg = a.length > 2 ? a[2] : "";
        switch (arg) {
          case "on" -> {
            String r = names(true, app, true);
            if (!names) return r;
            InspectCounts.set(true);
            for (View root : roots) observeAll(root, app);
            return "{\"recompositions\":\"" + InspectCounts.state() + "\",\"names\":\"on\""
                + (InspectCounts.note() != null ? ",\"note\":" + JsonOut.quote(InspectCounts.note())
                    : ",\"note\":\"counting from now; a screen composed before names were on shows its counts after `recreate`\"") + "}";
          }
          case "off" -> {
            InspectCounts.set(false);
            return "{\"recompositions\":\"off\"}";
          }
          case "reset" -> {
            InspectCounts.reset();
            return "{\"recompositions\":\"" + InspectCounts.state() + "\",\"reset\":true}";
          }
          default -> {
            return "error: usage: ui recompositions on|off|reset";
          }
        }
      }
      case "attributes" -> {
        if (a.length < 3 || !(a[2].equals("on") || a[2].equals("off"))) return "error: usage: ui attributes on|off";
        View.sDebugViewAttributes = a[2].equals("on");
        bump();
        return "{\"attributes\":\"" + a[2] + "\",\"note\":\"views inflated from now on record their XML attributes: `recreate` for the current screen\"}";
      }
      default -> {
        return "error: usage: ui [rev | tree [all] [since=REV] [FILE] | find SELECTOR [limit=N] | node ID | at X Y | names on|off | recompositions on|off|reset | attributes on|off | stats [reset]]";
      }
    }
  }

  private static InspectTree.Snapshot fresh(List<View> roots, int width, int height, String activity, boolean all) {
    InspectTree.Snapshot s = last;
    return s != null && s.rev == rev() && s.all == all ? s : capture(roots, width, height, activity, false, all);
  }

  private static String status() {
    JsonOut j = new JsonOut(512);
    j.obj().kv("rev", rev()).kv("names", names ? "on" : namesNote != null ? "unavailable" : "off");
    if (namesNote != null) j.kv("namesNote", namesNote);
    j.kv("recompositions", InspectCounts.state());
    if (InspectCounts.note() != null) j.kv("recompositionsNote", InspectCounts.note());
    j.kv("attributes", View.sDebugViewAttributes ? "on" : "off");
    j.key("captures").obj().kv("count", captures).kv("afterAFrame", deferred).kv("putOff", putOffs)
        .kv("lastUs", lastCaptureNanos / 1000).kv("avgUs", captures == 0 ? 0 : captureNanos / captures / 1000).kv("maxUs", maxCaptureNanos / 1000)
        .kv("lastJsonUs", lastJsonNanos / 1000).kv("avgWaitUs", captures == 0 ? 0 : waitedNanos / Math.max(1, captures) / 1000);
    InspectTree.Snapshot s = last;
    if (s != null) j.kv("nodes", s.nodes);
    j.endObj().endObj();
    return j.toString();
  }

  /** A node as the snapshot has it, with why there is no more to say. */
  private static String lastRead(InspectTree.Snapshot s, InspectTree.N n, String note) {
    JsonOut light = new JsonOut(512);
    InspectTree.node(light, n, false, -1);
    String body = light.toString();
    return "{\"rev\":" + s.rev + "," + body.substring(1, body.length() - 1) + ",\"note\":" + JsonOut.quote(note) + "}";
  }

  private static String node(String id, List<View> roots, int width, int height, String activity) {
    if (id.matches("v\\d+:-?\\d+")) {
      InspectTree.Snapshot s = fresh(roots, width, height, activity, last != null && last.all);
      InspectTree.N n = InspectTree.find(s, id);
      if (n == null) return "error: no node " + id + " now (it is gone: ask ui tree again)";
      return lastRead(s, n, "this node is one its view publishes to accessibility: the tree has all that is known of it");
    }
    int number;
    try {
      number = Integer.parseInt(id.substring(1));
    } catch (RuntimeException e) {
      return "error: no such id: " + id + " (ids come from ui tree: v12 a view, c345 a Compose layout node)";
    }
    JsonOut j = new JsonOut(2048);
    j.obj().kv("rev", rev());
    try {
      if (id.charAt(0) == 'v' || id.charAt(0) == 'w') {
        View v = InspectTree.findView(roots, number);
        if (v == null) return "error: no view " + id + " now (it is gone: ask ui tree again)";
        InspectTree.viewDetails(j, v);
      } else if (id.charAt(0) == 'c') {
        Object[] hit = InspectCompose.find(roots, number);
        if (hit == null) {
          // A node read from accessibility (a minified app's): what the tree has is all there is.
          InspectTree.Snapshot s = last;
          InspectTree.N n = s == null ? null : InspectTree.find(s, id);
          if (n == null || n.type != InspectTree.COMPOSE) return "error: no Compose layout node " + id + " now (it is gone: ask ui tree again)";
          return lastRead(s, n, "this node was read from accessibility (this app's Compose cannot be read): the tree has all that is known of it");
        }
        InspectCompose.details(j, (View) hit[0], hit[1], new InspectTree.Ctx(new InspectTree.Snapshot(), false));
      } else {
        return "error: no such id: " + id + " (ids come from ui tree: v12 a view, c345 a Compose layout node)";
      }
    } catch (Throwable e) {
      return "error: reading " + id + " failed: " + e;
    }
    return j.endObj().toString();
  }

  /**
   * Compose's own inspector switch (androidx.compose.ui.platform.isDebugInspectorInfoEnabled, which Android Studio's
   * inspector sets too): every host composed while it is on keeps its composition data where tools find it and
   * records source information. It cannot reach what is already composed, hence `recreate`.
   */
  private static String names(boolean on, ClassLoader app, boolean forCounts) {
    try {
      Class<?> k = Class.forName("androidx.compose.ui.platform.InspectableValueKt", true, app);
      k.getMethod("setDebugInspectorInfoEnabled", boolean.class).invoke(null, on);
      names = on;
      namesNote = null;
    } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
      names = false;
      namesNote = "this app has no Compose, or a minified one (androidx.compose.ui.platform.InspectableValueKt is not there): composable names"
          + " and recomposition counts cannot be had";
    }
    bump();
    if (namesNote != null) return "{\"names\":\"unavailable\"" + (forCounts ? ",\"recompositions\":\"unavailable\"" : "") + ",\"note\":" + JsonOut.quote(namesNote) + "}";
    return "{\"names\":\"" + (on ? "on" : "off") + "\",\"note\":\"" + (on
        ? "composables composed from now on carry their names and call sites; `recreate` composes the current screen again"
        : "compositions made from now on keep no names") + "\"}";
  }

  private static void observeAll(View v, ClassLoader app) {
    if (ViewTree.isCompose(v)) InspectCounts.observe(v, v.getClass().getClassLoader());
    if (v instanceof android.view.ViewGroup g) {
      for (int i = 0; i < g.getChildCount(); i++) observeAll(g.getChildAt(i), app);
    }
  }

  /**
   * `--ui-inspect names,recompositions,attributes` (apksim.uiInspect): on before the first activity, so the first
   * screen is composed and inflated with them and needs no `recreate`. Called once the Application is up, on every
   * launch; without the option it reads one property.
   */
  static void start(ClassLoader app) {
    String want = System.getProperty("apksim.uiInspect");
    if (want == null || want.isEmpty()) return;
    for (String w : want.split(",")) {
      switch (w.trim()) {
        case "names" -> names(true, app, false);
        case "recompositions" -> {
          names(true, app, true);
          if (names) InspectCounts.set(true);
        }
        case "attributes" -> View.sDebugViewAttributes = true;
        default -> System.err.println("[apksim] --ui-inspect: unknown item '" + w + "' (names, recompositions, attributes)");
      }
    }
  }
}
