package dev.apksim;

import dev.apksim.dex.ClassTranslator;
import dev.apksim.dex.DexFile;
import dev.apksim.dex.MethodCounts;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Serves the APK's classes to the JVM's application class loader. Classes are translated from DEX
 * only when something first asks for them (or speculatively in parallel on background cores), and
 * kept in {@link ClassCache} for the next launch.
 */
final class AppClasses {
  private static final Pattern DEX = Pattern.compile("classes\\d*\\.dex");
  private static final int ACC_INTERFACE = 0x0200;
  private static final int SPEC_CAP = Integer.getInteger("apksim.speculateCap", 400);
  private static final boolean SPECULATE = Boolean.parseBoolean(System.getProperty("apksim.speculate", "true"));

  /** Stops speculative BFS once the first frame is drawn so no idle CPU is spent translating unused classes. */
  private static volatile boolean firstFrame;

  /** Background disk writer for freshly inflated DEX files so startup never blocks on APFS writes. */
  private static final ConcurrentLinkedQueue<DexWrite> DEX_WRITES = new ConcurrentLinkedQueue<>();
  private static final AtomicInteger DEX_PENDING = new AtomicInteger();
  private static volatile Thread dexWriterThread;
  private static final Object DEX_WRITER_LOCK = new Object();

  private record DexWrite(Path file, ByteBuffer buf) {}

  /** A DEX file in the APK, or in one of its splits ({@link #apks}[apk]): name is "classes2.dex" in the base. */
  private record DexEntry(int apk, String name, int method, long crc, int compSize, int uncompSize, long localHeader) {}

  private record Ahead(byte[] bytes, String[] refs, Map<String, Byte> answers, int dex, int classDef) {}

  /** Lookups by name so far: "a/b/C" -> {dex, classDef}, or {@link #NONE}. See {@link #find}. */
  private final Map<String, int[]> found = new ConcurrentHashMap<>();
  private static final int[] NONE = new int[0];
  /** Per DEX file, each type's class definition there or -1. Populated before {@link #ready}. */
  private final List<int[]> defsByType = new ArrayList<>();
  private final List<DexFile> dexes = new ArrayList<>();
  private final Map<String, Boolean> otherInterfaces = new ConcurrentHashMap<>();
  /** Classes translated ahead by background workers and not yet asked for by the app. */
  private final Map<String, Ahead> ahead = new ConcurrentHashMap<>();
  /** Per-class in-flight translations so workers and main thread never serialize on one coarse lock. */
  private final Map<String, CompletableFuture<Ahead>> inFlight = new ConcurrentHashMap<>();
  private final Set<String> asked = ConcurrentHashMap.newKeySet();
  private final ClassLoader loader = ClassLoader.getSystemClassLoader();
  /**
   * For DEX code the app loads at run time ({@link DexLoading}): the loader its classes are defined in, which is asked
   * about the classes they name (its parents', the app's, another loaded file's). Weak, as the loader owns this.
   */
  private final java.lang.ref.WeakReference<ClassLoader> resolver;
  private final Path apkPath;
  /**
   * The base APK, then its splits when the app is a set of them (Splits): DEX files are looked up in that order, as
   * Android's class loader for a package installed with splits (base.apk, then each split's) does.
   */
  private final List<Path> apks;
  private volatile ZipFile lazyZip;
  private volatile List<ZipFile> splitZips;
  private volatile ClassCache cache;
  private volatile boolean stripKotlinMetadata;
  /** Where this APK's files appear on the class path: "/app/", or "/test/" for a test APK. */
  private final String root;
  /** Classes of the APK this one is tested against (a test APK calls the app's classes), or null. */
  private final AppClasses target;
  /**
   * Whether these classes are a test process's (an {@code --instrument} run, or {@link ApkAot}'s cache for a pair of
   * APKs, which such a process loads): they keep Kotlin's metadata ({@link #shouldStripKotlinMetadata}).
   */
  private final boolean forTests;
  private final String hintName;
  private final CountDownLatch ready = new CountDownLatch(1);
  private volatile IOException initError;
  private final AtomicInteger translatedCount = new AtomicInteger();
  private final AtomicLong translateNanosCount = new AtomicLong();
  public int translated;
  public long translateNanos;
  private final AtomicInteger translatedAheadCount = new AtomicInteger();
  private volatile boolean aheadStarted;
  private volatile boolean specActive;
  private final ConcurrentLinkedDeque<String> urgentQueue = new ConcurrentLinkedDeque<>();
  private final ConcurrentLinkedQueue<String> specQueue = new ConcurrentLinkedQueue<>();
  /** The baseline profile's classes ({@link #queueProfile}), taken when the two queues above are empty. */
  private final ConcurrentLinkedQueue<String> profileQueue = new ConcurrentLinkedQueue<>();
  /** The same as a set once read, or null: what the other two queues keep to. */
  private volatile Set<String> profileSet;
  /** Classes the app asked for since the profile was read, and those of them it does not name ({@link #profileAsk}). */
  private final AtomicInteger profileAsks = new AtomicInteger(), profileMisses = new AtomicInteger();
  /** The manifest's classes, translated ahead whatever the profile says. */
  private final Set<String> seedSet = ConcurrentHashMap.newKeySet();
  /** The DEX files' names in the APK ("classes2.dex") and their zip CRCs, in {@link #dexes}' order. */
  private final List<String> dexNames = new ArrayList<>();
  private final List<Integer> dexCrcs = new ArrayList<>();
  /** {@link #hints}, once worked out. */
  private volatile List<String> usableHints;
  private final Set<String> seenSpec = ConcurrentHashMap.newKeySet();
  private final AtomicInteger specQueued = new AtomicInteger();
  private final Object specSignal = new Object();
  private final ThreadLocal<DexFile[]> threadViews = new ThreadLocal<>();

  private AppClasses(Path apk, String root, AppClasses target, String hintName, boolean async) throws IOException {
    this(apk, root, target, hintName, async, target != null || System.getProperty("apksim.instrument") != null);
  }

  private AppClasses(Path apk, String root, AppClasses target, String hintName, boolean async, boolean forTests)
      throws IOException {
    this.forTests = forTests;
    this.apkPath = apk;
    List<Path> all = new ArrayList<>();
    all.add(apk);
    if ("/app/".equals(root)) all.addAll(Splits.splitPaths());
    this.apks = List.copyOf(all);
    this.root = root;
    this.target = target;
    this.hintName = hintName;
    this.resolver = null;
    if (async) {
      Thread init = new Thread(this::initSafe, "apksim-dex-init");
      init.setDaemon(true);
      init.start();
    } else {
      initDexAndCache();
    }
  }

