package dev.apksim;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Parcel;
import android.os.SystemClock;
import dev.apksim.rec.JsonLine;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ActivityController;

/**
 * `apksim replay BUNDLE` inside the app's process (docs/replay.md). {@link ReplayPlan} has unpacked the bundle into
 * `-Dapksim.replay` and its checkpoint's data into this instance's data slot, and launched with the checkpoint's
 * device. Here: the checkpoint's activity stack is rebuilt in place of the start activity (each activity from its
 * parcelled intent and saved instance state, as `process-death` rebuilds them), the wall clock set to the
 * checkpoint's, then `input.jsonl` goes to the Host loop at its recorded uptime offsets from the checkpoint, through
 * the same dispatch as live input, and device commands run as commands. Before each gesture, and at the end, the
 * screen is compared with the recorded frames (`screen.avi`), scaled and JPEG-encoded as the recorder kept them; the
 * first point where it differs is reported with both frames and a difference map. Without `--control` the process
 * then ends: 0 when every compared point matched, 3 when one diverged, 10 for a crash (as any crash). With
 * `--control` the app stays up for a person to take over, and `replay` reports.
 */
final class Replay {
  /** Exit status of a replay that diverged. */
  static final int DIVERGED = 3;
  /** A pixel counts as different when a channel differs by more than this (the frames went through JPEG). */
  static final int DELTA = 64;

  /** What the Host lends the replay (main thread). */
  interface HostSide {
    String run(String[] command) throws Exception;

    /** The latest frame presented (app pixels, as the recorder kept them), or null. The caller recycles it. */
    Bitmap screen();

    /** Frames drawn so far. */
    long frames();

    /** Whether an event is to wait for a new activity's window, as it does live (Host.waitsForWindow). */
    boolean waitsForWindow(SimWindow.Event e);

    void exit(int code, String why);
  }

  private static volatile Replay current;

  private final Path dir;
  private final Path out;
  private final Properties plan = new Properties();
  private final Map<String, Object> manifest;
  private final Map<String, Object> checkpoint;
  private final long cpUptime;
  private final long cpWall;
  /** Optional trace viewer position in milliseconds from the checkpoint, on the recorder's wall clock. */
  private final long untilMs;
  private final long endUptime;
  private final long windowTo;
  private final List<Item> items = new ArrayList<>();
  private final Movie movie;
  private final String compareMode;
  private final double threshold;
  private final boolean control = System.getProperty("apksim.control") != null;
  /** `--journey`: the replay also writes a journey that targets nodes (Journey), or null. */
  private Journey journey;

  /** One line of input.jsonl: an event to dispatch or a command to run, and whether a gesture starts with it. */
  record Item(long t, long w, SimWindow.Event event, String[] command, boolean point, String what, Secret secret) {}

  /** The character of a kept password an event types, in place of its placeholder (only into a password field). */
  record Secret(String name, int ch) {}


  /** One compared point: where, how many pixels differ in the best recorded candidate, and the verdict. */
  record Point(int n, String label, long offsetMs, long over, long total, boolean diverged, String files) {}

  private final List<Point> points = new ArrayList<>();
  private final List<String> notes = new ArrayList<>();
  private Point firstDivergence;
  private long base = -1;
  private int next;
  private int dispatched;
  private int commandsRun;
  private long endSince;
  private long framesAtEnd = -1;
  private long quietSince;
  private String result;  // null while running
  private int pointers;
  private SimWindow.Event lastTouch;
  private boolean cutoffCompared;
  /** Characters the journal left out (password fields, pasted text), typed here as `x`. */
  private int leftOut;
  /** What the app asked of the recorded network (Net.replayReport), once the replay is over; null with a live network. */
  private Map<String, Object> requests;

