package dev.apksim.composeapp

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A final class of the test APK with a suspend function, as use cases are. */
class Switcher {
  suspend fun switch(to: String): String = "switched to $to"
}

sealed interface SwitchParam {
  data object Next : SwitchParam
}

sealed interface SwitchResult {
  data object NoOther : SwitchResult
  data object Switched : SwitchResult
}

/** A use case as apps write them: a suspend operator whose body suspends (a state machine), on a final class. */
class AccountSwitch(private val current: Deferred<String?>) {
  suspend operator fun invoke(param: SwitchParam): SwitchResult {
    val account = current.await()
    delay(1)
    return if (account == null || param != SwitchParam.Next) SwitchResult.NoOther else SwitchResult.Switched
  }
}

/** A Kotlin object, for mockkObject. */
object Clock {
  fun now(): Long = 42L
}

/** Interfaces of an app's over methods whose calls apksim redirects when the receiver is a pool or a class loader. */
interface Resizable {
  fun setCorePoolSize(size: Int)
}

interface Loads {
  fun loadClass(name: String): Class<*>
  fun loadClass(name: String, resolve: Boolean): Class<*>
}

class ResizablePool : ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue()), Resizable

class LoadsClasses : ClassLoader(Loads::class.java.classLoader), Loads {
  override fun loadClass(name: String, resolve: Boolean): Class<*> = super.loadClass(name, resolve)
}

class CallsThroughInterfaces {
  fun resize(pool: Resizable, size: Int) = pool.setCorePoolSize(size)
  fun load(loader: Loads, name: String): Class<*> = loader.loadClass(name)
  fun loadResolved(loader: Loads, name: String): Class<*> = loader.loadClass(name, false)
}

/** A top-level function (a static method of MockkTestKt), for mockkStatic. */
fun greeting(name: String): String = "Hello, $name"

/**
 * MockK's mocks of final classes, objects, static functions and constructors. On a device mockk-android does them
 * through ART's JVMTI; apksim runs MockK's JVM agent, which asks Byte Buddy for an Instrumentation, and Byte Buddy's
 * self-attach threw "Could not self-attach to current VM" from JvmMockKGateway's static initialiser.
 */
@RunWith(AndroidJUnit4::class)
class MockkTest {
  @After
  fun unmock() = unmockkAll()

  @Test
  fun aFinalClassOfTheAppIsMocked() {
    val place = mockk<Place>()
    every { place.name } returns "mocked"
    assertEquals("mocked", place.name)
    verify { place.name }
  }

  @Test
  fun aSuspendFunctionIsStubbed() = runBlocking {
    val switcher = mockk<Switcher>()
    coEvery { switcher.switch(any()) } returns "stubbed"
    assertEquals("stubbed", switcher.switch("work"))
    coVerify(exactly = 1) { switcher.switch("work") }
  }

  /**
   * A suspend function of the app's, stubbed for one argument. MockK reads the app class's `@kotlin.Metadata` (through
   * kotlin-reflect, which only the test APK has) to know the function suspends, and leaves its continuation out of the
   * match; without the metadata it matched the recording's continuation with `eq`, found no answer and threw.
   */
  @Test
  fun aSuspendFunctionOfTheAppIsStubbed() = runBlocking {
    val greeter = mockk<Greeter>()
    coEvery { greeter.greet("you") } returns "stubbed"
    assertEquals("stubbed", greeter.greet("you"))
    coVerify(exactly = 1) { greeter.greet("you") }
  }

  /** What a device's app classes carry for any reflection library in the test APK: Kotlin's metadata. */
  @Test
  fun theAppsClassesKeepKotlinMetadata() {
    assertNotNull(Greeter::class.java.getAnnotation(Metadata::class.java))
    assertTrue(Greeter::greet.isSuspend)
  }

  /** Stubbed with coEvery, called from a coroutine the main thread starts (a view model's), which goes on after it. */
  @Test
  fun aSuspendingOperatorIsStubbedForTheMainThread() {
    val switch = mockk<AccountSwitch>()
    coEvery { switch(SwitchParam.Next) } returns SwitchResult.NoOther
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val done = CompletableDeferred<SwitchResult>()
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      scope.launch {
        val result = switch(SwitchParam.Next)
        val io = withContext(Dispatchers.IO) { result.toString() }
        withContext(Dispatchers.Main) { if (io.isNotEmpty()) done.complete(result) }
      }
    }
    val result = runBlocking {
      while (!done.isCompleted) {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        delay(10)
      }
      done.await()
    }
    scope.cancel()
    assertEquals(SwitchResult.NoOther, result)
    coVerify(exactly = 1) { switch(SwitchParam.Next) }
  }

  @Test
  fun anObjectIsMocked() {
    mockkObject(Clock)
    every { Clock.now() } returns 7L
    assertEquals(7L, Clock.now())
    unmockkAll()
    assertEquals(42L, Clock.now())
  }

  @Test
  fun aStaticFunctionIsMocked() {
    mockkStatic(::greeting)
    every { greeting(any()) } returns "Hi"
    assertEquals("Hi", greeting("you"))
    unmockkAll()
    assertEquals("Hello, you", greeting("you"))
  }

  @Test
  fun aConstructorIsMocked() {
    mockkConstructor(Place::class)
    every { anyConstructed<Place>().name } returns "built"
    assertEquals("built", Place(3).name)
    unmockkAll()
    assertEquals("Item 3", Place(3).name)
  }

  /** A mocked class is verified, all its methods: calls that reach a pool or a class loader through an interface too. */
  @Test
  fun aClassWithCallsThroughInterfacesIsSpied() {
    val calls = spyk(CallsThroughInterfaces())
    val pool = ResizablePool()
    calls.resize(pool, 2)
    assertEquals(2 to 1, pool.corePoolSize to pool.maximumPoolSize)
    pool.shutdown()
    assertEquals(String::class.java, calls.load(LoadsClasses(), "java.lang.String"))
    assertEquals(String::class.java, calls.loadResolved(LoadsClasses(), "java.lang.String"))
    verify(exactly = 1) { calls.resize(pool, 2) }
  }

  /** Any library that calls Byte Buddy's agent installer itself (Mockito's inline mock maker does) gets one too. */
  @Test
  fun byteBuddysAgentInstalls() {
    assumeTrue("Byte Buddy's agent is the JVM's", Build.FINGERPRINT == "robolectric")
    assertNotNull(net.bytebuddy.agent.ByteBuddyAgent.install())
  }
}
