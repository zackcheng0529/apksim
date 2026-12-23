package dev.apksim.composeapp

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * apksim://labels: what `tap-text` finds (scripts/ui-inspect-check.py). A Flutter bottom tab is described by lines ("Send",
 * "Tab 2 of 3"), and an empty field by its hint only. Where a name fits several elements the order here is the wrong
 * one: the hint first, then the line, then the whole label, which has to win. "tapped" says which one a tap reached.
 */
class LabelsActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val d = resources.displayMetrics.density
    val said = TextView(this).apply { text = "tapped: none" }
    fun <V : View> V.named(name: String) = apply { setOnClickListener { said.text = "tapped: $name" } }
    fun field(asks: String, name: String) = EditText(this).apply {
      hint = asks
      isFocusable = false  // no keyboard over the rest
      inputType = InputType.TYPE_CLASS_TEXT
      // As Flutter's fields: the hint is no text. (An EditText's node has an empty field's hint as its text too.)
      accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          info.text = ""
          info.hintText = asks
        }
      }
    }.named(name)
    fun tab(label: String, name: String) = Button(this).apply { contentDescription = label }.named(name)
    setContentView(LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding((24 * d).toInt(), (64 * d).toInt(), (24 * d).toInt(), 0)
      addView(said)
      addView(field("Send", "field Send"))
      addView(field("Search notes or merchants", "field Search"))
      addView(field("Settings", "field Settings"))
      addView(tab("Receive\nTab 1 of 3", "tab Receive"))
      addView(tab("Send\nTab 2 of 3", "tab Send"))
      addView(tab("Settings\nTab 3 of 3", "tab Settings"))
      addView(Button(context).apply { text = "Settings" }.named("button Settings"))
      addView(Button(context).apply { text = "Settings" }.named("second button Settings"))
    })
  }
}