  private Replay(Path dir) throws IOException {
    this.dir = dir;
    byte[] planBytes = Files.readAllBytes(dir.resolve("plan.properties"));
    Path stateFile = dir.resolve("checkpoint/state.bin");
    state = Files.isRegularFile(stateFile) ? Files.readAllBytes(stateFile) : null;
    try (InputStream in = new java.io.ByteArrayInputStream(planBytes)) {
      plan.load(in);
    }
    out = Path.of(plan.getProperty("out"));
    byte[] manifestBytes = Files.readAllBytes(dir.resolve("manifest.json"));
    manifest = ReplayPlan.map(json(new String(manifestBytes, StandardCharsets.UTF_8)));
    checkpoint = ReplayPlan.map(manifest.get("checkpoint"));
    cpUptime = (long) num(checkpoint.get("uptime"));
    cpWall = (long) num(checkpoint.get("wall"));
    Map<String, Object> window = ReplayPlan.map(manifest.get("window"));
    untilMs = Long.parseLong(plan.getProperty("untilMs", "-1"));
    endUptime = untilMs >= 0 ? Long.parseLong(plan.getProperty("cutoffUptime"))
        : window != null && window.get("uptimeAtSave") != null ? (long) num(window.get("uptimeAtSave")) : -1;
    windowTo = untilMs >= 0 ? cpWall + untilMs : window != null && window.get("to") != null ? (long) num(window.get("to")) : 0;
    compareMode = plan.getProperty("compare", "all");
    Path avi = dir.resolve("screen.avi");
    movie = Files.isRegularFile(avi) && !compareMode.equals("none") ? Movie.read(avi, dir.resolve("screen-times.txt"),
        window != null && window.get("from") != null ? (long) num(window.get("from")) : 0) : null;
    // Pixels over DELTA that still count as the same screen: a fraction of the frame (under 1) or a count. The default
    // lets a blinking caret or a ripple's last step through and catches a changed word.
    String t = plan.getProperty("threshold");
    long total = movie == null ? 0 : (long) movie.w * movie.h;
    double th = t == null ? 0.00005 : Double.parseDouble(t);
    threshold = th < 1 ? Math.max(16, th * total) : th;
    // Passwords the owner kept, or gave (Secrets): typed for their placeholders, and blanked in what the app sends before
    // it is matched with the recording, where they are blank too.
    Path input = dir.resolve("input.jsonl");
    byte[] journal = Files.isRegularFile(input) ? Files.readAllBytes(input) : null;
    Map<String, byte[]> read = new LinkedHashMap<>();
    read.put("manifest.json", manifestBytes);
    read.put("input.jsonl", journal);
    read.put("checkpoint/state.bin", state);
    read.put("plan.properties", planBytes);
    Map<String, String> values = Secrets.take(read);
    Map<String, int[]> typedOf = new LinkedHashMap<>();
    Map<String, Integer> eventsOf = new LinkedHashMap<>();
    if (!values.isEmpty()) blank(values);
    if (!values.isEmpty() && journal != null) {
      for (String line : new String(journal, StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank()) continue;
        Map<String, Object> m = ReplayPlan.map(json(line));
        if ((long) num(m.get("t")) >= cpUptime && m.get("secret") instanceof String s) eventsOf.merge(s, 1, Integer::sum);
      }
    }
    // --input none: the checkpoint only (scripts/journey.py drives from there).
    if (journal != null && !"none".equals(plan.getProperty("input"))) {
      int down = 0;
      try (java.io.BufferedReader lines = new java.io.BufferedReader(new java.io.StringReader(new String(journal, StandardCharsets.UTF_8)))) {
        for (String line; (line = lines.readLine()) != null; ) {
          if (line.isBlank()) continue;
          Map<String, Object> m = ReplayPlan.map(json(line));
          long at = (long) num(m.get("t"));
          long wall = (long) num(m.get("w"));
          if (at < cpUptime) continue;  // from before the checkpoint (none are saved, but an older bundle might)
          if (untilMs >= 0 && wall > windowTo) continue;
          if (m.get("cmd") instanceof List<?> c) {
            String[] a = c.stream().map(String::valueOf).toArray(String[]::new);
            if (a.length == 0) continue;
            items.add(new Item(at, wall, null, a, true, String.join(" ", a), null));
            continue;
          }
          int type = (int) num(m.get("type"));
          if (type == SimWindow.CLOSE) continue;  // closing the window ended the recording: not repeated
          float x = (float) num(m.get("x"));
          float y = (float) num(m.get("y"));
          float v = (float) num(m.get("v"));
          if (Boolean.TRUE.equals(m.get("modifier"))) continue;  // Shift going down in a password field types nothing
          String value = m.get("secret") instanceof String s ? values.get(s) : null;
          if (m.get("secretDelete") instanceof String s && values.containsKey(s)) continue;  // its final text is typed
          int[] chars = {};
          if (value != null) {
            // One character an event, as it was typed; a value of another length (--secrets) ends early or late.
            String name = (String) m.get("secret");
            int[] cps = value.codePoints().toArray();
            int[] at0 = typedOf.computeIfAbsent(name, k -> new int[1]);
            int i = at0[0]++;
            if (i >= cps.length) continue;
            chars = i == eventsOf.get(name) - 1 ? Arrays.copyOfRange(cps, i, cps.length) : new int[] {cps[i]};
            kept++;
            type = SimWindow.CHAR;
            x = 0;
            y = 0;
            v = 'x';
          } else if (Boolean.TRUE.equals(m.get("redacted"))) {
            leftOut++;
            // Left out of the recording (a password field, pasted text): a placeholder of the same kind.
            if (type == SimWindow.KEY) {
              x = 0;
              v = android.view.KeyEvent.KEYCODE_X;
            } else {
              type = SimWindow.CHAR;
              x = 0;
              y = 0;
              v = 'x';
            }
          }
          boolean point = switch (type) {
            case SimWindow.DOWN, SimWindow.TOUCH2_CENTRE -> down == 0;
            case SimWindow.KEY, SimWindow.BACK, SimWindow.RESIZE -> true;
            case SimWindow.CHAR, SimWindow.WHEEL, SimWindow.ROTARY -> items.isEmpty() || items.get(items.size() - 1).event == null
                || items.get(items.size() - 1).event.type() != type;  // the first of a run
            default -> false;
          };
          if (type == SimWindow.DOWN || type == SimWindow.TOUCH2_DOWN) down++;
          else if (type == SimWindow.UP || type == SimWindow.CANCEL || type == SimWindow.TOUCH2_UP) down = Math.max(0, down - 1);
          String what = String.valueOf(m.get("ev")) + (type == SimWindow.CHAR || type == SimWindow.KEY ? "" : " " + Math.round(x) + "," + Math.round(y));
          if (chars.length == 0) items.add(new Item(at, wall, new SimWindow.Event(type, x, y, v), null, point, what, null));
          for (int i = 0; i < chars.length; i++) {
            items.add(new Item(at, wall, new SimWindow.Event(type, x, y, v), null, point && i == 0, what, new Secret((String) m.get("secret"), chars[i])));
          }
        }
      }
    }
    items.sort(java.util.Comparator.comparingLong(Item::t));
  }

