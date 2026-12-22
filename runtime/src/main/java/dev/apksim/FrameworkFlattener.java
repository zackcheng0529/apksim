package dev.apksim;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.robolectric.internal.ShadowProvider;

/**
 * Offline framework-jar trampoline flattener (docs/perf-plan.md, B2).
 *
 * <p>Robolectric's instrumented Android framework jar wraps every method, constructor, static initializer, and
 * {@code $$robo$init} call in an {@code invokedynamic} or reflective {@code classInitializing} trampoline. On every
 * cold launch, linking those call sites spins ~1,100 runtime {@code LambdaForm$MH} hidden classes and burns ~20-30%
 * of startup time.
 *
 * <p>For every framework method that NO shadow in Robolectric's {@link ShadowProvider}s or {@code apksim.jar} can ever
 * intercept (non-native methods only, so {@link Gaps} keeps counting unshadowed natives), this tool rewrites the
 * {@code invokedynamic} directly into the underlying {@code invokespecial}/{@code invokestatic} call to the class's
 * {@code $$robo$$} body. It likewise rewrites unshadowed {@code <clinit>} trampolines to call
 * {@code __staticInitializer__()} directly, and rewrites {@code $$robo$init()} on classes with no shadow anywhere in
 * their superclass chain to store {@code InvokeDynamicSupport.NO_SHADOW} directly.
 *
 * <p>All {@code $$robo$$} bodies remain intact (so {@code Shadow.directlyOn} and {@code Shadow.invokeConstructor} keep
 * working), all shadowed methods and all native methods stay untouched, and the original
 * {@code android-all-instrumented-*.jar} is never modified (keeping {@code APKSIM_FLAT_FRAMEWORK=0} as an instant A/B
 * switch and preserving {@code resources.arsc} in {@code robolectric.dependency.dir}).
 *
 * <p>It also moves the static fields of the classes in {@link #STATICS_APART} into a class of their own
 * ({@code X$ApksimStatics}), because of how HotSpot runs a static initializer: until a class is fully initialized, each
 * {@code getstatic}/{@code putstatic} of one of its fields goes through the VM's resolution path again (the interpreter
 * does not rewrite the instruction, and C1's code calls its patching stub every time), ~0.4 us each instead of a
 * load. An initializer that loops over its own class's tables pays that per iteration: tagsoup's {@code HTMLScanner}
 * builds its state index with ~0.8 million of them, 320 ms interpreted or under C1 and 60 ms under C2 where the same
 * loops over locals take 2-7 ms, and {@code Html.fromHtml} runs it on the main thread. The fields' new holder has no
 * initializer, so it is initialized at its first use and the loops run at full speed. Of the framework's 46 static
 * initializers that touch their own statics in a loop, it is the only one with nested loops (the others run a few
 * hundred iterations, under a millisecond). A class listed there must not have its static fields read by name
 * (reflection, a shadow's accessor): every {@code getstatic}/{@code putstatic} in the jar that names one is redirected,
 * nothing else. Nor may it have a {@code <clinit>} of its own beside Robolectric's three instructions: one that is
 * replayed as it is ({@code ClinitFlattener}) is not redirected.
 *
 * <p>Last, it redirects the framework's references to JDK-internal classes ({@link #JDK_INTERNALS}) and to members
 * libcore added to public ones ({@link #JDK_MEMBERS}) to the stand-ins in {@link JdkInternals}, and fails the build at
 * one that is neither redirected nor accounted for in {@link #JDK_LEFT}: on the JVM such a call throws
 * IllegalAccessError, NoClassDefFoundError or NoSuchMethodError (issue 1078).
 * It also has ExpatParser's static initializer load the library with its native methods ({@link NativeExpat}), and the
 * framework's own calls of javax.xml's parser factories get Android's, as an app's do ({@link AndroidXml}).
 */
public final class FrameworkFlattener {
  private static final int ASM = Opcodes.ASM9;
  private static final String IDS = "org/robolectric/internal/bytecode/InvokeDynamicSupport";
  private static final String RI = "org/robolectric/internal/bytecode/RobolectricInternals";
  private static final String IMPLEMENTS_DESC = "Lorg/robolectric/annotation/Implements;";
  private static final String IMPLEMENTATION_DESC = "Lorg/robolectric/annotation/Implementation;";
  private static final String FOR_TYPE_DESC = "Lorg/robolectric/util/reflector/ForType;";
  private static final String DIRECT_DESC = "Lorg/robolectric/util/reflector/Direct;";
  private static final String WITH_NAME_DESC = "Lorg/robolectric/util/reflector/WithType;";
  private static final String VERSION = "b2-v21";
  /** Classes whose static fields live in {@code X$ApksimStatics} (see the class comment). */
  private static final Set<String> STATICS_APART = Set.of("org/ccil/cowan/tagsoup/HTMLScanner");
  private static final String STATICS_SUFFIX = "$ApksimStatics";
  /** Its static initializer calls its first native method, after {@link NativeExpat#load}, which this adds. */
  private static final String EXPAT_PARSER = "org/apache/harmony/xml/ExpatParser";
  /** Android's parser factories, whose base classes are the JDK's here (see {@link #addXIncludeRefusal}). */
  private static final Set<String> XML_FACTORIES = Set.of("org/apache/harmony/xml/parsers/SAXParserFactoryImpl",
      "org/apache/harmony/xml/parsers/DocumentBuilderFactoryImpl");
  /** JDK-internal classes the framework calls, and what stands in for each. */
  private static final Map<String, String> JDK_INTERNALS = Map.of(
      "sun/security/jca/Providers", "dev/apksim/JdkInternals$Providers",
      "sun/security/pkcs/PKCS7", "dev/apksim/JdkInternals$PKCS7",
      "sun/security/pkcs/SignerInfo", "dev/apksim/JdkInternals$SignerInfo",
      "sun/util/locale/provider/CalendarDataUtility", "dev/apksim/JdkInternals$CalendarDataUtility",
      "sun/util/locale/LanguageTag", "dev/apksim/JdkInternals$LanguageTag",
      "sun/misc/CompoundEnumeration", "dev/apksim/JdkInternals$CompoundEnumeration");
  /**
   * Members libcore added to public JDK classes, and the static method of {@link JdkInternals} that answers for each: an
   * instance method's receiver comes first.
   */
  private static final Map<String, String> JDK_MEMBERS = Map.ofEntries(
      Map.entry("java/lang/System.logI", "logI"),
      Map.entry("java/lang/System.logW", "logW"),
      Map.entry("java/net/DatagramSocket.getFileDescriptor$", "getFileDescriptor"),
      Map.entry("java/net/InetAddress.getAllByNameOnNet", "getAllByNameOnNet"),
      Map.entry("java/net/InetAddress.getByNameOnNet", "getByNameOnNet"),
      Map.entry("java/net/InetAddress.parseNumericAddress", "parseNumericAddress"),
      Map.entry("java/nio/ByteBuffer.setAccessible", "setAccessible"),
      Map.entry("java/text/DateFormat.is24Hour", "is24Hour"),
      Map.entry("java/util/zip/ZipEntry.getDataOffset", "getDataOffset"));
  /** The references that stay as they are: why that breaks nothing (or what it still breaks), the class, what it names. */
  private static final String[][] JDK_LEFT = {
      {"cleaner is shadowed", "android/system/SystemCleaner", "jdk/internal/ref/CleanerFactory"},
      {"the system server's calls and handleBindApplication, neither made here (is24Hour reads the setting itself)",
          "android/app/ActivityThread", "java/net/InetAddress.clearDnsCache", "java/text/DateFormat.set24HourTimePref"},
      {"the same", "android/app/ActivityThread$ApplicationThread",
          "java/net/InetAddress.clearDnsCache", "java/text/DateFormat.set24HourTimePref"},
      {"after NetworkUtils.bindProcessToNetwork succeeds, a native that answers false here",
          "android/net/ConnectivityManager", "java/net/InetAddress.clearDnsCache"},
      {"HIDL services', of which there are none", "android/os/HidlMemoryUtil", "java/nio/DirectByteBuffer.<init>"},
      {"map is shadowed", "android/os/SharedMemory", "java/nio/DirectByteBuffer.<init>"},
      {"CryptoObject.getOpId, which asks, is shadowed", "android/security/keystore2/AndroidKeyStoreProvider",
          "java/security/Signature.getCurrentSpi", "javax/crypto/Cipher.getCurrentSpi",
          "javax/crypto/KeyAgreement.getCurrentSpi", "javax/crypto/Mac.getCurrentSpi"},
      {"feedIntoDataDigester is shadowed (ApkSignatures)",
          "android/util/apk/MemoryMappedFileDataSource", "java/nio/DirectByteBuffer.<init>"},
      {"libcore's charsets; the JDK's are the ones here",
          "com/android/icu/charset/CharsetEncoderICU", "java/nio/charset/CharsetEncoder.<init>"},
      {"the zygote's", "com/android/internal/os/ZygoteInit", "java/security/Provider.warmUpServiceProvision"},
      {"the zygote's", "com/android/internal/os/ZygoteServer", "java/io/FileDescriptor.getInt$"},
      {"the zygote's", "dalvik/system/ZygoteHooks", "java/io/FileDescriptor.cloneForFork", "java/lang/Daemons",
          "java/lang/Math.setRandomSeedInternal", "java/util/Locale.cleanCache", "sun/util/locale/BaseLocale"},
      {"asked by Conscrypt's native-backed sockets, keys and certificates; TLS and X.509 are the JDK's",
          "com/android/org/conscrypt/Platform", "java/net/Socket.getFileDescriptor$",
          "java/security/spec/ECParameterSpec.getCurveName", "java/security/spec/ECParameterSpec.setCurveName",
          "sun/security/x509/AlgorithmId"},
      {"ART's method handle transformers; MethodHandle is the JDK's",
          "dalvik/system/EmulatedStackFrame", "java/lang/invoke/MethodType.ptypes", "java/lang/invoke/MethodType.rtype"},
      {"the same", "dalvik/system/EmulatedStackFrame$Range", "java/lang/invoke/MethodType.ptypes"},
      {"the same", "dalvik/system/EmulatedStackFrame$StackFrameAccessor",
          "java/lang/invoke/MethodType.ptypes", "java/lang/invoke/MethodType.rtype", "sun/invoke/util/Wrapper"},
      {"RuntimeInit's, as a process starts", "dalvik/system/RuntimeHooks", "java/lang/Thread.setUncaughtExceptionPreHandler"},
      {"Process.setThreadPriority, which asks, is shadowed; nothing in the framework calls the others",
          "dalvik/system/VMRuntime", "java/lang/Thread.getPosixNicenessInternal",
          "java/lang/Thread.setPosixNicenessInternal", "java/lang/ref/FinalizerReference"},
      {"ART's virtual threads; Thread is the JDK's", "dalvik/system/VirtualThreadContext",
          "java/lang/Thread.acquireThinLockId", "java/lang/Thread.releaseThinLockId", "jdk/internal/misc/Unsafe"},
      {"create, which asks, is shadowed (ShadowSimZoneStrings)",
          "libcore/icu/TimeZoneNames$ZoneStringsCache", "java/util/TimeZone.createGmtOffsetString"},
      {"close is shadowed", "libcore/io/BlockGuardOs", "java/io/FileDescriptor.isSocket$"},
      {"acquireRawFd (Descriptors) and setFdOwner are shadowed", "libcore/io/IoUtils",
          "java/io/FileDescriptor.getOwnerId$", "java/io/FileDescriptor.setOwnerId$"},
      {"shadowed (DexLoading)", "libcore/io/ClassPathURLStreamHandler",
          "java/util/jar/JarFile.<init>", "sun/net/www/ParseUtil", "sun/net/www/protocol/jar/Handler"},
      {"libcore's sockets; the JDK's are the ones here", "libcore/io/IoBridge", "java/net/BindException.<init>",
          "java/net/ConnectException.<init>", "java/net/DatagramPacket.setReceivedLength",
          "java/net/InetSocketAddress.<init>", "java/net/PortUnreachableException.<init>"},
      {"libcore's Class asks; the JDK's is the one here",
          "libcore/reflect/RecordComponents", "java/lang/Class.getRecordAnnotationElement"},
      {"nothing in the framework uses this format, gone from the JDK",
          "org/apache/commons/compress/compressors/pack200/Pack200CompressorInputStream",
          "java/util/jar/Pack200", "java/util/jar/Pack200$Unpacker"},
      {"the same", "org/apache/commons/compress/compressors/pack200/Pack200CompressorOutputStream",
          "java/util/jar/Pack200", "java/util/jar/Pack200$Packer"},
      {"the same", "org/apache/commons/compress/compressors/pack200/Pack200Utils",
          "java/util/jar/Pack200", "java/util/jar/Pack200$Packer", "java/util/jar/Pack200$Unpacker"},
  };
  /** Classes of the system server, which apksim does not run: left as they are. */
  private static final String SYSTEM_SERVER = "com/android/server/";
  /** Sentinel set meaning every method of a shadowed target class must stay untouched. */
  private static final Set<String> OPAQUE = Set.of("<OPAQUE>");

