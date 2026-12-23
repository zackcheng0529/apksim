package dev.apksim;

import android.view.View;
import java.util.Arrays;
import java.util.List;

/**
 * `wait until SELECTOR [present|absent] [timeout=MS]` (docs/internals/control-commands.md): answered from Host's loop on the
 * turn whose frame shows the condition, so a spinner or animation elsewhere does not hold it up, as it does `settle`.
 */
final class WaitUntil {
  static final String USAGE = "error: usage: wait until KEY=VALUE... [present|absent] [timeout=MS] (keys as for ui find)";

  final Control.Pending pending;
  private final Selector selector;
  private final boolean absent;
  private final long maxMs;
  private final long started = System.nanoTime();
  private long checkedFrame = -1;
  private long checkedAt;

  /** Throws IllegalArgumentException, its message an `error:` answer, for a bad command. */
  WaitUntil(Control.Pending pending) {
    String[] a = pending.args;
    int end = a.length;
    long max = 5000;
    // Bare numbers may be part of a label ("Page 2"). Only a mode makes a positional timeout unambiguous.
    if (end > 2 && a[end - 1].startsWith("timeout=")) {
      String value = a[--end].substring(8);
      if (!value.matches("[0-9]{1,5}")) throw new IllegalArgumentException(USAGE);
      max = Long.parseLong(value);
    } else if (end > 3 && a[end - 2].matches("present|absent") && a[end - 1].matches("[0-9]{1,5}")) {
      max = Long.parseLong(a[--end]);
    }
    if (max > 60000) throw new IllegalArgumentException(USAGE);
    boolean gone = false;
    if (end > 2 && (a[end - 1].equals("present") || a[end - 1].equals("absent"))) gone = a[--end].equals("absent");
    if (end <= 2 || !a[1].equals("until")) throw new IllegalArgumentException(USAGE);
    this.pending = pending;
    this.selector = Selector.parse(Arrays.copyOf(a, end), 2);
    this.absent = gone;
    this.maxMs = max;
  }

  long nextCheckMs() {
    long now = System.nanoTime();
    return Math.min(100 - (now - checkedAt) / 1_000_000, maxMs - (now - started) / 1_000_000);
  }

  /**
   * Whether it has answered. The tree is read once per frame drawn (every 100 ms when none is: the app in the
   * background), and at MAX_MS. A view that builds its tree only once asked is asked here, as it may come after the
   * command, and while it has none nothing is absent.
   */
  boolean check(List<View> roots, long frames, boolean hidden) {
    long now = System.nanoTime();
    long ms = (now - started) / 1_000_000;
    boolean timedOut = ms >= maxMs;
    if (frames == checkedFrame && now - checkedAt < 100_000_000L && !timedOut) return false;
    checkedFrame = frames;
    checkedAt = now;
    boolean waking = !hidden && LateTrees.waking(roots);
    List<View> shown = AccessibleWindows.reported(roots);
    List<Nodes.Node> found = selector.find(shown);
    if (found.isEmpty() == absent && !(absent && waking)) {
      pending.finish("ok " + ms + (absent ? "" : " " + selector.json(found)));
      return true;
    }
    if (!timedOut) return false;
    pending.finish("error: timed out after " + ms + " ms: " + (waking && found.isEmpty() ? "a view's first tree is still to come" : absent ? "still there: " + selector.json(found) : closest(shown)));
    return true;
  }

  /** The first node that meets the most of the selector's keys, so a wrong key is told from a slow app. */
  private String closest(List<View> roots) {
    Nodes.Node[] best = {null};
    int[] most = {0};
    Nodes.walk(roots, n -> {
      int met = selector.met(n, false);
      if (met > most[0]) {
        most[0] = met;
        best[0] = n;
      }
    });
    return best[0] == null ? "none" : "closest, " + most[0] + " of " + selector.keys() + " keys: " + Selector.json(best[0]);
  }
}