  private int kept;
  /** checkpoint/state.bin as it was read (and checked, when passwords are typed). */
  private byte[] state;

  /** What the app sends that carries these, written as the recording has it: as many x as the recorded one was long. */
  private void blank(Map<String, String> values) {
    Map<String, Integer> lengths = new LinkedHashMap<>();
    Map<String, Object> s = ReplayPlan.map(manifest.get("secrets"));
    if (s != null && s.get("items") instanceof List<?> l) {
      for (Object o : l) {
        Map<String, Object> i = ReplayPlan.map(o);
        if (i != null && i.get("length") instanceof Number n && n.intValue() >= 0 && n.intValue() <= Secrets.MAX_VALUE) {
          lengths.put(String.valueOf(i.get("name")), n.intValue());
        }
      }
    }
    // Every one that is typed is blanked, with its own length when the recording does not say the recorded one's.
    List<dev.apksim.net.Net.Blank> out = new ArrayList<>();
    values.forEach((name, v) -> out.add(new dev.apksim.net.Net.Blank(v, lengths.getOrDefault(name, v.length()))));
    dev.apksim.net.Net.blank(out);
  }

  /**
   * Whether a character like this is among those typed with the event {@link #next} just returned: its neighbours in the
   * journal, each less than {@code gapMs} from the one before it, as one `type` sends them.
   */
  boolean runHas(java.util.function.Predicate<Character> like, long gapMs) {
    int last = next - 1;
    int from = last;
    while (from > 0 && typedWith(from - 1, from, gapMs)) from--;
    for (int i = from; i == from || i < items.size() && typedWith(i - 1, i, gapMs); i++) {
      Item it = items.get(i);
      if (like.test(it.secret != null ? (char) it.secret.ch : (char) it.event.value())) return true;
    }
    return false;
  }

  private boolean typedWith(int a, int b, long gapMs) {
    Item x = items.get(a);
    Item y = items.get(b);
    return x.event != null && y.event != null && x.event.type() == SimWindow.CHAR && y.event.type() == SimWindow.CHAR && y.t - x.t < gapMs;
  }

  /** Whether the journal has been played and the result is known (main thread). */
  boolean done() {
    return result != null;
  }

  /** The replay this launch asked for (-Dapksim.replay), or null. Main thread, before the first activity. */
  static Replay load() throws IOException {
    String d = System.getProperty("apksim.replay");
    if (d == null || d.isEmpty()) return null;
    current = new Replay(Path.of(d));
    return current;
  }

  // ---------------------------------------------------------------- the checkpoint

