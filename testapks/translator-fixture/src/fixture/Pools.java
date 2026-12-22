package fixture;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * ThreadPoolExecutor.setCorePoolSize above the maximum: ART takes it ("Android-changed" in its ThreadPoolExecutor), the
 * JDK throws. Picasso's executor, a subclass, sets its core size first and its maximum next (issue 1194).
 */
final class Pools {
  private Pools() {}

  static class Pool extends ThreadPoolExecutor {
    Pool(int core, int max) {
      super(core, max, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    }

    /** As PicassoExecutorService.setThreadCount. */
    void setThreadCount(int n) {
      setCorePoolSize(n);
      setMaximumPoolSize(n);
    }
  }

  /** An override of the app's, which calls super: a call of either kind through {@link Middle}, which has none. */
  static final class Counting extends Middle {
    int calls;

    Counting(int core, int max) {
      super(core, max);
    }

    @Override
    public void setCorePoolSize(int n) {
      calls++;
      super.setCorePoolSize(n);
    }
  }

  static class Middle extends Pool {
    Middle(int core, int max) {
      super(core, max);
    }
  }

  /** The app's own interface, which a pool implements with the method it inherits, and something else with its own. */
  interface Resizable {
    void setCorePoolSize(int n);
  }

  static final class ResizablePool extends Pool implements Resizable {
    ResizablePool(int core, int max) {
      super(core, max);
    }
  }

  static final class Size implements Resizable {
    int size;

    @Override
    public void setCorePoolSize(int n) {
      size = n;
    }
  }

  /** A pool that reports sizes of its own: ART's setCorePoolSize reads its fields, not these. */
  static final class Reporting extends Pool {
    Reporting(int core, int max) {
      super(core, max);
    }

    @Override
    public int getMaximumPoolSize() {
      return 100;
    }

    @Override
    public int getPoolSize() {
      return 100;
    }

    @Override
    public BlockingQueue<Runnable> getQueue() {
      throw new IllegalStateException("the app's own");
    }
  }

  private static String sizes(ThreadPoolExecutor p) {
    return p.getCorePoolSize() + "/" + p.getMaximumPoolSize();
  }

  static String subclass() {
    Pool p = new Pool(3, 3);
    p.setThreadCount(4);
    String up = sizes(p);
    p.setThreadCount(1);
    return up + " " + sizes(p);
  }

  static String base() {
    ThreadPoolExecutor p = new ThreadPoolExecutor(1, 2, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    p.setCorePoolSize(5);
    ScheduledThreadPoolExecutor s = new ScheduledThreadPoolExecutor(1);
    s.setMaximumPoolSize(2);
    s.setCorePoolSize(3);
    return sizes(p) + " " + sizes(s);
  }

  static String override() {
    Counting p = new Counting(1, 2);
    p.setCorePoolSize(2);
    p.setCorePoolSize(3);
    ThreadPoolExecutor seen = p;
    seen.setCorePoolSize(4);
    return sizes(p) + " calls " + p.calls;
  }

  static String throughInterface() {
    ResizablePool p = new ResizablePool(1, 2);
    Size size = new Size();
    for (Resizable r : new Resizable[] {p, size}) r.setCorePoolSize(3);
    return sizes(p) + " " + size.size;
  }

  static String reportedSizes() {
    Reporting p = new Reporting(1, 2);
    p.setCorePoolSize(3);
    return sizes(p);
  }

  static String refused() {
    ThreadPoolExecutor p = new Pool(1, 2);
    String out;
    try {
      p.setCorePoolSize(-1);
      out = "taken";
    } catch (IllegalArgumentException e) {
      out = "refused";
    }
    p.setCorePoolSize(3);
    try {
      p.setMaximumPoolSize(2); // below the core size: refused by both
      return out + " taken";
    } catch (IllegalArgumentException e) {
      return out + " refused " + sizes(p);
    }
  }

  /**
   * A task given to the pool then gets a thread at once, past the maximum: with the one worker busy, it runs. (A thread
   * started for a task that was already waiting ends without taking it, as it finds more threads than the maximum.)
   */
  static String runsPastMaximum() throws InterruptedException {
    Pool p = new Pool(1, 1);
    CountDownLatch free = new CountDownLatch(1), ran = new CountDownLatch(1);
    try {
      p.execute(() -> {
        try {
          free.await();
        } catch (InterruptedException e) {
          // the pool ends
        }
      });
      p.setCorePoolSize(2);
      p.execute(ran::countDown);
      return ran.await(10, TimeUnit.SECONDS) ? "ran" : "still waiting";
    } finally {
      free.countDown();
      p.shutdownNow();
    }
  }
}