  /**
   * DEX files the app handed a class loader at run time, already read: no APK and nothing on the class path.
   * {@link DexLoading} defines what {@link #translate} returns in the app's own loader. Translated classes are kept
   * between launches as the APK's are ({@link ClassCache#atRunTime}), unless {@code cached} says the files are not
   * worth it.
   */
  private AppClasses(List<ByteBuffer> dexData, ClassLoader resolver, boolean cached) {
    this.apkPath = null;
    this.apks = List.of();
    this.root = "/isolated/";
    this.target = null;
    this.forTests = false;  // (the app's choice decides, below)
    this.hintName = null;
    this.resolver = new java.lang.ref.WeakReference<>(resolver);
    for (ByteBuffer data : dexData) {
      DexFile dex = new DexFile(data);
      dexes.add(dex);
      defsByType.add(dex.classDefsByType());
      dexNames.add("classes" + (dexes.size() == 1 ? "" : dexes.size()) + ".dex");
      dexCrcs.add(dex.checksum());
    }
    // What the app's own classes keep (kotlin-reflect reads it), these keep too: the app may reflect on them.
    AppClasses app = activeApp;
    boolean appStrips = true;
    if (app != null) {
      app.ensureReady();
      appStrips = app.stripKotlinMetadata;
    }
    ready.countDown();
    stripKotlinMetadata = appStrips && shouldStripKotlinMetadata();
    cache = cached ? ClassCache.atRunTime(stripKotlinMetadata) : null;
    if (cache != null) {
      slots = new int[dexes.size()];
      for (int i = 0; i < slots.length; i++) slots[i] = cache.slot(runTimeKey(dexData.get(i)));
    }
    LOADED_BY.computeIfAbsent(resolver, l -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(this);
  }

  static AppClasses loadedAtRunTime(List<ByteBuffer> dexData, ClassLoader resolver, boolean cached) {
    return new AppClasses(dexData, resolver, cached);
  }

  /**
   * The class cache's name for a file loaded at run time: its bytes' CRC and size, as for an APK's DEX files, under a
   * prefix of their own (what is recorded with a class of theirs is more, {@link #answer}). A container's files, which
   * share their bytes, have their place in it besides.
   */
  private static String runTimeKey(ByteBuffer dex) {
    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
    crc.update(dex.duplicate().clear());
    return String.format("rt-%08x-%d", crc.getValue(), dex.capacity()) + (dex.position() == 0 ? "" : "-" + dex.position());
  }

  /** For files loaded at run time, where each DEX file's classes are in the cache they all share; null: in their order. */
  private int[] slots;

  private int slot(int dex) {
    return slots == null ? dex : slots[dex];
  }

  /** Classes of files loaded at run time that were translated, and that the class cache had. */
  private static final AtomicInteger RUN_TIME_TRANSLATED = new AtomicInteger(), RUN_TIME_CACHED = new AtomicInteger();

  /** One line for a run that loaded code at run time, or null. */
  static String runTimeReport() {
    int t = RUN_TIME_TRANSLATED.get(), c = RUN_TIME_CACHED.get();
    return t + c == 0 ? null : "[apksim] code loaded at run time: " + t + " classes translated, " + c + " from the class cache";
  }

  /** The cached translation of a class, if what it was made from still holds. */
  private byte[] cached(int[] at, String name) {
    if (resolver == null) return cache.get(at[0], name, this::answer, hashOf(at, name));
    // Answered before the cache is asked, not under its lock: an answer here can load a class of a parent loader's,
    // with that loader's lock, which another thread may hold while it waits for the cache.
    String[] owners = cache.owners(slot(at[0]), name);
    if (owners == null) return null;
    Map<String, Integer> now = new java.util.HashMap<>();
    for (String o : owners) now.put(o, answer(o));
    byte[] hit = cache.get(slot(at[0]), name, o -> now.getOrDefault(o, -1), () -> null);
    if (hit != null) RUN_TIME_CACHED.incrementAndGet();
    return hit;
  }

  /**
   * The files loaded at run time by the loader that defines their classes, in its path's order. A path's files name
   * each other's classes, and one is asked about another's here, without loading the class: loading it translates it,
   * which asks about the class that is being translated, and that waited for itself. Weak, as the loader owns them.
   */
  private static final Map<ClassLoader, List<AppClasses>> LOADED_BY =
      java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

  /** Another file of the same loader that defines the class ("a/b/C"), or null. */
  private AppClasses sibling(String internalName) {
    ClassLoader of = resolver == null ? null : resolver.get();
    // (Files on the app's own path, by the path: it can change.)
    List<AppClasses> all = of == null ? null : of == loader ? AppLoader.addedClasses() : LOADED_BY.get(of);
    if (all == null) return null;
    for (AppClasses a : all) {
      if (a != this && a.find(internalName) != null) return a;
    }
    return null;
  }

  private static volatile AppClasses activeApp;
  /** The app's classes and, in a test run, the test APK's: what is on the class path. */
  private static final List<AppClasses> INSTALLED = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** Whether the app or its test APK defines the class ("a/b/C"). */
  static boolean installedHas(String internalName) {
    for (AppClasses a : INSTALLED) {
      if (a.find(internalName) != null) return true;
    }
    return false;
  }

  private static dev.apksim.dex.Hierarchy.Shape installedShape(String cls, String name, String desc) {
    for (AppClasses a : INSTALLED) {
      if (a.find(cls) != null) return a.shape(cls, name, desc);
    }
    return null;
  }

  static void onFirstFrame() {
    firstFrame = true;
    AppClasses a = activeApp;
    if (a != null) {
      if ("verbose".equals(System.getProperty("apksim.timing"))) {
        System.err.printf("[apksim] translate stats: main=%d ahead=%d specQueued=%d seeds=%d%n",
            a.translatedCount.get(), a.translatedAheadCount.get(), a.specQueued.get(), AppInfo.startupClasses().size());
      }
      synchronized (a.specSignal) {
        // Under the lock: queueProfile publishes under it, after checking firstFrame.
        a.profileSet = null;
        a.specSignal.notifyAll();
      }
      // Drop unused speculative translations and BFS state so they don't stay in heap after first frame.
      a.seedSet.clear();
      a.urgentQueue.clear();
      a.specQueue.clear();
      a.profileQueue.clear();
      a.seenSpec.clear();
      a.ahead.clear();
      a.asked.clear();
    }
  }

  /** Drops decoded DEX string/member caches, open APK ZipFiles, and parsed class-pack indices on idle trim. */
  static void trimIdle() {
    AppClasses a = activeApp;
    if (a == null || a.ready.getCount() != 0) return;
    a.found.clear();
    a.otherInterfaces.clear();
    a.shapeHashes.clear();
    a.asked.clear();
    a.usableHints = null;
    synchronized (a) {
      if (a.lazyZip != null) {
        try { a.lazyZip.close(); } catch (IOException ignored) {}
        a.lazyZip = null;
      }
      if (a.splitZips != null) {
        for (ZipFile z : a.splitZips) {
          try { z.close(); } catch (IOException ignored) {}
        }
        a.splitZips = null;
      }
    }
    for (int i = 0; i < a.defsByType.size(); i++) a.defsByType.set(i, null);
    for (DexFile dex : a.dexes) dex.clearCaches();
    ClassCache c = a.cache;
    if (c != null) c.trimIdle();
    ClassCache.trimRunTime();
  }

  /** Waits briefly for any in-flight background DEX cache writes before the process halts. */
  static void flushDexCache() {
    long deadline = System.nanoTime() + 1_500_000_000L;
    while (DEX_PENDING.get() > 0 && System.nanoTime() < deadline) {
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private static void enqueueDexWrite(Path file, ByteBuffer buf) {
    DEX_PENDING.incrementAndGet();
    DEX_WRITES.add(new DexWrite(file, buf));
    synchronized (DEX_WRITER_LOCK) {
      if (dexWriterThread == null || !dexWriterThread.isAlive()) {
        Thread t = new Thread(() -> {
          while (true) {
            DexWrite w = DEX_WRITES.poll();
            if (w == null) {
              synchronized (DEX_WRITER_LOCK) {
                if (DEX_WRITES.isEmpty()) {
                  dexWriterThread = null;
                  return;
                }
              }
              continue;
            }
            try {
              Files.createDirectories(w.file.getParent());
              Path tmp = w.file.resolveSibling(w.file.getFileName() + Storage.tmpTag());
              try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer src = w.buf.duplicate();
                src.position(0);
                while (src.hasRemaining()) out.write(src);
              }
              Files.move(tmp, w.file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
              // Next launch inflates again.
            } finally {
              DEX_PENDING.decrementAndGet();
            }
          }
        }, "apksim-dex-cache-write");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        dexWriterThread = t;
        t.start();
      }
    }
  }

  private void initSafe() {
    try {
      initDexAndCache();
    } catch (IOException e) {
      initError = e;
      ready.countDown();
    } catch (Throwable t) {
      initError = new IOException("DEX init failed", t);
      ready.countDown();
    }
  }

  private void ensureReady() {
    if (ready.getCount() == 0) {
      if (initError != null) throw new java.io.UncheckedIOException(initError);
      return;
    }
    try {
      ready.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
    if (initError != null) throw new java.io.UncheckedIOException(initError);
  }

  private void initDexAndCache() throws IOException {
    List<DexEntry> entries = new ArrayList<>();
    for (int a = 0; a < apks.size() && entries != null; a++) {
      List<DexEntry> one = scanDexEntries(apks.get(a), a);
      if (one == null) {
        entries = null;
        break;
      }
      // classes.dex must win over classes2.dex and so on, and the base's over a split's.
      one.sort((x, y) -> {
        int c = Integer.compare(x.name.length(), y.name.length());
        return c != 0 ? c : x.name.compareTo(y.name);
      });
      entries.addAll(one);
    }
    if (entries != null) {
      int n = entries.size();
      for (DexEntry e : entries) {
        dexNames.add(dexName(e.apk, e.name));
        dexCrcs.add((int) e.crc);
      }
      DexFile[] loadedDex = new DexFile[n];
      int[][] loadedDefs = new int[n][];
      String[] keys = new String[n];
      String cacheDir = System.getProperty("apksim.cache");
      int threads = Math.min(n, Math.max(1, Runtime.getRuntime().availableProcessors()));
      FileChannel[] chs = new FileChannel[apks.size()];
      try {
        for (int a = 0; a < chs.length; a++) chs[a] = FileChannel.open(apks.get(a), StandardOpenOption.READ);
        if (threads <= 1) {
          for (int i = 0; i < n; i++) loadOneDex(chs[entries.get(i).apk], entries.get(i), cacheDir, i, loadedDex, loadedDefs, keys);
        } else {
          ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "apksim-dex-inflate");
            t.setDaemon(true);
            return t;
          });
          try {
            List<CompletableFuture<Void>> fs = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
              final int idx = i;
              final DexEntry de = entries.get(i);
              fs.add(CompletableFuture.runAsync(() -> {
                try {
                  loadOneDex(chs[de.apk], de, cacheDir, idx, loadedDex, loadedDefs, keys);
                } catch (IOException e) {
                  throw new java.io.UncheckedIOException(e);
                }
              }, pool));
            }
            for (CompletableFuture<Void> f : fs) f.join();
          } catch (java.util.concurrent.CompletionException ce) {
            if (ce.getCause() instanceof java.io.UncheckedIOException u) throw u.getCause();
            throw new IOException("parallel DEX load failed", ce.getCause());
          } finally {
            pool.shutdown();
          }
        }
      } finally {
        for (FileChannel c : chs) if (c != null) c.close();
      }
      for (int i = 0; i < n; i++) {
        dexes.add(loadedDex[i]);
        defsByType.add(loadedDefs[i]);
      }
      if (MethodCounts.ON && "/app/".equals(root)) MethodCounts.layOut(dexes);
      stripKotlinMetadata = shouldStripKotlinMetadata();
      cache = hintName == null ? null : ClassCache.open(keys, hintName, stripKotlinMetadata);
    } else {
      initDexViaZipFile();
    }
    ready.countDown();
    // Kick off background acceleration immediately (while the main thread is still booting the framework).
    // Skip when a per-APK AOT cache already provides startup classes on -cp, or when opened offline by ApkAot.
    if (cache != null && !Boolean.getBoolean("apksim.apkAot") && !"/isolated/".equals(root)) {
      if (!hints().isEmpty()) {
        startTranslateAhead();
        startLoadAhead();
      } else if (SPECULATE && "/app/".equals(root) && System.getProperty("apksim.instrument") == null) {
        startSpeculateAhead();
      }
    }
  }