  private FrameworkFlattener() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 3) {
      System.err.println("usage: FrameworkFlattener <framework-jar> <out-jar> <jar-or-dir>...");
      System.exit(2);
    }
    Path frameworkJar = Path.of(args[0]).toAbsolutePath();
    Path outJar = Path.of(args[1]).toAbsolutePath();
    Path stampFile = outJar.resolveSibling(outJar.getFileName() + ".stamp");
    List<Path> scanJars = new ArrayList<>();
    for (int i = 2; i < args.length; i++) {
      Path p = Path.of(args[i]).toAbsolutePath();
      if (Files.isDirectory(p)) {
        try (var s = Files.list(p)) {
          s.filter(f -> f.getFileName().toString().endsWith(".jar"))
              .filter(f -> !f.getFileName().toString().startsWith("android-all-instrumented-"))
              .filter(f -> !f.getFileName().toString().startsWith("nativeruntime-dist-"))
              .sorted()
              .forEach(scanJars::add);
        }
      } else if (Files.isRegularFile(p)) {
        scanJars.add(p);
      }
    }

    long t0 = System.nanoTime();
    ShadowIndex shadows = discoverShadows(scanJars);
    String stamp = computeStamp(frameworkJar, shadows);
    if (Files.isRegularFile(outJar) && Files.isRegularFile(stampFile)
        && stamp.equals(Files.readString(stampFile).trim())) {
      return;
    }

    Stats stats = flatten(frameworkJar, outJar, shadows);
    Files.writeString(stampFile, stamp + "\n");
    long ms = (System.nanoTime() - t0) / 1_000_000;
    System.err.printf("[apksim] flattened %s -> %s in %d ms (classes=%d shadowedTargets=%d indyFlat=%d indyKept=%d roboInlined=%d clinitFlat=%d clinitInlined=%d ctorPruned=%d ctorInlined=%d initFlat=%d roboDupPruned=%d reflectors=%d)%n",
        frameworkJar.getFileName(), outJar.getFileName(), ms,
        stats.classes.get(), shadows.shadowedTargets.size(),
        stats.indyFlat.get(), stats.indyKept.get(), stats.roboInlined.get(),
        stats.clinitFlat.get(), stats.clinitInlined.get(), stats.ctorPruned.get(), stats.ctorInlined.get(), stats.initFlat.get(),
        stats.roboDupPruned.get(), stats.reflectorsPregen.get());
  }

  private static final class ShadowIndex {
    /** Normalized dot-form and canonical-dot-form names of every shadowed target class. */
    final Set<String> shadowedTargets = new HashSet<>();
    /** Target name (both binary dot and canonical dot forms) -> set of shadowed method names (or OPAQUE). */
    final Map<String, Set<String>> shadowedMethods = new HashMap<>();
    /** Target internal name (or dot name) -> method names called via @Direct Reflector (keep $$robo$$). */
    final Map<String, Set<String>> directMethods = new HashMap<>();
    /** Target dot/canonical names referenced by @ForType (keep __constructor__ / $$robo$$$__constructor__). */
    final Set<String> reflectorTargets = new HashSet<>();
    /** Internal names of classes whose __staticInitializer__ is invoked explicitly (DefaultNativeRuntimeLoader). */
    final Set<String> deferredStaticInits = new HashSet<>();
    /** Internal names of all @ForType reflector interfaces discovered across runtime + Robolectric jars. */
    final Set<String> forTypeInterfaces = new TreeSet<>();
    /** Raw classfile bytes of each @ForType interface, hashed into the flattener stamp so edits trigger reflattening. */
    final Map<String, byte[]> forTypeInterfaceBytes = new TreeMap<>();

    boolean isShadowed(String internalName) {
      String dot = internalName.replace('/', '.');
      if (shadowedTargets.contains(dot)) return true;
      String canon = dot.replace('$', '.');
      return shadowedTargets.contains(canon);
    }

    boolean isDirectKept(String internalName, String methodName) {
      String dot = internalName.replace('/', '.');
      Set<String> s = directMethods.get(dot);
      if (s != null && (s == OPAQUE || s.contains(methodName))) return true;
      String canon = dot.replace('$', '.');
      if (!canon.equals(dot)) {
        Set<String> s2 = directMethods.get(canon);
        if (s2 != null && (s2 == OPAQUE || s2.contains(methodName))) return true;
      }
      return false;
    }

    boolean isReflectorTarget(String internalName) {
      String dot = internalName.replace('/', '.');
      return reflectorTargets.contains(dot) || reflectorTargets.contains(dot.replace('$', '.'));
    }

    Set<String> methodsFor(String internalName) {
      String dot = internalName.replace('/', '.');
      Set<String> a = shadowedMethods.get(dot);
      String canon = dot.replace('$', '.');
      Set<String> b = dot.equals(canon) ? null : shadowedMethods.get(canon);
      if (a == OPAQUE || b == OPAQUE) return OPAQUE;
      if (a == null) return b;
      if (b == null) return a;
      Set<String> merged = new HashSet<>(a);
      merged.addAll(b);
      return merged;
    }
  }

  private static final class ShadowClassMeta {
    final String internalName;
    String superName;
    final Set<String> methodNames = new HashSet<>();
    final List<String> targets = new ArrayList<>();
    /** If this class is a @ForType reflector interface, its target class names and @Direct method names (or OPAQUE). */
    final List<String> forTypeTargets = new ArrayList<>();
    final Set<String> directMethodNames = new HashSet<>();
    boolean directAll;
    byte[] rawBytes;

    ShadowClassMeta(String internalName) {
      this.internalName = internalName;
    }
  }

  /**
   * Discovers every shadow class from both Robolectric's {@link ShadowProvider} SPI and a full ASM scan of
   * {@code @Implements} across all runtime and library jars.
   */
  private static ShadowIndex discoverShadows(List<Path> jars) throws IOException {
    Map<String, ShadowClassMeta> allClasses = new HashMap<>();
    Set<String> legacyShadows = new HashSet<>();
    for (Path jar : jars) {
      try (ZipFile zf = new ZipFile(jar.toFile())) {
        Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
          ZipEntry e = en.nextElement();
          String name = e.getName();
          if (!name.endsWith(".class") || name.equals("module-info.class")) continue;
          byte[] bytes;
          try (InputStream in = zf.getInputStream(e)) {
            bytes = in.readAllBytes();
          }
          ShadowClassMeta meta = inspectClass(bytes, legacyShadows);
          if (meta != null) {
            if (!meta.forTypeTargets.isEmpty()) meta.rawBytes = bytes;
            allClasses.putIfAbsent(meta.internalName, meta);
          }
        }
      }
    }

    // Target dot/canonical name -> set of shadow internal names (null value means OPAQUE).
    Map<String, Set<String>> targetToShadows = new HashMap<>();
    Set<String> opaqueTargets = new HashSet<>();

    // 1) Every active @Implements class found in the jar scan (skipping unused legacy shadows that GraphicsMode.NATIVE,
    // SQLiteMode.NATIVE, and LooperMode.PAUSED never select).
    for (ShadowClassMeta meta : allClasses.values()) {
      if (isUnusedLegacyShadow(meta.internalName, legacyShadows)) continue;
      for (String target : meta.targets) {
        addTargetShadow(targetToShadows, target, meta.internalName);
      }
    }

    // 2) Cross-check Robolectric's ShadowProvider SPI (getShadows and getShadowPickerMap).
    for (ShadowProvider provider : ServiceLoader.load(ShadowProvider.class)) {
      for (Map.Entry<String, String> entry : provider.getShadows()) {
        String target = entry.getKey();
        String shadowInternal = entry.getValue().replace('.', '/');
        if (isUnusedLegacyShadow(shadowInternal, legacyShadows)) continue;
        if (allClasses.containsKey(shadowInternal)) {
          addTargetShadow(targetToShadows, target, shadowInternal);
        } else {
          markOpaque(opaqueTargets, target);
        }
      }
      for (Map.Entry<String, String> entry : provider.getShadowPickerMap().entrySet()) {
        String target = entry.getKey();
        // Ensure target is recorded as shadowed even if a picker could return null or a class not yet seen.
        addTargetShadow(targetToShadows, target, null);
      }
    }

    ShadowIndex index = new ShadowIndex();
    // Collect @ForType + @Direct reflector targets so $$robo$$ bodies they invoke stay intact.
    for (ShadowClassMeta meta : allClasses.values()) {
      if (!meta.forTypeTargets.isEmpty()) {
        index.forTypeInterfaces.add(meta.internalName);
        if (meta.rawBytes != null) index.forTypeInterfaceBytes.put(meta.internalName, meta.rawBytes);
      }
      for (String target : meta.forTypeTargets) {
        String dot = target.replace('/', '.');
        String canon = dot.replace('$', '.');
        index.reflectorTargets.add(dot);
        index.reflectorTargets.add(canon);
        Set<String> directNames = meta.directAll ? meta.methodNames : meta.directMethodNames;
        if (!directNames.isEmpty()) {
          for (String key : (canon.equals(dot) ? List.of(dot) : List.of(dot, canon))) {
            Set<String> cur = index.directMethods.get(key);
            if (cur != OPAQUE) {
              if (cur == null) index.directMethods.put(key, new HashSet<>(directNames));
              else cur.addAll(directNames);
            }
          }
        }
      }
    }
    // Deferred native static initializers (DefaultNativeRuntimeLoader calls __staticInitializer__ reflectively).
    try {
      var f = org.robolectric.nativeruntime.DefaultNativeRuntimeLoader.class.getDeclaredField("DEFERRED_STATIC_INITIALIZERS");
      f.setAccessible(true);
      Object val = f.get(null);
      if (val instanceof Iterable<?> it) {
        for (Object o : it) {
          if (o instanceof String s) index.deferredStaticInits.add(s.replace('.', '/'));
        }
      }
    } catch (Throwable t) {
      throw new IllegalStateException("FrameworkFlattener: cannot read DEFERRED_STATIC_INITIALIZERS", t);
    }

    Set<String> allTargets = new HashSet<>(targetToShadows.keySet());
    allTargets.addAll(opaqueTargets);
    for (String target : allTargets) {
      index.shadowedTargets.add(target);
      if (opaqueTargets.contains(target)) {
        index.shadowedMethods.put(target, OPAQUE);
        continue;
      }
      Set<String> shadowNames = targetToShadows.get(target);
      Set<String> methods = new HashSet<>();
      boolean opaque = false;
      if (shadowNames != null) {
        for (String sName : shadowNames) {
          if (sName == null) continue;
          if (!collectShadowMethods(sName, allClasses, methods, new HashSet<>())) {
            opaque = true;
            break;
          }
        }
      }
      index.shadowedMethods.put(target, opaque ? OPAQUE : methods);
    }
    return index;
  }

  private static void addTargetShadow(Map<String, Set<String>> map, String target, String shadowInternal) {
    String dot = target.replace('/', '.');
    String canon = dot.replace('$', '.');
    Set<String> s1 = map.computeIfAbsent(dot, k -> new HashSet<>());
    if (shadowInternal != null) s1.add(shadowInternal);
    if (!canon.equals(dot)) {
      Set<String> s2 = map.computeIfAbsent(canon, k -> new HashSet<>());
      if (shadowInternal != null) s2.add(shadowInternal);
    }
  }

  private static void markOpaque(Set<String> opaque, String target) {
    String dot = target.replace('/', '.');
    opaque.add(dot);
    opaque.add(dot.replace('$', '.'));
  }

  private static boolean collectShadowMethods(String internalName, Map<String, ShadowClassMeta> allClasses,
      Set<String> out, Set<String> visited) {
    if (internalName == null || internalName.equals("java/lang/Object")) return true;
    if (!visited.add(internalName)) return true;
    ShadowClassMeta meta = allClasses.get(internalName);
    if (meta == null) return false;
    out.addAll(meta.methodNames);
    return collectShadowMethods(meta.superName, allClasses, out, visited);
  }

  private static boolean isUnusedLegacyShadow(String internalName, Set<String> legacyShadows) {
    return internalName != null && (legacyShadows.contains(internalName)
        || internalName.startsWith("org/robolectric/shadows/ShadowLegacy")
        || internalName.equals("org/robolectric/shadows/ShadowNoopNativeAllocationRegistry"));
  }

  private static ShadowClassMeta inspectClass(byte[] bytes, Set<String> legacyShadows) {
    ClassReader cr = new ClassReader(bytes);
    String internalName = cr.getClassName();
    ShadowClassMeta meta = new ShadowClassMeta(internalName);
    meta.superName = cr.getSuperName();
    boolean isModePicker = "org/robolectric/shadows/GraphicsShadowPicker".equals(meta.superName)
        || "org/robolectric/shadows/SQLiteShadowPicker".equals(meta.superName)
        || "org/robolectric/shadows/LooperShadowPicker".equals(meta.superName);
    cr.accept(new ClassVisitor(ASM) {
      @Override
      public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
        if (IMPLEMENTS_DESC.equals(descriptor)) {
          return new AnnotationVisitor(ASM) {
            String valueClass;
            String className;

            @Override
            public void visit(String name, Object value) {
              if ("value".equals(name) && value instanceof Type t) {
                String cls = t.getClassName();
                if (!"java.lang.Object".equals(cls) && !"void".equals(cls)) valueClass = cls;
              } else if ("className".equals(name) && value instanceof String s && !s.isEmpty()) {
                className = s;
              }
            }

            @Override
            public void visitEnd() {
              if (valueClass != null) meta.targets.add(valueClass);
              if (className != null) meta.targets.add(className);
            }
          };
        }
        if (FOR_TYPE_DESC.equals(descriptor)) {
          return new AnnotationVisitor(ASM) {
            String valueClass;
            String className;
            boolean direct;

            @Override
            public void visit(String name, Object value) {
              if ("value".equals(name) && value instanceof Type t) {
                String cls = t.getClassName();
                if (!"java.lang.Object".equals(cls) && !"void".equals(cls)) valueClass = cls;
              } else if ("className".equals(name) && value instanceof String s && !s.isEmpty()) {
                className = s;
              } else if ("direct".equals(name) && Boolean.TRUE.equals(value)) {
                direct = true;
              }
            }

            @Override
            public void visitEnd() {
              if (valueClass != null) meta.forTypeTargets.add(valueClass);
              if (className != null) meta.forTypeTargets.add(className);
              if (direct) meta.directAll = true;
            }
          };
        }
        return null;
      }

      @Override
      public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
        if (!"<init>".equals(name) && !"<clinit>".equals(name)) {
          meta.methodNames.add(name);
        }
        if (isModePicker && "<init>".equals(name)) {
          return new MethodVisitor(ASM) {
            boolean afterAload0;
            boolean seenFirst;

            @Override
            public void visitVarInsn(int op, int var) {
              afterAload0 = (op == Opcodes.ALOAD && var == 0);
            }

            @Override
            public void visitInsn(int op) {
              afterAload0 = false;
            }

            @Override
            public void visitLdcInsn(Object value) {
              if (!seenFirst && afterAload0 && value instanceof Type t && t.getSort() == Type.OBJECT) {
                seenFirst = true;
                legacyShadows.add(t.getInternalName());
              }
              afterAload0 = false;
            }
          };
        }
        return new MethodVisitor(ASM) {
          @Override
          public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
            if (DIRECT_DESC.equals(desc)) {
              meta.directMethodNames.add(name);
              return null;
            }
            if (!IMPLEMENTATION_DESC.equals(desc)) return null;
            return new AnnotationVisitor(ASM) {
              @Override
              public void visit(String attr, Object value) {
                if ("methodName".equals(attr) && value instanceof String s && !s.isEmpty()) {
                  meta.methodNames.add(s);
                }
              }
            };
          }
        };
      }
    }, (isModePicker ? 0 : ClassReader.SKIP_CODE) | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return meta;
  }

  private static String computeStamp(Path frameworkJar, ShadowIndex shadows) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    md.update(VERSION.getBytes(StandardCharsets.UTF_8));
    md.update(new TreeSet<>(STATICS_APART).toString().getBytes(StandardCharsets.UTF_8));
    md.update(new TreeMap<>(JDK_INTERNALS).toString().getBytes(StandardCharsets.UTF_8));
    md.update(new TreeMap<>(JDK_MEMBERS).toString().getBytes(StandardCharsets.UTF_8));
    md.update(Arrays.deepToString(JDK_LEFT).getBytes(StandardCharsets.UTF_8));
    // The stand-ins' members are checked against the framework's calls while it is rewritten.
    for (Class<?> c : standIns()) {
      try (InputStream in = c.getResourceAsStream(c.getName().substring(c.getPackageName().length() + 1) + ".class")) {
        md.update(in.readAllBytes());
      }
    }
    md.update(frameworkJar.getFileName().toString().getBytes(StandardCharsets.UTF_8));
    md.update(Long.toString(Files.size(frameworkJar)).getBytes(StandardCharsets.UTF_8));
    md.update(Long.toString(Files.getLastModifiedTime(frameworkJar).toMillis()).getBytes(StandardCharsets.UTF_8));
    TreeMap<String, Set<String>> sorted = new TreeMap<>(shadows.shadowedMethods);
    for (Map.Entry<String, Set<String>> e : sorted.entrySet()) {
      md.update(e.getKey().getBytes(StandardCharsets.UTF_8));
      md.update((byte) '=');
      for (String m : new TreeSet<>(e.getValue())) {
        md.update(m.getBytes(StandardCharsets.UTF_8));
        md.update((byte) ',');
      }
      md.update((byte) '\n');
    }
    for (Map.Entry<String, byte[]> e : shadows.forTypeInterfaceBytes.entrySet()) {
      md.update(e.getKey().getBytes(StandardCharsets.UTF_8));
      md.update((byte) ':');
      md.update(e.getValue());
      md.update((byte) '\n');
    }
    return HexFormat.of().formatHex(md.digest());
  }

  private static final class Stats {
    final AtomicInteger classes = new AtomicInteger();
    final AtomicInteger indyFlat = new AtomicInteger();
    final AtomicInteger indyKept = new AtomicInteger();
    final AtomicInteger roboInlined = new AtomicInteger();
    final AtomicInteger clinitFlat = new AtomicInteger();
    final AtomicInteger clinitInlined = new AtomicInteger();
    final AtomicInteger ctorPruned = new AtomicInteger();
    final AtomicInteger ctorInlined = new AtomicInteger();
    final AtomicInteger initFlat = new AtomicInteger();
    final AtomicInteger roboDupPruned = new AtomicInteger();
    final AtomicInteger reflectorsPregen = new AtomicInteger();
  }

  /** Classes a thread rewrites at a time in pass 2. */
  private static final int SLICE = 256;

  private static boolean skipEntry(String name) {
    // Unpacked into work/runtime/ (prepare-runtime.sh) or read from work/lib/android-all-instrumented-*.jar.
    return name.startsWith("native/")
        || name.startsWith("icu/")
        || name.startsWith("fonts/")
        || name.startsWith("hyphen-data/")
        // res/ is the framework's compiled resources, read from the original jar; but the files directly in res/
        // (android/debian/vendor.mime.types) are read as class resources by MimeMap's DefaultMimeMapFactory
        // (issue 599), so they stay in the flat jar.
        || (name.startsWith("res/") && name.indexOf('/', 4) >= 0)
        || name.equals("resources.arsc");
  }

  private static Stats flatten(Path frameworkJar, Path outJar, ShadowIndex shadows) throws Exception {
    List<String> classEntries = new ArrayList<>();
    List<String> otherEntries = new ArrayList<>();
    try (ZipFile zf = new ZipFile(frameworkJar.toFile())) {
      Enumeration<? extends ZipEntry> en = zf.entries();
      while (en.hasMoreElements()) {
        ZipEntry e = en.nextElement();
        String name = e.getName();
        if (e.isDirectory() || skipEntry(name)) continue;
        if (name.endsWith(".class") && !name.equals("module-info.class")) {
          classEntries.add(name);
        } else {
          otherEntries.add(name);
        }
      }
    }

    int threads = Math.max(2, Math.min(12, Runtime.getRuntime().availableProcessors()));
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    Path tmp = outJar.resolveSibling(outJar.getFileName() + ".new");
    try {
      // Pass 1: read superclass links, __staticInitializer__ presence, and __robo_data__/$$robo$init/getData in parallel.
      ConcurrentHashMap<String, String> superOf = new ConcurrentHashMap<>(classEntries.size() * 2);
      Set<String> hasStaticInit = ConcurrentHashMap.newKeySet();
      Set<String> hasRoboData = ConcurrentHashMap.newKeySet();
      // "owner.name" of each static field that moves to its class's X$ApksimStatics, with its descriptor.
      ConcurrentHashMap<String, String> movedStatics = new ConcurrentHashMap<>();
      int chunk = Math.max(1, (classEntries.size() + threads - 1) / threads);
      List<Future<?>> pass1 = new ArrayList<>();
      for (int i = 0; i < classEntries.size(); i += chunk) {
        List<String> slice = classEntries.subList(i, Math.min(classEntries.size(), i + chunk));
        pass1.add(pool.submit(() -> {
          try (ZipFile zf = new ZipFile(frameworkJar.toFile())) {
            for (String name : slice) {
              byte[] bytes;
              try (InputStream in = zf.getInputStream(zf.getEntry(name))) {
                bytes = in.readAllBytes();
              }
              ClassReader cr = new ClassReader(bytes);
              String cls = cr.getClassName();
              String sup = cr.getSuperName();
              boolean isIface = (cr.getAccess() & Opcodes.ACC_INTERFACE) != 0;
              if (sup != null) superOf.put(cls, sup);
              boolean[] roboFlags = new boolean[3]; // 0: __robo_data__, 1: $$robo$init, 2: $$robo$getData
              cr.accept(new ClassVisitor(ASM) {
                @Override
                public org.objectweb.asm.FieldVisitor visitField(int access, String fName, String desc, String sig, Object value) {
                  // A field with a ConstantValue is set by the VM before any code runs: it stays.
                  if (STATICS_APART.contains(cls) && (access & Opcodes.ACC_STATIC) != 0 && value == null) {
                    movedStatics.put(cls + "." + fName, desc);
                  }
                  if (!isIface && "__robo_data__".equals(fName) && "Ljava/lang/Object;".equals(desc)
                      && (access & Opcodes.ACC_PUBLIC) != 0 && (access & Opcodes.ACC_STATIC) == 0) {
                    roboFlags[0] = true;
                  }
                  return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String mName, String desc, String sig, String[] ex) {
                  if ("__staticInitializer__".equals(mName) && "()V".equals(desc) && (access & Opcodes.ACC_STATIC) != 0) {
                    hasStaticInit.add(cls);
                  } else if (!isIface && "$$robo$init".equals(mName) && "()V".equals(desc)
                      && (access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) {
                    roboFlags[1] = true;
                  } else if (!isIface && "$$robo$getData".equals(mName) && "()Ljava/lang/Object;".equals(desc)
                      && (access & Opcodes.ACC_PUBLIC) != 0 && (access & Opcodes.ACC_STATIC) == 0) {
                    roboFlags[2] = true;
                  }
                  return null;
                }
              }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
              if (roboFlags[0] && roboFlags[1] && roboFlags[2]) hasRoboData.add(cls);
            }
          } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
          }
        }));
      }
      for (Future<?> f : pass1) f.get();
      for (String cls : STATICS_APART) {
        // A listed class that is gone, or has no static fields left, is a list to look at again, not a silent no-op.
        if (movedStatics.keySet().stream().noneMatch(k -> k.startsWith(cls + "."))) {
          throw new IllegalStateException("FrameworkFlattener: " + cls + " has no static fields to move (STATICS_APART)");
        }
      }

      // Precompute which classes have NO shadow anywhere in their superclass chain.
      Set<String> noShadowInHierarchy = new HashSet<>(classEntries.size());
      for (String cls : superOf.keySet()) {
        if (!hasShadowInHierarchy(cls, superOf, shadows)) noShadowInHierarchy.add(cls);
      }

      // Build lazy SystemServiceRegistry table before Pass 2.
      LazyRegistryPlan lazyRegistry = buildLazySystemServices(frameworkJar);

      // Pass 2: rewrite classes in parallel into per-slice buffers, and meanwhile stream them, in order, to outJar.
      // Compressing takes one thread about as long as the rewriting takes all of them: small slices let it start at once.
      Stats stats = new Stats();
      JdkInternalRefs internals = new JdkInternalRefs();
      record RewrittenEntry(String name, byte[] bytes) {}
      List<Future<List<RewrittenEntry>>> pass2 = new ArrayList<>();
      for (int i = 0; i < classEntries.size(); i += SLICE) {
        List<String> slice = classEntries.subList(i, Math.min(classEntries.size(), i + SLICE));
        pass2.add(pool.submit(() -> {
          List<RewrittenEntry> out = new ArrayList<>(slice.size());
          try (ZipFile zf = new ZipFile(frameworkJar.toFile())) {
            for (String name : slice) {
              byte[] bytes;
              try (InputStream in = zf.getInputStream(zf.getEntry(name))) {
                bytes = in.readAllBytes();
              }
              byte[] rewritten = rewriteClass(bytes, shadows, hasStaticInit, noShadowInHierarchy, hasRoboData, superOf, movedStatics, stats);
              if (name.equals("android/app/SystemServiceRegistry.class") && lazyRegistry != null) {
                rewritten = rewriteSystemServiceRegistry(rewritten, lazyRegistry.cacheSize);
              } else if (name.equals("android/graphics/Typeface.class")) {
                rewritten = rewriteTypeface(rewritten);
              }
              rewritten = internals.redirect(rewritten);
              out.add(new RewrittenEntry(name, rewritten));
              String cls = name.substring(0, name.length() - ".class".length());
              if (STATICS_APART.contains(cls)) {
                out.add(new RewrittenEntry(cls + STATICS_SUFFIX + ".class", staticsHolder(cls, movedStatics)));
              }
            }
          } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
          }
          return out;
        }));
      }

      Files.createDirectories(outJar.getParent());
      try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 20))) {
        zos.setLevel(Deflater.DEFAULT_COMPRESSION);
        for (int i = 0; i < pass2.size(); i++) {
          for (RewrittenEntry re : pass2.set(i, null).get()) {  // (written once, then garbage)
            ZipEntry ze = new ZipEntry(re.name());
            zos.putNextEntry(ze);
            zos.write(re.bytes());
            zos.closeEntry();
          }
        }
        internals.check();
        if (lazyRegistry != null) {
          zos.putNextEntry(new ZipEntry("META-INF/apksim-system-services.tsv"));
          zos.write(lazyRegistry.tsvBytes);
          zos.closeEntry();
        }
        for (Map.Entry<String, byte[]> ref : pregenerateReflectors(shadows.forTypeInterfaces).entrySet()) {
          zos.putNextEntry(new ZipEntry(ref.getKey()));
          zos.write(ref.getValue());
          zos.closeEntry();
          stats.reflectorsPregen.incrementAndGet();
        }
        try (ZipFile zf = new ZipFile(frameworkJar.toFile())) {
          for (String name : otherEntries) {
            ZipEntry orig = zf.getEntry(name);
            ZipEntry ze = new ZipEntry(name);
            zos.putNextEntry(ze);
            try (InputStream in = zf.getInputStream(orig)) {
              in.transferTo(zos);
            }
            zos.closeEntry();
          }
        }
      }
      Files.move(tmp, outJar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return stats;
    } finally {
      pool.shutdownNow();
      Files.deleteIfExists(tmp);  // still there only if a class could not be rewritten
    }
  }

  private static boolean hasShadowInHierarchy(String cls, Map<String, String> superOf, ShadowIndex shadows) {
    String cur = cls;
    int guard = 0;
    while (cur != null && !cur.equals("java/lang/Object") && guard++ < 128) {
      if (shadows.isShadowed(cur)) return true;
      String next = superOf.get(cur);
      if (next == null) {
        // Superclass is outside the framework jar (typically a JDK class). Resolve via reflection.
        try {
          Class<?> c = Class.forName(cur.replace('/', '.'), false, ClassLoader.getSystemClassLoader());
          while (c != null && c != Object.class) {
            if (shadows.isShadowed(c.getName().replace('.', '/'))) return true;
            c = c.getSuperclass();
          }
          return false;
        } catch (Throwable t) {
          // Unknown superclass: stay conservative.
          return true;
        }
      }
      cur = next;
    }
    return guard >= 128;
  }

  /** {@link JdkInternals} and its nested classes, in a fixed order. */
  private static List<Class<?>> standIns() {
    List<Class<?>> all = new ArrayList<>(List.of(JdkInternals.class.getDeclaredClasses()));
    all.add(JdkInternals.class);
    all.sort(java.util.Comparator.comparing(Class::getName));
    return all;
  }

  /**
   * The framework's references to JDK classes and members that no code outside java.base can link to: in a package its
   * module does not export, not public, or not in the JDK at all. Those with a stand-in are redirected; the rest must be
   * accounted for.
   */
  private static final class JdkInternalRefs {
    private static final String STAND_INS = "dev/apksim/JdkInternals";
    private final Map<String, Module> modules = new HashMap<>();
    private final Map<String, java.util.Optional<Class<?>>> classes = new ConcurrentHashMap<>();
    private final Set<String> faults = Collections.synchronizedSet(new TreeSet<>());
    private final Set<String> left = new HashSet<>();
    private final Set<String> leftSeen = ConcurrentHashMap.newKeySet();

    JdkInternalRefs() {
      for (Module m : ModuleLayer.boot().modules()) for (String p : m.getPackages()) modules.put(p, m);
      for (String[] row : JDK_LEFT) for (int i = 2; i < row.length; i++) left.add(row[1] + " uses " + row[i]);
    }

    byte[] redirect(byte[] bytes) {
      ClassReader cr = new ClassReader(bytes);
      String cls = cr.getClassName();
      int nested = cls.indexOf('$');
      // The JDK's own copy is the one loaded.
      if (cls.startsWith("java/") || jdkClass(nested < 0 ? cls : cls.substring(0, nested)) != null) return bytes;
      if (cls.startsWith(SYSTEM_SERVER)) return bytes;
      Map<String, String> redirected = new HashMap<>();
      boolean members = false;
      char[] buf = new char[cr.getMaxStringLength()];
      for (int i = 1; i < cr.getItemCount(); i++) {
        int item = cr.getItem(i);
        if (item == 0) continue;
        int tag = cr.readByte(item - 1);
        if (tag == 7 /* CONSTANT_Class */) {
          String name = cr.readUTF8(item, buf);
          if (name.startsWith("[")) {
            Type element = Type.getObjectType(name).getElementType();
            if (element.getSort() != Type.OBJECT) continue;
            name = element.getInternalName();
          }
          if (!isInternal(name)) continue;
          if (JDK_INTERNALS.containsKey(name) && !left.contains(cls + " uses " + name)) {
            redirected.put(name, JDK_INTERNALS.get(name));
          } else {
            leave(cls, name);
          }
        } else if (tag >= 9 && tag <= 11 /* Fieldref, Methodref, InterfaceMethodref */) {
          int nameAndType = cr.getItem(cr.readUnsignedShort(item + 2));
          members |= isMissing(cr.readClass(item, buf), cr.readUTF8(nameAndType, buf), cr.readUTF8(nameAndType + 2, buf));
        }
      }
      // A constant alone may be left over from a call the instrumentor or this class replaced: the code decides.
      if (redirected.isEmpty() && !members) return bytes;
      ClassWriter cw = new ClassWriter(0);
      cr.accept(new org.objectweb.asm.commons.ClassRemapper(new ClassVisitor(ASM, cw) {
        @Override
        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exceptions) {
          return new MethodVisitor(ASM, super.visitMethod(access, name, desc, sig, exceptions)) {
            @Override
            public void visitMethodInsn(int op, String owner, String mName, String mDesc, boolean itf) {
              if (redirected.containsValue(owner) && !hasMethod(owner, mName, mDesc)) {
                faults.add(cls + " calls " + owner + "." + mName + mDesc + ", which is not there");
              }
              // The instrumentor gives every class a constructor without arguments, which nothing calls.
              boolean instrumentors = mName.equals("<init>") && mDesc.equals("()V") && owner.equals(cr.getSuperName());
              if (!instrumentors && isMissing(owner, mName, mDesc)) {
                String self = op == Opcodes.INVOKESTATIC ? "" : "L" + owner + ";";
                if (answer(owner, mName, "(" + self + mDesc.substring(1))) return;
              }
              super.visitMethodInsn(op, owner, mName, mDesc, itf);
            }

            @Override
            public void visitFieldInsn(int op, String owner, String fName, String fDesc) {
              if (redirected.containsValue(owner)) faults.add(cls + " reads the field " + owner + "." + fName);
              if (isMissing(owner, fName, fDesc)) {
                if (op != Opcodes.GETSTATIC) leave(cls, owner + "." + fName);
                else if (answer(owner, fName, "()" + fDesc)) return;
              }
              super.visitFieldInsn(op, owner, fName, fDesc);
            }

            @Override
            public void visitInvokeDynamicInsn(String iName, String iDesc, Handle bsm, Object... args) {
              for (Object a : args) {
                if (a instanceof Handle h && isMissing(h.getOwner(), h.getName(), h.getDesc())) {
                  leave(cls, h.getOwner() + "." + h.getName());  // a method reference: not redirected
                }
              }
              super.visitInvokeDynamicInsn(iName, iDesc, bsm, args);
            }

            /** Calls the member's stand-in, if it has one. */
            private boolean answer(String owner, String member, String standInDesc) {
              String target = owner + "." + member;
              String standIn = JDK_MEMBERS.get(target);
              if (standIn == null) {
                leave(cls, target);
                return false;
              }
              if (!hasMethod(STAND_INS, standIn, standInDesc)) {
                faults.add(cls + " uses " + target + ", whose stand-in JdkInternals." + standIn + standInDesc + " is not there");
              }
              super.visitMethodInsn(Opcodes.INVOKESTATIC, STAND_INS, standIn, standInDesc, false);
              return true;
            }
          };
        }
      }, new org.objectweb.asm.commons.SimpleRemapper(ASM, redirected)), 0);
      return cw.toByteArray();
    }

    private void leave(String cls, String target) {
      String ref = cls + " uses " + target;
      if (left.contains(ref)) leftSeen.add(ref);
      else faults.add(ref);
    }

    /** The JDK's class of that name, or null. */
    private Class<?> jdkClass(String name) {
      return classes.computeIfAbsent(name, n -> {
        try {
          return java.util.Optional.of(Class.forName(n.replace('/', '.'), false, ClassLoader.getPlatformClassLoader()));
        } catch (ClassNotFoundException | LinkageError e) {
          return java.util.Optional.empty();
        }
      }).orElse(null);
    }

    private boolean isInternal(String name) {
      if (JDK_INTERNALS.containsKey(name)) return true;
      int slash = name.lastIndexOf('/');
      if (slash < 0) return false;
      String pkg = name.substring(0, slash).replace('/', '.');
      Module m = modules.get(pkg);
      if (m != null && !m.isExported(pkg)) return true;
      return (name.startsWith("java/") || name.startsWith("sun/") || name.startsWith("jdk/")) && jdkClass(name) == null;
    }

    /** Whether {@code owner} is one of the JDK's exported classes, without that member for others to use. */
    private boolean isMissing(String owner, String name, String desc) {
      if (!owner.startsWith("java/") && !owner.startsWith("javax/")) return false;
      Class<?> c = jdkClass(owner);
      if (c == null || isInternal(owner)) return false;  // counted as a class, or not the JDK's
      return desc.startsWith("(") ? !hasMethod(c, name, desc) : !hasField(c, name, desc);
    }

    private static boolean usable(int modifiers) {
      return (modifiers & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0;
    }

    private static boolean hasMethod(Class<?> c, String name, String desc) {
      if (name.equals("<init>")) {
        for (var k : c.getDeclaredConstructors()) {
          if (usable(k.getModifiers()) && Type.getConstructorDescriptor(k).equals(desc)) return true;
        }
        return false;
      }
      for (Class<?> s = c; s != null; s = s.getSuperclass()) {
        for (var m : s.getDeclaredMethods()) {
          if (!m.getName().equals(name) || !usable(m.getModifiers())) continue;
          // MethodHandle and VarHandle's take any arguments.
          if (Type.getMethodDescriptor(m).equals(desc) || m.isVarArgs() && s.getPackageName().equals("java.lang.invoke")) return true;
        }
        for (Class<?> i : s.getInterfaces()) if (hasMethod(i, name, desc)) return true;
      }
      return c.isInterface() && hasMethod(Object.class, name, desc);
    }

    private static boolean hasField(Class<?> c, String name, String desc) {
      for (Class<?> s = c; s != null; s = s.getSuperclass()) {
        for (var f : s.getDeclaredFields()) {
          if (f.getName().equals(name) && usable(f.getModifiers()) && Type.getDescriptor(f.getType()).equals(desc)) return true;
        }
        for (Class<?> i : s.getInterfaces()) if (hasField(i, name, desc)) return true;
      }
      return false;
    }

    private static boolean hasMethod(String standIn, String name, String desc) {
      try {
        return hasMethod(Class.forName(standIn.replace('/', '.'), false, FrameworkFlattener.class.getClassLoader()), name, desc);
      } catch (ClassNotFoundException e) {
        return false;
      }
    }

    void check() {
      for (String ref : left) if (!leftSeen.contains(ref)) faults.add(ref + ": not any more (JDK_LEFT)");
      if (faults.isEmpty()) return;
      throw new IllegalStateException("FrameworkFlattener: JDK classes and members the framework cannot reach on a JVM; give"
          + " each a stand-in (JDK_INTERNALS, JDK_MEMBERS, JdkInternals) or a reason (JDK_LEFT):\n  " + String.join("\n  ", faults));
    }
  }

  /** The class that holds {@code cls}'s moved static fields: public, no initializer, every field public and not final. */
  private static byte[] staticsHolder(String cls, Map<String, String> movedStatics) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER | Opcodes.ACC_SYNTHETIC,
        cls + STATICS_SUFFIX, null, "java/lang/Object", null);
    for (Map.Entry<String, String> e : new TreeMap<>(movedStatics).entrySet()) {
      if (!e.getKey().startsWith(cls + ".")) continue;
      // Volatile is not carried over: none of the listed classes' fields has it (checked where they are dropped).
      cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, e.getKey().substring(cls.length() + 1), e.getValue(), null, null).visitEnd();
    }
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static byte[] rewriteClass(byte[] bytes, ShadowIndex shadows, Set<String> hasStaticInit,
      Set<String> noShadowInHierarchy, Set<String> hasRoboData, Map<String, String> superOf,
      Map<String, String> movedStatics, Stats stats) {
    ClassReader cr = new ClassReader(bytes);
    String cls = cr.getClassName();
    stats.classes.incrementAndGet();
    boolean classShadowed = shadows.isShadowed(cls);
    Set<String> shadowedMethodNames = classShadowed ? shadows.methodsFor(cls) : Collections.emptySet();
    boolean canFlatClinit = hasStaticInit.contains(cls)
        && (!classShadowed || (shadowedMethodNames != OPAQUE && !shadowedMethodNames.contains("__staticInitializer__")));
    boolean canFlatInit = noShadowInHierarchy.contains(cls);
    String sup = superOf.get(cls);
    boolean canPruneDupRobo = canFlatInit && !classShadowed && hasRoboData.contains(cls)
        && sup != null && noShadowInHierarchy.contains(sup) && hasRoboData.contains(sup);

    boolean[] modified = {false};
    org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode(ASM);
    cr.accept(new ClassVisitor(ASM, cn) {
      @Override
      public org.objectweb.asm.FieldVisitor visitField(int access, String fName, String desc, String sig, Object value) {
        if (movedStatics.containsKey(cls + "." + fName) && (access & Opcodes.ACC_STATIC) != 0) {
          if ((access & Opcodes.ACC_VOLATILE) != 0) {
            throw new IllegalStateException("FrameworkFlattener: " + cls + "." + fName + " is volatile (STATICS_APART)");
          }
          modified[0] = true;
          return null;  // it is X$ApksimStatics' now
        }
        return super.visitField(access, fName, desc, sig, value);
      }

      @Override
      public MethodVisitor visitMethod(int access, String mName, String desc, String sig, String[] exceptions) {
        MethodVisitor mv = super.visitMethod(access, mName, desc, sig, exceptions);
        if (canFlatClinit && "<clinit>".equals(mName) && "()V".equals(desc)) {
          return new ClinitFlattener(cls, mv, modified, stats);
        }
        return new MethodVisitor(ASM, mv) {
          @Override
          public void visitLocalVariable(String name, String descriptor, String signature, org.objectweb.asm.Label start,
              org.objectweb.asm.Label end, int index) {
            // Drop LocalVariableTable/LocalVariableTypeTable (keeps LineNumberTable for stack traces).
            modified[0] = true;
          }

          @Override
          public void visitFieldInsn(int opcode, String owner, String fName, String fDesc) {
            if ((opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC) && STATICS_APART.contains(owner)
                && movedStatics.containsKey(owner + "." + fName)) {
              owner += STATICS_SUFFIX;
              modified[0] = true;
            }
            super.visitFieldInsn(opcode, owner, fName, fDesc);
          }

          @Override
          public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            if (EXPAT_PARSER.equals(owner) && "staticInitialize".equals(name)) {
              super.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/apksim/NativeExpat", "load", "()V", false);
              modified[0] = true;
            }
            if (opcode == Opcodes.INVOKESTATIC && "newInstance".equals(name) && descriptor.startsWith("()")
                && ("javax/xml/parsers/SAXParserFactory".equals(owner) || "javax/xml/parsers/DocumentBuilderFactory".equals(owner))) {
              name = owner.endsWith("/SAXParserFactory") ? "saxFactory" : "domFactory";
              owner = "dev/apksim/AndroidXml";
              modified[0] = true;
            }
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
          }

          @Override
          public void visitInvokeDynamicInsn(String name, String descriptor, Handle bsm, Object... bsmArgs) {
            if (IDS.equals(bsm.getOwner())) {
              String bsmName = bsm.getName();
              if ("bootstrapInit".equals(bsmName) && canFlatInit && "$$robo$init".equals(mName)
                  && "initializing".equals(name) && ("(L" + cls + ";)Ljava/lang/Object;").equals(descriptor)) {
                mv.visitInsn(Opcodes.POP);
                mv.visitFieldInsn(Opcodes.GETSTATIC, IDS, "NO_SHADOW", "Ljava/lang/Object;");
                modified[0] = true;
                stats.initFlat.incrementAndGet();
                return;
              }
              if (("bootstrap".equals(bsmName) || "bootstrapStatic".equals(bsmName))
                  && bsmArgs != null && bsmArgs.length == 2
                  && bsmArgs[0] instanceof Handle orig && bsmArgs[1] instanceof Integer isNative) {
                if (isNative == 0 && (!classShadowed
                    || (shadowedMethodNames != OPAQUE && !shadowedMethodNames.contains(name)))) {
                  int op = directOpcode(cls, bsmName, descriptor, orig);
                  if (op != -1) {
                    mv.visitMethodInsn(op, orig.getOwner(), orig.getName(), orig.getDesc(), orig.isInterface());
                    modified[0] = true;
                    stats.indyFlat.incrementAndGet();
                    return;
                  }
                }
                stats.indyKept.incrementAndGet();
              }
            }
            super.visitInvokeDynamicInsn(name, descriptor, bsm, bsmArgs);
          }
        };
      }
    }, 0);

    if (inlineAndPruneMethods(cn, cls, shadows, classShadowed, canFlatClinit, canFlatInit, canPruneDupRobo, stats)) {
      modified[0] = true;
    }
    if ("android/app/Activity".equals(cls) && addActivityUiContextOverrides(cn)) {
      modified[0] = true;
    }
    if (XML_FACTORIES.contains(cls)) {
      addXIncludeRefusal(cn);
      modified[0] = true;
    }
    if (!modified[0]) return bytes;
    ClassWriter cw = new ClassWriter(0);
    cn.accept(cw);
    return cw.toByteArray();
  }

  /**
   * Android's {@code SAXParserFactory} and {@code DocumentBuilderFactory} refuse {@code setXIncludeAware} whatever the
   * argument, the JDK's, which are the base classes here, only true: this override always passes that.
   */
  private static void addXIncludeRefusal(org.objectweb.asm.tree.ClassNode cn) {
    MethodVisitor mv = cn.visitMethod(Opcodes.ACC_PUBLIC, "setXIncludeAware", "(Z)V", null, null);
    mv.visitCode();
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitInsn(Opcodes.ICONST_1);
    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, cn.superName, "setXIncludeAware", "(Z)V", false);
    mv.visitInsn(Opcodes.RETURN);
    mv.visitMaxs(2, 2);
    mv.visitEnd();
  }

  /**
   * Robolectric attaches an Activity to the Application's ContextImpl rather than a per-Activity visual ContextImpl,
   * so ContextWrapper.isUiContext()/isConfigurationContext()/getDisplay() would otherwise see the non-UI application
   * base. Adding these overrides on Activity makes an Activity (and wrappers over it) a UI context with a display
   * while letting Application.getDisplay() keep the real UnsupportedOperationException check.
   */
  private static boolean addActivityUiContextOverrides(org.objectweb.asm.tree.ClassNode cn) {
    if (cn.methods == null) cn.methods = new ArrayList<>();
    boolean added = false;
    if (cn.methods.stream().noneMatch(m -> "isUiContext".equals(m.name) && "()Z".equals(m.desc))) {
      var m = new org.objectweb.asm.tree.MethodNode(Opcodes.ACC_PUBLIC, "isUiContext", "()Z", null, null);
      m.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
      m.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
      m.maxStack = 1;
      m.maxLocals = 1;
      cn.methods.add(m);
      added = true;
    }
    if (cn.methods.stream().noneMatch(m -> "isConfigurationContext".equals(m.name) && "()Z".equals(m.desc))) {
      var m = new org.objectweb.asm.tree.MethodNode(Opcodes.ACC_PUBLIC, "isConfigurationContext", "()Z", null, null);
      m.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
      m.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
      m.maxStack = 1;
      m.maxLocals = 1;
      cn.methods.add(m);
      added = true;
    }
    if (cn.methods.stream().noneMatch(m -> "getDisplay".equals(m.name) && "()Landroid/view/Display;".equals(m.desc))) {
      var m = new org.objectweb.asm.tree.MethodNode(Opcodes.ACC_PUBLIC, "getDisplay", "()Landroid/view/Display;", null, null);
      m.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
      m.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(
          Opcodes.INVOKEVIRTUAL, "android/app/Activity", "getDisplayNoVerify", "()Landroid/view/Display;", false));
      m.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
      m.maxStack = 1;
      m.maxLocals = 1;
      cn.methods.add(m);
      added = true;
    }
    return added;
  }

  /**
   * Moves flattened {@code $$robo$$} method bodies and unshadowed {@code __staticInitializer__} bodies directly into
   * their wrapper methods and deletes the now-unused duplicate methods (halving method metadata in {@code app.aot} RW,
   * Metaspace, and CodeCache). Also prunes unreferenced {@code private __constructor__} wrappers on unshadowed
   * hierarchies.
   */
  private static boolean inlineAndPruneMethods(org.objectweb.asm.tree.ClassNode cn, String cls, ShadowIndex shadows,
      boolean classShadowed, boolean canFlatClinit, boolean canFlatInit, boolean canPruneDupRobo, Stats stats) {
    if (cn.methods == null || cn.methods.isEmpty()) return false;
    Map<String, org.objectweb.asm.tree.MethodNode> byKey = new HashMap<>(cn.methods.size() * 2);
    for (var m : cn.methods) byKey.put(m.name + m.desc, m);

    // Count all intra-class references to every method of this class (calls, method handles, indy bsmArgs).
    Map<String, Integer> refCount = new HashMap<>(cn.methods.size() * 2);
    for (var m : cn.methods) {
      if (m.instructions == null) continue;
      for (var insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
        if (insn instanceof org.objectweb.asm.tree.MethodInsnNode mi && cls.equals(mi.owner)) {
          refCount.merge(mi.name + mi.desc, 1, Integer::sum);
        } else if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
          if (indy.bsm != null && cls.equals(indy.bsm.getOwner())) {
            refCount.merge(indy.bsm.getName() + indy.bsm.getDesc(), 1, Integer::sum);
          }
          if (indy.bsmArgs != null) {
            for (Object a : indy.bsmArgs) {
              if (a instanceof Handle h && cls.equals(h.getOwner())) {
                refCount.merge(h.getName() + h.getDesc(), 1, Integer::sum);
              }
            }
          }
        } else if (insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc && ldc.cst instanceof Handle h && cls.equals(h.getOwner())) {
          refCount.merge(h.getName() + h.getDesc(), 1, Integer::sum);
        }
      }
    }

    Set<org.objectweb.asm.tree.MethodNode> toRemove = new HashSet<>();
    boolean changed = false;

    // 1) Inline flattened normal methods: wrapper calls $$robo$$... directly with exact parameter forwarding.
    for (var wrapper : cn.methods) {
      if (wrapper.name.startsWith("$$robo$$") || "<init>".equals(wrapper.name) || "<clinit>".equals(wrapper.name)
          || "__constructor__".equals(wrapper.name)) {
        continue;
      }
      if (shadows.isDirectKept(cls, wrapper.name)) continue;
      String targetName = pureRoboTrampolineTarget(cls, wrapper);
      if (targetName == null) continue;
      String targetKey = targetName + wrapper.desc;
      if (refCount.getOrDefault(targetKey, 0) != 1) continue;
      var target = byKey.get(targetKey);
      if (target == null || target == wrapper) continue;
      if ((target.access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) != 0) continue;
      if ((target.access & Opcodes.ACC_STATIC) != (wrapper.access & Opcodes.ACC_STATIC)) continue;
      if (target.instructions == null || target.instructions.size() == 0) continue;

      wrapper.instructions = target.instructions;
      wrapper.tryCatchBlocks = target.tryCatchBlocks;
      wrapper.maxStack = target.maxStack;
      wrapper.maxLocals = target.maxLocals;
      wrapper.localVariables = null;
      if ((target.access & Opcodes.ACC_SYNCHRONIZED) != 0) wrapper.access |= Opcodes.ACC_SYNCHRONIZED;
      if ((target.access & Opcodes.ACC_STRICT) != 0) wrapper.access |= Opcodes.ACC_STRICT;
      toRemove.add(target);
      stats.roboInlined.incrementAndGet();
      changed = true;
    }

    // 2) Inline __staticInitializer__()V directly into flattened <clinit>()V when not shadowed and not deferred.
    if (canFlatClinit && !classShadowed && !shadows.deferredStaticInits.contains(cls)
        && !shadows.isReflectorTarget(cls)) {
      var clinit = byKey.get("<clinit>()V");
      var sinit = byKey.get("__staticInitializer__()V");
      if (clinit != null && sinit != null && refCount.getOrDefault("__staticInitializer__()V", 0) == 1
          && (sinit.access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) == 0
          && sinit.instructions != null && sinit.instructions.size() > 0
          && matchesFlattenedClinit(cls, clinit)) {
        clinit.instructions = sinit.instructions;
        clinit.tryCatchBlocks = sinit.tryCatchBlocks;
        clinit.maxStack = sinit.maxStack;
        clinit.maxLocals = sinit.maxLocals;
        clinit.localVariables = null;
        toRemove.add(sinit);
        stats.clinitInlined.incrementAndGet();
        changed = true;
      }
    }

    // 3) On unshadowed hierarchies (never touched by Shadow.invokeConstructor or @ForType), prune unreferenced
    // private __constructor__ wrappers and inline straight-line $$robo$$...$__constructor__ bodies into <init>.
    if (canFlatInit && !classShadowed && !shadows.isReflectorTarget(cls)) {
      for (var m : cn.methods) {
        if ("__constructor__".equals(m.name) && (m.access & Opcodes.ACC_PRIVATE) != 0
            && refCount.getOrDefault(m.name + m.desc, 0) == 0) {
          toRemove.add(m);
          stats.ctorPruned.incrementAndGet();
          changed = true;
          // Subtract calls made by the pruned __constructor__ so <init> becomes the sole caller of $$robo$$...$__constructor__.
          if (m.instructions != null) {
            for (var insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
              if (insn instanceof org.objectweb.asm.tree.MethodInsnNode mi && cls.equals(mi.owner)) {
                refCount.merge(mi.name + mi.desc, -1, Integer::sum);
              }
            }
          }
        }
      }
      for (var init : cn.methods) {
        if (!"<init>".equals(init.name)) continue;
        if (init.tryCatchBlocks != null && !init.tryCatchBlocks.isEmpty()) continue;
        var tail = matchInitRoboCtorTail(cls, init);
        if (tail == null) continue;
        String targetKey = tail.targetName + init.desc;
        if (refCount.getOrDefault(targetKey, 0) != 1) continue;
        var target = byKey.get(targetKey);
        if (target == null || target == init) continue;
        if ((target.access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_STATIC)) != 0) continue;
        if (target.tryCatchBlocks != null && !target.tryCatchBlocks.isEmpty()) continue;
        if (target.instructions == null || target.instructions.size() == 0) continue;
        if (hasFrameNode(target)) continue;
        // Remove the tail [aload_0, arg loads..., invokespecial $$robo$$...$__constructor__, return] and splice target.
        for (var cur = tail.tailStart; cur != null; ) {
          var next = cur.getNext();
          init.instructions.remove(cur);
          cur = next;
        }
        init.instructions.add(target.instructions);
        init.maxStack = Math.max(init.maxStack, target.maxStack);
        init.maxLocals = Math.max(init.maxLocals, target.maxLocals);
        init.localVariables = null;
        toRemove.add(target);
        stats.ctorInlined.incrementAndGet();
        changed = true;
      }
    }

    if (canPruneDupRobo) {
      // Safe when no method invokespecial's cls.$$robo$init or cls.$$robo$getData directly (Robolectric uses
      // invokevirtual $$robo$init, which inherits the unshadowed superclass's identical NO_SHADOW implementation
      // and its public __robo_data__ field).
      boolean hasSpecial = false;
      for (var m : cn.methods) {
        if ("$$robo$init".equals(m.name) || "$$robo$getData".equals(m.name) || m.instructions == null) continue;
        for (var insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
          if (insn instanceof org.objectweb.asm.tree.MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESPECIAL
              && cls.equals(mi.owner) && ("$$robo$init".equals(mi.name) || "$$robo$getData".equals(mi.name))) {
            hasSpecial = true;
            break;
          }
        }
        if (hasSpecial) break;
      }
      if (!hasSpecial) {
        var initM = byKey.get("$$robo$init()V");
        var getM = byKey.get("$$robo$getData()Ljava/lang/Object;");
        if (initM != null && getM != null && cn.fields != null) {
          boolean removedField = cn.fields.removeIf(
              f -> "__robo_data__".equals(f.name) && "Ljava/lang/Object;".equals(f.desc)
                  && (f.access & Opcodes.ACC_STATIC) == 0);
          if (removedField) {
            toRemove.add(initM);
            toRemove.add(getM);
            if (cn.interfaces != null) {
              cn.interfaces.remove("org/robolectric/internal/bytecode/ShadowedObject");
            }
            stats.roboDupPruned.addAndGet(2);
            changed = true;
          }
        }
      }
    }

    if (!toRemove.isEmpty()) {
      cn.methods.removeAll(toRemove);
    }
    return changed;
  }

  /**
   * Pre-generates concrete {@code $$ApksimReflector} classes for every {@code @ForType} reflector interface on the
   * runtime classpath, upgraded to Java 8 with StackMapTable frames so JDK 24 CDS archives them into clean shared RO
   * pages and runtime never loads {@code org.objectweb.asm} for Robolectric reflectors.
   */
  private static Map<String, byte[]> pregenerateReflectors(Set<String> forTypeInterfaces) {
    Map<String, byte[]> out = new TreeMap<>();
    ClassLoader cl = FrameworkFlattener.class.getClassLoader();
    for (String internalName : forTypeInterfaces) {
      String dotName = internalName.replace('/', '.');
      try {
        Class<?> iClass = Class.forName(dotName, false, cl);
        if (!iClass.isInterface()) continue;
        Class<?> targetClass = org.robolectric.util.reflector.Reflector.determineTargetClass(iClass);
        String genName = dotName + org.robolectric.util.reflector.Reflector.PREGEN_SUFFIX;
        byte[] raw = org.robolectric.util.reflector.Reflector.pregenerate(iClass, targetClass, genName);
        byte[] framed = upgradeToV8WithFrames(raw);
        out.put(genName.replace('.', '/') + ".class", framed);
      } catch (Throwable ignored) {
        // Optional/older-API target class not present in API 37: falls back to runtime generation if ever used.
      }
    }
    return out;
  }

  private static byte[] upgradeToV8WithFrames(byte[] raw) {
    ClassReader cr = new ClassReader(raw);
    // Do NOT pass `cr` to ClassWriter: the copy constructor short-circuits method copying and skips COMPUTE_FRAMES!
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
      @Override
      protected ClassLoader getClassLoader() {
        return FrameworkFlattener.class.getClassLoader();
      }
    };
    cr.accept(new ClassVisitor(ASM, cw) {
      @Override
      public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
        super.visit(Math.max(version, Opcodes.V1_8), access, name, signature, superName, interfaces);
      }
    }, ClassReader.SKIP_FRAMES);
    return cw.toByteArray();
  }

  private record InitCtorTail(org.objectweb.asm.tree.AbstractInsnNode tailStart, String targetName) {}

  private static boolean hasFrameNode(org.objectweb.asm.tree.MethodNode m) {
    for (var n = m.instructions.getFirst(); n != null; n = n.getNext()) {
      if (n.getType() == org.objectweb.asm.tree.AbstractInsnNode.FRAME) return true;
    }
    return false;
  }

  /**
   * Matches an {@code <init>} whose straight-line prefix (no branches, frames, or local writes) ends in
   * {@code aload_0; <exact param loads>; invokespecial cls.$$robo$$...$__constructor__; return}.
   */
  private static InitCtorTail matchInitRoboCtorTail(String cls, org.objectweb.asm.tree.MethodNode init) {
    if (init.instructions == null) return null;
    Type[] args = Type.getArgumentTypes(init.desc);
    int tailLen = 1 + args.length + 2; // aload_0 + arg loads + invokespecial + return
    List<org.objectweb.asm.tree.AbstractInsnNode> real = new ArrayList<>();
    for (var n = init.instructions.getFirst(); n != null; n = n.getNext()) {
      int t = n.getType();
      if (t == org.objectweb.asm.tree.AbstractInsnNode.FRAME) return null;
      if (t == org.objectweb.asm.tree.AbstractInsnNode.LABEL
          || t == org.objectweb.asm.tree.AbstractInsnNode.LINE) {
        continue;
      }
      if (t == org.objectweb.asm.tree.AbstractInsnNode.JUMP_INSN
          || t == org.objectweb.asm.tree.AbstractInsnNode.LOOKUPSWITCH_INSN
          || t == org.objectweb.asm.tree.AbstractInsnNode.TABLESWITCH_INSN
          || t == org.objectweb.asm.tree.AbstractInsnNode.IINC_INSN) {
        return null;
      }
      int op = n.getOpcode();
      if (op >= Opcodes.ISTORE && op <= Opcodes.ASTORE) return null;
      real.add(n);
    }
    if (real.size() < tailLen + 2) return null; // must at least have aload_0 + super.<init> before tail
    int base = real.size() - tailLen;
    int idx = base;
    if (!(real.get(idx++) instanceof org.objectweb.asm.tree.VarInsnNode v0)
        || v0.getOpcode() != Opcodes.ALOAD || v0.var != 0) {
      return null;
    }
    int slot = 1;
    for (Type a : args) {
      if (!(real.get(idx++) instanceof org.objectweb.asm.tree.VarInsnNode v)
          || v.getOpcode() != a.getOpcode(Opcodes.ILOAD) || v.var != slot) {
        return null;
      }
      slot += a.getSize();
    }
    if (!(real.get(idx++) instanceof org.objectweb.asm.tree.MethodInsnNode mi)
        || mi.getOpcode() != Opcodes.INVOKESPECIAL
        || !cls.equals(mi.owner)
        || !mi.name.startsWith("$$robo$$")
        || !mi.name.endsWith("$__constructor__")
        || !init.desc.equals(mi.desc)) {
      return null;
    }
    if (real.get(idx).getOpcode() != Opcodes.RETURN) return null;
    return new InitCtorTail(real.get(base), mi.name);
  }

  /** Returns the {@code $$robo$$...} target method name if {@code m} is a pure parameter-forwarding trampoline, else null. */
  private static String pureRoboTrampolineTarget(String cls, org.objectweb.asm.tree.MethodNode m) {
    if (m.tryCatchBlocks != null && !m.tryCatchBlocks.isEmpty()) return null;
    if (m.instructions == null) return null;
    boolean isStatic = (m.access & Opcodes.ACC_STATIC) != 0;
    Type[] args = Type.getArgumentTypes(m.desc);
    Type ret = Type.getReturnType(m.desc);
    int expectedLoads = (isStatic ? 0 : 1) + args.length;
    List<org.objectweb.asm.tree.AbstractInsnNode> real = new ArrayList<>(expectedLoads + 2);
    for (var n = m.instructions.getFirst(); n != null; n = n.getNext()) {
      int t = n.getType();
      if (t == org.objectweb.asm.tree.AbstractInsnNode.LABEL
          || t == org.objectweb.asm.tree.AbstractInsnNode.LINE
          || t == org.objectweb.asm.tree.AbstractInsnNode.FRAME) {
        continue;
      }
      real.add(n);
      if (real.size() > expectedLoads + 2) return null;
    }
    if (real.size() != expectedLoads + 2) return null;
    int idx = 0;
    int slot = 0;
    if (!isStatic) {
      if (!(real.get(idx++) instanceof org.objectweb.asm.tree.VarInsnNode v)
          || v.getOpcode() != Opcodes.ALOAD || v.var != 0) {
        return null;
      }
      slot = 1;
    }
    for (Type a : args) {
      if (!(real.get(idx++) instanceof org.objectweb.asm.tree.VarInsnNode v)
          || v.getOpcode() != a.getOpcode(Opcodes.ILOAD) || v.var != slot) {
        return null;
      }
      slot += a.getSize();
    }
    if (!(real.get(idx++) instanceof org.objectweb.asm.tree.MethodInsnNode mi)) return null;
    int expectedOp = isStatic ? Opcodes.INVOKESTATIC : Opcodes.INVOKESPECIAL;
    if (mi.getOpcode() != expectedOp || !cls.equals(mi.owner) || !mi.name.startsWith("$$robo$$")
        || !m.desc.equals(mi.desc)) {
      return null;
    }
    var retInsn = real.get(idx);
    if (retInsn.getOpcode() != ret.getOpcode(Opcodes.IRETURN)) return null;
    return mi.name;
  }

  private static boolean matchesFlattenedClinit(String cls, org.objectweb.asm.tree.MethodNode clinit) {
    if (clinit.tryCatchBlocks != null && !clinit.tryCatchBlocks.isEmpty()) return false;
    List<org.objectweb.asm.tree.AbstractInsnNode> real = new ArrayList<>(2);
    for (var n = clinit.instructions.getFirst(); n != null; n = n.getNext()) {
      int t = n.getType();
      if (t == org.objectweb.asm.tree.AbstractInsnNode.LABEL
          || t == org.objectweb.asm.tree.AbstractInsnNode.LINE
          || t == org.objectweb.asm.tree.AbstractInsnNode.FRAME) {
        continue;
      }
      real.add(n);
      if (real.size() > 2) return false;
    }
    return real.size() == 2
        && real.get(0) instanceof org.objectweb.asm.tree.MethodInsnNode mi
        && mi.getOpcode() == Opcodes.INVOKESTATIC
        && cls.equals(mi.owner)
        && "__staticInitializer__".equals(mi.name)
        && "()V".equals(mi.desc)
        && real.get(1).getOpcode() == Opcodes.RETURN;
  }

  private static int directOpcode(String cls, String bsmName, String indyDesc, Handle orig) {
    if (!cls.equals(orig.getOwner())) return -1;
    if ("bootstrapStatic".equals(bsmName)) {
      if (orig.getTag() == Opcodes.H_INVOKESTATIC && orig.getDesc().equals(indyDesc)) {
        return Opcodes.INVOKESTATIC;
      }
      return -1;
    }
    String expectedDesc = "(L" + cls + ";" + orig.getDesc().substring(1);
    if (!expectedDesc.equals(indyDesc)) return -1;
    return switch (orig.getTag()) {
      case Opcodes.H_INVOKESPECIAL -> Opcodes.INVOKESPECIAL;
      case Opcodes.H_INVOKEVIRTUAL -> Opcodes.INVOKEVIRTUAL;
      case Opcodes.H_INVOKEINTERFACE -> Opcodes.INVOKEINTERFACE;
      default -> -1;
    };
  }

  /**
   * Recognizes Robolectric's exact 3-instruction {@code <clinit>}:
   * {@code LDC Type(cls); INVOKESTATIC RobolectricInternals.classInitializing(Class)V; RETURN}
   * with no exception handlers, and rewrites it to {@code INVOKESTATIC cls.__staticInitializer__()V; RETURN}.
   * Any other {@code <clinit>} is replayed verbatim via ASM's {@link org.objectweb.asm.tree.MethodNode}.
   */
  private static final class ClinitFlattener extends org.objectweb.asm.tree.MethodNode {
    private final String cls;
    private final MethodVisitor target;
    private final boolean[] modified;
    private final Stats stats;

    ClinitFlattener(String cls, MethodVisitor target, boolean[] modified, Stats stats) {
      super(ASM);
      this.cls = cls;
      this.target = target;
      this.modified = modified;
      this.stats = stats;
    }

    @Override
    public void visitEnd() {
      if (matchesRoboClinit()) {
        target.visitCode();
        target.visitMethodInsn(Opcodes.INVOKESTATIC, cls, "__staticInitializer__", "()V", false);
        target.visitInsn(Opcodes.RETURN);
        target.visitMaxs(Math.max(1, maxStack), maxLocals);
        target.visitEnd();
        modified[0] = true;
        stats.clinitFlat.incrementAndGet();
      } else {
        accept(target);
      }
    }

    private boolean matchesRoboClinit() {
      if (tryCatchBlocks != null && !tryCatchBlocks.isEmpty()) return false;
      List<org.objectweb.asm.tree.AbstractInsnNode> real = new ArrayList<>(4);
      for (var n = instructions.getFirst(); n != null; n = n.getNext()) {
        int type = n.getType();
        if (type == org.objectweb.asm.tree.AbstractInsnNode.LABEL
            || type == org.objectweb.asm.tree.AbstractInsnNode.LINE
            || type == org.objectweb.asm.tree.AbstractInsnNode.FRAME) {
          continue;
        }
        real.add(n);
        if (real.size() > 3) return false;
      }
      if (real.size() != 3) return false;
      if (!(real.get(0) instanceof org.objectweb.asm.tree.LdcInsnNode ldc)
          || !(ldc.cst instanceof Type t)
          || t.getSort() != Type.OBJECT
          || !cls.equals(t.getInternalName())) {
        return false;
      }
      if (!(real.get(1) instanceof org.objectweb.asm.tree.MethodInsnNode mi)
          || mi.getOpcode() != Opcodes.INVOKESTATIC
          || !RI.equals(mi.owner)
          || !"classInitializing".equals(mi.name)
          || !"(Ljava/lang/Class;)V".equals(mi.desc)) {
        return false;
      }
      return real.get(2).getOpcode() == Opcodes.RETURN;
    }
  }

  // ---------------------------------------------------------------- lazy SystemServiceRegistry

  private record LazyRegistryPlan(byte[] tsvBytes, int cacheSize) {}

  private static LazyRegistryPlan buildLazySystemServices(Path frameworkJar) throws IOException {
    final String ssr = "android/app/SystemServiceRegistry";
    try (ZipFile zf = new ZipFile(frameworkJar.toFile())) {
      ZipEntry ze = zf.getEntry(ssr + ".class");
      if (ze == null) return null;
      org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode(ASM);
      try (InputStream in = zf.getInputStream(ze)) {
        new ClassReader(in.readAllBytes()).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
      }
      org.objectweb.asm.tree.MethodNode init = null;
      for (org.objectweb.asm.tree.MethodNode m : cn.methods) {
        if (m.name.endsWith("$registerServices") && "()V".equals(m.desc)) {
          init = m;
          break;
        }
      }
      if (init == null) {
        for (org.objectweb.asm.tree.MethodNode m : cn.methods) {
          if ("__staticInitializer__".equals(m.name) && "()V".equals(m.desc)) {
            init = m;
            break;
          }
        }
      }
      if (init == null) return null;

      StringBuilder tsv = new StringBuilder(16384);
      int directCount = 0;
      int initServiceCount = 0;
      boolean inInitializing = false;
      String flagOwner = "";
      String flagMethod = "";
      org.objectweb.asm.tree.LabelNode flagSkipLabel = null;

      for (var n = init.instructions.getFirst(); n != null; n = n.getNext()) {
        if (n == flagSkipLabel) {
          flagOwner = "";
          flagMethod = "";
          flagSkipLabel = null;
        }
        // Track sInitializing = true / false
        if (n instanceof org.objectweb.asm.tree.FieldInsnNode fi
            && fi.getOpcode() == Opcodes.PUTSTATIC
            && ssr.equals(fi.owner)
            && "sInitializing".equals(fi.name)) {
          var prev = prevReal(n);
          inInitializing = prev != null && prev.getOpcode() == Opcodes.ICONST_1;
          continue;
        }
        // A condition: Flags.foo() and a jump over what it guards. IFNE guards with !Flags.foo(), written "!foo".
        if (n instanceof org.objectweb.asm.tree.JumpInsnNode ji
            && (ji.getOpcode() == Opcodes.IFEQ || ji.getOpcode() == Opcodes.IFNE)) {
          var prev = prevReal(n);
          if (prev instanceof org.objectweb.asm.tree.MethodInsnNode fm
              && fm.getOpcode() == Opcodes.INVOKESTATIC
              && "()Z".equals(fm.desc)) {
            flagOwner = fm.owner.replace('/', '.');
            flagMethod = (ji.getOpcode() == Opcodes.IFNE ? "!" : "") + fm.name;
            flagSkipLabel = ji.label;
          }
          continue;
        }
        // An else branch: a jump over it just before the label the condition skips to.
        if (flagSkipLabel != null
            && n instanceof org.objectweb.asm.tree.JumpInsnNode ji
            && ji.getOpcode() == Opcodes.GOTO
            && nextReal(flagSkipLabel) == nextReal(n)) {
          flagMethod = flagMethod.startsWith("!") ? flagMethod.substring(1) : "!" + flagMethod;
          flagSkipLabel = ji.label;
          continue;
        }
        // Pattern 1: registerService("name", Cls.class, new SystemServiceRegistry$N())
        if (n instanceof org.objectweb.asm.tree.MethodInsnNode mi
            && mi.getOpcode() == Opcodes.INVOKESTATIC
            && ssr.equals(mi.owner)
            && "registerService".equals(mi.name)) {
          var p1 = prevReal(n);   // invokespecial fetcher.<init>()V
          var p2 = prevReal(p1);  // dup
          var p3 = prevReal(p2);  // new fetcher
          var p4 = prevReal(p3);  // ldc Type (mgr)
          var p5 = prevReal(p4);  // ldc String (svc)
          if (p1 instanceof org.objectweb.asm.tree.MethodInsnNode ctor
              && ctor.getOpcode() == Opcodes.INVOKESPECIAL
              && "<init>".equals(ctor.name)
              && "()V".equals(ctor.desc)
              && p2 != null && p2.getOpcode() == Opcodes.DUP
              && p3 instanceof org.objectweb.asm.tree.TypeInsnNode nw && nw.getOpcode() == Opcodes.NEW
              && p4 instanceof org.objectweb.asm.tree.LdcInsnNode mgrLdc && mgrLdc.cst instanceof Type mgrType
              && mgrType.getSort() == Type.OBJECT
              && p5 instanceof org.objectweb.asm.tree.LdcInsnNode svcLdc && svcLdc.cst instanceof String svcName) {
            tsv.append("F\t").append(svcName)
                .append('\t').append(mgrType.getClassName())
                .append('\t').append(nw.desc.replace('/', '.'))
                .append('\t').append(flagOwner)
                .append('\t').append(flagMethod).append('\n');
            directCount++;
          }
          continue;
        }
        // Pattern 2: SYSTEM_SERVICE_NAMES.put(Alias.class, "name")
        if (n instanceof org.objectweb.asm.tree.MethodInsnNode mi
            && mi.getOpcode() == Opcodes.INVOKEINTERFACE
            && "java/util/Map".equals(mi.owner)
            && "put".equals(mi.name)) {
          var p1 = prevReal(n);   // ldc String (svc)
          var p2 = prevReal(p1);  // ldc Type (alias)
          var p3 = prevReal(p2);  // getstatic SYSTEM_SERVICE_NAMES
          if (p1 instanceof org.objectweb.asm.tree.LdcInsnNode svcLdc && svcLdc.cst instanceof String svcName
              && p2 instanceof org.objectweb.asm.tree.LdcInsnNode clsLdc && clsLdc.cst instanceof Type aliasType
              && aliasType.getSort() == Type.OBJECT
              && p3 instanceof org.objectweb.asm.tree.FieldInsnNode fi && "SYSTEM_SERVICE_NAMES".equals(fi.name)) {
            tsv.append("A\t").append(svcName).append('\t').append(aliasType.getClassName()).append('\n');
          }
          continue;
        }
        // Pattern 3: *FrameworkInitializer.registerServiceWrappers() / initialize() while sInitializing
        if (inInitializing
            && n instanceof org.objectweb.asm.tree.MethodInsnNode mi
            && mi.getOpcode() == Opcodes.INVOKESTATIC
            && "()V".equals(mi.desc)
            && !ssr.equals(mi.owner)) {
          String spec = mi.owner.replace('/', '.') + "#" + mi.name;
          List<String[]> found = new ArrayList<>();
          initializerServices(zf, mi.owner, mi.name, 0, found);
          for (String[] f : found) {
            tsv.append("I\t").append(f[0])
                .append('\t').append(f[1])
                .append('\t').append(spec)
                .append('\t').append(flagOwner)
                .append('\t').append(flagMethod).append('\n');
            initServiceCount++;
          }
        }
      }

      if (directCount < 100 || initServiceCount < 50) {
        throw new IllegalStateException("FrameworkFlattener: unexpected SystemServiceRegistry layout (direct="
            + directCount + " initServices=" + initServiceCount + ")");
      }
      int total = directCount + initServiceCount;
      return new LazyRegistryPlan(tsv.toString().getBytes(StandardCharsets.UTF_8), Math.max(256, total + 32));
    }
  }

  /**
   * The services (name, manager class) an initializer class registers. One that registers none itself passes the call
   * on (TelecomDependencies.registerServiceWrapper to DependencyAdapter to TelecomFrameworkInitializer): followed.
   */
  private static void initializerServices(ZipFile zf, String owner, String method, int depth, List<String[]> out)
      throws IOException {
    ZipEntry iz = zf.getEntry(owner + ".class");
    if (iz == null || depth > 3) return;
    org.objectweb.asm.tree.ClassNode icn = new org.objectweb.asm.tree.ClassNode(ASM);
    try (InputStream iin = zf.getInputStream(iz)) {
      new ClassReader(iin.readAllBytes()).accept(icn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
    for (org.objectweb.asm.tree.MethodNode im : icn.methods) {
      for (var x = im.instructions.getFirst(); x != null; x = x.getNext()) {
        if (x instanceof org.objectweb.asm.tree.MethodInsnNode reg
            && reg.getOpcode() == Opcodes.INVOKESTATIC
            && "android/app/SystemServiceRegistry".equals(reg.owner)
            && reg.name.startsWith("register")
            && reg.name.endsWith("Service")) {
          // Scan backwards for ldc String (the name) and ldc Type (the manager class).
          String svcName = null;
          String mgrClass = null;
          var cur = prevReal(x);
          for (int step = 0; step < 12 && cur != null; step++, cur = prevReal(cur)) {
            if (cur instanceof org.objectweb.asm.tree.LdcInsnNode ldc) {
              if (mgrClass == null && ldc.cst instanceof Type t && t.getSort() == Type.OBJECT) {
                mgrClass = t.getClassName();
              } else if (mgrClass != null && svcName == null && ldc.cst instanceof String str) {
                svcName = str;
                break;
              }
            }
          }
          if (svcName != null && mgrClass != null) out.add(new String[] {svcName, mgrClass});
        }
      }
    }
    if (!out.isEmpty()) return;
    for (org.objectweb.asm.tree.MethodNode im : icn.methods) {
      if (!im.name.equals(method) && !im.name.endsWith("$" + method)) continue;
      for (var x = im.instructions.getFirst(); x != null; x = x.getNext()) {
        if (x instanceof org.objectweb.asm.tree.MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
            && "()V".equals(call.desc) && !call.owner.equals(owner)) {
          initializerServices(zf, call.owner, call.name, depth + 1, out);
        }
      }
    }
  }

  private static org.objectweb.asm.tree.AbstractInsnNode nextReal(org.objectweb.asm.tree.AbstractInsnNode n) {
    for (var p = n.getNext(); p != null; p = p.getNext()) if (p.getOpcode() >= 0) return p;
    return null;
  }

  private static org.objectweb.asm.tree.AbstractInsnNode prevReal(org.objectweb.asm.tree.AbstractInsnNode n) {
    if (n == null) return null;
    for (var p = n.getPrevious(); p != null; p = p.getPrevious()) {
      int t = p.getType();
      if (t != org.objectweb.asm.tree.AbstractInsnNode.LABEL
          && t != org.objectweb.asm.tree.AbstractInsnNode.LINE
          && t != org.objectweb.asm.tree.AbstractInsnNode.FRAME) {
        return p;
      }
    }
    return null;
  }

  private static byte[] rewriteSystemServiceRegistry(byte[] bytes, int cacheSize) {
    final String ssr = "android/app/SystemServiceRegistry";
    final String sf = "android/app/SystemServiceRegistry$ServiceFetcher";
    final String lazy = "dev/apksim/LazySystemServices";
    final String chm = "java/util/concurrent/ConcurrentHashMap";

    org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode(ASM);
    new ClassReader(bytes).accept(cn, 0);

    boolean hasStaticInit = false;
    String registerTarget = "registerService";
    for (org.objectweb.asm.tree.MethodNode m : cn.methods) {
      if ("__staticInitializer__".equals(m.name) && "()V".equals(m.desc)) hasStaticInit = true;
      if (m.name.endsWith("$registerService")) registerTarget = m.name;
    }

    for (org.objectweb.asm.tree.MethodNode m : cn.methods) {
      if ((hasStaticInit ? "__staticInitializer__".equals(m.name) : "<clinit>".equals(m.name)) && "()V".equals(m.desc)) {
        m.instructions.clear();
        m.tryCatchBlocks.clear();
        m.localVariables = null;
        m.visitInsn(Opcodes.ICONST_0);
        m.visitFieldInsn(Opcodes.PUTSTATIC, ssr, "sEnableServiceNotFoundWtf", "Z");
        for (String field : new String[] {"SYSTEM_SERVICE_NAMES", "SYSTEM_SERVICE_FETCHERS", "SYSTEM_SERVICE_CLASS_NAMES"}) {
          m.visitTypeInsn(Opcodes.NEW, chm);
          m.visitInsn(Opcodes.DUP);
          m.visitMethodInsn(Opcodes.INVOKESPECIAL, chm, "<init>", "()V", false);
          m.visitFieldInsn(Opcodes.PUTSTATIC, ssr, field, "Ljava/util/Map;");
        }
        m.visitMethodInsn(Opcodes.INVOKESTATIC, lazy, "onRegistryInit", "()V", false);
        m.visitInsn(Opcodes.RETURN);
      } else if (("createServiceCache".equals(m.name) || m.name.endsWith("$createServiceCache"))
          && "()[Ljava/lang/Object;".equals(m.desc)) {
        m.instructions.clear();
        m.tryCatchBlocks.clear();
        m.localVariables = null;
        m.visitIntInsn(Opcodes.SIPUSH, cacheSize);
        m.visitFieldInsn(Opcodes.GETSTATIC, ssr, "sServiceCacheSize", "I");
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Math", "max", "(II)I", false);
        m.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        m.visitInsn(Opcodes.ARETURN);
      } else if (("getSystemServiceFetcher".equals(m.name) || m.name.endsWith("$getSystemServiceFetcher"))
          && ("(Ljava/lang/String;)L" + sf + ";").equals(m.desc)) {
        m.instructions.clear();
        m.tryCatchBlocks.clear();
        m.localVariables = null;
        org.objectweb.asm.Label nonNull = new org.objectweb.asm.Label();
        org.objectweb.asm.Label gotFetcher = new org.objectweb.asm.Label();
        org.objectweb.asm.Label retNull = new org.objectweb.asm.Label();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitJumpInsn(Opcodes.IFNONNULL, nonNull);
        m.visitInsn(Opcodes.ACONST_NULL);
        m.visitInsn(Opcodes.ARETURN);
        m.visitLabel(nonNull);
        m.visitFieldInsn(Opcodes.GETSTATIC, ssr, "SYSTEM_SERVICE_FETCHERS", "Ljava/util/Map;");
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        m.visitTypeInsn(Opcodes.CHECKCAST, sf);
        m.visitVarInsn(Opcodes.ASTORE, 1);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitJumpInsn(Opcodes.IFNONNULL, gotFetcher);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, lazy, "loadFetcher", "(Ljava/lang/String;)Ljava/lang/Object;", false);
        m.visitTypeInsn(Opcodes.CHECKCAST, sf);
        m.visitVarInsn(Opcodes.ASTORE, 1);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitJumpInsn(Opcodes.IFNONNULL, gotFetcher);
        m.visitFieldInsn(Opcodes.GETSTATIC, ssr, "sEnableServiceNotFoundWtf", "Z");
        m.visitJumpInsn(Opcodes.IFEQ, retNull);
        m.visitLdcInsn("SystemServiceRegistry");
        m.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        m.visitInsn(Opcodes.DUP);
        m.visitLdcInsn("Unknown manager requested: ");
        m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "(Ljava/lang/String;)V", false);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "android/util/Slog", "wtf", "(Ljava/lang/String;Ljava/lang/String;)I", false);
        m.visitInsn(Opcodes.POP);
        m.visitLabel(retNull);
        m.visitInsn(Opcodes.ACONST_NULL);
        m.visitInsn(Opcodes.ARETURN);
        m.visitLabel(gotFetcher);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitInsn(Opcodes.ARETURN);
      } else if (("getSystemServiceName".equals(m.name) || m.name.endsWith("$getSystemServiceName"))
          && "(Ljava/lang/Class;)Ljava/lang/String;".equals(m.desc)) {
        m.instructions.clear();
        m.tryCatchBlocks.clear();
        m.localVariables = null;
        org.objectweb.asm.Label nonNull = new org.objectweb.asm.Label();
        org.objectweb.asm.Label done = new org.objectweb.asm.Label();
        org.objectweb.asm.Label retNull = new org.objectweb.asm.Label();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitJumpInsn(Opcodes.IFNONNULL, nonNull);
        m.visitInsn(Opcodes.ACONST_NULL);
        m.visitInsn(Opcodes.ARETURN);
        m.visitLabel(nonNull);
        m.visitFieldInsn(Opcodes.GETSTATIC, ssr, "SYSTEM_SERVICE_NAMES", "Ljava/util/Map;");
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        m.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
        m.visitVarInsn(Opcodes.ASTORE, 1);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitJumpInsn(Opcodes.IFNONNULL, done);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, lazy, "serviceNameForClass", "(Ljava/lang/Class;)Ljava/lang/String;", false);
        m.visitVarInsn(Opcodes.ASTORE, 1);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitJumpInsn(Opcodes.IFNULL, retNull);
        m.visitFieldInsn(Opcodes.GETSTATIC, ssr, "SYSTEM_SERVICE_NAMES", "Ljava/util/Map;");
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        m.visitInsn(Opcodes.POP);
        m.visitJumpInsn(Opcodes.GOTO, done);
        m.visitLabel(retNull);
        m.visitFieldInsn(Opcodes.GETSTATIC, ssr, "sEnableServiceNotFoundWtf", "Z");
        m.visitJumpInsn(Opcodes.IFEQ, done);
        m.visitLdcInsn("SystemServiceRegistry");
        m.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        m.visitInsn(Opcodes.DUP);
        m.visitLdcInsn("Unknown manager requested: ");
        m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "(Ljava/lang/String;)V", false);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getCanonicalName", "()Ljava/lang/String;", false);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "android/util/Slog", "wtf", "(Ljava/lang/String;Ljava/lang/String;)I", false);
        m.visitInsn(Opcodes.POP);
        m.visitLabel(done);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitInsn(Opcodes.ARETURN);
      } else if (("getSystemServiceClassName".equals(m.name) || m.name.endsWith("$getSystemServiceClassName"))
          && "(Ljava/lang/String;)Ljava/lang/String;".equals(m.desc)) {
        m.instructions.clear();
        m.tryCatchBlocks.clear();
        m.localVariables = null;
        org.objectweb.asm.Label nonNull = new org.objectweb.asm.Label();
        org.objectweb.asm.Label done = new org.objectweb.asm.Label();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitJumpInsn(Opcodes.IFNONNULL, nonNull);
        m.visitInsn(Opcodes.ACONST_NULL);
        m.visitInsn(Opcodes.ARETURN);
        m.visitLabel(nonNull);
        m.visitFieldInsn(Opcodes.GETSTATIC, ssr, "SYSTEM_SERVICE_CLASS_NAMES", "Ljava/util/Map;");
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        m.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
        m.visitVarInsn(Opcodes.ASTORE, 1);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitJumpInsn(Opcodes.IFNONNULL, done);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, lazy, "classNameForService", "(Ljava/lang/String;)Ljava/lang/String;", false);
        m.visitInsn(Opcodes.ARETURN);
        m.visitLabel(done);
        m.visitVarInsn(Opcodes.ALOAD, 1);
        m.visitInsn(Opcodes.ARETURN);
      }
    }

    // Helper: public static void $$apksim$registerLazy(String name, Class cls, Object fetcher)
    org.objectweb.asm.tree.MethodNode regLazy = new org.objectweb.asm.tree.MethodNode(
        Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
        "$$apksim$registerLazy", "(Ljava/lang/String;Ljava/lang/Class;Ljava/lang/Object;)V", null, null);
    regLazy.visitVarInsn(Opcodes.ALOAD, 0);
    regLazy.visitVarInsn(Opcodes.ALOAD, 1);
    regLazy.visitVarInsn(Opcodes.ALOAD, 2);
    regLazy.visitTypeInsn(Opcodes.CHECKCAST, sf);
    regLazy.visitMethodInsn(Opcodes.INVOKESTATIC, ssr, registerTarget,
        "(Ljava/lang/String;Ljava/lang/Class;L" + sf + ";)V", false);
    regLazy.visitInsn(Opcodes.RETURN);
    cn.methods.add(regLazy);

    // Helper: public static void $$apksim$setInitializing(boolean on)
    org.objectweb.asm.tree.MethodNode setInit = new org.objectweb.asm.tree.MethodNode(
        Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
        "$$apksim$setInitializing", "(Z)V", null, null);
    setInit.visitVarInsn(Opcodes.ILOAD, 0);
    setInit.visitFieldInsn(Opcodes.PUTSTATIC, ssr, "sInitializing", "Z");
    setInit.visitInsn(Opcodes.RETURN);
    cn.methods.add(setInit);

    // Helper: public static Object $$apksim$getFetcher(String name)
    org.objectweb.asm.tree.MethodNode getF = new org.objectweb.asm.tree.MethodNode(
        Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
        "$$apksim$getFetcher", "(Ljava/lang/String;)Ljava/lang/Object;", null, null);
    getF.visitFieldInsn(Opcodes.GETSTATIC, ssr, "SYSTEM_SERVICE_FETCHERS", "Ljava/util/Map;");
    getF.visitVarInsn(Opcodes.ALOAD, 0);
    getF.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
    getF.visitInsn(Opcodes.ARETURN);
    cn.methods.add(getF);

    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
      @Override
      protected String getCommonSuperClass(String type1, String type2) {
        return "java/lang/Object";
      }
    };
    cn.accept(cw);
    return cw.toByteArray();
  }

  /**
   * Turns {@code android.graphics.Typeface.staticInitializer()} into a no-op (matching Android's own host-side
   * {@code staticInitializer$ravenwood()}). Stock {@code staticInitializer()} calls {@code Typeface.init()}, which
   * parses {@code fonts.xml}, calls {@code ULocale.addLikelySubtags} (~874 KB Tenured {@code LikelySubtags} + 110 ICU
   * classes), and pre-warms native font caches for Zygote fork even though {@link FastNativeLoader} loads the cached
   * {@code fontmap-*.bin} right after.
   */
  private static byte[] rewriteTypeface(byte[] bytes) {
    ClassReader cr = new ClassReader(bytes);
    ClassWriter cw = new ClassWriter(cr, 0);
    cr.accept(new ClassVisitor(ASM, cw) {
      @Override
      public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
        MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
        if ("staticInitializer".equals(name) && "()V".equals(desc)) {
          mv.visitCode();
          mv.visitInsn(Opcodes.RETURN);
          mv.visitMaxs(0, 0);
          mv.visitEnd();
          return null;
        }
        return mv;
      }
    }, 0);
    return cw.toByteArray();
  }
}
