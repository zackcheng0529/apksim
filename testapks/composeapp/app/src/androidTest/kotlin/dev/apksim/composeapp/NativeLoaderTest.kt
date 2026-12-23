package dev.apksim.composeapp

import android.graphics.SurfaceTexture
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.OsConstants
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/**
 * The native loader fixture (testapks/loader-fixture/loaderfixture.c): the stack guard read through the thread
 * pointer, thread-local variables on several threads, barriers, mutexes and condition variables at 4 mod 8, thread attributes
 * and setjmp/longjmp and zlib (imported from libz.so), as Android code uses them. Each passes on a device; on the Mac and in both Linux images (arm64
 * and x86_64) they check the loader and the bionic shims. A broken stack guard aborts the process instead of failing.
 */
@RunWith(AndroidJUnit4::class)
class NativeLoaderTest {
  // A broken barrier, wait or join would hang: the watchdog then ends the process and instrument.py runs the rest.
  @get:Rule val timeout: Timeout = Timeout.seconds(60)

  // A library loaded first as another's dependency, then by the app: ART runs its JNI_OnLoad then (fbjni under React
  // Native's SoLoader registers its natives there). apksim ran it only for a library not loaded before.
  @Test fun jniOnLoadRunsForALibraryFirstLoadedAsADependency() {
    OnLoadFixture.loadParentThenChild()
    assertEquals(false, OnLoadFixture.probeInitialized)
    assertEquals(42, OnLoadFixture.childValue())
    assertEquals(43, OnLoadFixture.parentValue())
  }

  // Exported Java_* functions in direct and transitive DT_NEEDED dependencies are bound when their dependent library is
  // loaded (matching ART's FindNativeMethod -> bionic dlsym(handle)), with the loaded library taking precedence over its
  // dependencies and without running a dependency's JNI_OnLoad prematurely.
  @Test fun javaSymbolsInDtNeededDependenciesAreBound() {
    DepJavaFixture.loadParentOnly()
    // Load an unrelated library afterwards exporting depjava_grand_helper (999) so dlsym(parent_handle, ...) can only
    // return 30 by searching parent's DT_NEEDED local group rather than falling back to newest-first global lookup.
    DepJavaFixture.loadOther()
    assertEquals(10, DepJavaFixture.parentValue())
    assertEquals(20, DepJavaFixture.childValue())
    assertEquals(30, DepJavaFixture.grandValue())
    assertEquals(1, DepJavaFixture.shadowedValue())
    assertEquals(30, DepJavaFixture.dlsymHandleDep())
    assertEquals(false, DepJavaFixture.childOnLoadRan)
  }

  // Loading a dependent library afterwards must not re-bind an already-loaded dependency's Java_* export over a
  // function registered via RegisterNatives in that dependency's JNI_OnLoad.
  @Test fun rebindingDependencyDoesNotOverwriteRegisterNatives() {
    DepJavaFixture.loadReg()
    assertEquals(200, DepJavaFixture.registeredOverride())
    DepJavaFixture.loadRegUser()
    assertEquals(200, DepJavaFixture.registeredOverride())
    assertEquals(201, DepJavaFixture.regUserValue())
  }

  // FindClass from a native method, long after JNI_OnLoad (React Native's merged library registers each part's natives so):
  // ART loads the class and leaves it uninitialized. HotSpot's initializes it (issue 1131).
  @Test fun findClassFromANativeMethodDoesNotInitialize() {
    OnLoadFixture.loadParentThenChild()
    assertTrue(OnLoadFixture.findClassOnNativeThread("android/os/Bundle"))
    // On a thread the library attached a device has no app classes (its system loader is asked), apksim the app's.
    val foundOnThread = OnLoadFixture.findClassOnNativeThread("dev/apksim/composeapp/LaterProbe")
    assertEquals(android.os.Build.FINGERPRINT == "robolectric", foundOnThread)
    assertFalse("initialized from a native thread", OnLoadFixture.laterProbeInitialized)
    val found = OnLoadFixture.findClass("dev/apksim/composeapp/LaterProbe")
    assertFalse("initialized", OnLoadFixture.laterProbeInitialized)
    assertEquals(LaterProbe::class.java, found)
    assertEquals(Array<LaterProbe>::class.java, OnLoadFixture.findClass("[Ldev/apksim/composeapp/LaterProbe;"))
    assertEquals(IntArray::class.java, OnLoadFixture.findClass("[I"))
    assertEquals(String::class.java, OnLoadFixture.findClass("java/lang/String"))
    val missing = assertThrows(Throwable::class.java) { OnLoadFixture.findClass("dev/apksim/composeapp/NoSuchClass") }
    assertTrue("$missing", missing is ClassNotFoundException || missing is NoClassDefFoundError)
    LaterProbe()
    assertTrue(OnLoadFixture.laterProbeInitialized)
  }

  // NewObjectArray's class is another that HotSpot initializes and ART does not.
  @Test fun aNativeMethodsArrayDoesNotInitializeItsClass() {
    OnLoadFixture.loadParentThenChild()
    val empty = OnLoadFixture.newArray(ElementProbe::class.java, 2, null)
    assertFalse("initialized", OnLoadFixture.elementInitialized)
    assertEquals(Array<ElementProbe>::class.java, empty.javaClass)
    assertEquals(listOf(null, null), empty.toList())
    val element = ElementProbe()
    assertEquals(listOf(element, element, element), OnLoadFixture.newArray(ElementProbe::class.java, 3, element).toList())
    assertEquals(Array<IntArray>::class.java, OnLoadFixture.newArray(IntArray::class.java, 0, null).javaClass)
  }

  // Issue 1131's deadlock: one thread holds a lock and looks up a class, whose initializer runs on another and waits
  // for that lock (ReactNativeJniCommonSoLoader.staticInit, taken by NativeArray's and NativeMap's initializers).
  @Test fun findClassDoesNotWaitForAnotherThreadsInitializer() {
    OnLoadFixture.loadParentThenChild()
    val lock = Any()
    val initializing = CountDownLatch(1)
    OnLoadFixture.onColdInitializer = Runnable {
      initializing.countDown()
      synchronized(lock) {}
    }
    val initializer = thread(start = false, isDaemon = true, name = "initializer") { ColdClass() }
    val lookup = thread(start = false, isDaemon = true, name = "lookup") {
      synchronized(lock) {
        initializer.start()
        initializing.await()
        OnLoadFixture.findClass("dev/apksim/composeapp/ColdClass")
      }
    }
    lookup.start()
    lookup.join(20_000)
    assertFalse("FindClass waits for the initializer, which waits for its caller's lock", lookup.isAlive)
    initializer.join(20_000)
    assertFalse(initializer.isAlive)
  }