  private void loadOneDex(FileChannel ch, DexEntry z, String cacheDir, int idx,
      DexFile[] loadedDex, int[][] loadedDefs, String[] keys) throws IOException {
    ByteBuffer local = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
    readFully(ch, local, z.localHeader);
    if (local.getInt(0) != 0x04034b50) throw new IOException("bad local header for " + z.name);
    long dataOffset = z.localHeader + 30 + (local.getShort(26) & 0xffff) + (local.getShort(28) & 0xffff);
    ByteBuffer data;
    if (z.method == 0) {
      data = ch.map(FileChannel.MapMode.READ_ONLY, dataOffset, z.uncompSize);
    } else {
      data = inflatedDirect(ch, dataOffset, z, cacheDir);
    }
    DexFile dex = new DexFile(data);
    loadedDex[idx] = dex;
    loadedDefs[idx] = dex.classDefsByType();
    keys[idx] = String.format("%08x-%d", z.crc, z.uncompSize);
  }

  private static void readFully(FileChannel ch, ByteBuffer dst, long pos) throws IOException {
    while (dst.hasRemaining()) {
      int r = ch.read(dst, pos);
      if (r < 0) throw new IOException("unexpected EOF reading APK");
      pos += r;
    }
    dst.flip();
  }

  private static ByteBuffer inflatedDirect(FileChannel ch, long dataOffset, DexEntry z, String cacheDir) throws IOException {
    Path file = cacheDir == null ? null : Path.of(cacheDir, "dex", String.format("%08x-%d.dex", z.crc, z.uncompSize));
    if (file != null && file.toFile().length() == z.uncompSize) {
      try (FileChannel dch = FileChannel.open(file, StandardOpenOption.READ)) {
        return dch.map(FileChannel.MapMode.READ_ONLY, 0, z.uncompSize);
      }
    }
    // Direct-to-direct native zlib inflate: zero Java heap allocation for 68+ MB of DEX (avoids GC pauses & Old Gen promotion).
    ByteBuffer comp = ch.map(FileChannel.MapMode.READ_ONLY, dataOffset, z.compSize);
    ByteBuffer out = ByteBuffer.allocateDirect(z.uncompSize);
    Inflater inf = new Inflater(true);
    try {
      inf.setInput(comp);
      while (out.hasRemaining()) {
        int n = inf.inflate(out);
        if (n == 0) {
          if (inf.finished() || inf.needsDictionary() || inf.needsInput()) break;
        }
      }
      if (out.position() != z.uncompSize) {
        throw new IOException("truncated DEX inflate for " + z.name + ": " + out.position() + "/" + z.uncompSize);
      }
    } catch (DataFormatException e) {
      throw new IOException("corrupt DEX " + z.name, e);
    } finally {
      inf.end();
    }
    out.flip();
    if (file != null) enqueueDexWrite(file, out);
    return out;
  }

  /** Fallback for zip64 APKs where the fast central-directory scan returns null. */
  private void initDexViaZipFile() throws IOException {
    List<ZipEntry> entries = new ArrayList<>();
    List<ZipFile> zipOf = new ArrayList<>();
    List<Integer> apkOf = new ArrayList<>();
    for (int a = 0; a < apks.size(); a++) {
      ZipFile zip = a == 0 ? zipFile() : splitZips().get(a - 1);
      List<ZipEntry> one = new ArrayList<>();
      Enumeration<? extends ZipEntry> e = zip.entries();
      while (e.hasMoreElements()) {
        ZipEntry z = e.nextElement();
        if (DEX.matcher(z.getName()).matches()) one.add(z);
      }
      one.sort((x, y) -> {
        int c = Integer.compare(x.getName().length(), y.getName().length());
        return c != 0 ? c : x.getName().compareTo(y.getName());
      });
      for (ZipEntry z : one) {
        entries.add(z);
        zipOf.add(zip);
        apkOf.add(a);
      }
    }
    String[] keys = new String[entries.size()];
    String cacheDir = System.getProperty("apksim.cache");
    for (int i = 0; i < entries.size(); i++) {
      ZipEntry z = entries.get(i);
      ZipFile zip = zipOf.get(i);
      Path file = cacheDir == null ? null : Path.of(cacheDir, "dex", String.format("%08x-%d.dex", z.getCrc(), z.getSize()));
      ByteBuffer data;
      if (file != null && file.toFile().length() == z.getSize()) {
        try (FileChannel dch = FileChannel.open(file, StandardOpenOption.READ)) {
          data = dch.map(FileChannel.MapMode.READ_ONLY, 0, z.getSize());
        }
      } else {
        byte[] bytes;
        try (InputStream in = zip.getInputStream(z)) {
          bytes = in.readAllBytes();
        }
        if (file != null) enqueueDexWrite(file, ByteBuffer.wrap(bytes));
        data = ByteBuffer.wrap(bytes);
      }
      DexFile dex = new DexFile(data);
      keys[i] = String.format("%08x-%d", z.getCrc(), z.getSize());
      dexNames.add(dexName(apkOf.get(i), z.getName()));
      dexCrcs.add((int) z.getCrc());
      dexes.add(dex);
      defsByType.add(dex.classDefsByType());
    }
    if (MethodCounts.ON && "/app/".equals(root)) MethodCounts.layOut(dexes);
    stripKotlinMetadata = shouldStripKotlinMetadata();
    cache = hintName == null ? null : ClassCache.open(keys, hintName, stripKotlinMetadata);
  }

  private int[] defsByType(int i) {
    int[] d = defsByType.get(i);
    if (d != null) return d;
    synchronized (defsByType) {
      d = defsByType.get(i);
      if (d == null) {
        d = dexes.get(i).classDefsByType();
        defsByType.set(i, d);
      }
      return d;
    }
  }

  private boolean hasClassInDexes(String name) {
    for (int i = 0; i < dexes.size(); i++) {
      int t = dexes.get(i).findClassType(name);
      if (t >= 0 && defsByType(i)[t] >= 0) return true;
    }
    return false;
  }

  /** Whether one of the DEX files has a string that starts with {@code prefix} (ASCII). */
  private boolean hasStringInDexes(String prefix) {
    for (DexFile dex : dexes) {
      if (dex.hasStringStarting(prefix)) return true;
    }
    return false;
  }

