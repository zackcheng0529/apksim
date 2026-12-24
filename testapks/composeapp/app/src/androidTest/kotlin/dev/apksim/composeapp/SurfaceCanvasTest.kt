package dev.apksim.composeapp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.SurfaceTexture
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SurfaceCanvasTest {
  @Test fun postingToAnImageReaderNotifiesItsListener() {
    val callbacks = HandlerThread("image-listener").apply { start() }
    try {
      ImageReader.newInstance(16, 16, PixelFormat.RGBA_8888, 2).use { reader ->
        val available = CountDownLatch(1)
        reader.setOnImageAvailableListener({ available.countDown() }, Handler(callbacks.looper))
        val surface = reader.surface
        val canvas = surface.lockCanvas(null)
        canvas.drawColor(Color.RED)
        surface.unlockCanvasAndPost(canvas)
        assertTrue("missing image callback", available.await(2, TimeUnit.SECONDS))
        checkNotNull(reader.acquireNextImage()).use { image ->
          val pixels = image.planes[0].buffer
          assertEquals(255, pixels.get(0).toInt() and 255)
          assertEquals(0, pixels.get(1).toInt() and 255)
          assertEquals(0, pixels.get(2).toInt() and 255)
        }
      }
    } finally {
      callbacks.quitSafely()
    }
  }

  /**
   * What Flutter does for a platform view (a WebView, a map): the view is drawn with a hardware canvas into the
   * Surface of an ImageReader made by its builder (PRIVATE format, GPU usage), and the listener takes the newest
   * frame with acquireLatestImage. That call must come back, with a frame or without, each time.
   */
  @Test fun latestImageOfAHardwareCanvasFrameComesBack() {
    assumeTrue(Build.VERSION.SDK_INT >= 33)
    val failures = ArrayList<String>()
    for (hardware in listOf(false, true)) {
      for (private in listOf(false, true)) {
        if (private && !hardware) continue // a buffer for the GPU only has no software canvas
        val what = (if (hardware) "hardware" else "software") + " canvas, " + (if (private) "PRIVATE" else "RGBA_8888")
        val reader = if (private) {
          ImageReader.Builder(64, 48).setMaxImages(5).setImageFormat(android.graphics.ImageFormat.PRIVATE)
            .setUsage(android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).build()
        } else {
          ImageReader.newInstance(64, 48, PixelFormat.RGBA_8888, 5)
        }
        try {
          reader.use {
            val surface = reader.surface
            repeat(3) { round ->
              val canvas = if (hardware) surface.lockHardwareCanvas() else surface.lockCanvas(null)
              canvas.drawColor(Color.RED)
              surface.unlockCanvasAndPost(canvas)
              val call = FutureTask { reader.acquireLatestImage()?.close() }
              Thread(call, "acquire-latest").apply { isDaemon = true }.start()
              try {
                call.get(5, TimeUnit.SECONDS)
              } catch (e: java.util.concurrent.TimeoutException) {
                throw AssertionError("acquireLatestImage did not come back (frame ${round + 1})")
              }
            }
          }
        } catch (e: Throwable) {
          failures += "$what: $e"
        }
      }
    }
    assertTrue(failures.joinToString("; "), failures.isEmpty())
  }

  @Test fun fullImageReaderDropsNewCanvasFramesAndAcceptsMoreAfterImageClose() {
    // A physical producer can block waiting for a free buffer. This checks the simulator's drop policy.
    assumeTrue(Build.FINGERPRINT == "robolectric")
    ImageReader.newInstance(16, 16, PixelFormat.RGBA_8888, 2).use { reader ->
      val surface = reader.surface
      fun post(color: Int) {
        val canvas = surface.lockCanvas(null)
        canvas.drawColor(color)
        surface.unlockCanvasAndPost(canvas)
      }
      post(Color.RED)
      post(Color.GREEN)
      repeat(4) { post(Color.BLUE) }
      checkNotNull(reader.acquireNextImage()).use { image ->
        assertEquals(255, image.planes[0].buffer.get(0).toInt() and 255)
        post(Color.BLUE) // One acquired and one queued still fill the reader.
      }
      post(Color.argb(128, 255, 0, 0))
      checkNotNull(reader.acquireNextImage()).use { image ->
        assertEquals(255, image.planes[0].buffer.get(1).toInt() and 255)
      }
      checkNotNull(reader.acquireNextImage()).use { image ->
        val pixels = image.planes[0].buffer
        assertEquals(128, pixels.get(0).toInt() and 255)
        assertEquals(0, pixels.get(2).toInt() and 255)
        assertEquals(128, pixels.get(3).toInt() and 255)
      }
    }
  }

  // A software draw creates the texture on apksim. A device needs a hardware window traversal.
  private fun withSurface(check: (Surface, TextureView) -> Unit) {
    assumeTrue(Build.FINGERPRINT == "robolectric")
    ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
      scenario.onActivity { activity ->
        val view = TextureView(activity)
        activity.setContentView(view)
        view.layout(0, 0, 48, 32)
        view.draw(Canvas())
        val surface = Surface(checkNotNull(view.surfaceTexture))
        try {
          check(surface, view)
        } finally {
          surface.release()
        }
      }
    }
  }

  @Test fun postedCanvasReachesTheTextureView() = withSurface { surface, view ->
    val output = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
    val first = surface.lockCanvas(null)
    assertEquals(48, first.width)
    assertEquals(32, first.height)
    first.drawColor(Color.RED)
    surface.unlockCanvasAndPost(first)
    view.draw(Canvas(output))
    assertEquals(Color.RED, output.getPixel(24, 16))

    checkNotNull(view.surfaceTexture).setDefaultBufferSize(24, 16)
    val dirty = Rect(1, 1, 4, 4)
    val next = surface.lockCanvas(dirty)
    assertEquals(Rect(0, 0, 24, 16), dirty)
    assertEquals(24, next.width)
    assertEquals(16, next.height)
    next.drawColor(Color.BLUE)
    view.draw(Canvas(output))
    assertEquals(Color.RED, output.getPixel(24, 16))
    surface.unlockCanvasAndPost(next)
    view.draw(Canvas(output))
    assertEquals(Color.BLUE, output.getPixel(24, 16))
  }

  @Test fun reusedBuffersDoNotChangeTheDisplayedFrameUntilPost() = withSurface { surface, view ->
    val output = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
    var previous = Color.TRANSPARENT
    // More than one trip around the three buffers, including a resize after all three are allocated.
    for (i in 0..6) {
      if (i == 3) checkNotNull(view.surfaceTexture).setDefaultBufferSize(24, 16)
      val frame = surface.lockCanvas(null)
      assertEquals(if (i < 3) 48 else 24, frame.width)
      val color = Color.rgb(i * 30, 80, 120)
      frame.drawColor(color)
      if (i > 0) {
        view.draw(Canvas(output))
        assertEquals(previous, output.getPixel(24, 16))
      }
      surface.unlockCanvasAndPost(frame)
      view.draw(Canvas(output))
      assertEquals(color, output.getPixel(24, 16))
      previous = color
    }
  }

  @Test fun releaseDuringDrawDiscardsTheFrameAndKeepsTheSurfaceInvalid() = withSurface { surface, view ->
    val first = surface.lockCanvas(null)
    first.drawColor(Color.RED)
    surface.unlockCanvasAndPost(first)
    val last = surface.lockCanvas(null)
    last.drawColor(Color.BLUE)
    surface.release()
    surface.unlockCanvasAndPost(last)
    val output = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
    view.draw(Canvas(output))
    assertEquals(Color.RED, output.getPixel(24, 16))
    assertThrows(IllegalStateException::class.java) { surface.lockCanvas(null) }
  }

  @Test fun onlyTheLockedCanvasCanBePosted() = withSurface { surface, _ ->
    val canvas = surface.lockCanvas(null)
    assertThrows(IllegalArgumentException::class.java) { surface.lockCanvas(null) }
    assertThrows(IllegalArgumentException::class.java) { surface.unlockCanvasAndPost(Canvas()) }
    surface.unlockCanvasAndPost(canvas)
    assertThrows(IllegalStateException::class.java) { surface.unlockCanvasAndPost(canvas) }
  }

  @Test fun slowDrawKeepsItsPixelsThroughReuseResizeAndRelease() = withSurface { surface, view ->
    val texture = checkNotNull(view.surfaceTexture)
    val output = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
    fun post(color: Int) {
      val frame = surface.lockCanvas(null)
      frame.drawColor(color)
      surface.unlockCanvasAndPost(frame)
    }
    post(Color.RED)
    val slow = object : Canvas(output) {
      override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
        // Hold the selected frame while another thread laps the buffer pool, resizes and releases.
        val producer = FutureTask {
          repeat(24) { post(Color.BLUE) }
          texture.setDefaultBufferSize(24, 16)
          repeat(12) { post(Color.GREEN) }
          surface.release()
        }
        Thread(producer).start()
        producer.get(10, TimeUnit.SECONDS)
        super.drawBitmap(bitmap, src, dst, paint)
      }
    }
    view.draw(slow)
    assertEquals(Color.RED, output.getPixel(24, 16))
    view.draw(Canvas(output))
    assertEquals(Color.GREEN, output.getPixel(24, 16))
    assertThrows(IllegalStateException::class.java) { surface.lockCanvas(null) }
  }

  private fun Surface.postColor(color: Int) {
    val frame = lockCanvas(null)
    frame.drawColor(color)
    unlockCanvasAndPost(frame)
  }

  // The view's handler is the app's to clear. A frame's notice lost with it would leave the view without any later one.
  @Test fun clearingTheViewsHandlerLosesNoFrameNotice() {
    assumeTrue(Build.FINGERPRINT == "robolectric")
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
      lateinit var surface: Surface
      var updates = 0
      scenario.onActivity { activity ->
        val view = TextureView(activity)
        activity.setContentView(view)
        view.layout(0, 0, 48, 32)
        view.draw(Canvas())
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
          override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {}
          override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}
          override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true
          override fun onSurfaceTextureUpdated(texture: SurfaceTexture) { updates++ }
        }
        surface = Surface(checkNotNull(view.surfaceTexture))
        surface.postColor(Color.RED)
        checkNotNull(view.handler) { "the view is in no window" }.removeCallbacksAndMessages(null)
      }
      instrumentation.waitForIdleSync()
      assertEquals("notices of the frame posted before the handler was cleared", 1, updates)
      scenario.onActivity { surface.postColor(Color.BLUE) }
      instrumentation.waitForIdleSync()
      assertEquals("and of the next one", 2, updates)
      surface.release()
    }
  }

  // Observe the actual pool slot passed to a software draw, without keeping a framework read open.
  private fun TextureView.posted(): Bitmap {
    lateinit var frame: Bitmap
    draw(object : Canvas() {
      override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
        frame = bitmap
      }
    })
    return frame
  }

  @Test fun recordedPixelsSurvivePoolLapsUntilRasterization() = withSurface { surface, view ->
    surface.postColor(Color.RED)
    val recorded = view.posted()
    val picture = Picture()
    view.draw(picture.beginRecording(48, 32))
    picture.endRecording()
    val producer = FutureTask {
      repeat(24) { surface.postColor(Color.BLUE) }
    }
    Thread(producer).start()
    producer.get(10, TimeUnit.SECONDS)
    val output = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
    view.draw(Canvas(output))
    assertEquals(Color.BLUE, output.getPixel(24, 16))
    assertFalse(recorded.isRecycled)
    assertEquals(Color.RED, recorded.getPixel(24, 16))
    picture.draw(Canvas(output))
    assertEquals(Color.RED, output.getPixel(24, 16))

    // Release the producer without losing the last frame, then retire both pictures on detach.
    val current = view.posted()
    surface.release()
    assertFalse(current.isRecycled)
    assertFalse(recorded.isRecycled)
    (view.parent as ViewGroup).removeView(view)
    assertTrue(current.isRecycled)
    assertTrue(recorded.isRecycled)
  }

  @Test fun hardwareRecordingsRetireAfterTheOverlappingFrame() = withSurface { surface, view ->
    assumeTrue(Build.VERSION.SDK_INT >= 29)
    val node = RenderNode("surface")
    fun record(color: Int): Bitmap {
      surface.postColor(color)
      val bitmap = view.posted()
      view.draw(node.beginRecording(48, 32))
      node.endRecording()
      return bitmap
    }

    val red = record(Color.RED)
    repeat(12) { surface.postColor(Color.BLUE) }
    val green = record(Color.GREEN)
    repeat(12) { surface.postColor(Color.BLUE) }
    assertFalse(red.isRecycled)
    assertEquals(Color.RED, red.getPixel(4, 4))
    val current = record(Color.YELLOW)
    assertTrue(red.isRecycled)
    assertFalse(green.isRecycled)
    surface.release()
    assertFalse(current.isRecycled)
    (view.parent as ViewGroup).removeView(view)
    assertTrue(green.isRecycled)
    assertTrue(current.isRecycled)
  }

  @Test fun animatedResizeRetiresOldSlotsAndReleaseKeepsOnlyCurrent() = withSurface { surface, view ->
    val texture = checkNotNull(view.surfaceTexture)
    val slots = mutableListOf<Bitmap>()
    repeat(80) { i ->
      texture.setDefaultBufferSize(64 + i, 80 + i)
      surface.postColor(Color.GREEN)
      slots.add(view.posted())
      if (i >= 3) assertTrue(slots[i - 3].isRecycled)
    }
    val last = surface.lockCanvas(null)
    surface.release()
    last.drawColor(Color.BLUE)
    surface.unlockCanvasAndPost(last)
    assertTrue(slots.dropLast(1).all { it.isRecycled })
    assertFalse(slots.last().isRecycled)
    assertEquals(Color.GREEN, view.posted().getPixel(4, 4))
    (view.parent as ViewGroup).removeView(view)
    assertTrue(slots.last().isRecycled)
  }
}