  /**
   * In place of the start activity: the checkpoint's stack, bottom first, each activity built with its intent and
   * created, started and restored from its saved state, the top one resumed (DeviceControls.rebuildFromSavedState's
   * order). The device's rotation first, so the activities are created in it; then the wall clock.
   */
  void restore(android.app.Application app, ArrayDeque<ActivityController<? extends Activity>> stack, DeviceControls controls)
      throws Exception {
    String pkg = String.valueOf(manifest.get("package"));
    if (!pkg.equals(app.getPackageName())) {
      throw new IllegalStateException("the recording is of " + pkg + ", the APK is " + app.getPackageName());
    }
    Map<String, Object> device = ReplayPlan.map(checkpoint.get("device"));
    int rotation = device != null && device.get("rotation") != null ? (int) num(device.get("rotation")) : 0;
    if (rotation == 0 && device != null && String.valueOf(device.get("qualifiers")).contains("-land-")
        && app.getResources().getDisplayMetrics().widthPixels < app.getResources().getDisplayMetrics().heightPixels) {
      rotation = 1;  // an older bundle: landscape on a portrait device
    }
    // The skin's shape the app was told (cutout, corners), before the stack is rebuilt: its windows lay out with it.
    if (device != null && device.get("skin") instanceof Map<?, ?> shape) {
      @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) shape;
      Skinning.restoreShape(m);
      SkinShape.changed();
    }
    for (int i = 0; i < rotation; i++) controls.run(new String[] {"rotate", "right"});
    // The app's wall clock as the checkpoint had it. ReplayPlan launched with it (--clock, so the Application and its
    // providers saw that date); set again now, after the start, unless the replay was given a --clock of its own.
    String clock = plan.getProperty("clock");
    if (clock != null && clock.equals(System.getProperty("apksim.clock"))) SimClock.set(clock);
    if ("true".equals(plan.getProperty("journey"))) {
      journey = new Journey(out.resolve("journey.json"), app.getResources().getDisplayMetrics().density, manifest, plan.getProperty("bundle"));
    }
    int count = restoreStack(app, stack, state, notes);
    String how = count + " activit" + (count == 1 ? "y" : "ies") + " from checkpoint #" + str(checkpoint.get("id"))
        + ", " + items.size() + " input events and commands, network " + plan.getProperty("network")
        + ", compare " + (movie == null ? "none (no screen channel)" : compareMode);
    System.err.println("[apksim] replay: " + how);
  }

  static int restoreStack(android.app.Application app, ArrayDeque<ActivityController<? extends Activity>> stack,
      byte[] encoded, List<String> notes) throws Exception {
    String pkg = app.getPackageName();
    ClassLoader loader = app.getClassLoader();
    List<String> names = new ArrayList<>();
    List<Intent> intents = new ArrayList<>();
    List<Bundle> states = new ArrayList<>();
    try (DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(encoded))) {
      int n = in.readInt();
      for (int i = 0; i < n; i++) {
        String name = in.readUTF();
        byte[] intent = bytes(in);
        byte[] state = bytes(in);
        names.add(name);
        Intent it = null;
        if (intent != null) {
          Parcel p = Parcel.obtain();
          try {
            p.unmarshall(intent, 0, intent.length);
            p.setDataPosition(0);
            it = Intent.CREATOR.createFromParcel(p);
            it.setExtrasClassLoader(loader);
          } finally {
            p.recycle();
          }
        } else {
          notes.add(name + ": its intent was not saved; started with its component alone");
          it = new Intent().setClassName(pkg, name);
        }
        intents.add(it);
        Bundle b = null;
        if (state != null) {
          Parcel p = Parcel.obtain();
          try {
            p.unmarshall(state, 0, state.length);
            p.setDataPosition(0);
            b = p.readBundle(loader);
          } finally {
            p.recycle();
          }
        } else {
          notes.add(name + ": its saved state was not kept; created without it");
        }
        states.add(b);
      }
    }
    if (names.isEmpty()) throw new IllegalStateException("the checkpoint has no activity");
    // Found (not initialized) before any app code runs: a build without the recording's activity cannot replay it
    // (exit 2), which is not the app crashing (Crashes.app would make it one).
    for (String name : names) {
      try {
        Class<?> c = Class.forName(name, false, Host.class.getClassLoader());
        if (!Activity.class.isAssignableFrom(c)) throw new IllegalStateException(name + " is not an activity in this build");
      } catch (ClassNotFoundException | LinkageError e) {
        throw new IllegalStateException("this build has no activity " + name + " (the recording's)");
      }
    }
    Crashes.app(() -> {
      for (int i = 0; i < names.size(); i++) {
        Class<? extends Activity> cls = Class.forName(names.get(i), true, Host.class.getClassLoader()).asSubclass(Activity.class);
        Bundle b = states.get(i);
        ActivityController<? extends Activity> c = Robolectric.buildActivity(cls, intents.get(i));
        if (b != null) c.create(b).start().restoreInstanceState(b).postCreate(b);
        else c.create().start().postCreate(null);
        if (i == names.size() - 1) c.resume().visible();
        else c.stop();
        stack.push(c);
      }
      Host.arrange(new ArrayList<>(stack), false);
      return null;
    });
    return names.size();
  }

  // ---------------------------------------------------------------- the journal

  /**
   * Each loop turn (main thread): runs the command due, or returns the input event due now (dispatched by the Host as
   * live input), or null. The journal's clock starts once the rebuilt stack's first frame is drawn.
   */
  SimWindow.Event next(boolean firstFrameDrawn, HostSide host) {
    if (result != null || !firstFrameDrawn) return null;
    long now = SystemClock.uptimeMillis();
    if (base < 0) base = now;
    if (next < items.size()) {
      Item it = items.get(next);
      if (now - base < it.t - cpUptime || it.event != null && host.waitsForWindow(it.event)) return null;
      if (it.point && pointers == 0 && compareMode.equals("all")) compare(host, "before " + it.what, it.w - 20, it.t - cpUptime);
      if (it.point && pointers == 0 && journey != null) journey.point();
      next++;
      if (it.command != null) {
        if (journey != null && !it.command[0].equals("paste")) journey.command(it.command);
        runCommand(it, host);
        return null;  // what it started or posted runs in this loop turn, before an event due with it (issue 1178)
      }
      SimWindow.Event e = it.event;
      if (journey != null) journey.event(e, it.t - cpUptime);
      if (e.type() == SimWindow.DOWN || e.type() == SimWindow.TOUCH2_DOWN) pointers++;
      else if (e.type() == SimWindow.UP || e.type() == SimWindow.CANCEL || e.type() == SimWindow.TOUCH2_UP) pointers = Math.max(0, pointers - 1);
      if (e.type() == SimWindow.DOWN || e.type() == SimWindow.MOVE || e.type() == SimWindow.TOUCH2_DOWN
          || e.type() == SimWindow.TOUCH2_MOVE) lastTouch = e;
      dispatched++;
      // (The journey above has the placeholder.) Into a password field only: a bundle someone else made could otherwise
      // have the password typed where it is shown or sent.
      if (it.secret != null && FlightRecorder.passwordFocused(false)) return new SimWindow.Event(e.type(), e.x(), e.y(), it.secret.ch);
      return e;
    }
    // The journal is done: wait for the recording's end (the save), then for the screen to be still (300 ms without a
    // frame, at most 3 s), and compare the last frame.
    // Up to the recording's end, also for a journal with no input (a checkpoint, then a delayed task or an answer that
    // changed the screen); only --input none (journey.py's start) skips it.
    long end = endUptime >= 0 && !"none".equals(plan.getProperty("input")) ? endUptime - cpUptime : 0;
    if (now - base < end) return null;
    if (untilMs >= 0) {
      // Compare once, before a synthetic cancel can clear the recorded pressed state.
      if (!cutoffCompared && !compareMode.equals("none")) {
        compare(host, "cutoff", windowTo, now - base);
        cutoffCompared = true;
      }
      // Return to the Host to dispatch the cancel before the next turn announces the handoff.
      if (pointers > 0) {
        pointers = 0;
        notes.add("cancelled the active touch at the replay cutoff");
        return new SimWindow.Event(SimWindow.CANCEL, lastTouch.x(), lastTouch.y(), 0);
      }
      // Hand off immediately. Waiting for quiet could run a timer well past the selected moment.
      finish(host);
      return null;
    }
    long real = System.nanoTime();
    if (endSince == 0) {
      endSince = real;
      framesAtEnd = host.frames();
      quietSince = real;
    }
    if (host.frames() != framesAtEnd) {
      framesAtEnd = host.frames();
      quietSince = real;
    }
    if (real - quietSince < 300_000_000L && real - endSince < 3_000_000_000L) return null;
    if (!compareMode.equals("none")) compare(host, "end", windowTo, now - base);
    finish(host);
    return null;
  }

  private void runCommand(Item it, HostSide host) {
    String[] a = it.command;
    switch (a[0]) {
      case "paste" -> {
        return;  // its characters are in the journal, as placeholders
      }
      case "clipboard" -> {
        if (a.length > 2 && a[1].equals("set") && a[2].matches("<\\d+ characters>")) {
          a = new String[] {"clipboard", "set", "x".repeat(Integer.parseInt(a[2].replaceAll("\\D", "")))};
        }
      }
      default -> {
      }
    }
    try {
      String r = host.run(a);
      commandsRun++;
      if (r != null && r.startsWith("error")) notes.add("+" + (it.t - cpUptime) + " ms " + it.what + ": " + r);
    } catch (Crashes.AppCrash crash) {
      throw crash;
    } catch (Exception e) {
      notes.add("+" + (it.t - cpUptime) + " ms " + it.what + ": " + e);
    }
  }

  // ---------------------------------------------------------------- frames

  /**
   * Compares the screen now with what the recording showed at wall time `at` (and up to 1.5 s before it: animations
   * do not run at the same phase in a replay), each scaled and JPEG-encoded as the recorder keeps frames. The best of
   * those candidates decides. Both frames are written to the report's `points/`; for a divergence, the difference map.
   */
  private void compare(HostSide host, String label, long at, long offset) {
    if (movie == null || movie.frames.isEmpty()) return;
    Bitmap shot = host.screen();
    if (shot == null) return;
    int n = points.size() + 1;
    Bitmap mine = null;
    try {
      byte[] mineJpeg = encode(shot, movie.w, movie.h, Math.max(movie.w, movie.h));
      mine = BitmapFactory.decodeByteArray(mineJpeg, 0, mineJpeg.length);
      if (mine == null) {
        notes.add("point " + n + " (" + label + ") not compared: the screen's JPEG did not decode");
        return;
      }
      int[] mp = new int[movie.w * movie.h];
      mine.getPixels(mp, 0, movie.w, 0, 0, movie.w, movie.h);
      long best = Long.MAX_VALUE;
      byte[] bestJpeg = null;
      int[] bestPixels = null;
      for (byte[] f : movie.around(at, 1500)) {
        Bitmap r = BitmapFactory.decodeByteArray(f, 0, f.length);
        if (r == null) continue;
        try {
          if (r.getWidth() != movie.w || r.getHeight() != movie.h) continue;
          int[] rp = new int[movie.w * movie.h];
          r.getPixels(rp, 0, movie.w, 0, 0, movie.w, movie.h);
          long over = ImageDiff.diff(rp, mp, DELTA, null).over();
          if (over < best) {
            best = over;
            bestJpeg = f;
            bestPixels = rp;
          }
        } finally {
          r.recycle();
        }
      }
      if (bestJpeg == null) return;
      boolean diverged = best > threshold;
      String stem = String.format("%02d", n);
      Path pts = out.resolve("points");
      Files.createDirectories(pts);
      Files.write(pts.resolve(stem + "-recorded.jpg"), bestJpeg);
      Files.write(pts.resolve(stem + "-replayed.jpg"), mineJpeg);
      String files = "points/" + stem + "-recorded.jpg points/" + stem + "-replayed.jpg";
      if (diverged) {
        int[] map = new int[mp.length];
        ImageDiff.diff(bestPixels, mp, DELTA, map);
        Bitmap mb = Bitmap.createBitmap(map, movie.w, movie.h, Bitmap.Config.ARGB_8888);
        try (FileOutputStream f = new FileOutputStream(pts.resolve(stem + "-diff.png").toFile())) {
          mb.compress(Bitmap.CompressFormat.PNG, 100, f);
        } finally {
          mb.recycle();
        }
        files += " points/" + stem + "-diff.png";
      }
      Point p = new Point(n, label, offset, best, (long) movie.w * movie.h, diverged, files);
      points.add(p);
      if (diverged && firstDivergence == null) {
        firstDivergence = p;
        System.err.println("[apksim] replay: diverged at point " + n + " (" + label + ", +" + offset + " ms): " + best
            + " pixels differ (threshold " + Math.round(threshold) + "); frames in " + out.resolve("points"));
      }
      writeReport("running");
    } catch (IOException | RuntimeException e) {
      notes.add("point " + n + " (" + label + ") not compared: " + e);
    } finally {
      shot.recycle();
      if (mine != null) mine.recycle();
    }
  }

  /**
   * A frame as the recorder keeps it and the movie shows it: scaled to fit `max` on its long side (even sizes) and
   * JPEG-encoded at quality 70 (FlightRecorder.encodeLoop), then, when that is not the movie's size (a frame from
   * before a rotation or resize), letterboxed into it and encoded again (FlightRecorder.fitted).
   */
  static byte[] encode(Bitmap src, int w, int h, int max) {
    float s = Math.min(1f, max / (float) Math.max(src.getWidth(), src.getHeight()));
    int sw = Math.max(2, Math.round(src.getWidth() * s) & ~1);
    int sh = Math.max(2, Math.round(src.getHeight() * s) & ~1);
    Bitmap scaled = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
    byte[] jpeg;
    try {
      new Canvas(scaled).drawBitmap(src, null, new Rect(0, 0, sw, sh), new Paint(Paint.FILTER_BITMAP_FLAG));
      jpeg = jpeg(scaled);
    } finally {
      scaled.recycle();
    }
    if (sw == w && sh == h) return jpeg;
    Bitmap kept = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
    Bitmap fit = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    try {
      Canvas c = new Canvas(fit);
      c.drawColor(android.graphics.Color.BLACK);
      float f = Math.min(w / (float) sw, h / (float) sh);
      int dw = Math.round(sw * f);
      int dh = Math.round(sh * f);
      c.drawBitmap(kept, null, new Rect((w - dw) / 2, (h - dh) / 2, (w - dw) / 2 + dw, (h - dh) / 2 + dh),
          new Paint(Paint.FILTER_BITMAP_FLAG));
      return jpeg(fit);
    } finally {
      kept.recycle();
      fit.recycle();
    }
  }

  private static byte[] jpeg(Bitmap b) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 16);
    b.compress(Bitmap.CompressFormat.JPEG, 70, out);
    return out.toByteArray();
  }

  /**
   * The bundle's screen.avi and screen-times.txt: the frames the recorder kept, each with the wall time it was
   * presented. The movie repeats each kept frame in its 200 ms slots (slot j stands for start + j * step and shows the
   * newest frame kept by then), so kept frame k is the one slot ceil((wall_k - start) / step) shows.
   */
  static final class Movie {
    final int w;
    final int h;
    /** Kept frames, oldest first: when each was presented, and its JPEG. */
    final List<Long> walls = new ArrayList<>();
    final List<byte[]> frames = new ArrayList<>();

    private Movie(int w, int h) {
      this.w = w;
      this.h = h;
    }

    /** MjpegRecorder's AVI: avih for the size and rate, idx1 for the slots (offsets from the movi list). */
    static Movie read(Path avi, Path times, long windowFrom) throws IOException {
      byte[] d = Files.readAllBytes(avi);
      ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
      int avih = indexOf(d, "avih", 0);
      int usec = b.getInt(avih + 8);
      int w = b.getInt(avih + 8 + 32);
      int h = b.getInt(avih + 8 + 36);
      long step = Math.max(1, usec / 1000);
      int movi = indexOf(d, "movi", 0);
      int idx = indexOf(d, "idx1", movi);
      int n = b.getInt(idx + 4) / 16;
      List<byte[]> slots = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        int off = b.getInt(idx + 8 + i * 16 + 8);
        int size = b.getInt(idx + 8 + i * 16 + 12);
        int at = movi + off + 8;
        slots.add(Arrays.copyOfRange(d, at, at + size));
      }
      Movie m = new Movie(w, h);
      List<Long> kept = new ArrayList<>();
      if (Files.isRegularFile(times)) {
        for (String l : Files.readAllLines(times)) if (!l.isBlank()) kept.add(Long.parseLong(l.strip()));
      }
      if (slots.isEmpty()) return m;
      long start = kept.isEmpty() ? windowFrom : Math.max(windowFrom, kept.get(0));
      if (kept.isEmpty()) {
        // No times (an older or hand-made bundle): each slot as a frame of its own.
        for (int j = 0; j < slots.size(); j++) {
          m.walls.add(start + j * step);
          m.frames.add(slots.get(j));
        }
        return m;
      }
      int last = -1;
      for (long wall : kept) {
        int j = (int) Math.max(0, Math.min(slots.size() - 1, Math.floorDiv(wall - start + step - 1, step)));
        if (j == last) continue;  // two kept within one slot: only the newer is in the movie
        if (last >= 0 && Arrays.equals(slots.get(j), m.frames.get(m.frames.size() - 1))) continue;
        last = j;
        m.walls.add(wall);
        m.frames.add(slots.get(j));
      }
      return m;
    }

    /**
     * The frames the screen may have shown at wall time `at`: the newest kept by then, those kept in the `backMs`
     * before it (not one older: a build that never left an old screen must not match it), and the next one if kept
     * within 250 ms after (the recorder keeps a presented frame up to 200 ms late).
     */
    List<byte[]> around(long at, long backMs) {
      List<byte[]> out = new ArrayList<>();
      // walls only grow: the newest kept by `at` by binary search.
      int lo = 0;
      int hi = walls.size() - 1;
      int newest = -1;
      while (lo <= hi) {
        int mid = (lo + hi) >>> 1;
        if (walls.get(mid) <= at) {
          newest = mid;
          lo = mid + 1;
        } else {
          hi = mid - 1;
        }
      }
      if (newest + 1 < walls.size() && walls.get(newest + 1) <= at + 250) out.add(frames.get(newest + 1));
      if (newest >= 0) out.add(frames.get(newest));
      for (int k = newest - 1; k >= 0 && walls.get(k) >= at - backMs; k--) out.add(frames.get(k));
      if (out.isEmpty() && !frames.isEmpty()) out.add(frames.get(0));
      return out;
    }

    private static int indexOf(byte[] d, String tag, int from) throws IOException {
      byte[] t = tag.getBytes(StandardCharsets.US_ASCII);
      outer:
      for (int i = from; i + t.length <= d.length; i++) {
        for (int k = 0; k < t.length; k++) if (d[i + k] != t[k]) continue outer;
        return i;
      }
      throw new IOException("screen.avi has no " + tag);
    }
  }

  // ---------------------------------------------------------------- the report

  private void finish(HostSide host) {
    try {
      String unmatched = host.run(new String[] {"network", "unmatched"});
      if (unmatched != null && !unmatched.startsWith("no unmatched") && !unmatched.startsWith("error")) {
        notes.add("requests the recording has no answer for: " + unmatched.replace('\n', ';'));
      }
    } catch (Exception e) {
      // not replaying the network
    }
    String asked = requests();
    if ("true".equals(plan.getProperty("liveAtCutoff"))) dev.apksim.net.Net.leaveReplay();
    if (journey != null) {
      try {
        System.err.println("[apksim] replay: journey " + journey.finish());
      } catch (IOException | RuntimeException e) {
        notes.add("journey not written: " + e);
      }
    }
    result = firstDivergence != null ? "diverged" : "matched";
    writeReport(result);
    String line = firstDivergence != null
        ? "diverged at point " + firstDivergence.n + " of " + points.size() + " (" + firstDivergence.label + ", +" + firstDivergence.offsetMs + " ms)"
        : points.isEmpty() ? "done (nothing compared)" : "matched at all " + points.size() + " points";
    System.err.println("[apksim] replay: " + line + "; " + dispatched + " events, " + commandsRun + " commands; "
        + (asked == null ? "" : asked + "; ") + "report " + out.resolve("report.json") + (notes.isEmpty() ? "" : "; " + notes.size() + " notes"));
    for (String n : notes) System.err.println("[apksim] replay note: " + n);
    if (control) {
      System.err.println("[apksim] replay: the app is yours (--control); `replay` reports, `quit` ends it");
    } else {
      host.exit(firstDivergence != null ? DIVERGED : 0, "replay " + result);
    }
  }

  /**
   * What the app asked of the recorded network, for the report (`requests`) and the summary line ("N of M recorded
   * requests asked again, K unmatched"); null with a live network. Adds a note naming the option that would have
   * matched requests that differ from a recorded one in one way only: a value made at run time in the query, or a body
   * that carried input the recording left out.
   */
  private String requests() {
    if (requests != null) return null;  // reported already (a crash, then the end)
    try {
      requests = dev.apksim.net.Net.replayReport();
    } catch (RuntimeException e) {
      notes.add("requests not reported: " + e);
    }
    if (requests == null) return null;
    java.util.Set<String> names = new java.util.TreeSet<>();
    int query = 0, body = 0;
    if (requests.get("unmatchedRequests") instanceof List<?> l) {
      for (Object o : l) {
        Map<String, Object> m = ReplayPlan.map(o);
        if (m == null) continue;
        if (m.get("ignoreQuery") instanceof List<?> q) {
          query++;
          for (Object n : q) names.add(String.valueOf(n));
        }
        if (Boolean.TRUE.equals(m.get("bodyOnly"))) body++;
      }
    }
    if (query > 0) {
      notes.add(query + " unmatched request" + (query == 1 ? " differs" : "s differ") + " from a recorded one only in the value of "
          + String.join(", ", names) + " in the query (made at run time?): --network-ignore-query " + String.join(",", names)
          + " matches " + (query == 1 ? "it" : "them") + ", or `apksim replay --loose` for every such value");
    }
    if (body > 0 && leftOut > 0) {
      notes.add(body + " unmatched request" + (body == 1 ? " differs" : "s differ") + " from a recorded one only in the body, and the recording left "
          + leftOut + " typed or pasted character" + (leftOut == 1 ? "" : "s") + " out (typed here as x): if the body carries them (a sign-in),"
          + " --network-match method,url matches it without its body");
    }
    return requests.get("asked") + " of " + requests.get("recorded") + " recorded requests asked again, " + requests.get("unmatched") + " unmatched";
  }

  /** The app crashed during the replay (Crashes.terminate): the report says where. */
  static void crashed(Throwable e) {
    Replay r = current;
    if (r == null || r.result != null) return;
    r.result = "crashed";
    String where = r.next > 0 && r.next <= r.items.size() ? r.items.get(r.next - 1).what + " at +" + (r.items.get(r.next - 1).t - r.cpUptime) + " ms"
        : "before the first event";
    r.notes.add("crashed after " + where + ": " + e);
    r.requests();
    if (r.journey != null) {
      // The steps up to the crash: a journey that reproduces it is as useful as one that ends normally.
      try {
        System.err.println("[apksim] replay: journey " + r.journey.crashed("the app crashed after " + where + ": " + e, r.base >= 0 ? SystemClock.uptimeMillis() - r.base : -1));
      } catch (Throwable t) {
        r.notes.add("journey not written: " + t);
      }
    }
    r.writeReport("crashed");
    System.err.println("[apksim] replay: the app crashed after " + where + "; report " + r.out.resolve("report.json"));
  }

  /** `replay`: where the replay is, or its result. */
  String command() {
    String state = result != null ? result : base < 0 ? "starting" : "running";
    StringBuilder b = new StringBuilder("replay: ").append(state).append("; ").append(next).append('/').append(items.size())
        .append(" events and commands; ").append(points.size()).append(" points compared");
    if (firstDivergence != null) {
      b.append("; first divergence at point ").append(firstDivergence.n).append(" (").append(firstDivergence.label)
          .append(", +").append(firstDivergence.offsetMs).append(" ms, ").append(firstDivergence.over).append(" pixels)");
    }
    b.append("; report ").append(out.resolve("report.json"));
    return b.toString();
  }

  static String commandNow() {
    Replay r = current;
    return r == null ? "error: not a replay (apksim replay BUNDLE)" : r.command();
  }

  private void writeReport(String state) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("result", state);
    m.put("bundle", plan.getProperty("bundle"));
    m.put("apk", plan.getProperty("apk"));
    m.put("package", manifest.get("package"));
    m.put("checkpoint", checkpoint.get("id"));
    m.put("network", plan.getProperty("network"));
    m.put("data", plan.getProperty("data"));
    if (untilMs >= 0) m.put("untilMs", untilMs);
    m.put("events", items.size());
    m.put("done", next);
    m.put("threshold", Math.round(threshold));
    if (movie != null) m.put("frameSize", movie.w + "x" + movie.h);
    List<Object> ps = new ArrayList<>();
    for (Point p : points) {
      Map<String, Object> x = new LinkedHashMap<>();
      x.put("n", p.n);
      x.put("label", p.label);
      x.put("offsetMs", p.offsetMs);
      x.put("pixels", p.over);
      x.put("diverged", p.diverged);
      x.put("files", p.files);
      ps.add(x);
    }
    m.put("points", ps);
    if (firstDivergence != null) m.put("firstDivergence", firstDivergence.n);
    if (leftOut > 0) m.put("redactedInput", leftOut);
    if (kept > 0) m.put("secretInput", kept);
    if (requests != null) m.put("requests", requests);
    m.put("notes", notes);
    try {
      Files.createDirectories(out);
      Path tmp = out.resolve("report.json" + Storage.tmpTag());
      Files.writeString(tmp, JsonLine.write(m) + "\n");
      Files.move(tmp, out.resolve("report.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      System.err.println("[apksim] replay: report not written: " + e);
    }
  }

  // ---------------------------------------------------------------- helpers

  private static Object json(String s) throws IOException {
    return dev.apksim.serve.Json.parse(s);
  }

  private static double num(Object o) {
    return o instanceof Number n ? n.doubleValue() : 0;
  }

  private static String str(Object o) {
    return o instanceof Double d && d == Math.rint(d) ? String.valueOf(d.longValue()) : String.valueOf(o);
  }

  private static byte[] bytes(DataInputStream in) throws IOException {
    int n = in.readInt();
    if (n < 0) return null;
    byte[] b = new byte[n];
    in.readFully(b);
    return b;
  }
}