  /**
   * Whether the app may read the {@code @kotlin.Metadata} of its classes at run time. A minified app's library classes
   * have other names (issue 1162: kotlin-reflect's ReflectionFactoryImpl was "kx"), so by what R8 leaves:
   * <ul>
   * <li>The annotation's name as a string: kotlin-reflect compares each annotation of a class with it, Moshi looks the
   *     class up by it.
   * <li>R8's marker. R8 removes the annotation from every class but those the app's rules keep it on, so what is there
   *     was asked for, and code that names the annotation's class (kotlin-metadata-jvm, the app's own) leaves nothing
   *     else to go by. An app that keeps none has nothing to leave out.
   * </ul>
   */
  private boolean readsKotlinMetadata() {
    return hasClassInDexes("kotlin/reflect/jvm/internal/ReflectionFactoryImpl")
        || hasClassInDexes("com/squareup/moshi/kotlin/reflect/KotlinJsonAdapterFactory")
        || hasClassInDexes("com/fasterxml/jackson/module/kotlin/KotlinModule")
        || hasClassInDexes("kotlin/metadata/jvm/KotlinClassMetadata")
        || hasClassInDexes("kotlinx/metadata/jvm/KotlinClassMetadata")
        || hasStringInDexes("kotlin.Metadata")
        || hasStringInDexes("~~R8{");
  }

  /**
   * Whether to leave out the classes' {@code @kotlin.Metadata} (it is read only through reflection, and is 15-20% of a
   * Kotlin class's annotations): in a launch, when nothing in the APK shows that it reads it. A test process keeps it
   * whatever the APKs bring, as a device does: its test APK reflects on the app's classes with libraries the app does
   * not have (MockK brings kotlin-reflect and tells a suspend function by it), and a test may ask for it itself.
   */
  private boolean shouldStripKotlinMetadata() {
    if ("false".equals(System.getProperty("apksim.stripKotlinMetadata"))) return false;
    return !forTests && !readsKotlinMetadata();
  }

  /** Single-pass scan of the APK's ZIP central directory for all classes*.dex entries, or null for zip64. */
  private static List<DexEntry> scanDexEntries(Path apk, int apkIndex) throws IOException {
    try (FileChannel ch = FileChannel.open(apk, StandardOpenOption.READ)) {
      long size = ch.size();
      int tail = (int) Math.min(size, 0xffff + 22);
      ByteBuffer end = ByteBuffer.allocate(tail).order(ByteOrder.LITTLE_ENDIAN);
      readFully(ch, end, size - tail);
      int eocd = -1;
      for (int i = tail - 22; i >= 0; i--) {
        if (end.getInt(i) == 0x06054b50) {
          eocd = i;
          break;
        }
      }
      if (eocd < 0) return null;
      long cdSize = end.getInt(eocd + 12) & 0xffffffffL;
      long cdOffset = end.getInt(eocd + 16) & 0xffffffffL;
      if (cdOffset == 0xffffffffL || cdSize == 0xffffffffL || cdSize > Integer.MAX_VALUE) return null;
      ByteBuffer cd = ByteBuffer.allocate((int) cdSize).order(ByteOrder.LITTLE_ENDIAN);
      readFully(ch, cd, cdOffset);
      List<DexEntry> out = new ArrayList<>();
      for (int p = 0; p + 46 <= cdSize && cd.getInt(p) == 0x02014b50; ) {
        int method = cd.getShort(p + 10) & 0xffff;
        long crc = cd.getInt(p + 16) & 0xffffffffL;
        long compSize = cd.getInt(p + 20) & 0xffffffffL;
        long uncompSize = cd.getInt(p + 24) & 0xffffffffL;
        int nameLen = cd.getShort(p + 28) & 0xffff;
        int extraLen = cd.getShort(p + 30) & 0xffff;
        int commentLen = cd.getShort(p + 32) & 0xffff;
        long header = cd.getInt(p + 42) & 0xffffffffL;
        if (nameLen >= 11 && nameLen <= 16) {
          byte[] name = new byte[nameLen];
          cd.get(p + 46, name);
          String n = new String(name, StandardCharsets.UTF_8);
          if (DEX.matcher(n).matches()) {
            if (header == 0xffffffffL || compSize == 0xffffffffL || uncompSize == 0xffffffffL
                || compSize > Integer.MAX_VALUE || uncompSize > Integer.MAX_VALUE
                || (method != 0 && method != 8)) {
              return null; // zip64 or unsupported compression: fall back to ZipFile
            }
            out.add(new DexEntry(apkIndex, n, method, crc, (int) compSize, (int) uncompSize, header));
          }
        }
        p += 46 + nameLen + extraLen + commentLen;
      }
      return out;
    }
  }

  /**
   * A DEX file's name as a baseline profile names it: "classes2.dex" in the base, "split_NAME.apk!classes.dex" in a
   * split, as ART names a split's DEX files (so none is taken for the base's file of the same name).
   */
  private String dexName(int apk, String name) {
    if (apk == 0) return name;
    Splits.Apks set = Splits.current();
    String split = set != null && apk - 1 < set.names().size() ? set.names().get(apk - 1) : String.valueOf(apk);
    return "split_" + split + ".apk!" + name;
  }

  /** The splits' archives, opened when first needed (the zip64 fallback, Java resources a split holds). */
  private List<ZipFile> splitZips() throws IOException {
    List<ZipFile> z = splitZips;
    if (z != null) return z;
    synchronized (this) {
      if (splitZips == null) {
        List<ZipFile> out = new ArrayList<>();
        for (int a = 1; a < apks.size(); a++) out.add(new ZipFile(apks.get(a).toFile()));
        splitZips = out;
      }
      return splitZips;
    }
  }

  private ZipFile zipFile() throws IOException {
    ZipFile z = lazyZip;
    if (z != null) return z;
    synchronized (this) {
      if (lazyZip == null) lazyZip = new ZipFile(apkPath.toFile());
      return lazyZip;
    }
  }

  private DexFile dexView(int idx) {
    DexFile[] views = threadViews.get();
    if (views == null) {
      views = new DexFile[dexes.size()];
      threadViews.set(views);
    }
    DexFile v = views[idx];
    if (v == null) views[idx] = v = dexes.get(idx).view();
    return v;
  }

  /**
   * Where the APK defines class "a/b/C" ({dex, classDef}), or null. The first DEX file that has it wins, as on
   * Android (classes.dex, then classes2.dex...).
   */
  private int[] find(String name) {
    ensureReady();
    int[] at = found.get(name);
    if (at == null) {
      at = NONE;
      for (int i = 0; i < dexes.size(); i++) {
        int t = dexes.get(i).findClassType(name);
        if (t >= 0) {
          int[] defs = defsByType(i);
          if (defs[t] >= 0) {
            at = new int[] {i, defs[t]};
            break;
          }
        }
      }
      found.putIfAbsent(name, at);
    }
    return at == NONE ? null : at;
  }

  /** The class's content hash (see {@link dev.apksim.dex.ClassHash}), worked out when the cache asks, on a view of its DEX file. */
  private java.util.function.Supplier<byte[]> hashOf(int[] at, String name) {
    return () -> dev.apksim.dex.ClassHash.of(dexes.get(at[0]).view(), at[1]);
  }

  private boolean isInterface(String owner) {
    int[] at = find(owner);
    if (at != null) return (dexes.get(at[0]).classAccess(at[1]) & ACC_INTERFACE) != 0;
    if (target != null && target.find(owner) != null) return target.isInterface(owner);
    AppClasses sibling = sibling(owner);
    if (sibling != null) return sibling.isInterface(owner);
    if (resolver != null && resolver.get() == loader) {
      // On the app's own path: asked of the APKs, not by loading the class, which may extend the one being translated.
      for (AppClasses a : INSTALLED) if (a.find(owner) != null) return a.isInterface(owner);
    }
    Boolean known = otherInterfaces.get(owner);
    if (known != null) return known;
    // Not computeIfAbsent: loading a class while holding the map's lock could deadlock with another thread.
    boolean is;
    try {
      ClassLoader from = resolver == null ? null : resolver.get();
      is = Class.forName(owner.replace('/', '.'), false, from != null ? from : loader).isInterface();
    } catch (ClassNotFoundException | LinkageError ex) {
      is = false;
    }
    otherInterfaces.putIfAbsent(owner, is);
    return is;
  }

  /**
   * A class's place in the hierarchy wherever the app defines it (its other DEX files, the test APK's), or null. R8
   * puts a class and its superclass in different files.
   */
  private dev.apksim.dex.Hierarchy.Shape shape(String cls, String name, String desc) {
    int[] at = find(cls);
    if (at == null) {
      if (target != null) return target.shape(cls, name, desc);
      if (resolver == null) return null;
      // Code loaded at run time: another file of its path, or the app's own classes, which its loader's parents
      // usually hold.
      AppClasses sibling = sibling(cls);
      return sibling != null ? sibling.shape(cls, name, desc) : installedShape(cls, name, desc);
    }
    DexFile d = dexView(at[0]);
    return new dev.apksim.dex.Hierarchy.Shape(d.superclassOf(at[1]), d.interfacesOf(at[1]), d.methodAccess(at[1], name, desc));
  }

