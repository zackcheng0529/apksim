package dev.apksim.composeapp

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * apksim://own-nodes: a chart whose bars are nodes of its own accessibility provider, one with a negative id
 * (scripts/ui-inspect-check.py). ?bars=none: the chart is empty. ?bars=broken: reading any of its nodes throws.
 * ?bars=late: the chart is shown after 1 s, and has nodes only while accessibility is on, as a Flutter screen another one
 * opens. ?bars=renamed: a tap renames the first bar 2 s later and tells accessibility, with no frame, as Flutter does.
 * ?bars=churn: an empty chart of a class of its own, made again every 200 ms. ?bars=mixed: two charts of one class, the
 * second one empty.
 */
class OwnNodesActivity : Activity() {
  private val main = Handler(Looper.getMainLooper())

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val which = intent.data?.getQueryParameter("bars")
    if (which == "late") main.postDelayed({ setContentView(ChartView(this, which)) }, 1000)
    else if (which == "churn") churn(FrameLayout(this).also(::setContentView))
    else if (which == "mixed") setContentView(LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      for (bars in listOf("all", "none")) addView(MixedChart(context, bars), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    })
    else setContentView(ChartView(this, which))
  }

  private fun churn(parent: FrameLayout) {
    parent.removeAllViews()
    parent.addView(object : ChartView(this, "none") {})
    parent.getChildAt(0).layout(0, 0, 400, 400)  // at once, as a RecyclerView lays its items out
    main.postDelayed({ churn(parent) }, 200)
  }

  override fun onDestroy() {
    main.removeCallbacksAndMessages(null)
    super.onDestroy()
  }
}

private class MixedChart(context: Context, which: String) : ChartView(context, which)

private open class ChartView(context: Context, private val which: String?) : View(context) {
  private val accessibility = context.getSystemService(AccessibilityManager::class.java)
  private var first = "bar 1"

  init {
    if (which == "renamed") setOnClickListener { postDelayed(::rename, 2000) }
  }

  private fun rename() {
    first = "bar one"
    if (accessibility.isEnabled) sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
  }

  private val bars = if (which == "none") emptyList() else listOf(7, -2)

  private val provider = object : AccessibilityNodeProvider() {
    override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
      check(which != "broken") { "a chart with broken nodes" }
      if (virtualViewId == HOST_VIEW_ID) {
        return AccessibilityNodeInfo.obtain(this@ChartView).also { info ->
          onInitializeAccessibilityNodeInfo(info)
          bars.forEach { info.addChild(this@ChartView, it) }
        }
      }
      val i = bars.indexOf(virtualViewId)
      if (i < 0) return null
      return AccessibilityNodeInfo.obtain(this@ChartView, virtualViewId).apply {
        text = if (i == 0) first else "bar ${i + 1}"
        setParent(this@ChartView)
        setBoundsInScreen(Rect(100 + 200 * i, 400, 200 + 200 * i, 800))
        isVisibleToUser = true
      }
    }
  }

  override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? =
    if (which == "late" && !accessibility.isEnabled) null else provider
}
