package fixture;

import android.os.SystemClock;
import com.facebook.react.modules.core.JavaTimerManager;
import java.lang.reflect.Method;

/**
 * apksim's translator check (scripts/check-translator.sh): R8-built code whose shapes the DEX translator once
 * miscompiled, run after translation. Returns "" when every check passes, else what went wrong.
 */
public final class Checks {
  private Checks() {}

  private static long createTimer() {
    return System.nanoTime();
  }

  public static String run() {
    StringBuilder out = new StringBuilder();
    try {
      SystemClock.reads = 0;
      expect(out, "timer via React Native clock", 123_000_000L, JavaTimerManager.createTimer(false));
      expect(out, "timer with inlined clock", 123_000_000L, JavaTimerManager.createTimer(true));
      expect(out, "relocated timer wrapper", 123_000_000L, fixture.react.modules.core.JavaTimerManager.createTimer(false));
      expect(out, "relocated inlined timer", 123_000_000L, fixture.react.modules.core.JavaTimerManager.createTimer(true));
      expect(out, "timer uptime reads", 4, SystemClock.reads);
      SystemClock.reads = 0;
      JavaTimerManager.poll();
      fixture.react.modules.core.JavaTimerManager.poll();
      fixture.react.modules.core.JavaTimerManager.createTimer();  // another namespace's clock
      createTimer();
      expect(out, "other methods and other owners keep host time", 0, SystemClock.reads);
    } catch (RuntimeException | LinkageError e) {
      out.append("timer clock threw ").append(e).append('\n');
    }
    try {
      SyncCache c = new SyncCache();
      expect(out, "SyncCache.lookup(4) empty", 0, c.lookup(4));
      expect(out, "SyncCache.lookup(5)", 1, c.lookup(5));
      expect(out, "SyncCache.lookup(4) cached", 0, c.lookup(4));
      expect(out, "SyncCache.lookup(3) newer entry", 0, c.lookup(3));
      expect(out, "SyncCache.computed", 2, c.computed());
    } catch (RuntimeException e) {
      out.append("SyncCache threw ").append(e).append('\n');
    }
    try {
      expect(out, "super call through an indirect superinterface", "impl+base", new SuperCall.Impl().who());
    } catch (RuntimeException | LinkageError e) {
      out.append("SuperCall threw ").append(e).append('\n');
    }
    try {
      expect(out, "super call through the superclass's interface", "impl+base", new SuperCall2.Impl().who());
    } catch (RuntimeException | LinkageError e) {
      out.append("SuperCall2 threw ").append(e).append('\n');
    }
    try {
      // ART runs the named interface's default, not the superclass's override (React Native's view managers).
      expect(out, "super call to an interface reached through an overriding superclass", "impl+k", new SuperCall3.Impl().who());
    } catch (RuntimeException | LinkageError e) {
      out.append("SuperCall3 threw ").append(e).append('\n');
    }
    try {
      // The same through the class's own interface, which redeclares the method (AwakeTimeSinceBootClock.now).
      expect(out, "super call to an interface reached through a redeclaring interface", "impl+b", new SuperCall4.Impl().who());
    } catch (RuntimeException | LinkageError e) {
      out.append("SuperCall4 threw ").append(e).append('\n');
    }
    try {
      Animate.Ref last = new Animate.Ref();
      float half = Animate.animate(1f, 0f, 100, 1f, now -> now + 50, last);
      expect(out, "animate to its end", 0f, half);
      expect(out, "animate frames", 100L, last.element);
      float cancelled = Animate.animate(1f, 0f, 100, 1f, now -> {
        if (now >= 50) throw new IllegalStateException("cancelled");
        return now + 25;
      }, last);
      expect(out, "animate cancelled midway", 0.5f, cancelled);
      expect(out, "animate cancel reason", "cancelled", last.element);
      expect(out, "animate with scale 0 ends at once", 0f, Animate.animate(1f, 0f, 100, 0f, now -> now + 16, last));
      expect(out, "scaledOrCancelled", 5f, Animate.scaledOrCancelled(0.5f, f -> f + 1));
      expect(out, "scaledOrCancelled cancelled", -3f, Animate.scaledOrCancelled(1.5f, f -> {
        throw new IllegalStateException();
      }));
    } catch (RuntimeException e) {
      out.append("Animate threw ").append(e).append('\n');
    }
    try {
      expect(out, "a pool's subclass sets its core size, then its maximum", "4/4 1/1", Pools.subclass());
      expect(out, "setCorePoolSize above the maximum", "5/2 3/2", Pools.base());
      expect(out, "an app's own setCorePoolSize", "4/2 calls 3", Pools.override());
      expect(out, "setCorePoolSize through an interface of the app's", "3/2 3", Pools.throughInterface());
      expect(out, "the sizes ART refuses too", "refused refused 3/2", Pools.refused());
      expect(out, "a new task runs past the maximum", "ran", Pools.runsPastMaximum());
    } catch (InterruptedException | RuntimeException | LinkageError e) {
      out.append("Pools threw ").append(e).append('\n');
    }
    try {
      expect(out, "setCorePoolSize on a pool that reports its own sizes", "3/100", Pools.reportedSizes());
    } catch (RuntimeException | LinkageError e) {
      out.append("Pools.reportedSizes threw ").append(e).append('\n');
    }
    try {
      java.util.HashMap<Integer, Integer> map = new java.util.HashMap<>();
      expect(out, "putIfAbsent new", 1, Shapes.putIfAbsent(map, 7));
      expect(out, "putIfAbsent present", 2, Shapes.putIfAbsent(map, 7));
      java.util.ArrayList<Integer> list = new java.util.ArrayList<>(java.util.List.of(1, 5, 9));
      expect(out, "countUnder", 2, Shapes.countUnder(list, 6));
      expect(out, "sizeTimes", 30L, Shapes.sizeTimes(list, 10));
      float[] acc = new float[1];
      expect(out, "lastLabel", "b", Shapes.lastLabel(1f, "a", "b", f -> {
        if (f == 3) throw new IllegalStateException();
        return f;
      }, acc));
      expect(out, "lastLabel acc", 31f, acc[0]);
      expect(out, "lastLabel no throw", null, Shapes.lastLabel(1f, "a", "b", f -> f, acc));
      Animate.Ref ref = new Animate.Ref();
      expect(out, "lastScale", 5.0625f, Shapes.lastScale(1f, f -> f, ref));
      expect(out, "lastScale cancelled", -2.25f, Shapes.lastScale(1f, f -> {
        if (f == 1) throw new IllegalStateException();
        return f;
      }, ref));
      Animate.Frame twice = f -> {
        if (f == 2) throw new IllegalStateException();
        return f * 2;
      };
      expect(out, "pick a", "a", Shapes.pick(1.5f, "a", "b", f -> f * 2));
      expect(out, "pick b", "b", Shapes.pick(0.5f, "a", "b", f -> f * 2));
      expect(out, "pick a cancelled", "a", Shapes.pick(1.5f, "a", "b", twice));
      expect(out, "pick b cancelled", "b", Shapes.pick(0.5f, "a", "b", twice));
      expect(out, "pickScale a", 2f, Shapes.pickScale(1.5f, "a", "b", f -> f * 2, ref));
      expect(out, "pickScale a label", "a", ref.element);
      expect(out, "pickScale b cancelled", -2f, Shapes.pickScale(0.5f, "a", "b", twice, ref));
      expect(out, "pickScale b label", "b", ref.element);
      java.util.ArrayList<Object> log = new java.util.ArrayList<>();
      Shapes.level = 31;
      Shapes.unregister(log, "x");
      Shapes.level = 29;
      Shapes.LISTENERS.put("y", "t");
      Shapes.unregister(log, "y");
      expect(out, "unregister by level", java.util.List.of("direct", "transport t", "removed"), log);
    } catch (RuntimeException e) {
      out.append("Shapes threw ").append(e).append('\n');
    }
    try {
      // A public member of a class that is not public, from another package (react-native-svg's view managers).
      Object h = fixture.hidden.Factory.make();
      expect(out, "Method.invoke on a public method of a non-public class", "hidden!", Reflect.invoke(h));
      expect(out, "Constructor.newInstance on a non-public class", "Hidden", Reflect.construct(h));
      expect(out, "Field.set/get on a non-public class", "set", Reflect.field(h));
      expect(out, "what ART refuses stays refused", "method refused, field refused, final refused", Reflect.refused(h));
      expect(out, "a package-private method from its own package", "package", fixture.hidden.Factory.packageWho(h));
      expect(out, "a private final field read, then written, by its own class", "secret, final refused",
          fixture.hidden.Factory.selfField(h));
      StringBuilder self = new StringBuilder();
      Method opened = fixture.hidden.Factory.selfMethod(h, self);
      expect(out, "a private method called by its own class", "private", self.toString());
      expect(out, "that Method reused by another class", "refused", Reflect.reuse(opened, h));
      expect(out, "a protected method on the subclass's own instance", "protected", new Sub().viaSelf());
      expect(out, "a protected method on another instance", "refused", new Sub().viaOther());
      // Class.forName is caller-sensitive: through Method.invoke it must still see this class's loader.
      expect(out, "Class.forName through Method.invoke", "Factory", Reflect.forName("fixture.hidden.Factory"));
      for (String name : new String[] {"java.util.ArrayList", "java/util/ArrayList"}) {
        expect(out, "loadClass(" + name + ") through Method.invoke", "ArrayList IllegalAccessException ArrayList IllegalArgumentException ArrayList",
            Reflect.loadClass(Checks.class.getClassLoader(), name));
      }
    } catch (ReflectiveOperationException | RuntimeException e) {
      out.append("Reflect threw ").append(e).append('\n');
    }
    try {
      FinalFields.run(out);
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      out.append("FinalFields threw ").append(e).append('\n');
    }
    try {
      ProtectedSibling.Asset asset = new ProtectedSibling.Asset("asset"), overriding = new ProtectedSibling.Overriding("asset");
      expect(out, "protected method of a sibling", "asset", new ProtectedSibling.Item("item").readSibling(asset));
      expect(out, "the sibling's override", "overridden asset", new ProtectedSibling.Item("item").readSibling(overriding));
      expect(out, "protected method of a distant sibling", "asset", new ProtectedSibling.Distant("item").readSibling(asset));
    } catch (LinkageError e) {
      out.append("ProtectedSibling threw ").append(e).append('\n');
    }
    return out.toString();
  }

  static void expect(StringBuilder out, String what, Object want, Object got) {
    if (!java.util.Objects.equals(want, got)) out.append(what).append(": expected ").append(want).append(", got ").append(got).append('\n');
  }
}