  /**
   * The cache's key for a hierarchy question: {@code NUL class NUL method descriptor}; the same with a NUL after it
   * holds the next bits of the answer's hash ({@link #shapeAnswer}).
   */
  private static final char HIERARCHY = '\0';

  /**
   * A byte that changes when the answer to a hierarchy question does: 7 bits of a hash of the answer, and 7 more under
   * the question's second key (the cache keeps answers as signed bytes). A changed answer then leaves a stale entry in
   * use once in ~16,000 rather than once in 127, which matters now that packs outlive apksim's builds
   * ({@link ClassCache#runtimeHash}).
   */
  private int shapeAnswer(String key) {
    boolean second = key.charAt(key.length() - 1) == HIERARCHY;
    long h = shapeHashes.computeIfAbsent(second ? key.substring(0, key.length() - 1) : key, this::shapeHash);
    if (h < 0) return 0;
    return 1 + Math.floorMod((int) (second ? h >>> 16 : h) & 0xffff, 127); // 1..127
  }

  /** Each hierarchy question's {@link #shapeHash}: its two keys are checked together, for every class read from a pack. */
  private final ConcurrentHashMap<String, Long> shapeHashes = new ConcurrentHashMap<>();

  /** A hash (32 bits) of the answer to a hierarchy question ({@code NUL class NUL method descriptor}), or -1 for none. */
  private long shapeHash(String question) {
    int sep = question.indexOf(HIERARCHY, 1);
    String cls = question.substring(1, sep);
    String rest = question.substring(sep + 1);
    int paren = rest.indexOf('(');
    var sh = shape(cls, rest.substring(0, paren), rest.substring(paren));
    if (sh == null) return -1;
    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
    crc.update((sh.superclass() + "\n" + String.join("\n", sh.interfaces()) + "\n" + sh.access()).getBytes(StandardCharsets.UTF_8));
    return crc.getValue();
  }

  /** What a translation learned about a class it calls, or (a key starting with NUL) about the hierarchy; see {@link ClassCache}. */
  private int answer(String owner) {
    if (!owner.isEmpty() && owner.charAt(0) == HIERARCHY) return shapeAnswer(owner);
    int[] at = find(owner);
    if (at == null) {
      // For a file loaded at run time nothing around it is fixed: the app, or another file, may be another next time.
      if (resolver != null) return isInterface(owner) ? ClassCache.INTERFACE : ClassCache.CLASS;
      return target != null ? target.answer(owner) : ClassCache.NOT_APP;
    }
    return (dexes.get(at[0]).classAccess(at[1]) & ACC_INTERFACE) != 0 ? ClassCache.INTERFACE : ClassCache.CLASS;
  }

  /** Every class of this APK, by internal name (coverage reports the ones nothing ran too). */
  List<String> internalNames() {
    ensureReady();
    List<String> out = new ArrayList<>();
    for (DexFile d : dexes) {
      for (int i = 0; i < d.classDefsSize; i++) {
        String t = d.className(i);
        out.add(t.substring(1, t.length() - 1));
      }
    }
    return out;
  }

  static AppClasses active() {
    return activeApp;
  }

  /** What identifies the classes' content, cheaply: each DEX file's own checksum and size. */
  String fingerprint() {
    ensureReady();
    StringBuilder b = new StringBuilder();
    for (DexFile d : dexes) b.append(Integer.toHexString(d.checksum())).append('.').append(d.classDefsSize).append(';');
    return b.toString();
  }

  /** A class's bytes without marking it loaded (the load hints would then define it at the next start). */
  byte[] peek(String internalName) {
    int[] at = find(internalName);
    if (at == null) return null;
    if (cache != null) {
      byte[] hit = cached(at, internalName);
      if (hit != null) return hit;
    }
    Ahead a = translateOne(dexView(at[0]), at, internalName, false, true);
    return a == null ? null : a.bytes;
  }

  private void commitAhead(String internalName, int[] at, Ahead a) {
    if (a == null) return;
    if (cache != null && a.answers != null) {
      cache.put(slot(a.dex), internalName, a.bytes, a.answers, hashOf(at, internalName));
    }
    if (specActive && !firstFrame && a.refs != null) {
      enqueueUrgentBatch(a.refs);
    }
  }

  /**
   * Translates every class of the APK's DEX files that their packs lack, DEX file by DEX file, each pack saved as it is
   * done ({@link Prepare}). Returns {classes translated, packs filled}; a pack filled before costs opening it.
   * {@code beside} a listing, it gives up after 5 s of another process's fill ({@link ClassCache#fillLock}).
   */
  int[] translateAll(boolean beside) throws IOException {
    ensureReady();
    if (cache == null) throw new IOException("the class cache is off");
    boolean whole = true;
    for (int d = 0; d < dexes.size() && whole; d++) whole = cache.whole(d);
    if (whole) return new int[2];
    int[] out = new int[2];
    try (FileChannel lock = beside ? cache.fillLock(5_000, false) : cache.fillLock(60_000, true)) {
      int threads = Integer.getInteger("apksim.prepareThreads", Math.max(1, Runtime.getRuntime().availableProcessors() * 2 / 3));
      for (int d = 0; d < dexes.size(); d++) {
        if (cache.whole(d)) continue;  // (again under the lock: another process may have filled it)
        int dex = d, defs = dexes.get(d).classDefsSize;
        AtomicInteger next = new AtomicInteger(), done = new AtomicInteger(), ended = new AtomicInteger();
        Runnable work = () -> {
          DexFile view = dexes.get(dex).view();
          for (int from; (from = next.getAndAdd(32)) < defs; ) {
            for (int i = from; i < Math.min(from + 32, defs); i++) {
              String t = view.className(i), name = t.substring(1, t.length() - 1);
              int[] at = find(name);
              if (at == null || at[0] != dex || at[1] != i) continue;  // an earlier DEX file's class wins
              if (cache.has(dex, name, this::answer, null)) continue;
              if (translateOne(view, at, name, false, true) != null) done.incrementAndGet();
            }
          }
          ended.incrementAndGet();
        };
        Thread[] workers = new Thread[Math.min(threads, 1 + defs / 32)];
        for (int i = 0; i < workers.length; i++) {
          workers[i] = new Thread(work, "apksim-prepare-" + i);
          workers[i].setDaemon(true);
          workers[i].start();
        }
        for (Thread w : workers) w.join();
        cache.saveWhole(dex, ended.get() == workers.length);  // (a thread an Error ended left classes out: the next fill's)
        out[0] += done.get();
        out[1]++;
      }
      cache.tidy();
    } catch (InterruptedException e) {
      throw new IOException("interrupted");
    }
    return out;
  }

  byte[] translate(String internalName) {
    int[] at = find(internalName);
    if (at == null) return null;
    if (MethodCounts.ON && "/app/".equals(root)) MethodCounts.loaded(internalName);
    TestAot.loaded(root, internalName);
    if (!firstFrame) asked.add(internalName);
    if (profileSet != null) profileAsk(internalName);
    if (cache != null) {
      if (!aheadStarted && !Boolean.getBoolean("apksim.apkAot") && !"/isolated/".equals(root)) startTranslateAhead();
      // Only record classes needed before first frame in normal launches: recording later screens or --instrument
      // tests bloats the startup hint list and makes startLoadAhead() eagerly define thousands of unused classes.
      if (!firstFrame && !"/isolated/".equals(root) && System.getProperty("apksim.instrument") == null) cache.loaded(internalName);
      Ahead done = ahead.remove(internalName);
      if (done != null) {
        commitAhead(internalName, at, done);
        return done.bytes;
      }
      byte[] hit = cached(at, internalName);
      if (hit != null) return hit;
    }
    // Per-class coordination: if a worker is already translating this class, wait only for it.
    CompletableFuture<Ahead> mine = new CompletableFuture<>();
    CompletableFuture<Ahead> existing = inFlight.putIfAbsent(internalName, mine);
    if (existing != null) {
      Ahead res = existing.join();
      ahead.remove(internalName);
      commitAhead(internalName, at, res);
      return res == null ? null : res.bytes;
    }
    try {
      // Re-check ahead after claiming inFlight in case a worker finished right before putIfAbsent.
      Ahead done = ahead.remove(internalName);
      if (done != null) {
        mine.complete(done);
        commitAhead(internalName, at, done);
        return done.bytes;
      }
      long t0 = System.nanoTime();
      boolean collectRefs = specActive && !firstFrame;
      Ahead a = translateOne(dexView(at[0]), at, internalName, collectRefs, true);
      mine.complete(a);
      if (a == null) return null;
      if (collectRefs && a.refs != null) {
        enqueueUrgentBatch(a.refs);
      }
      long elapsed = System.nanoTime() - t0;
      translateNanos = translateNanosCount.addAndGet(elapsed);
      int n = translatedCount.incrementAndGet();
      translated = n;
      if (resolver != null) RUN_TIME_TRANSLATED.incrementAndGet();
      // serve shows this to a tab waiting on a first launch (a large app takes minutes to translate on a few CPUs).
      if (n % 500 == 0 && !Boolean.getBoolean("apksim.quiet")) {
        System.err.printf("[apksim] translated %d classes so far%n", n);
      }
      return a.bytes;
    } catch (Throwable t) {
      mine.complete(null);
      throw t;
    } finally {
      inFlight.remove(internalName, mine);
    }
  }

