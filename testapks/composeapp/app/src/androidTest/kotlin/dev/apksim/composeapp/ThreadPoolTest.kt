package dev.apksim.composeapp

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ThreadPoolExecutor.setCorePoolSize above the pool's maximum: Android's takes it, the JDK's throws. Picasso sets its
 * pool's core size before its maximum when the network changes, which killed an app at startup (issue 1194).
 */
@RunWith(AndroidJUnit4::class)
class ThreadPoolTest {
  /** As PicassoExecutorService, whose network listener calls setThreadCount. */
  private class ImageLoader : ThreadPoolExecutor(3, 3, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) {
    fun setThreadCount(n: Int) {
      corePoolSize = n
      maximumPoolSize = n
    }
  }

  @Test
  fun aPoolGrowsCoreSizeFirst() {
    val pool = ImageLoader()
    pool.setThreadCount(4)
    assertEquals(4 to 4, pool.corePoolSize to pool.maximumPoolSize)
    pool.setThreadCount(2)
    assertEquals(2 to 2, pool.corePoolSize to pool.maximumPoolSize)
    pool.shutdown()
  }

  /** Android keeps the maximum as it was, and starts a new task's thread by the core size. */
  @Test
  fun aCoreSizeAboveTheMaximumHolds() {
    val pool = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue())
    val free = CountDownLatch(1)
    val ran = CountDownLatch(1)
    try {
      pool.execute { free.await() }
      pool.corePoolSize = 2
      assertEquals(2 to 1, pool.corePoolSize to pool.maximumPoolSize)
      pool.execute { ran.countDown() }
      assertTrue(ran.await(10, TimeUnit.SECONDS))
      assertThrows(IllegalArgumentException::class.java) { pool.corePoolSize = -1 }
      assertThrows(IllegalArgumentException::class.java) { pool.maximumPoolSize = 1 }
    } finally {
      free.countDown()
      pool.shutdown()
    }
  }
}