  // A class may not be initialized before the superclass whose initializer registers its natives is done: FindClass
  // that initialized LateMiddle on the thread initializing LateBase let another make a LateLeaf (UnsatisfiedLinkError:
  // WritableNativeMap.initHybrid).
  @Test fun aSubclassIsNotUsableWhileItsBaseRegistersItsNatives() {
    OnLoadFixture.loadParentThenChild()
    val value = AtomicReference<Result<Int>?>()
    val other = thread(start = false, isDaemon = true, name = "other") { value.set(runCatching { LateLeaf().value() }) }
    OnLoadFixture.onBetweenLookups = Runnable {
      other.start()
      other.join(2_000)  // it waits for this thread to have initialized LateBase
    }
    LateBase()
    other.join(20_000)
    assertEquals(Result.success(77), value.get())
  }

  // Packaged libraries whose DT_SONAME differs from their filename (e.g. libfoo.so with DT_SONAME libfoo.so.1):
  // bare names (DT_NEEDED, bare dlopen) match already-loaded libraries by DT_SONAME (oldest/first-loaded winning on
  // duplicates), on-disk lookup is strictly by filename (no directory scan), and path loads deduplicate by file/inode
  // rather than matching another library's DT_SONAME.
  @Test fun dtNeededAndDlopenMatchLoadedLibrariesBySoname() {
    SonameFixture.loadDep1ThenUser1()
    assertEquals(43, SonameFixture.user1Value())
    assertEquals(42, SonameFixture.dlopenLoadedBySoname())
    // Duplicate DT_SONAME: the first-loaded library wins, matching bionic.
    SonameFixture.loadDep1Dup()
    assertEquals(42, SonameFixture.dlopenLoadedBySoname())
    // Unloaded libraries are not discovered on disk by DT_SONAME (matching bionic).
    assertEquals(1, SonameFixture.dlopenUnloadedBySoname())
    assertThrows(UnsatisfiedLinkError::class.java) { SonameFixture.loadUser2Only() }
    // Once preloaded by filename, DT_NEEDED and dlopen find it by DT_SONAME without double-init.
    SonameFixture.loadDep2()
    SonameFixture.loadUser2Only()
    assertEquals(99, SonameFixture.user2Value())
    assertEquals(99, SonameFixture.dlopenDep2BySoname())
    assertEquals(1, SonameFixture.dep2Inits())
    SonameFixture.loadDep2()
    assertEquals(1, SonameFixture.dep2Inits())
    // Path loads must not match another library's DT_SONAME: libsonameclash_v2.so carries DT_SONAME libsonameclash.so,
    // yet loading sonameclash must still map libsonameclash.so and run its JNI_OnLoad.
    SonameFixture.loadClashV2()
    assertEquals(2, SonameFixture.clashV2Value())
    assertFalse(SonameFixture.clashRealOnLoadRan)
    val dir = InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.nativeLibraryDir
    val clashPath = dir?.let { File(it, "libsonameclash.so") }
    if (clashPath != null && clashPath.isFile) {
      assertEquals(0, SonameFixture.dlopenClashSource(clashPath.path, true))
    }
    assertEquals(0, SonameFixture.dlopenClashSource("/data/app/fake/lib/arm64/libsonameclash.so", true))
    SonameFixture.loadClash()
    assertTrue(SonameFixture.clashRealOnLoadRan)
    assertEquals(1, SonameFixture.clashValue())
    if (clashPath != null && clashPath.isFile) {
      assertEquals(1, SonameFixture.dlopenClashSource(clashPath.path, true))
    }
    assertEquals(1, SonameFixture.dlopenClashSource("/data/app/fake/lib/arm64/libsonameclash.so", true))
    assertEquals(1, SonameFixture.dlopenClashSource("libsonameclash.so", true))
  }

  // dlsym(RTLD_NEXT) from an interposer (a library defining __cxa_throw or getpagesize that forwards to the real one):
  // the next definition, never the caller's own (issue 875: apksim's returned it, and the call recursed until the
  // stack overflowed). In a dependency of the caller, in a dependency of that, in a library opened RTLD_GLOBAL after
  // the caller (the first of two, ahead of the dependency's), then in the C library.
  @Test fun rtldNextSkipsTheCallersOwnDefinition() {
    OnLoadFixture.loadParentThenChild()
    assertEquals(107, OnLoadFixture.rtldNext())
    assertEquals(213, OnLoadFixture.rtldNextDeep())
    assertEquals(123, OnLoadFixture.rtldNextChain())
    assertEquals(301, OnLoadFixture.rtldNextLater())
    assertEquals("ok", LoaderFixture.check("rtldNext"))
  }

  // SoLoader (React Native) makes a File of ApplicationInfo.nativeLibraryDir (apksim left it null: a
  // NullPointerException in Application.onCreate) and names libraries with System.mapLibraryName (the host's
  // libNAME.dylib here before). A library found there loads by path, as SoLoader loads it.
  @Test fun nativeLibraryDirAndLibraryNamesAreAndroids() {
    assertEquals("libonloadchild.so", System.mapLibraryName("onloadchild"))
    val dir = InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.nativeLibraryDir
    assertTrue("nativeLibraryDir is null", dir != null)
    // A device leaves the folder empty when the APK keeps its libraries uncompressed (extractNativeLibs false).
    val lib = java.io.File(dir, System.mapLibraryName("onloadchild"))
    if (lib.isFile) {
      System.load(lib.path)
      assertEquals(false, OnLoadFixture.probeInitialized)
      assertEquals(42, OnLoadFixture.childValue())
    }
  }

  // Only with `-e nativeStackOverflow java` or `native` (scripts/native-overflow-check.sh): native code that overflows
  // its stack, on a Java thread or on one the library started, ends the process, as on a device, and apksim must say so
  // ("native crash: stack overflow") rather than vanish with SIGILL (issue 876). Skipped otherwise: it ends the run.
  @Test fun nativeStackOverflowIsReported() {
    val where = InstrumentationRegistry.getArguments().getString("nativeStackOverflow")
    assumeTrue(where == "java" || where == "native")
    // Load the library here, so the worker's alternate stack can only come from the native-entry trampoline
    // (jt_common), not from System.loadLibrary on the worker.
    LoaderFixture.toString()
    val worker = Thread { LoaderFixture.overflowStack(where == "native") }
    worker.start()
    worker.join()
  }

  @Test fun nativeEntryRebuildsStackArguments() {
    assertEquals(-41, LoaderFixture.stackArgs(1, 2, 3, 4, 5, 6, -7, 8))
  }