  private Ahead translateOne(DexFile dex, int[] at, String internalName, boolean collectRefs, boolean putCache) {
    byte[] out;
    Map<String, Byte> answers = new LinkedHashMap<>();
    List<String> refs = collectRefs ? new ArrayList<>(16) : null;
    Consumer<String> sink = refs == null ? null : refs::add;
    try {
      out = new ClassTranslator(dex, at[1], owner -> {
        answers.computeIfAbsent(owner, o -> (byte) answer(o));
        return isInterface(owner);
      }, (cls, name, desc) -> {
        String question = HIERARCHY + cls + HIERARCHY + name + desc;
        answers.computeIfAbsent(question, o -> (byte) answer(o));
        answers.computeIfAbsent(question + HIERARCHY, o -> (byte) answer(o));
        return shape(cls, name, desc);
      }, sink, stripKotlinMetadata).translate();
    } catch (RuntimeException e) {
      // The class loader would report this only as "class not found".
      System.err.println("[apksim] cannot translate " + internalName);
      e.printStackTrace();
      return null;
    }
    if (putCache && cache != null) cache.put(slot(at[0]), internalName, out, answers, hashOf(at, internalName));
    String[] refArr = refs == null || refs.isEmpty() ? null : refs.toArray(new String[0]);
    return new Ahead(out, refArr, putCache ? null : answers, at[0], at[1]);
  }

  /**
   * The cache's load hints: the classes the last launches of this package loaded. They are kept per package, so the
   * list can be the package's other build's (its minified one, in R8's names), which would stand in for a first
   * launch's speculation and leave the main thread to translate nearly everything: such a list is not used. A sample of
   * its names tells which it is. A list a launch of this build (or of an earlier one) added to holds the classes that
   * launch loaded, a ninth to a third of the APK's in the builds measured, however many other names it has gathered
   * (the other build's test runs add thousands, and a list only grows); another build's holds the few names its R8
   * rules kept (the test app's debug build: 24 of its 34,818 classes in its minified build's list).
   */
  private List<String> hints() {
    List<String> h = usableHints;
    if (h == null) {
      List<String> all = cache == null ? List.of() : cache.hints();
      // A sample spread over the list, not every name: the threads that use the list wait for this, and they find each
      // name anyway, in parallel.
      int n = Math.min(all.size(), 64), found = 0;
      for (int i = 0; i < n; i++) if (find(all.get((int) ((long) i * all.size() / n))) != null) found++;
      long classes = 0;
      for (DexFile d : dexes) classes += d.classDefsSize;
      h = hintsUsable(found, n, all.size(), classes) ? all : List.of();
      if (h.isEmpty() && !all.isEmpty() && !Boolean.getBoolean("apksim.quiet")) {
        System.err.printf("[apksim] load hints: %d of %d sampled names are classes of this APK, about %d of its %d classes (another build's list), not used%n",
            found, n, (long) found * all.size() / n, classes);
      }
      usableHints = h;
    }
    return h;
  }

  /**
   * Whether a list of {@code size} load hints, {@code found} of {@code sampled} names spread over it classes of the APK,
   * is this build's ({@link #hints}): a quarter of the sample, or enough names for one in 50 of the APK's classes.
   */
  static boolean hintsUsable(int found, int sampled, int size, long classes) {
    return found * 4 >= sampled || (long) found * size * 50 >= sampled * classes;
  }

  private void startTranslateAhead() {
    if (aheadStarted || cache == null) return;
    synchronized (this) {
      if (aheadStarted) return;
      aheadStarted = true;
    }
    if (hints().isEmpty()) return;
    Thread planner = new Thread(this::translateAhead, "apksim-translate");
    planner.setDaemon(true);
    planner.start();
  }

