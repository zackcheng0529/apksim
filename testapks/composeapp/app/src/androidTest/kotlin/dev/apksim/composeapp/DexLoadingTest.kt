package dev.apksim.composeapp

import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dalvik.system.DelegateLastClassLoader
import dalvik.system.DexClassLoader
import dalvik.system.DexFile
import dalvik.system.InMemoryDexClassLoader
import dalvik.system.PathClassLoader
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.zip.ZipFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Code loaded at run time: the `:plugin` module's APK (an asset of this test APK, "plugin.apk") through each of
 * Android's loaders of DEX code, from an APK, from a bare .dex file and from memory. Plugin frameworks, feature
 * delivery, dexmaker and SDKs that download their code all end in one of these. The expectations were read on an
 * API 37 emulator, but for those added once it had gone, which are libcore's source read: the form of a resource's
 * URL, DelegateLastClassLoader's platform, parent and resource lookups, the app's own APK as a DexFile, files of one
 * path that need each other, a buffer's position, a broken file, and a plugin's own copy of a library; and all of what
 * follows: files put on the app's own path by reflection, native libraries of a loader's own, the system class loader,
 * checksums, containers (the DEX format's specification) and close().
 */
@RunWith(AndroidJUnit4::class)
class DexLoadingTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val host: ClassLoader = DexLoadingTest::class.java.classLoader!!
  private val dir = File(instrumentation.targetContext.codeCacheDir, "dexload")

  @Before
  fun emptyFolder() {
    clear()
    assertTrue(dir.mkdirs())
  }

  @After
  fun clear() {
    dir.listFiles()?.forEach { it.setWritable(true) }
    dir.deleteRecursively()
  }

  /** The plugin's APK as a file. Read-only, as Android 14 asks of code loaded at run time. */
  private fun pluginApk(name: String = "plugin.apk", readOnly: Boolean = true): File {
    val file = File(dir, name)
    if (file.exists()) return file  // asked for twice in a test, and not to be written again
    instrumentation.context.assets.open("plugin.apk").use { from -> file.outputStream().use { from.copyTo(it) } }
    if (readOnly) assertTrue(file.setReadOnly())
    return file
  }

  /** The plugin APK's DEX files, in the order a loader reads them. */
  private fun pluginDex(): List<ByteArray> = ZipFile(pluginApk("unzip.apk")).use { zip ->
    zip.entries().asSequence().filter { Regex("classes\\d*\\.dex").matches(it.name) }
      .sortedWith(compareBy({ it.name.length }, { it.name }))
      .map { entry -> zip.getInputStream(entry).use { it.readBytes() } }.toList()
  }

  /** A new Greeter of the loader's, called: the answer goes through every kind of class the plugin has. */
  private fun greet(loader: ClassLoader): String {
    val greeter = loader.loadClass(GREETER)
    assertSame("the loader that was asked defines the class", loader, greeter.classLoader)
    @Suppress("UNCHECKED_CAST")
    return (greeter.getDeclaredConstructor().newInstance() as Callable<String>).call()
  }

  private fun who(loader: ClassLoader): String = loader.loadClass(WHICH).getMethod("who").invoke(null) as String

  @Test
  fun dexClassLoaderLoadsAnApk() {
    val loader = DexClassLoader(pluginApk().path, null, null, host)
    assertEquals(GREETING, greet(loader))
    assertSame("asked twice, one class", loader.loadClass(GREETER), loader.loadClass(GREETER))
    assertSame(loader.loadClass(GREETER), Class.forName(GREETER, true, loader))
  }

  @Test
  fun pathClassLoaderLoadsAnApk() {
    assertEquals(GREETING, greet(PathClassLoader(pluginApk().path, host)))
  }

  @Test
  fun dexClassLoaderLoadsBareDexFiles() {
    // A path of several files: the plugin's classes are spread over the APK's DEX files.
    val files = pluginDex().mapIndexed { i, bytes ->
      File(dir, "plugin$i.dex").apply {
        writeBytes(bytes)
        assertTrue(setReadOnly())
      }
    }
    assertTrue("the plugin APK has several DEX files", files.size > 1)
    assertEquals(GREETING, greet(DexClassLoader(files.joinToString(File.pathSeparator) { it.path }, null, null, host)))
  }

  @Test(timeout = 30_000)
  fun filesOfOnePathNeedEachOther() {
    // Ping (the plugin module's) and Pong (a module it depends on) are in two DEX files and call each other.
    val files = pluginDex().mapIndexed { i, bytes ->
      File(dir, "part$i.dex").apply {
        writeBytes(bytes)
        assertTrue(setReadOnly())
      }
    }
    @Suppress("DEPRECATION")
    fun fileOf(name: String) = files.single { file -> DexFile(file).run { entries().toList().also { close() } }.contains(name) }
    assertFalse("Ping and Pong are in one DEX file: nothing is tested", fileOf(PING) == fileOf(PONG))
    val loader = DexClassLoader(files.joinToString(File.pathSeparator) { it.path }, null, null, host)
    assertEquals("pong>ping>pong>ping", loader.loadClass(PING).getMethod("ping", Int::class.java).invoke(null, 3))
    assertSame(loader, loader.loadClass(PONG).classLoader)
  }

  @Test
  fun inMemoryLoaderLoadsHeapBuffers() {
    val buffers = pluginDex().map { ByteBuffer.wrap(it) }.toTypedArray()
    assertEquals(GREETING, greet(InMemoryDexClassLoader(buffers, host)))
  }

  @Test
  fun inMemoryLoaderLoadsDirectBuffers() {
    val buffers = pluginDex().map { bytes -> ByteBuffer.allocateDirect(bytes.size).put(bytes).apply { flip() } }.toTypedArray()
    assertEquals(GREETING, greet(InMemoryDexClassLoader(buffers, host)))
  }

  @Test
  fun inMemoryLoaderReadsFromABuffersPosition() {
    // The DEX file is the bytes between the buffer's position and its limit, and the buffer is the caller's still.
    val dex = pluginDex()
    val heap = dex.map { bytes -> ByteBuffer.wrap(ByteArray(7) + bytes + ByteArray(9), 7, bytes.size) }.toTypedArray()
    assertEquals(GREETING, greet(InMemoryDexClassLoader(heap, host)))
    val direct = dex.map { bytes ->
      ByteBuffer.allocateDirect(bytes.size + 16).apply {
        position(5)
        put(bytes)
        limit(5 + bytes.size)
        position(5)
      }
    }.toTypedArray()
    assertEquals(GREETING, greet(InMemoryDexClassLoader(direct, host)))
    for ((buffers, start) in listOf(heap to 7, direct to 5)) {
      buffers.forEachIndexed { i, buffer ->
        assertEquals(start, buffer.position())
        assertEquals(start + dex[i].size, buffer.limit())
      }
    }
  }

  @Test
  fun aBrokenFileIsPassedOver() {
    // A download cut short: the loader is made all the same, and the path's other files still answer.
    val whole = pluginDex().last()
    val broken = File(dir, "broken.dex").apply {
      writeBytes(whole.copyOf(whole.size / 2))
      assertTrue(setReadOnly())
    }
    assertThrows(ClassNotFoundException::class.java) { DexClassLoader(broken.path, null, null, host).loadClass(GREETER) }
    val path = broken.path + File.pathSeparator + pluginApk().path
    assertEquals(GREETING, greet(DexClassLoader(path, null, null, host)))
    val half = ByteBuffer.wrap(whole.copyOf(whole.size / 2))
    assertThrows(ClassNotFoundException::class.java) { InMemoryDexClassLoader(half, host).loadClass(GREETER) }
  }

  @Test
  fun eachLoaderHasItsOwnClasses() {
    val apk = pluginApk().path
    val first = DexClassLoader(apk, null, null, host)
    val second = DexClassLoader(apk, null, null, host)
    assertNotSame(first.loadClass(GREETER), second.loadClass(GREETER))
    assertEquals(GREETING, greet(first))
    // The second loader's static count starts again: "inner1", not "inner2".
    assertEquals(GREETING, greet(second))
    val other = second.loadClass(GREETER).getDeclaredConstructor().newInstance()
    assertFalse(first.loadClass(GREETER).isInstance(other))
    assertEquals(2, second.loadClass(GREETER).getField("instances").getInt(null))
    assertEquals(1, first.loadClass(GREETER).getField("instances").getInt(null))
  }

  /**
   * Failed initialization is per class, and a class is per loader (JLS §12.4.2). `FailInit` lives only in the plugin
   * APK. The attempt counter is the host's `FailInitAttempts` (parent-first), so a second loader's initializer is the
   * next attempt rather than a count of its own. Exception classes and cause classes are compared; message text is not.
   */
  @Test
  fun aFailingInitializerIsTriedOncePerLoader() {
    assertThrows(ClassNotFoundException::class.java) { host.loadClass(FAIL_INIT) }
    failedInitOncePerLoader("DexClassLoader") { DexClassLoader(pluginApk().path, null, null, host) }
  }

  @Test
  fun otherDexLoadersKeepFailedInitApart() {
    failedInitOncePerLoader("PathClassLoader") { PathClassLoader(pluginApk().path, host) }
    val buffers = pluginDex().map { ByteBuffer.wrap(it) }.toTypedArray()
    failedInitOncePerLoader("InMemoryDexClassLoader") { InMemoryDexClassLoader(buffers, host) }
  }

  /** The sequence issue 1017 asks for, on two independent loaders of the same plugin DEX. */
  private fun failedInitOncePerLoader(kind: String, make: () -> ClassLoader) {
    dev.apksim.plugin.FailInitAttempts.reset()
    val loader1 = make()
    val cls1 = Class.forName(FAIL_INIT, false, loader1)
    assertSame("$kind: loader1 defines FailInit", loader1, cls1.classLoader)
    assertEquals("$kind: forName(false) does not run <clinit>", 0, attempts())

    val first1 = thrown { Class.forName(FAIL_INIT, true, loader1) }
    reportCause("$kind.loader1.init1", first1)
    assertEquals("$kind: first init in loader1", ExceptionInInitializerError::class.java, first1.javaClass)
    assertNotNull("$kind: first init cause", first1.cause)
    assertEquals("$kind: first init cause class", IllegalStateException::class.java, first1.cause!!.javaClass)
    assertEquals("$kind: <clinit> ran once", 1, attempts())

    val second1 = thrown { Class.forName(FAIL_INIT, true, loader1) }
    reportCause("$kind.loader1.init2", second1)
    assertEquals("$kind: second init in loader1", NoClassDefFoundError::class.java, second1.javaClass)
    assertRepeatInitCause("$kind: second init in loader1", second1)
    assertEquals("$kind: <clinit> did not run again", 1, attempts())

    val again1 = Class.forName(FAIL_INIT, false, loader1)
    assertSame("$kind: forName(false) after a failed init", cls1, again1)
    assertEquals("$kind: forName(false) after a failed init still does not run <clinit>", 1, attempts())

    val loader2 = make()
    assertNotSame("$kind: two loaders", loader1, loader2)
    val cls2 = Class.forName(FAIL_INIT, false, loader2)
    assertNotSame("$kind: each loader has its own FailInit", cls1, cls2)
    assertSame("$kind: loader2 defines FailInit", loader2, cls2.classLoader)
    assertEquals("$kind: forName(false) in loader2 does not run <clinit>", 1, attempts())

    val first2 = thrown { Class.forName(FAIL_INIT, true, loader2) }
    reportCause("$kind.loader2.init1", first2)
    assertEquals("$kind: first init in loader2", ExceptionInInitializerError::class.java, first2.javaClass)
    assertNotNull("$kind: loader2 first init cause", first2.cause)
    assertEquals("$kind: loader2 first init cause class", IllegalStateException::class.java, first2.cause!!.javaClass)
    assertEquals("$kind: loader2 runs its own <clinit>", 2, attempts())

    val second2 = thrown { Class.forName(FAIL_INIT, true, loader2) }
    reportCause("$kind.loader2.init2", second2)
    assertEquals("$kind: second init in loader2", NoClassDefFoundError::class.java, second2.javaClass)
    assertRepeatInitCause("$kind: second init in loader2", second2)
    assertEquals("$kind: loader2 <clinit> did not run again", 2, attempts())

    val again2 = Class.forName(FAIL_INIT, false, loader2)
    assertSame("$kind: loader2 forName(false) after a failed init", cls2, again2)
    assertEquals(2, attempts())
  }

  private fun attempts(): Int = dev.apksim.plugin.FailInitAttempts.get()

  private fun thrown(block: () -> Unit): Throwable {
    try {
      block()
    } catch (t: Throwable) {
      return t
    }
    throw AssertionError("expected a failure")
  }

  /**
   * A later use of a class whose initializer failed is a NoClassDefFoundError (JLS §12.4.2). HotSpot and ART both
   * supply an ExceptionInInitializerError as its cause. A passing run does not record whether that error still
   * has IllegalStateException as its cause: [reportCause] prints the chain so a device run can. Nested causes
   * are compared by class, never by message text.
   */
  private fun assertRepeatInitCause(where: String, thrown: Throwable) {
    val cause = thrown.cause
    assertNotNull("$where cause", cause)
    assertEquals("$where cause", ExceptionInInitializerError::class.java, cause!!.javaClass)
    val nested = cause.cause
    if (nested != null) {
      assertEquals("$where nested cause", IllegalStateException::class.java, nested.javaClass)
    }
  }

  /** Class names of [thrown] and its cause chain, for a later ART vs apksim comparison. Message text is left out. */
  private fun causeChain(thrown: Throwable): String {
    val parts = mutableListOf(thrown.javaClass.name)
    var cause = thrown.cause
    val seen = mutableSetOf<Throwable>()
    if (cause == null) parts.add("cause=null")
    while (cause != null && seen.add(cause) && parts.size < 8) {
      parts.add(cause.javaClass.name)
      cause = cause.cause
    }
    return parts.joinToString(" -> ")
  }

  /** Instrumentation status (device `am instrument -r`) and stdout (apksim `--instrument`). */
  private fun reportCause(key: String, thrown: Throwable) {
    val value = causeChain(thrown)
    println("failinit.$key=$value")
    instrumentation.sendStatus(0, Bundle().apply { putString("failinit.$key", value) })
  }

  @Test
  fun aParentIsAskedFirst() {
    // The test APK has dev.apksim.plugin.Which too.
    val loader = DexClassLoader(pluginApk().path, null, null, host)
    assertEquals("host", who(loader))
    assertSame(host, loader.loadClass(WHICH).classLoader)
  }

  @Test
  fun delegateLastAsksItsOwnFilesFirst() {
    val loader = DelegateLastClassLoader(pluginApk().path, host)
    assertEquals("plugin", who(loader))
    assertSame(loader, loader.loadClass(WHICH).classLoader)
    assertEquals(GREETING, greet(loader))
    // The platform's classes still come first, and the parent's are found after the loader's own.
    assertSame(String::class.java, loader.loadClass("java.lang.String"))
    assertSame(android.util.Base64::class.java, loader.loadClass("android.util.Base64"))
    assertSame(MainActivity::class.java, loader.loadClass(MainActivity::class.java.name))
    assertEquals("plugin resource", loader.getResourceAsStream(RESOURCE)!!.use { it.reader().readText() }.trim())
    // The plugin's own copy of a library (no device has ASM on its own): the plugin's, whatever this runtime runs on.
    assertEquals("plugin", loader.loadClass(LIBRARY).getMethod("who").invoke(null))
  }

  @Test
  fun withoutAParentOnlyThePlatformIsSeen() {
    val loader = DexClassLoader(pluginApk().path, null, null, null)
    assertEquals("plugin", who(loader))
    assertEquals("plugin", loader.loadClass(LIBRARY).getMethod("who").invoke(null))
    // Greeter uses android.util.Base64 and java.util.concurrent.Callable: the platform's, which every loader sees.
    assertEquals(GREETING, greet(loader))
    assertSame(android.util.Base64::class.java, loader.loadClass("android.util.Base64"))
    assertThrows(ClassNotFoundException::class.java) { loader.loadClass(MainActivity::class.java.name) }
  }

  @Test
  fun aMissingClassIsNotFound() {
    val loader = DexClassLoader(pluginApk().path, null, null, host)
    assertThrows(ClassNotFoundException::class.java) { loader.loadClass("dev.apksim.plugin.Missing") }
    // The loader still works after a miss.
    assertEquals(GREETING, greet(loader))
  }

  @Test
  fun aPluginExceptionKeepsItsClass() {
    val loader = DexClassLoader(pluginApk().path, null, null, host)
    val thrown = assertThrows(InvocationTargetException::class.java) {
      loader.loadClass("dev.apksim.plugin.Thrower").getMethod("fail").invoke(null)
    }.cause!!
    assertEquals("dev.apksim.plugin.Thrower\$PluginException", thrown.javaClass.name)
    assertSame(loader, thrown.javaClass.classLoader)
    assertEquals("from the plugin", thrown.message)
    assertEquals("dev.apksim.plugin.Thrower", thrown.stackTrace.first().className)
  }

  @Test
  fun theApksJavaResourcesAreFound() {
    val loader = DexClassLoader(pluginApk().path, null, null, host)
    val url = loader.getResource(RESOURCE)
    assertNotNull("getResource($RESOURCE)", url)
    assertEquals("jar", url!!.protocol)
    assertTrue("$url", url.toString().endsWith("/dexload/plugin.apk!/$RESOURCE"))
    assertEquals("plugin resource", url.openStream().use { it.reader().readText() }.trim())
    assertEquals("plugin resource", loader.getResourceAsStream(RESOURCE)!!.use { it.reader().readText() }.trim())
    assertNull(loader.getResource("dev/apksim/plugin/missing.txt"))
  }

  @Test
  @Suppress("DEPRECATION")
  fun dexFileListsItsClasses() {
    val file = DexFile(pluginApk().path)
    try {
      val names = file.entries().toList()
      assertTrue("$names", names.containsAll(listOf(GREETER, WHICH, "dev.apksim.plugin.Named", "dev.apksim.plugin.Tone")))
      assertFalse("$names", names.contains(DexLoadingTest::class.java.name))
    } finally {
      file.close()
    }
  }

  @Test
  @Suppress("DEPRECATION")
  fun theAppsOwnApkListsItsClasses() {
    // What class path scanners do (routers, event buses, old MultiDex). An installed APK is never the app's to write.
    val file = DexFile(instrumentation.targetContext.packageCodePath)
    try {
      assertTrue(file.entries().toList().contains(MainActivity::class.java.name))
    } finally {
      file.close()
    }
  }

  @Test
  fun aWritableFileIsRefused() {
    // Android 14, for apps that target it: code loaded at run time must be read-only.
    val apk = pluginApk("writable.apk", readOnly = false)
    assertTrue(apk.canWrite())
    val refused = assertThrows(SecurityException::class.java) { DexClassLoader(apk.path, null, null, host).loadClass(GREETER) }
    assertTrue(refused.message, refused.message!!.contains("Writable dex file"))
  }

  // ---- Files put on the app's own loader's path by reflection (SplitCompat, hot fixes, the old MultiDex library)

  private fun field(of: Any, name: String): java.lang.reflect.Field {
    var c: Class<*>? = of.javaClass
    while (c != null) {
      c.declaredFields.firstOrNull { it.name == name }?.let { return it.apply { isAccessible = true } }
      c = c.superclass
    }
    throw NoSuchFieldException("$name in ${of.javaClass}")
  }

  /** The loader an app patches: its Context's. */
  private val appLoader: ClassLoader get() = instrumentation.targetContext.classLoader

  /** The plugin's path elements, as these libraries make them: those of a loader over its file. */
  private fun pluginElements(): Array<*> {
    val loader = DexClassLoader(pluginApk().path, null, null, host)
    val pathList = field(loader, "pathList").get(loader)!!
    return field(pathList, "dexElements").get(pathList) as Array<*>
  }

  /** The app's loader's elements with [change] made, until [block] is done. */
  private fun <T> patched(change: (Array<*>) -> List<Any?>, block: () -> T): T {
    val pathList = field(appLoader, "pathList").get(appLoader)!!
    val elements = field(pathList, "dexElements")
    val before = elements.get(pathList) as Array<*>
    val after = change(before)
    val array = java.lang.reflect.Array.newInstance(before.javaClass.componentType!!, after.size)
    after.forEachIndexed { i, e -> java.lang.reflect.Array.set(array, i, e) }
    elements.set(pathList, array)
    try {
      return block()
    } finally {
      elements.set(pathList, before)
    }
  }

  // ART takes a class name with slashes wherever a loader is asked for one; the JDK's own loaders refuse it (issue 1067).
  @Test
  fun loadersTakeNamesWithSlashes() {
    val apk = pluginApk().path
    val greeter = GREETER.replace('.', '/')
    val activity = MainActivity::class.java
    val alone = ClassLoader.getSystemClassLoader()
    val own = object : DexClassLoader(apk, null, null, host) {
      override fun loadClass(name: String, resolve: Boolean): Class<*> = super.loadClass(name, resolve)
    }
    for (loader in listOf(DexClassLoader(apk, null, null, host), PathClassLoader(apk, host), DelegateLastClassLoader(apk, host), own)) {
      val found = loader.loadClass(greeter)
      assertSame("$loader", loader, found.classLoader)
      assertSame("$loader, again", found, loader.loadClass(greeter))
      assertSame("$loader, with dots", found, loader.loadClass(GREETER))
      assertSame("$loader, its parent's", activity, loader.loadClass(activity.name.replace('.', '/')))
      assertThrows(ClassNotFoundException::class.java) { loader.loadClass("missing/NoSuchClass") }
    }
    for (loader in listOf(DexClassLoader(apk, null, null, alone), DexClassLoader(apk, null, null, null), DelegateLastClassLoader(apk, alone))) {
      assertSame("$loader", loader, loader.loadClass(greeter).classLoader)
      assertSame("$loader", android.app.Activity::class.java, loader.loadClass("android/app/Activity"))
      assertThrows(ClassNotFoundException::class.java) { loader.loadClass(activity.name.replace('.', '/')) }
    }
  }

  @Test
  fun theAppsLoaderIsAPathClassLoader() {
    val loader = appLoader
    assertEquals(PathClassLoader::class.java, loader.javaClass)
    assertSame(loader, instrumentation.targetContext.applicationContext.classLoader)
    assertSame("the app's classes are the ones its code uses", MainActivity::class.java, loader.loadClass(MainActivity::class.java.name))
    assertThrows(ClassNotFoundException::class.java) { loader.loadClass("dev.apksim.plugin.Missing") }
    val pathList = field(loader, "pathList").get(loader)!!
    val elements = field(pathList, "dexElements").get(pathList) as Array<*>
    assertTrue("$pathList", elements.isNotEmpty())
    assertTrue("$pathList", "$pathList".contains(instrumentation.targetContext.packageCodePath))
    // The libraries' folder, which hot fixes put theirs before.
    val directories = field(pathList, "nativeLibraryDirectories").get(pathList) as List<*>
    assertTrue("$directories", directories.contains(File(instrumentation.targetContext.applicationInfo.nativeLibraryDir)))
    assertNotNull((loader as PathClassLoader).findLibrary("loaderfixture"))
    assertNull(loader.findLibrary("nosuchlibrary"))
    // The app's APK is on one path, not two: its service file is listed once (the test APK has another of that name).
    val services = loader.getResources("META-INF/services/kotlinx.coroutines.internal.MainDispatcherFactory").toList()
    val texts = services.map { url -> url.openStream().use { it.reader().readText() } }
    assertTrue("$services", texts.isNotEmpty())
    assertEquals("$services", texts.distinct(), texts)
  }

  @Test
  fun resourcesOfSharedLibrariesAreListed() {
    // A loader with shared libraries (<uses-library>) lists theirs, its own and those of the libraries after it. Only
    // hidden constructors take them, and a device refuses those to an app.
    assumeTrue("hidden API", Build.FINGERPRINT == "robolectric")
    fun loader(name: String, vararg libraries: Any?) = PathClassLoader::class.java.getConstructor(String::class.java,
      String::class.java, ClassLoader::class.java, Array<ClassLoader>::class.java, Array<ClassLoader>::class.java)
      .newInstance(pluginApk(name).path, null, ClassLoader.getSystemClassLoader(), *libraries)
    fun found(loader: ClassLoader) = loader.getResources("AndroidManifest.xml").toList().map { File(it.path.substringBefore('!')).name }
    val before = loader("before.apk", null, null)
    val after = loader("after.apk", null, null)
    assertEquals(listOf("before.apk"), found(before))
    assertEquals(listOf("before.apk", "own.apk", "after.apk"), found(loader("own.apk", arrayOf(before), arrayOf(after))))
    assertEquals(listOf("own.apk", "after.apk"), found(loader("own.apk", null, arrayOf(after))))
  }

  @Test
  fun filesPutOnTheAppsPathAreFound() {
    val plugin = pluginElements()
    assertThrows(ClassNotFoundException::class.java) { appLoader.loadClass(ADDED) }
    patched({ own -> own.toList() + plugin }) {
      // Through the Context's loader...
      val added = appLoader.loadClass(ADDED)
      @Suppress("UNCHECKED_CAST")
      assertEquals("added+helper", (added.getDeclaredConstructor().newInstance() as Callable<String>).call())
      assertSame("the app's own loader defines it", MainActivity::class.java.classLoader, added.classLoader)
      assertSame(added, appLoader.loadClass(ADDED))
      // ...and from the app's code, which names no loader.
      assertEquals("plugin", Class.forName(BY_NAME).getMethod("who").invoke(null))
      // Last on the path, so the app's own class of a name wins.
      assertEquals("host", Class.forName(KEPT).getMethod("who").invoke(null))
      assertEquals("plugin resource", appLoader.getResourceAsStream(RESOURCE)!!.use { it.reader().readText() }.trim())
    }
    assertNull(appLoader.getResource(RESOURCE))
  }

  @Test
  fun multiDexHasNothingToInstall() {
    // What androidx.multidex reads before it unpacks an APK's DEX files onto the app's path.
    val version = DexClassLoader(pluginApk().path, null, null, host).loadClass("androidx.multidex.VmVersion").getMethod("get").invoke(null)
    assertEquals("2.1.0", version)
  }

  @Test
  fun filesPutFirstReplaceClasses() {
    val plugin = pluginElements()
    patched({ own -> plugin.toList() + own }) {
      assertEquals("plugin", Class.forName(REPLACED).getMethod("who").invoke(null))
    }
  }

  // ---- Native libraries on a loader's path

  /** The plugin APK's libraries for this machine in a folder, as a plugin framework unpacks them. */
  private fun pluginLibraries(folder: String): File {
    val out = File(dir, folder)
    assertTrue(out.mkdirs())
    ZipFile(pluginApk("$folder.apk")).use { zip ->
      zip.entries().asSequence().filter { it.name.startsWith("lib/${ABI}/") }.forEach { entry ->
        File(out, entry.name.substringAfterLast('/')).outputStream().use { to -> zip.getInputStream(entry).use { it.copyTo(to) } }
      }
    }
    assertTrue("${out.list()?.toList()}", File(out, "libpluginfixture.so").exists())
    return out
  }

  private fun native(loader: ClassLoader) = loader.loadClass("dev.apksim.plugin.PluginNative")

  private fun load(natives: Class<*>, name: String, method: String = "load") {
    try {
      natives.getMethod(method, String::class.java).invoke(null, name)
    } catch (e: InvocationTargetException) {
      throw e.cause!!
    }
  }

  private fun assertPluginNatives(natives: Class<*>) {
    // 2 of its own, 40 of the library it needs: the plugin's libonloadgrand.so, though the app has one of that name.
    assertEquals(42, natives.getMethod("answer").invoke(null))
    assertEquals(40, natives.getMethod("depAnswer").invoke(null))
    assertEquals(14, natives.getMethod("registered", Int::class.java).invoke(null, 7))
    assertEquals(1, natives.getMethod("loads").invoke(null))
    // FindClass once JNI_OnLoad is over: the loader of the native method's class (issue 1131).
    assertSame(natives.classLoader!!.loadClass("dev.apksim.plugin.Tone"), natives.getMethod("findTone").invoke(null))
  }

  @Test
  fun aLoadersLibraryPathIsLookedIn() {
    val libraries = pluginLibraries("libs1")
    val loader = DexClassLoader(pluginApk().path, null, libraries.path, host)
    assertEquals(File(libraries, "libpluginfixture.so").path, loader.findLibrary("pluginfixture"))
    assertNull(loader.findLibrary("nosuchlibrary"))
    val natives = native(loader)
    load(natives, "pluginfixture")
    assertPluginNatives(natives)
    // Loaded once, however often it is asked for.
    load(natives, "pluginfixture", "loadThroughRuntime")
    assertEquals(1, natives.getMethod("loads").invoke(null))
    // The app's own library of the name the plugin's other one has is still the app's.
    System.loadLibrary("onloadgrand")
  }

  @Test
  fun aLibraryInsideTheApkIsLoaded() {
    val apk = pluginApk("inside.apk")
    val path = "${apk.path}!/lib/${ABI}"
    val loader = PathClassLoader(apk.path, path, host)
    assertEquals("$path/libpluginfixture.so", loader.findLibrary("pluginfixture"))
    val natives = native(loader)
    load(natives, "pluginfixture")
    assertPluginNatives(natives)
  }

  @Test
  fun aLibraryIsLoadedByItsPath() {
    val libraries = pluginLibraries("libs2")
    // No library path: the plugin gives the file itself.
    val natives = native(DexClassLoader(pluginApk().path, null, null, host))
    // (The library it needs first: without a library path nothing says where that is.)
    load(natives, File(libraries, "libonloadgrand.so").path, "loadFile")
    load(natives, File(libraries, "libpluginfixture.so").path, "loadFile")
    assertPluginNatives(natives)
  }

  @Test
  fun aLibraryNotOnTheLoadersPathIsNotFound() {
    val loader = DexClassLoader(pluginApk().path, null, null, host)
    // The app has libloaderfixture.so, and a loader is not asked for its parent's libraries.
    val error = assertThrows(UnsatisfiedLinkError::class.java) { load(native(loader), "loaderfixture") }
    assertTrue(error.message, error.message!!.endsWith("couldn't find \"libloaderfixture.so\""))
  }

  @Test
  fun oneLoaderHasALibraryAtATime() {
    val libraries = pluginLibraries("libs3")
    val first = native(DexClassLoader(pluginApk().path, null, libraries.path, host))
    val second = native(DexClassLoader(pluginApk("second.apk").path, null, libraries.path, host))
    load(first, "pluginfixture")
    val error = assertThrows(UnsatisfiedLinkError::class.java) { load(second, "pluginfixture") }
    assertTrue(error.message, error.message!!.contains("already opened by ClassLoader"))
    // A copy of its own is another library, with its own state.
    val copy = native(DexClassLoader(pluginApk("third.apk").path, null, pluginLibraries("libs4").path, host))
    load(copy, "pluginfixture")
    assertPluginNatives(copy)
    assertPluginNatives(first)
  }

  // A library's JNI_OnLoad calls Java, which calls a native method of another loader's class: FindClass there asks the
  // method's loader, not the one whose library is being loaded (issue 1131). Each of the two has a Tone of its own.
  @Test
  fun aNativeMethodCalledByJniOnLoadFindsItsOwnLoadersClasses() {
    val first = native(DexClassLoader(pluginApk().path, null, pluginLibraries("libs5").path, host))
    load(first, "pluginfixture")
    val second = native(DexClassLoader(pluginApk("second.apk").path, null, pluginLibraries("libs6").path, host))
    var found: Any? = null
    second.getField("whileLoading").set(null, Runnable { found = first.getMethod("findTone").invoke(null) })
    load(second, "pluginfixture")
    assertSame(first.classLoader!!.loadClass("dev.apksim.plugin.Tone"), found)
    assertPluginNatives(second)
    assertNotSame(found, second.getMethod("findTone").invoke(null))
  }

  @Test
  fun aPluginsPathDlopenDistinguishesDirectories() {
    val dirA = pluginLibraries("dlopenA")
    val dirB = pluginLibraries("dlopenB")
    val natives = native(DexClassLoader(pluginApk().path, null, dirA.path, host))
    load(natives, "pluginfixture")
    val dlopenPath = natives.getMethod("dlopenPath", String::class.java, Boolean::class.java)
    val aGrand = File(dirA, "libonloadgrand.so").path
    val bGrand = File(dirB, "libonloadgrand.so").path
    // dirA/libonloadgrand.so is already loaded in this loader's space as libpluginfixture.so's dependency.
    val hA = dlopenPath.invoke(null, aGrand, true) as Long
    assertTrue("expected dirA handle", hA != 0L)
    // dirB/libonloadgrand.so shares the basename but is a different file/inode: RTLD_NOLOAD must return NULL,
    // and RTLD_NOW must load dirB's copy as a distinct handle rather than returning dirA's.
    assertEquals(0L, dlopenPath.invoke(null, bGrand, true))
    val hB = dlopenPath.invoke(null, bGrand, false) as Long
    assertTrue("expected dirB handle", hB != 0L)
    assertFalse("dirB handle must differ from dirA handle", hB == hA)
    assertEquals(hB, dlopenPath.invoke(null, bGrand, true))
  }

  // ---- What a loader sees through its parent

  @Test
  fun theSystemLoaderHasNothingOfTheApp() {
    val system = ClassLoader.getSystemClassLoader()
    assertSame(system, ClassLoader.getSystemClassLoader())
    assertNotSame(system, appLoader)
    assertSame(android.util.Base64::class.java, system.loadClass("android.util.Base64"))
    assertSame(String::class.java, system.loadClass("java.lang.String"))
    assertThrows(ClassNotFoundException::class.java) { system.loadClass(MainActivity::class.java.name) }
    assertThrows(ClassNotFoundException::class.java) { system.loadClass(DexLoadingTest::class.java.name) }
    val loader = DexClassLoader(pluginApk().path, null, null, system)
    assertEquals("the test APK's class of that name is not seen", "plugin", who(loader))
    assertThrows(ClassNotFoundException::class.java) { loader.loadClass(MainActivity::class.java.name) }
    assertEquals(GREETING, greet(loader))
    val last = DelegateLastClassLoader(pluginApk().path, system)
    assertThrows(ClassNotFoundException::class.java) { last.loadClass(MainActivity::class.java.name) }
    assertEquals(GREETING, greet(last))
  }

  @Test
  fun aPluginsOwnCopyOfALibrary() {
    // Which copy a loader answers with. Its own, for a loader that looks in its own files before its parent, and for
    // one whose parents do not lead to the app.
    val apk = pluginApk().path
    val own = listOf(DelegateLastClassLoader(apk, host), DelegateLastClassLoader(apk, ClassLoader.getSystemClassLoader()),
      DexClassLoader(apk, null, null, ClassLoader.getSystemClassLoader()), PathClassLoader(apk, ClassLoader.getSystemClassLoader()))
    for (loader in own) assertEquals("$loader", "plugin", loader.loadClass(LIBRARY).getMethod("who").invoke(null))
    // Its parent's, when that has one, for one that asks the app's loader first. No device's app has this one unless it
    // brings it; apksim's runtime does (docs/internals/translator-and-caches.md), and then the two are the same class.
    for (loader in listOf(DexClassLoader(apk, null, null, host), PathClassLoader(apk, host))) {
      val found = loader.loadClass(LIBRARY)
      val parents = runCatching { host.loadClass(LIBRARY) }.getOrNull()
      if (parents != null) assertSame(parents, found) else assertEquals("plugin", found.getMethod("who").invoke(null))
    }
  }

  // ---- The files themselves

  @Test
  fun aDamagedFileIsRefused() {
    val whole = pluginDex().last()
    // One byte of the data, the header and its tables untouched: only the checksum tells.
    val damaged = whole.copyOf().also { it[it.size - 100] = (it[it.size - 100] + 1).toByte() }
    val file = File(dir, "damaged.dex").apply {
      writeBytes(damaged)
      assertTrue(setReadOnly())
    }
    @Suppress("DEPRECATION")
    val refused = assertThrows(IOException::class.java) { DexFile(file) }
    assertTrue(refused.message, refused.message!!.contains("Bad checksum"))
    assertThrows(ClassNotFoundException::class.java) { InMemoryDexClassLoader(ByteBuffer.wrap(damaged), host).loadClass(GREETER) }
    // The path's other files still answer.
    assertEquals(GREETING, greet(DexClassLoader(file.path + File.pathSeparator + pluginApk().path, null, null, host)))
  }

  @Test
  fun aContainerHoldsSeveralFiles() {
    val container = DexContainer.of("dev.apksim.container.One" to "one", "dev.apksim.container.Two" to "two")
    val file = File(dir, "container.dex").apply {
      writeBytes(container)
      assertTrue(setReadOnly())
    }
    fun said(loader: ClassLoader, name: String) = loader.loadClass("dev.apksim.container.$name").getMethod("who").invoke(null)
    for (loader in listOf(DexClassLoader(file.path, null, null, host), InMemoryDexClassLoader(ByteBuffer.wrap(container), host))) {
      assertEquals("one", said(loader, "One"))
      assertEquals("two", said(loader, "Two"))
      val missing = assertThrows(ClassNotFoundException::class.java) { loader.loadClass("dev.apksim.container.Three") }
      assertTrue("$missing", "$missing".contains("DexPathList["))  // the path's files, one from memory too
    }
    @Suppress("DEPRECATION")
    val names = DexFile(file).run { entries().toList().also { close() } }
    assertEquals(listOf("dev.apksim.container.One", "dev.apksim.container.Two"), names)
    // Each file of it has its own checksum: the second's is not covered by the first's.
    val damaged = container.copyOf().also { it[it.size - 6] = (it[it.size - 6] + 1).toByte() }
    assertThrows(ClassNotFoundException::class.java) {
      InMemoryDexClassLoader(ByteBuffer.wrap(damaged), host).loadClass("dev.apksim.container.One")
    }
  }

  @Test
  @Suppress("DEPRECATION")
  fun aClosedFile() {
    // Opened to be listed, and closed: nothing holds it any more.
    val listed = DexFile(pluginApk())
    assertTrue(listed.entries().toList().contains(GREETER))
    listed.close()
    assertNull(field(listed, "mInternalCookie").get(listed))
    listed.close()
    // Closed with classes loaded from it: they go on working.
    val used = DexFile(pluginApk("used.apk"))
    val loader = object : ClassLoader(host) {
      override fun findClass(name: String): Class<*> = used.loadClass(name, this) ?: throw ClassNotFoundException(name)
    }
    val added = loader.loadClass("dev.apksim.plugin.Greeter")
    assertSame(loader, added.classLoader)
    assertEquals(GREETING, greet(loader))
    used.close()
    assertNotNull("in use: ART keeps it", field(used, "mInternalCookie").get(used))
    assertEquals(GREETING.replace("inner1", "inner2"), greet(loader))
    // A loader over the same file is not touched by any of it.
    val other = DexClassLoader(pluginApk("other.apk").path, null, null, host)
    val third = DexFile(File(dir, "other.apk"))
    third.close()
    assertEquals(GREETING, greet(other))
  }

  private companion object {
    const val GREETER = "dev.apksim.plugin.Greeter"
    const val WHICH = "dev.apksim.plugin.Which"
    const val FAIL_INIT = "dev.apksim.plugin.FailInit"
    const val PING = "dev.apksim.plugin.Ping"
    const val PONG = "dev.apksim.plugin.part.Pong"
    const val LIBRARY = "org.objectweb.asm.Type"
    /** The classes only the tests of the app's own path load (the plugin's `patch` package). */
    /** This machine's, as the APK's lib/ folders name it. */
    val ABI = if (System.getProperty("os.arch") == "aarch64") "arm64-v8a" else "x86_64"
    const val ADDED = "dev.apksim.plugin.patch.Added"
    const val BY_NAME = "dev.apksim.plugin.patch.ByName"
    const val KEPT = "dev.apksim.plugin.patch.Kept"
    const val REPLACED = "dev.apksim.plugin.patch.Replaced"
    const val RESOURCE = "dev/apksim/plugin/plugin.txt"
    /** static initializer, default-method super call, lambda and enum, inner class and static count, framework class. */
    const val GREETING = "static plugin:named warm inner1 ZGV4"
  }
}