  @Test fun tailCallFromNativeToClassLoader() {
    val app = LoaderFixture::class.java
    val loader = app.classLoader!!
    assertEquals(app, LoaderFixture.load(loader, app.name))
    assertThrows(ClassNotFoundException::class.java) { LoaderFixture.load(loader, "missing.NoSuchClass") }
    val custom = object : ClassLoader(loader) {
      override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name == "my/alias") app else super.loadClass(name, resolve)
    }
    assertEquals(app, LoaderFixture.load(custom, "my/alias"))
    assertEquals(app, LoaderFixture.loadA(custom, "my/alias"))
    val contextLoader = InstrumentationRegistry.getInstrumentation().targetContext.classLoader
    assertEquals(String::class.java, LoaderFixture.loadA(contextLoader, "java/lang/String"))
    assertEquals(app, LoaderFixture.loadA(loader, app.name.replace('.', '/')))
    assertEquals(String::class.java, LoaderFixture.load(loader, "java/lang/String"))
    assertEquals(ByteArray::class.java, LoaderFixture.load(loader, "[B"))
    assertEquals(Array<String>::class.java, LoaderFixture.load(loader, "[Ljava/lang/String;"))
  }

  // Chromium's JNI (the embedded Cronet too) looks its classes up by JNI name in a ClassLoader of its own whose parent is
  // the app's, and the JDK's refuses such a name with NoClassDefFoundError, which ended the process (issue 1067). ART
  // takes it at every step: an own loader's overrides and its findClass see the name as it was asked for.
  @Test fun ownLoadersFindClassesByJniName() {
    val app = LoaderFixture::class.java
    val parent = app.classLoader!!
    val context = InstrumentationRegistry.getInstrumentation().targetContext.classLoader
    val missing = "missing/NoSuchClass"
    for ((how, load) in loads()) {
      for (root in listOf(parent, context)) {
        val asked = mutableListOf<String>()
        val loaders = listOf(
          Finds(root, asked),
          object : Finds(root, asked) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> = super.loadClass(name, resolve)
          },
          object : Finds(root, asked) {
            override fun loadClass(name: String): Class<*> = super.loadClass(name)
          },
          Finds(Finds(root, mutableListOf()), asked),
        )
        for ((i, loader) in loaders.withIndex()) {
          val at = "$how, loader $i of $root"
          assertEquals(at, app, load(loader, app.name.replace('.', '/')))
          assertEquals(at, String::class.java, load(loader, "java/lang/String"))
          assertEquals(at, android.app.Activity::class.java, load(loader, "android/app/Activity"))
          assertEquals(at, IntArray::class.java, load(loader, "[I"))
          assertEquals(at, Array<String>::class.java, load(loader, "[Ljava/lang/String;"))
          assertEquals("$at: found by its parent", emptyList<String>(), asked)
          assertThrows(at, ClassNotFoundException::class.java) { load(loader, missing) }
          assertEquals(at, listOf(missing), asked)
          asked.clear()
          assertEquals(at, app, load(loader, app.name))
        }
      }
      // What only its findClass finds (JNIUtils.JniClassLoader's delegate).
      val delegating = object : ClassLoader(ClassLoader.getSystemClassLoader()) {
        override fun findClass(name: String): Class<*> = context.loadClass(name)
      }
      assertEquals(how, app, load(delegating, app.name.replace('.', '/')))
      assertEquals(how, app, load(context, app.name.replace('.', '/')))
      assertThrows(how, ClassNotFoundException::class.java) { load(context, missing) }
    }
  }

  /** Every way to `loadClass` there is a hook for: from Java, by reflection and through the JNI functions (issue 1097). */
  private fun loads(): Map<String, (ClassLoader, String) -> Class<*>> = buildMap {
    put("CallObjectMethod", LoaderFixture::load)
    put("CallObjectMethodA", LoaderFixture::loadA)
    put("Java") { l, n -> l.loadClass(n) }
    put("ClassLoader's Method") { l, n -> reflected(ClassLoader::class.java.getMethod("loadClass", String::class.java), l, n) }
    put("the loader's Method") { l, n -> reflected(l.javaClass.getMethod("loadClass", String::class.java), l, n) }
    put("the protected Method") { l, n -> reflected(protectedLoad().apply { isAccessible = true }, l, n, false) }
    for (virtual in listOf(true, false)) for (resolve in listOf(true, false)) for (form in 0..(if (virtual) 5 else 2)) {
      put("loadBy virtual $virtual, resolve $resolve, form $form") { l, n -> LoaderFixture.loadBy(l, n, virtual, resolve, form) }
    }
  }

  private fun protectedLoad() =
    ClassLoader::class.java.getDeclaredMethod("loadClass", String::class.java, Boolean::class.javaPrimitiveType)

  private fun reflected(m: Method, loader: ClassLoader, vararg args: Any?): Class<*> =
    try {
      m.invoke(loader, *args) as Class<*>
    } catch (e: InvocationTargetException) {
      throw e.targetException
    }

  // What tells the JNI calls apart: a call that is not virtual runs ClassLoader's own method, not the loader's override.
  @Test fun nonvirtualLoadClassSkipsTheLoadersOverride() {
    val app = LoaderFixture::class.java
    val custom = object : ClassLoader(app.classLoader) {
      override fun loadClass(name: String): Class<*> = if (name == "my/public") app else super.loadClass(name)
      override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name == "my/protected") app else super.loadClass(name, resolve)
    }
    for (form in 0..2) {
      assertEquals(app, LoaderFixture.loadBy(custom, "my/public", virtual = true, resolve = false, form))
      assertEquals(app, LoaderFixture.loadBy(custom, "my/protected", virtual = true, resolve = true, form))
      // ClassLoader.loadClass(String) calls loadClass(String, boolean), which is virtual again.
      assertEquals(app, LoaderFixture.loadBy(custom, "my/protected", virtual = false, resolve = false, form))
      for ((name, resolve) in listOf("my/public" to false, "my/public" to true, "my/protected" to true)) {
        assertThrows("$name, $form", ClassNotFoundException::class.java) {
          LoaderFixture.loadBy(custom, name, virtual = false, resolve = resolve, form)
        }
      }
    }
  }

  // ClassLoader.loadClass(String, boolean) does not read its second argument; a loader's override of it may.
  @Test fun loadClassKeepsResolveForAnOverride() {
    val app = LoaderFixture::class.java
    val asked = mutableListOf<Boolean>()
    val custom = object : ClassLoader(app.classLoader), Resolves {
      override fun loadClass(name: String, resolve: Boolean): Class<*> {
        asked += resolve
        return super<ClassLoader>.loadClass(name, resolve)
      }
    }
    val name = app.name.replace('.', '/')
    for (resolve in listOf(true, false)) {
      assertEquals(app, custom.loadClass(name, resolve))
      assertEquals(app, resolving(custom, name, resolve))
      assertEquals(app, reflected(protectedLoad().apply { isAccessible = true }, custom, name, resolve))
      assertEquals(List(3) { resolve }, asked)
      asked.clear()
      // The native calls of the protected method pass true; loadClass(name) comes to it with false.
      for (form in 0..5) assertEquals(app, LoaderFixture.loadBy(custom, name, virtual = true, resolve = resolve, form))
      assertEquals(List(6) { resolve }, asked)
      asked.clear()
    }
  }

  private interface Loads {
    fun loadClass(name: String): Class<*>
  }

  private interface Resolves {
    fun loadClass(name: String, resolve: Boolean): Class<*>
  }

  // The calls as DEX's invoke-interface.
  private fun loading(source: Loads, name: String) = source.loadClass(name)

  private fun resolving(source: Resolves, name: String, resolve: Boolean) = source.loadClass(name, resolve)

  // An interface of the app's may have ClassLoader's method, and a loader that inherits it is one of its implementations.
  @Test fun loadClassThroughAnInterfaceTakesJniNames() {
    val app = LoaderFixture::class.java
    val asked = mutableListOf<String>()
    val inherits = object : Finds(app.classLoader!!, asked), Loads {}
    val overrides = object : Finds(app.classLoader!!, asked), Loads {
      override fun loadClass(name: String): Class<*> = if (name == "my/alias") app else super<Finds>.loadClass(name)
    }
    for (loader in listOf<Loads>(inherits, overrides)) {
      for (name in listOf(app.name, app.name.replace('.', '/'))) assertEquals(app, loading(loader, name))
      assertEquals(IntArray::class.java, loading(loader, "[I"))
      assertThrows(ClassNotFoundException::class.java) { loading(loader, "missing/NoSuchClass") }
      assertEquals(listOf("missing/NoSuchClass"), asked)
      asked.clear()
    }
    assertEquals(app, loading(overrides, "my/alias"))
    // What is no class loader gets its own call, with the arguments as they were.
    val names = mutableListOf<String>()
    val other = object : Loads, Resolves {
      override fun loadClass(name: String): Class<*> = app.also { names += name }
      override fun loadClass(name: String, resolve: Boolean): Class<*> = app.also { names += "$name $resolve" }
    }
    assertEquals(app, loading(other, "a/b"))
    assertEquals(app, resolving(other, "a/b", true))
    assertEquals(app, resolving(other, "[I", false))
    assertEquals(listOf("a/b", "a/b true", "[I false"), names)
  }

  // A reflective call keeps what Method.invoke checks and how it reports, whatever the name.
  @Test fun reflectiveLoadClassKeepsMethodInvokesRules() {
    val loader = LoaderFixture::class.java.classLoader!!
    val load = ClassLoader::class.java.getMethod("loadClass", String::class.java)
    for (name in listOf("missing/NoSuchClass", "missing.NoSuchClass")) {
      val e = assertThrows(name, InvocationTargetException::class.java) { load.invoke(loader, name) }
      assertTrue("$name: ${e.targetException}", e.targetException is ClassNotFoundException)
      assertThrows(name, IllegalAccessException::class.java) { protectedLoad().invoke(loader, name, false) }
      assertThrows(name, IllegalArgumentException::class.java) { load.invoke(loader, name, false) }
      assertThrows(name, IllegalArgumentException::class.java) { load.invoke("not a loader", name) }
      assertThrows(name, NullPointerException::class.java) { load.invoke(null, name) }
    }
    assertThrows(IllegalArgumentException::class.java) { load.invoke(loader, 1) }
    assertThrows(IllegalArgumentException::class.java) { load.invoke(loader) }
    val args = arrayOf<Any?>("java/lang/String")
    assertEquals(String::class.java, load.invoke(loader, *args))
    assertEquals("java/lang/String", args[0])
  }

  /** Finds nothing its parent does not, and says what it was asked for. */
  private open class Finds(parent: ClassLoader, private val asked: MutableList<String>) : ClassLoader(parent) {
    override fun findClass(name: String): Class<*> {
      asked += name
      throw ClassNotFoundException(name)
    }
  }

  @Test fun relocatedStringsOnNativeThread() = assertEquals("ok", LoaderFixture.check("table"))

  @Test fun stackGuardIsStableOnEveryThread() = assertEquals("ok", LoaderFixture.check("stackGuard"))

  @Test fun threadLocalsArePerThreadAndKeepRegisters() = assertEquals("ok", LoaderFixture.check("tls"))

  @Test fun mutexesWorkAtFourModEight() = assertEquals("ok", LoaderFixture.check("mutex"))

  @Test fun conditionVariablesWorkAtFourModEight() = assertEquals("ok", LoaderFixture.check("cond"))

  @Test fun threadAttributesReachTheThread() = assertEquals("ok", LoaderFixture.check("threadAttr"))

  @Test fun barriersCanBeReusedAndDestroyedAtOnce() = assertEquals("ok", LoaderFixture.check("barrier"))

  // Unnamed semaphores at 4 mod 8 (issue 848: macOS's sem_init fails, so sem_wait returned at once): a wait that
  // blocks until another thread posts, counts, trywait, timed waits on both clocks, and a semaphore as a mutex.
  @Test fun semaphoresBlockUntilPostedAtFourModEight() = assertEquals("ok", LoaderFixture.check("sem"))

  @Test fun setjmpStaysInsideItsBuffer() = assertEquals("ok", LoaderFixture.check("setjmp"))

  // The library imports zlib from libz.so: on Linux the JVM keeps its zlib private, so the loader must find the host's (issue 148).
  @Test fun zlibRoundTripsThroughTheHostsLibz() = assertEquals("ok", LoaderFixture.check("zlib"))

  // timerfd: counts added up for a late reader, EAGAIN, disarm, EINVAL, 200 create/close cycles (issue 477).
  // The fixture reads twice in a row and wants nothing the second time; a 10 ms expiry that falls between the two reads
  // gives it one more count, on Linux too (macOS wakes sleeps and timers together, so about one run in 50).
  @Test fun timerfdCountsLikeLinux() {
    val between = "a second read at once gave 8 "
    val result = (1..3).firstNotNullOfOrNull { LoaderFixture.check("timerfd").takeUnless { it.startsWith(between) } }
    assertEquals("ok", result)
  }

  // setpriority on a thread of the process succeeds, as on a device (Flutter's engine logs a failure otherwise).
  @Test fun setpriorityOnOwnThreadsSucceeds() = assertEquals("ok", LoaderFixture.check("priority"))

  // What Dart's event handler and Rust's mio need first (every Flutter app aborted at pipe2): pipe2's flags, eventfd's
  // counter, epoll level-triggered, edge-triggered and one-shot, and the API-26 system property calls.
  @Test fun pipe2TakesLinuxFlags() = assertEquals("ok", LoaderFixture.check("pipe2"))

  @Test fun eventfdCountsLikeLinux() = assertEquals("ok", LoaderFixture.check("eventfd"))

  @Test fun epollLevelEdgeAndOneShot() = assertEquals("ok", LoaderFixture.check("epoll"))

  // close(-1) and close(AT_FDCWD), which Flutter's file code does, are EBADF and write to no table.
  @Test fun closeOfANegativeDescriptorWritesNothing() = assertEquals("ok", LoaderFixture.check("closebadfd"))

  @Test fun systemPropertiesFindAndReadBack() = assertEquals("ok", LoaderFixture.check("properties"))

  // __openat_2, lseek64, malloc_usable_size: bionic names macOS lacks, which Dart's file code calls next.
  @Test fun bionicOnlyLibcNamesWork() = assertEquals("ok", LoaderFixture.check("libcNames"))

  // ioctl(FIOCLEX/FIONCLEX) with a stale pointer in the unused third argument (libuv's uv__cloexec): the shim read
  // through it and crashed (issue 829). FIONBIO, FIONREAD and an unhandled request's ENOTTY beside them.
  @Test fun ioctlCloexecIgnoresItsThirdArgument() = assertEquals("ok", LoaderFixture.check("ioctl"))

  // Bionic-only imports that were missing (issue 829): __fgets_chk, __fread_chk, __pread_chk, __pwrite_chk,
  // __readlink_chk, __strncpy_chk2, __get_h_errno, ATrace_beginSection/endSection.
  @Test fun bionicFortifyHErrnoAndATraceWork() = assertEquals(
    "ok",
    LoaderFixture.bionicExtras(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.path),
  )

  // Bionic's structs, constants and variadic functions against the host's (libcfixture.c), each struct with guard bytes
  // after it: macOS's statfs, utsname, termios and mbstate_t are larger and overran the caller's, and its msync,
  // unlinkat, signal and rlimit numbers differ.
  private fun libc(name: String) =
    LoaderFixture.checkLibc(name, InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.path)

  @Test fun unameIsLinux() = assertEquals("ok", libc("uname"))

  @Test fun statfsAndStatvfsStayInsideTheirStructs() = assertEquals("ok", libc("statfs"))

  @Test fun timevalsAndRusageAreLinuxs() = assertEquals("ok", libc("times"))

  @Test fun aSocketCallsFailureReachesErrnoReadThroughAnEarlierPointer() = assertEquals("ok", libc("socketErrno"))

  @Test fun tcgetattrStaysInsideTermios() = assertEquals("ok", libc("termios"))

  @Test fun sigaltstackReportsWhatWasSet() = assertEquals("ok", libc("sigaltstack"))

  @Test fun resourceLimitsHaveLinuxNumbers() = assertEquals("ok", libc("rlimits"))

  @Test fun multibyteConversionsStayInsideMbstate() = assertEquals("ok", libc("multibyte"))

  @Test fun fileFlagsAreLinuxs() = assertEquals("ok", libc("files"))

  @Test fun signalNumbersAreLinuxs() = assertEquals("ok", libc("signals"))

  @Test fun variadicFunctionsReadTheirArguments() = assertEquals("ok", libc("variadics"))

  // On Linux printf's wide conversions are glibc's, by the process's locale ("C" in the image).
  @Test fun wideTextIsUtf8InFormats() {
    assumeTrue(mac)
    assertEquals("ok", libc("wideText"))
  }

  // dlopen of a library that does not exist is NULL with a dlerror, so an app's probe falls back as on a device.
  @Test fun dlopenFailsForALibraryThatIsNotThere() = assertEquals("ok", libc("dlopen"))

  // System libraries apksim has nothing of (Vulkan, AAudio, OpenSL ES, NNAPI) are not there for a probe either.
  @Test fun dlopenOfASystemLibraryWithNoImplementationFails() {
    assumeTrue(mac)
    assertEquals("none", libc("unimplemented"))
  }

  // Imports nothing implements fail as the function does: NULL, 0, an error number (issue 897: glGetStringi's -1 crashed
  // the app in strlen).
  @Test fun missingImportsFailAsTheFunctionDoes() {
    val texture = SurfaceTexture(0)
    val surface = Surface(texture)
    assertEquals("ok", MissingFixture.check(surface))
    surface.release()
    texture.release()
  }

  // Names macOS, glibc or the JVM exports with another behaviour are missing imports, not bound (scripts/native-census.tsv).
  @Test fun aHostsOtherFunctionOfTheSameNameIsNotBound() {
    assumeTrue(!fallthrough && System.getProperties().stringPropertyNames().any { it.startsWith("apksim.") })
    assertEquals("refused", MissingFixture.refused())
  }

  // `--jvm -Dapksim.nativeFallthrough=true` (native-loader-check.sh), which binds them again. It goes with the switch.
  private val fallthrough = System.getProperty("apksim.nativeFallthrough") == "true"

  @Test fun theFallthroughSwitchBindsTheHostsFunctions() {
    assumeTrue(fallthrough)
    assertEquals("setitimer was bound (errno 0)", MissingFixture.refused())
  }

  // What every app process of a device has: ANDROID_ROOT, /proc/self/exe as a link to app_process, which is there (the
  // Dart VM reads the link as it starts, Swift's Foundation takes the program's folder for its main bundle: issue 1135), /system/etc/fonts.xml and the fonts under /system/fonts (Skia's Android font manager). Not in
  // the Linux image, whose /proc/self/exe is the JVM's.
  @Test fun aDevicesEnvironmentAndSystemFilesAreThere() {
    assumeTrue(mac || System.getProperties().stringPropertyNames().none { it.startsWith("apksim.") })
    assertEquals("ok", libc("deviceFiles"))
  }

  // __pread64_chk (a debug Flutter engine's), __sendto_chk and the like, and ppoll.
  @Test fun fortifiedCallsAreThere() =
    assertEquals("ok", FortifyFixture.check(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.path))

  // What a Rust async runtime (tokio) sets up as it is built: epoll, its eventfd waker, the signal socket pair.
  @Test fun anAsyncRuntimesPollerAndWakersAreBuilt() = assertEquals("ok", libc("asyncRuntime"))

  // Rust's thread parking: the futex system call's FUTEX_WAIT_BITSET (a deadline on CLOCK_MONOTONIC) and its wake.
  @Test fun futexWaitsUntilADeadlineOrAWake() = assertEquals("ok", libc("futex"))

  // Swift's libdispatch: the futex system call's locks that name their owner (issue 1166), as Linux's kernel has them:
  // the word's bits and the errors, deadlines and a lock handed on, and many threads at a few locks (futexfixture.c).
  @Test fun piFutexesKeepTheirOwnerInTheWord() = assertEquals("ok", libc("piFutex"))

  @Test fun aPiFutexIsHandedToTheThreadThatWaits() = assertEquals("ok", libc("piFutexOwner"))

  @Test fun contendedPiFutexesLetOneThreadIn() = assertEquals("ok", libc("piFutexContended"))

  // Realm sets room aside for its file (issue 1179); as an import nothing implemented, it threw as the database opened.
  @Test fun roomIsSetAsideForAFile() = assertEquals("ok", libc("room"))

  // readdir64 was a missing import in a Flutter app's Realm, and readdir_r, scandir and alphasort the host's, whose
  // dirent is another: every way to read a folder gives Android's, and each name with 64 is the one without.
  @Test fun aFolderIsReadEveryWayAndByItsNamesWith64() = assertEquals("ok", libc("folders"))

  // The same numbers, structs and types as bionic's where the host's differ: error numbers, long double, rounding
  // modes, regex_t, passwd, pathconf, sendfile, getnameinfo, the __sF streams (hostfixture.c).
  @Test fun numbersAndLongDoublesAreAndroids() = assertEquals("ok", libc("numbers"))

  @Test fun textAndPathFunctionsAreAndroids() = assertEquals("ok", libc("text"))

  // Byte and wide character classes, order, dates and nl_langinfo: the "C" locale with UTF-8, whatever the host's is.
  @Test fun localeFunctionsAreAndroids() = assertEquals("ok", libc("locale"))

  // glob_t and the GLOB_ numbers, popen's "e", hdestroy, zlib's CRC table, groups.
  @Test fun globAndOtherHostFunctionsAreAndroids() = assertEquals("ok", libc("glob"))

  // ptrace(PTRACE_TRACEME) as anti-debugging code calls it: on Linux the launcher became the JVM's tracer, and the next
  // signal stopped the process for good. Not on a device, where zygote would become it.
  @Test fun aLibraryThatTracesItselfIsNotTraced() {
    assumeTrue(System.getProperties().stringPropertyNames().any { it.startsWith("apksim.") })
    assertEquals("ok", libc("traceme"))
  }

  // /proc/self/stat and status, read as crash reporters do (a Mac has no /proc): Java's opens are ProcFilesTest's.
  @Test fun aLibraryReadsItsOwnProcessInProc() = assertEquals("ok", libc("proc"))

  // /proc/self/limits, fd and task (issue 1095): the limits getrlimit gives, a descriptor's number as a path that can be
  // listed, read and opened again, and the threads by the numbers gettid gives.
  @Test fun aLibraryReadsItsLimitsOpenFilesAndThreadsInProc() = assertEquals("ok", libc("procLists"))

  // A thread that native code named from another, which macOS cannot do itself, and that Java's setName then names.
  @Test fun aThreadHasTheNameItWasGivenLast() {
    var said = ""
    kotlin.concurrent.thread { said = libc("javaNames") }.join()
    assertEquals("ok", said)
  }

  @Test fun filesAndSocketsTransferAsOnAndroid() = assertEquals("ok", libc("transfers"))

  // QUIC libraries import both; macOS has neither (issue 1058).
  @Test fun recvmmsgAndSendmmsgTakeSeveralDatagrams() = assertEquals("ok", libc("messages"))

  @Test fun extendedAttributesAreLinuxs() = assertEquals("ok", libc("attributes"))

  // FrameworkNativesTest has Java's. On Linux the kernel's own calls answer native code, and tell of the mark.
  @Test fun apksimsMarkOnAPushedFileIsNotTheApps() {
    assumeTrue(mac)
    val file = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "pushed").apply { createNewFile() }
    val host = java.nio.file.Files.getFileAttributeView(file.toPath(), java.nio.file.attribute.UserDefinedFileAttributeView::class.java)
    host.write("apksim.pushed", java.nio.ByteBuffer.wrap(byteArrayOf(1)))
    assertEquals("ok", libc("pushed"))
    assertEquals(listOf("apksim.pushed"), host.list())
    file.delete()
  }

  // What cpuinfo (ONNX Runtime, XNNPACK, PyTorch) reads as its library loads, and gives up without: the processors'
  // lists in /sys and /proc/cpuinfo, through open, stdio, opendir and system calls (processorfixture.c; issue 1045).
  @Test fun theProcessorsFilesAreThere() = assertEquals("ok", libc("processors"))

  // Those and the others of /proc and /sys that a device has for any app, so that the next one missing shows here.
  @Test fun theKernelsFilesAreThere() = assertEquals("ok", libc("kernelFiles"))

  // The same files for Java code, saying the number of processors the runtime does. Linux's own files may list more
  // than a container or a cpuset gives the process, and so do a Mac's with -XX:ActiveProcessorCount.
  @Test fun javaReadsTheSameProcessors() {
    val n = Runtime.getRuntime().availableProcessors()
    val dir = File("/sys/devices/system/cpu")
    val folders = dir.listFiles { f -> f.name.matches(Regex("cpu[0-9]+")) }.orEmpty().size
    val blocks = File("/proc/cpuinfo").readLines().count { it.startsWith("processor\t") }
    assertTrue("$folders folders, $blocks blocks, $n processors", folders >= n && blocks >= n)
    assertEquals("/sys/devices/system/cpu/online", File(dir, "online").canonicalPath)
    if (!mac) return
    assertEquals(n, blocks)
    fun list(count: Int) = if (count > 1) "0-${count - 1}" else "0"
    val expected = mapOf("possible" to list(folders), "present" to list(folders), "online" to list(n))
    for ((name, list) in expected) assertEquals(name, list, File(dir, name).readText().trim())
  }

  // An app may read them and no more. On a Mac they are files of the instance's own, where all of this once worked but writing.
  @Test fun theProcessorsFilesCannotBeChanged() {
    val dir = File("/sys/devices/system/cpu")
    val online = File(dir, "online")
    val text = online.readText()
    val mine = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "online").also { it.delete() }
    assertFalse(online.delete() || online.renameTo(mine) || File(dir, "apksim-probe").mkdir() || File(dir, "cpu0/topology").delete())
    assertThrows(IOException::class.java) { File(dir, "apksim-probe").createNewFile() }
    if (mac) {  // the Linux image's user may be root
      assertThrows(IOException::class.java) { online.writeText("0") }
      assertFalse(online.setWritable(true) || online.canWrite() || dir.canWrite())
    }
    assertEquals(text, online.readText())
    java.nio.file.Files.copy(online.toPath(), mine.toPath())
    assertEquals(text, mine.readText())
    mine.delete()
  }

  // process_vm_readv and rt_sigprocmask as libunwind and Abseil use them, to ask whether an address can be read.
  @Test fun aLibraryCanAskWhetherAnAddressIsReadable() = assertEquals("ok", libc("ownMemory"))

  // nftw's struct stat (macOS) and FTW_ numbers (glibc).
  @Test fun nftwAndFtwWalkAsAndroids() = assertEquals("ok", libc("walk"))

  // android/sharedmem.h (issue 1173): made, mapped twice, protected and closed in native code.
  @Test fun sharedMemoryIsAndroids() = assertEquals("ok", libc("sharedMemory"))

  // The same region in Java and in native code, whichever takes its protection away.
  @Test fun sharedMemoryGoesBetweenJavaAndNativeCode() {
    val (read, write) = OsConstants.PROT_READ to OsConstants.PROT_WRITE
    SharedMemory.create("java", 5000).use { memory ->
      val before = memory.mapReadWrite()
      before.put(0, 7)
      val fd = LoaderFixture.sharedFromJava(memory)
      assertTrue("dupFromJava is $fd", fd >= 0 && fd != LoaderFixture.sharedFromJava(memory).also { FdFixture.close(it) })
      assertEquals(5000, LoaderFixture.sharedSize(fd))
      assertEquals("the byte Java wrote", 7, LoaderFixture.sharedByte(fd, 8))
      assertEquals("the byte native code wrote", 8.toByte(), before[0])
      assertTrue(memory.setProtect(read))
      assertEquals("a native map to write", -OsConstants.EPERM, LoaderFixture.sharedByte(fd, 9))
      before.put(0, 10)
      assertEquals(10, LoaderFixture.sharedByte(fd, 0))
      assertEquals(OsConstants.EINVAL, LoaderFixture.sharedProtect(fd, read or write))
      FdFixture.close(fd)
      SharedMemory.unmap(before)
    }
    val memory = SharedMemory.create("native", 1)
    val fd = LoaderFixture.sharedFromJava(memory)
    assertEquals(0, LoaderFixture.sharedProtect(fd, read))
    val refused = assertThrows(ErrnoException::class.java) { memory.mapReadWrite() }
    assertEquals(OsConstants.EPERM, refused.errno)
    assertFalse("protection given back", memory.setProtect(read or write))
    assertEquals(0.toByte(), memory.mapReadOnly()[0])
    memory.close()
    assertEquals("a duplicate outlives the memory", 1, LoaderFixture.sharedSize(fd))
    FdFixture.close(fd)
    assertEquals("a closed SharedMemory", -1, LoaderFixture.sharedFromJava(memory))
    assertEquals("null", -1, LoaderFixture.sharedFromJava(null))
    ParcelFileDescriptor.createPipe().forEach {
      assertEquals("another class with a getFd", -1, LoaderFixture.sharedFromJava(it))
      it.close()
    }
  }

  // A region native code made has no name on the disk, only descriptors (issues 1171 and 1173).
  @Test fun aNativeRegionIsASharedMemory() {
    val fd = LoaderFixture.sharedCreate(5000)
    assertEquals(0, LoaderFixture.sharedByte(fd, 7))
    SharedMemory.fromFileDescriptor(ParcelFileDescriptor.adoptFd(fd)).use { memory ->
      assertEquals(5000, memory.size)
      val map = memory.mapReadWrite()
      assertEquals(7.toByte(), map[0])
      SharedMemory.unmap(map)
      assertTrue(memory.setProtect(OsConstants.PROT_READ))
      assertEquals(OsConstants.EPERM, assertThrows(ErrnoException::class.java) { memory.mapReadWrite() }.errno)
      val copy = LoaderFixture.sharedFromJava(memory)
      assertEquals("a native map to write", -OsConstants.EPERM, LoaderFixture.sharedByte(copy, 9))
      FdFixture.close(copy)
    }
  }

  // Signal masks, and signals a thread blocks, sends to itself and takes (issue 1174): the shim's own, not the host's.
  // Before, a blocked signal ended the process.
  @Test fun signalMasksAreKeptByThread() = assertEquals("ok", libc("signalMasks"))

  @Test fun aBlockedSignalWaitsUntilItIsTaken() = assertEquals("ok", libc("signalQueue"))

  @Test fun signalfdReadsBlockedSignals() = assertEquals("ok", libc("signalfd"))

  // On a device the process's other threads block none of these, and one of them would take the signal.
  @Test fun aSignalToTheProcessWaitsForItsSender() {
    assumeTrue(System.getProperties().stringPropertyNames().any { it.startsWith("apksim.") })
    assertEquals("ok", libc("processSignals"))
  }

  // A thread whose library has blocked everything still runs Java: the JVM's own signals (a null pointer is a SIGSEGV
  // it catches, a thread is asked for its stack) are not what the library blocked.
  @Test fun javaRunsOnAThreadThatBlocksEverySignal() {
    assertEquals("ok", libc("blockAll"))
    try {
      val nothing: java.util.concurrent.atomic.AtomicReference<Collection<String>?> = java.util.concurrent.atomic.AtomicReference(null)
      repeat(20_000) {
        try {
          java.util.ArrayList(nothing.get())
          throw AssertionError("a list of null")
        } catch (e: NullPointerException) {
          // expected
        }
      }
      Runtime.getRuntime().gc()
      val me = Thread.currentThread()
      var stack: Array<StackTraceElement>? = null
      Thread { stack = me.stackTrace }.apply { start(); join() }
      assertTrue("no stack of this thread", stack!!.any { it.methodName == "javaRunsOnAThreadThatBlocksEverySignal" })
    } finally {
      assertEquals("ok", libc("unblockAll"))
    }
  }

  // Overloaded natives bound by their long JNI names, one naming a nested class (LoaderFixture$Callback, spelled
  // _00024 in the symbol): the binder compared against an unescaped '$' and left it unbound (issue 813).
  @Test fun overloadedNativesWithANestedClassInTheSignatureAreBound() {
    assertEquals("null callback", LoaderFixture.overloaded(null as LoaderFixture.Callback?))
    assertEquals("callback", LoaderFixture.overloaded(object : LoaderFixture.Callback {}))
    assertEquals("int 7", LoaderFixture.overloaded(7))
  }

  // JNI IsAssignableFrom(clazz1, clazz2) is "can clazz1 be cast to clazz2": (String, Object) true, (Object, String)
  // false, as on a device (issue 812 read the arguments the other way round).
  @Test fun isAssignableFromFollowsTheJniSpec() = assertEquals("ok", LoaderFixture.check("assignable"))

  // The APK's assets through AAssetManager_*/AAsset_*/AAssetDir_* (Flutter's engine reads flutter_assets so), on the
  // test's thread and on a native thread: lengths, buffer, read, seek, a folder's files, a stored asset's descriptor.
  @Test fun assetsReadThroughLibandroid() =
    assertEquals("ok", LoaderFixture.assets(InstrumentationRegistry.getInstrumentation().targetContext.assets))

  // The NDK's ALooper on a native thread, run with pollOnce: a periodic timerfd, idents, a wake (issue 477).
  @Test fun aNativeThreadsLooperRunsATimerfdAndPipes() = assertEquals("ok", LoaderFixture.check("looperThread"))

  // A pipe added to the main thread's ALooper (forThread, no prepare: its Java Looper's) has its callback run on the
  // main thread while that Looper loops, once per write. The test body waits off the main looper's queue on a device
  // (the instrumentation thread) and here runs the main queue while it sleeps.
  @Test fun theMainThreadsLooperRunsFdCallbacksThere() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    var added = ""
    instrumentation.runOnMainSync { added = LoaderFixture.check("looperJavaAdd") }
    assertEquals("ok", added)
    try {
      assertEquals("ok", LoaderFixture.check("looperJavaWrite"))
      awaitHits("1")
      assertEquals("ok", LoaderFixture.check("looperJavaWrite"))
      awaitHits("2")
    } finally {
      var removed = ""
      instrumentation.runOnMainSync { removed = LoaderFixture.check("looperJavaRemove") }
      assertEquals("ok", removed)
    }
  }

  // The same on a HandlerThread's looper.
  @Test fun aHandlerThreadsLooperRunsFdCallbacksThere() {
    val thread = android.os.HandlerThread("looper-fixture").apply { start() }
    val handler = android.os.Handler(thread.looper)
    fun onThread(name: String): String {
      val latch = java.util.concurrent.CountDownLatch(1)
      var r = ""
      handler.post { r = LoaderFixture.check(name); latch.countDown() }
      assertTrue("$name never ran on the HandlerThread", latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
      return r
    }
    try {
      assertEquals("ok", onThread("looperJavaAdd"))
      assertEquals("ok", LoaderFixture.check("looperJavaWrite"))
      awaitHits("1")
      assertEquals("ok", onThread("looperJavaRemove"))
    } finally {
      thread.quitSafely()
    }
  }

  private fun awaitHits(want: String) {
    val end = System.nanoTime() + 5_000_000_000L
    var hits = LoaderFixture.check("looperJavaHits")
    while (hits != want && System.nanoTime() < end) {
      Thread.sleep(10)
      hits = LoaderFixture.check("looperJavaHits")
    }
    assertEquals(want, hits)
  }

  // A library linked for 4 KB pages (an NDK before r27) whose code shares a page with RELRO: on macOS (16 KB pages,
  // never writable and executable at once) the page is read+execute once relocated, with or without
  // --move-shared-data. Relocated pointers in RELRO,
  // .data and .bss on pages of their own, an exported variable and calls through the PLT on the shared page all work.
  @Test fun codeSharingAPageWithRelroLoadsAndRuns() {
    PageFixtures.load4k()
    assertEquals("ok", PageFixtures.check4k())
    assertEquals("ok", PageFixtures.check4k())
  }

  // On the Mac the rest need writable data moved off a page it shares with code, which only --move-shared-data does
  // (apksim's property for it is visible here, as the test runs in apksim's process; `-e moveSharedData true` says the
  // same); by default such a library is refused (below). Elsewhere (Linux, a device) nothing moves and they always run.
  private val mac = System.getProperty("os.name").orEmpty().startsWith("Mac")
  private val moving = System.getProperty("apksim.moveSharedData") == "true" ||
    InstrumentationRegistry.getArguments().getString("moveSharedData") == "true"

  private fun assumeLoadable() = assumeTrue(!mac || moving)

  // By default, on the Mac: a library whose writable data shares a page with code (-z norelro) is an
  // UnsatisfiedLinkError naming its APK entry, the rebuild and the switch, raised before it is registered, so the
  // app can catch it and every retry fails the same way.
  @Test fun writableDataSharingAPageWithCodeIsRefusedByDefault() {
    assumeTrue(mac && !moving)
    repeat(3) {
      val e = assertThrows(UnsatisfiedLinkError::class.java) { PageFixtures.loadNoRelro() }
      val message = e.message.orEmpty()
      assertTrue(message, message.contains("lib/arm64-v8a/libpagefixturenorelro.so is 4 KB aligned"))
      assertTrue(message, message.contains("max-page-size=16384"))
      assertTrue(message, message.contains("--move-shared-data"))
    }
  }

  // The same library with --move-shared-data: writable data (the table, .data, the GOT, .dynamic) moved to pages of
  // its own, the code (adrp, adr, a load literal) and relocations repointed at it.
  @Test fun writableDataSharingAPageWithCodeLoadsAndRuns() {
    assumeLoadable()
    PageFixtures.loadNoRelro()
    assertEquals("ok", PageFixtures.checkNoRelro())
    assertEquals("ok", PageFixtures.checkNoRelro())
  }

  // Moved data a C++ exception's unwinding needs (the personality slot .eh_frame reaches indirectly, and the typed
  // catches' type table): thrown three frames deep and caught by the right clause in the same library.
  @Test fun aCppExceptionIsCaughtWithItsPersonalitySlotMoved() {
    assumeLoadable()
    PageFixtures.loadCxx()
    assertEquals("ok", PageFixtures.checkCxx())
    assertEquals("ok", PageFixtures.checkCxx())
  }

  // With --move-shared-data on the Mac, moving libpagefixturefar.so's data puts it out of an adr's reach: every try
  // is an UnsatisfiedLinkError naming the APK entry that the app can catch (the failed load gives its address space
  // back). Elsewhere it loads and runs.
  @Test fun dataMovedOutOfReachIsALinkErrorEveryTime() {
    assumeLoadable()
    if (!mac) {
      PageFixtures.loadFar()
      assertEquals("ok", PageFixtures.checkFar())
      return
    }
    repeat(5) {
      val e = assertThrows(UnsatisfiedLinkError::class.java) { PageFixtures.loadFar() }
      val message = e.message.orEmpty()
      assertTrue(message, message.contains("lib/arm64-v8a/libpagefixturefar.so is 4 KB aligned"))
      assertTrue(message, message.contains("out of reach"))
    }
  }

  // --skip-library: the app's System.loadLibrary throws as for a library the APK lacks (run with
  // `--skip-library pagefixtureskipped -e skipLibrary true`; on a device the library does not exist at all).
  @Test fun aSkippedLibraryIsALinkErrorNamingItsEntry() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("skipLibrary") == "true")
    val e = assertThrows(UnsatisfiedLinkError::class.java) { System.loadLibrary("pagefixtureskipped") }
    assertTrue(e.message, e.message.orEmpty().contains("lib/arm64-v8a/libpagefixtureskipped.so is skipped") ||
      e.message.orEmpty().contains("lib/x86_64/libpagefixtureskipped.so is skipped"))
  }

  // librawfixture.so: what Go's runtime does without the C library (WireGuard, gomobile). Before, its first write to the
  // thread block faulted (one read-only page stood for every thread's), and its own `svc` ended the process with SIGSYS.
  private fun raw(name: String) =
    assertEquals("ok", RawFixture.check(name, InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.path))

  // macOS has neither function: Go's syscall package imports both.
  @Test fun setresuidAndSetresgidTakeOnlyTheAppsOwnIds() = raw("ids")

  // A goroutine's stack has a few hundred bytes left when it makes a call, and its code counts on every register.
  @Test fun aSystemCallKeepsRegistersAndTheStack() = raw("registers")

  @Test fun everyThreadHasItsOwnThreadSlot() = raw("threadSlot")

  @Test fun rawFutexesWaitAndWake() = raw("futex")

  @Test fun rawFileCallsAnswerAsTheKernel() = raw("files")

  @Test fun rawCallsAnswerAsTheKernelNotTheCLibrary() = raw("kernel")

  // Go recovers from a nil dereference by its SIGSEGV handler (fmt prints <nil> for one that way): it must run for a
  // fault in the library's own code, and only for that, as the JVM's implicit null checks are faults too. The Linux
  // image installs no handler set through the C library, and Go sets its own with a system call there.
  @Test fun aFaultInTheLibraryReachesItsHandlerAndNoOther() {
    assumeTrue(mac || System.getProperties().stringPropertyNames().none { it.startsWith("apksim.") })
    raw("fault")
    val none: Array<String?> = arrayOfNulls(1)
    repeat(20_000) { assertThrows(NullPointerException::class.java) { none[0]!!.length } }
    raw("rawFault")
    raw("fault")
  }

  @Test fun rawEpollAndEventfd() = raw("events")

  // gomobile points 1 and 2 at a pipe whose reader logs: the app hung once the pipe was full.
  @Test fun loggingGoesOnWithStderrSentToAPipe() = raw("output")
}