  /**
   * Translates, on background threads, the classes this app loaded last time that the cache cannot supply (their
   * DEX file changed). Several threads soon get ahead of the main thread, which then finds most classes ready.
   */
  private void translateAhead() {
    List<String> todo = new ArrayList<>();
    for (String name : hints()) {
      // Own pack only here: looking for the class by content hashes it, which the workers below do in parallel.
      int[] at = find(name);
      if (at != null && !cache.has(at[0], name, this::answer, null)) todo.add(name);
    }
    if (todo.isEmpty()) return;
    AtomicInteger next = new AtomicInteger();
    int threads = Integer.getInteger("apksim.translateAheadThreads", Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors() / 2)));
    AtomicInteger running = new AtomicInteger(threads);
    long t0 = System.nanoTime();
    for (int t = 0; t < threads; t++) {
      Thread worker = new Thread(() -> {
        DexFile[] views = new DexFile[dexes.size()];
        // Historical hints include later screens. Finish in-flight work, then yield to demand.
        for (int i; !firstFrame && (i = next.getAndIncrement()) < todo.size(); ) {
          String name = todo.get(i);
          if (asked.contains(name)) continue;
          int[] at = find(name);
          if (views[at[0]] == null) views[at[0]] = dexes.get(at[0]).view();
          if (cache.has(at[0], name, this::answer, () -> dev.apksim.dex.ClassHash.of(views[at[0]], at[1]))) continue;
          CompletableFuture<Ahead> mine = new CompletableFuture<>();
          if (inFlight.putIfAbsent(name, mine) != null) continue;
          try {
            Ahead a = translateOne(views[at[0]], at, name, false, true);
            mine.complete(a);
            if (a != null && !asked.contains(name)) {
              ahead.put(name, a);
              translatedAheadCount.incrementAndGet();
            }
          } catch (Throwable ex) {
            mine.complete(null);
          } finally {
            inFlight.remove(name, mine);
          }
        }
        if (running.decrementAndGet() == 0 && !Boolean.getBoolean("apksim.quiet")) {
          System.err.printf("[apksim] translated %d of %d classes missing from their pack ahead in %d ms%n",
              translatedAheadCount.get(), todo.size(), (System.nanoTime() - t0) / 1_000_000);
        }
      }, "apksim-translate-" + t);
      worker.setDaemon(true);
      worker.start();
    }
  }

  /**
   * First-ever launch of a brand-new APK (no hints yet): seeds a bounded parallel pre-translator from the manifest's
   * entry points (Application, AppComponentFactory, ContentProviders, androidx.startup Initializers, launcher Activity)
   * and then stays laser-locked 1 hop ahead of every class the main thread loads. Speculative translations are only
   * committed to {@link ClassCache} if the app actually loads them. Stops immediately once the first frame is drawn.
   */
  private void startSpeculateAhead() {
    List<String> seeds = AppInfo.startupClasses();
    if (seeds.isEmpty()) return;
    specActive = true;
    seedSet.addAll(seeds);
    for (String s : seeds) enqueueSpec(s, true);
    // Read here, not at class initialization: a standby takes the launch with the switch (the launcher's warm list).
    if (Boolean.parseBoolean(System.getProperty("apksim.baselineProfile", "true"))) {
      Thread profile = new Thread(this::queueProfile, "apksim-profile");
      profile.setDaemon(true);
      profile.start();
    }
    int cpus = Runtime.getRuntime().availableProcessors();
    // Keep background workers well within P-core headroom so the main thread and JIT are never preempted.
    int threads = Integer.getInteger("apksim.speculateThreads", Math.max(2, Math.min(3, cpus / 4)));
    for (int t = 0; t < threads; t++) {
      Thread w = new Thread(this::speculateWorker, "apksim-spec-" + t);
      w.setDaemon(true);
      w.setPriority(Thread.NORM_PRIORITY - 1);
      w.start();
    }
  }

  /**
   * Pushes a newly loaded class's references onto the front of {@link #urgentQueue} in reverse order so its
   * superclass, interfaces, fields, and {@code <clinit>}/{@code <init>} targets are translated first.
   */
  private void enqueueUrgentBatch(String[] refs) {
    if (firstFrame) return;
    boolean added = false;
    Set<String> ps = profileSet;
    for (int i = refs.length - 1; i >= 0; i--) {
      String ref = refs[i];
      if (ref == null || ref.isEmpty() || ref.charAt(0) == '[') continue;
      if (ps != null && !ps.contains(ref)) continue;  // most of a class's references are never loaded; the profile knows
      if (!seenSpec.add(ref)) continue;
      if (find(ref) == null) continue;
      urgentQueue.addFirst(ref);
      added = true;
    }
    if (added) {
      synchronized (specSignal) {
        specSignal.notifyAll();
      }
    }
  }

  private void enqueueSpec(String ref, boolean urgent) {
    if (firstFrame || ref == null || ref.isEmpty() || ref.charAt(0) == '[') return;
    // With a profile the walk from the manifest keeps to its classes, as far as they go: in the order references lead
    // to them, which the profile's own order (by name) is not.
    Set<String> ps = profileSet;
    boolean inProfile = ps != null && ps.contains(ref);
    if (!urgent && ps != null && !inProfile) return;
    if (!urgent && !inProfile && specQueued.get() >= SPEC_CAP) return;
    if (!seenSpec.add(ref)) return;
    if (find(ref) == null) return;
    if (urgent) {
      urgentQueue.addLast(ref);
    } else {
      if (!inProfile && specQueued.incrementAndGet() > SPEC_CAP) return;
      specQueue.add(ref);
    }
    synchronized (specSignal) {
      specSignal.notify();
    }
  }

  /**
   * Steers a launch with no load hints by the APK's baseline profile ({@link BaselineProfile}: release builds made with
   * a generated profile ship one). Once it is read, the speculation keeps to the classes it names: of the references
   * each loaded class makes (most of which a launch never loads) and of the walk from the manifest (within the profile,
   * past its cap); and its classes, those with startup methods first, fill the threads' idle time. The large R8 app's
   * profile names 96% of the ~3,000 classes its first frame loads (and ~2,800 it does not): its first launch with no
   * cache went from 633 to 539 ms. A profile made of its libraries' rules alone (the test app's names 75%) would hold
   * the app's own classes back, so one that does not name the activity the launch starts is not used, and one that
   * misses too many of the classes the app asks for is dropped ({@link #profileAsk}). Speculative like the rest: a
   * translation is kept only if the app asks for its class before the first frame.
   */
  private void queueProfile() {
    try {
      ZipFile zip = zipFile();
      ZipEntry z = zip.getEntry(BaselineProfile.ENTRY);
      if (z == null || z.getSize() > BaselineProfile.MAX_BYTES) return;
      byte[] bytes;
      try (InputStream in = zip.getInputStream(z)) {
        bytes = in.readNBytes(BaselineProfile.MAX_BYTES + 1);
      }
      if (bytes.length > BaselineProfile.MAX_BYTES) return;
      java.util.LinkedHashSet<String> startup = new java.util.LinkedHashSet<>(), rest = new java.util.LinkedHashSet<>();
      for (BaselineProfile.Dex p : BaselineProfile.parse(bytes)) {
        int i = dexNames.indexOf(p.name());
        if (i < 0) continue;
        if (dexCrcs.get(i) != p.checksum()) continue;  // made for another build of this DEX file (ART keeps its zip CRC)
        DexFile d = dexes.get(i).view();
        int types = d.typeIdsSize(), methods = d.methodIdsSize;
        java.util.BitSet early = new java.util.BitSet();
        for (int m : p.startupMethods()) if (m < methods) early.set(d.methodOwner(m));
        for (int t = early.nextSetBit(0); t >= 0 && t < types; t = early.nextSetBit(t + 1)) startup.add(d.internalType(t));
        for (int t : p.classTypes()) if (t < types) rest.add(d.internalType(t));
      }
      rest.removeAll(startup);
      int queued = 0;
      Set<String> all = ConcurrentHashMap.newKeySet();
      for (Set<String> group : List.of(startup, rest)) {
        for (String n : group) {
          if (firstFrame) return;
          if (n.charAt(0) == '[' || find(n) == null) continue;
          all.add(n);
          queued++;
        }
      }
      String start = AppInfo.startActivityClass();
      if (start == null || !all.contains(start)) {
        if (queued > 0 && !Boolean.getBoolean("apksim.quiet")) {
          System.err.printf("[apksim] baseline profile: %d classes, not used: the activity the app starts is not one%n", queued);
        }
        return;
      }
      for (Set<String> group : List.of(startup, rest)) {
        for (String n : group) if (all.contains(n)) profileQueue.add(n);
      }
      // Queued first: profileAsk can drop the profile from here on, and clears the queue when it does.
      synchronized (specSignal) {
        if (firstFrame) {
          profileQueue.clear();  // onFirstFrame's clear may have come before these
          return;
        }
        profileSet = all;
        specSignal.notifyAll();
      }
      if (queued > 0 && !Boolean.getBoolean("apksim.quiet")) {
        System.err.printf("[apksim] baseline profile: %d classes to translate ahead (%d with startup methods)%n", queued, startup.size());
      }
    } catch (IOException | RuntimeException e) {
      // No profile, or one this does not read: the other predictions only.
    }
  }

  /**
   * Counts a class the app asked for against the profile: one that misses more than one in eight of them, from the
   * 200th on, was made for other code paths (an older build's, or its libraries' alone) and stops steering the
   * speculation. The large R8 app's misses stay under 5% all through its first launch; the test app's library-only
   * profile misses 16% of its first 200 (it is not used anyway: it does not name the app's activity).
   */
  private void profileAsk(String name) {
    Set<String> ps = profileSet;
    if (ps == null || firstFrame) return;
    int asks = profileAsks.incrementAndGet();
    int misses = ps.contains(name) ? profileMisses.get() : profileMisses.incrementAndGet();
    if (asks < 200 || misses * 8 <= asks) return;
    synchronized (specSignal) {
      if (profileSet != ps) return;
      profileSet = null;
    }
    profileQueue.clear();
    if (!Boolean.getBoolean("apksim.quiet")) {
      System.err.printf("[apksim] baseline profile: dropped, %d of the %d classes asked for since it was read are not in it%n", misses, asks);
    }
  }

  private void speculateWorker() {
    DexFile[] views = new DexFile[dexes.size()];
    while (!firstFrame) {
      String name = urgentQueue.pollFirst();
      if (name == null) name = specQueue.poll();
      boolean fromProfile = false;
      if (name == null && (name = profileQueue.poll()) != null) {
        if (!seenSpec.add(name)) continue;  // the queues above have had it
        fromProfile = true;
      }
      if (name == null) {
        synchronized (specSignal) {
          if (firstFrame) return;
          if (urgentQueue.isEmpty() && specQueue.isEmpty() && profileQueue.isEmpty()) {
            try {
              specSignal.wait(25);
            } catch (InterruptedException e) {
              return;
            }
          }
        }
        continue;
      }
      Set<String> ps = profileSet;
      if (!fromProfile && ps != null && !ps.contains(name) && !seedSet.contains(name)) {
        // Queued before the profile was read. Not seen yet, so that a reference can queue it again if the profile is
        // dropped (profileAsk); the queues take no class the profile does not name while it is in use.
        seenSpec.remove(name);
        continue;
      }
      if (asked.contains(name) || ahead.containsKey(name)) continue;
      int[] at = find(name);
      if (at == null) continue;
      if (cache != null && cache.has(at[0], name, this::answer, null)) continue;
      CompletableFuture<Ahead> mine = new CompletableFuture<>();
      if (inFlight.putIfAbsent(name, mine) != null) continue;
      try {
        if (views[at[0]] == null) views[at[0]] = dexes.get(at[0]).view();
        Ahead a = translateOne(views[at[0]], at, name, true, false);
        mine.complete(a);
        if (a != null && !firstFrame && !asked.contains(name)) {
          ahead.put(name, a);
          if (firstFrame) {
            ahead.remove(name, a);
            return;
          }
          translatedAheadCount.incrementAndGet();
          // Bounded cold BFS from manifest seeds only while specQueued < SPEC_CAP (with a profile: within its classes, see
          // enqueueSpec); live main-thread loads drive urgentQueue directly.
          if (a.refs != null && (profileSet != null || specQueued.get() < SPEC_CAP)) {
            for (String ref : a.refs) enqueueSpec(ref, false);
          }
        }
      } catch (Throwable ex) {
        mine.complete(null);
      } finally {
        inFlight.remove(name, mine);
      }
    }
  }

  /**
   * Loads (defines, without initializing: no app code runs) the classes the app loaded last time, in that order, on
   * background threads, while the main thread starts the framework and then the app.
   */
  void loadAhead() {
    // When async init is running, initDexAndCache() kicks off startLoadAhead() as soon as DEX + cache are ready.
    if (ready.getCount() == 0) startLoadAhead();
  }

  private volatile boolean loadAheadStarted;

  private void startLoadAhead() {
    // (--record-profile lists the classes the app asks for: one loaded ahead would look as if it had.)
    // Not in test runs: the hints are what a launch of the app loads, and a test that does not start the app uses few of
    // them. Machines running tests are short of CPU, not of threads: 11-20% of a one-test process's CPU-seconds went
    // into it on the test app, for no shorter a process (docs/perf-plan.md "A test process's start").
    String on = System.getProperty("apksim.loadAhead", String.valueOf(System.getProperty("apksim.instrument") == null));
    if (loadAheadStarted || cache == null || MethodCounts.ON || !Boolean.parseBoolean(on)) return;
    synchronized (this) {
      if (loadAheadStarted) return;
      loadAheadStarted = true;
    }
    List<String> names = hints();
    if (names.isEmpty()) return;
    Set<String> replaced = ReplacedClasses.known();
    AtomicInteger next = new AtomicInteger();
    int threads = Integer.getInteger("apksim.loadAheadThreads", Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));
    for (int t = 0; t < threads; t++) {
      Thread worker = new Thread(() -> {
        // Historical hints include later screens. Finish in-flight work, then yield to demand.
        for (int i; !firstFrame && (i = next.getAndIncrement()) < names.size(); ) {
          String name = names.get(i);
          if (find(name) == null || skipsReplaced(name, replaced)) continue;
          try {
            Class.forName(name.replace('/', '.'), false, loader);
          } catch (Throwable e) {
            // Gone from this build, or broken: the app finds out itself if it asks.
          }
        }
      }, "apksim-load-" + t);
      worker.setDaemon(true);
      worker.start();
    }
  }

  /** Whether load-ahead should skip {@code name} because it or a supertype in this APK was hot-fixed on an earlier launch. */
  private boolean skipsReplaced(String name, Set<String> replaced) {
    if (replaced.isEmpty()) return false;
    if (replaced.contains(name)) return true;
    Set<String> seen = new java.util.HashSet<>();
    java.util.ArrayDeque<String> q = new java.util.ArrayDeque<>();
    q.add(name);
    seen.add(name);
    while (!q.isEmpty()) {
      String cur = q.poll();
      int[] at = find(cur);
      if (at == null) continue;
      DexFile d = dexView(at[0]);
      String sup = d.superclassOf(at[1]);
      if (sup != null) {
        if (replaced.contains(sup)) return true;
        if (seen.add(sup)) q.add(sup);
      }
      for (String iface : d.interfacesOf(at[1])) {
        if (replaced.contains(iface)) return true;
        if (seen.add(iface)) q.add(iface);
      }
    }
    return false;
  }

  int translatedAhead() {
    return translatedAheadCount.get();
  }

  int cached() {
    return cache == null ? 0 : cache.hits;
  }

  private InputStream open(String path) throws IOException {
    if (path.startsWith(root)) path = path.substring(root.length());
    if (path.endsWith(".class")) {
      String name = path.substring(0, path.length() - 6);
      // Files the app put on its own path while it runs (AppLoader): nearly always none.
      AppLoader.Added added = "/app/".equals(root) ? AppLoader.added() : null;
      byte[] b = added == null ? null : added.first(name);
      if (b == null && find(name) != null) b = translate(name);
      if (b == null && added != null && !installedHas(name)) b = added.last(name);
      if (b != null) return new ByteArrayInputStream(b);
    } else {
      ZipFile zip = zipFile();
      ZipEntry z = zip.getEntry(path);
      if (z != null) {
        // Mockito's mock maker: a JVM one for the ART makers test APKs name (MockMakers, --mock-maker).
        if (path.equals(MockMakers.RESOURCE)) return MockMakers.serve(zip.getInputStream(z));
        return zip.getInputStream(z);
      }
      // A Java resource a feature split brings (after the base's, as its class loader finds them).
      if (apks.size() > 1) {
        for (ZipFile split : splitZips()) {
          ZipEntry e = split.getEntry(path);
          if (e != null) return split.getInputStream(e);
        }
      }
      AppLoader.Added added = "/app/".equals(root) ? AppLoader.added() : null;
      InputStream in = added == null ? null : added.resource(path);
      if (in != null) return in;
    }
    throw NOT_FOUND;
  }

  private static final FileNotFoundException NOT_FOUND = new FileNotFoundException() {
    @Override
    public synchronized Throwable fillInStackTrace() {
      return this;
    }
  };

  static AppClasses install(Path apk) throws Exception {
    AppClasses c = install(apk, "/app/", null, System.getProperty("apksim.package"), true);
    activeApp = c;
    return c;
  }

  /**
   * Adds a test APK's classes after the app's, as Android does for an instrumentation that targets the app: both run
   * in one process and the test calls the app's classes directly. AGP leaves out of the test APK what the app has.
   */
  static AppClasses installTest(Path apk, AppClasses app) throws Exception {
    return install(apk, "/test/", app, System.getProperty("apksim.package") + ".test", false);
  }

  /**
   * An APK whose classes stay apart from the app's: an instrumentation installed over adb, which brings its own copies
   * of libraries the app also has (Kotlin, AndroidX Test, often minified into each other). Its loader asks
   * {@link #translate} itself (LiveInstrumentation.Loader); nothing is added to the class path.
   */
  static AppClasses isolated(Path apk) throws IOException {
    return new AppClasses(apk, "/isolated/", null, null, false);
  }

  /** Opens the APK's DEX files and class cache offline (no URLClassPath changes, no background threads) for {@link ApkAot}. */
  static AppClasses forHints(Path apk, String hintName) throws IOException {
    return new AppClasses(apk, "/isolated/", null, hintName, false);
  }

  /**
   * The app's classes for {@link ApkAot}'s cache for a pair of APKs: as a test process translates them (Kotlin's
   * metadata kept), since that process loads them from the cache.
   */
  static AppClasses forTestHints(Path apk, String hintName) throws IOException {
    return new AppClasses(apk, "/isolated/", null, hintName, false, true);
  }

  /** The same for a test APK, whose classes call {@code app}'s ({@link ApkAot}'s cache for a pair of APKs). */
  static AppClasses forHints(Path apk, AppClasses app, String hintName) throws IOException {
    return new AppClasses(apk, "/isolated/", app, hintName, false);
  }

  /** Startup hints recorded for this APK, or empty if none yet. */
  List<String> startupHints() {
    ensureReady();
    return hints();
  }

  /** The APK's loaded DEX files, in lookup order. */
  List<DexFile> dexFiles() {
    ensureReady();
    return dexes;
  }

  /** True if {@code internalName} is defined in this APK's DEX files. */
  boolean hasClass(String internalName) {
    ensureReady();
    return find(internalName) != null;
  }

  /** The test APK's classes, in DEX order, as "a.b.C". */
  List<String> classNames() {
    ensureReady();
    java.util.Set<String> out = new java.util.LinkedHashSet<>();
    for (DexFile dex : dexes) {
      for (int i = 0; i < dex.classDefsSize; i++) {
        String d = dex.className(i);
        out.add(d.substring(1, d.length() - 1).replace('/', '.'));
      }
    }
    return new ArrayList<>(out);
  }

  private static AppClasses install(Path apk, String rootPath, AppClasses target, String hintName, boolean async) throws Exception {
    AppClasses classes = new AppClasses(apk, rootPath, target, hintName, async);
    URLStreamHandler handler = new URLStreamHandler() {
      @Override
      protected URLConnection openConnection(URL u) {
        return new URLConnection(u) {
          private InputStream in;

          @Override
          public void connect() throws IOException {
            if (in == null) in = classes.open(MappedClassPath.decodePercent(u.getPath()));
          }

          @Override
          public InputStream getInputStream() throws IOException {
            connect();
            return in;
          }

          // Without a length the JDK reads a class into a buffer it grows (1K, 3K, 7K, ...) and then trims; with it,
          // into one array of the class's size: ~15 MB less allocated before the test app's first frame.
          @Override
          public long getContentLengthLong() {
            try {
              connect();
            } catch (IOException e) {
              return -1;
            }
            return in instanceof ByteArrayInputStream b ? b.available() : -1;
          }
        };
      }
    };
    URL root = new URL(null, "apksim:" + rootPath, handler);
    Field ucp = classes.loader.getClass().getSuperclass().getDeclaredField("ucp");
    ucp.setAccessible(true);
    Object path = ucp.get(classes.loader);
    Method add = path.getClass().getDeclaredMethod("addURL", URL.class);
    add.setAccessible(true);
    add.invoke(path, root);
    INSTALLED.add(classes);
    return classes;
  }
}
