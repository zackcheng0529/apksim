package dev.apksim.composeapp

import android.app.Dialog
import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * InputMethodManager asks the view that has the focus for an InputConnection and keeps it until another takes its
 * place. Flutter's view depends on it: it says nothing through onCheckIsTextEditor, and gives a typed key to its text
 * field only once it was asked for a connection and while isAcceptingText is true.
 */
@RunWith(AndroidJUnit4::class)
class InputConnectionTest {
  private val log = mutableListOf<String>()

  /** An editor of its own kind, as Flutter's: a connection when it has a text field, else none. */
  private inner class Editor(context: Context, val name: String, var field: Boolean = true) : View(context) {
    init {
      isFocusable = true
      isFocusableInTouchMode = true
    }

    override fun onCreateInputConnection(info: EditorInfo): InputConnection? {
      if (!field) return null
      log += "$name open"
      return object : BaseInputConnection(this, true) {
        override fun closeConnection() {
          super.closeConnection()
          log += "$name closed"
        }
      }
    }
  }

  private lateinit var a: Editor
  private lateinit var b: Editor

  private fun withEditors(test: (ActivityScenario<MainActivity>, InputMethodManager) -> Unit) =
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      lateinit var imm: InputMethodManager
      scenario.onActivity {
        imm = it.getSystemService(InputMethodManager::class.java)
        a = Editor(it, "a")
        b = Editor(it, "b")
        it.setContentView(LinearLayout(it).apply {
          orientation = LinearLayout.VERTICAL
          for (v in listOf(a, b)) addView(v, LinearLayout.LayoutParams(200, 100))
        })
      }
      idle()
      log.clear()
      test(scenario, imm)
    }

  @Test
  fun theFocusedViewHasOneOpenConnection() = withEditors { scenario, imm ->
    scenario.onActivity { a.requestFocus() }
    idle()
    assertEquals(listOf("a open"), taken())
    scenario.onActivity {
      assertTrue("a's connection", imm.isAcceptingText)
      assertTrue("a is active", imm.isActive(a))
      assertFalse("b is not", imm.isActive(b))
      for (code in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_B)) {
        val now = SystemClock.uptimeMillis()
        a.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
      }
    }
    idle()
    assertEquals("keys leave the connection as it is", emptyList<String>(), taken())
    scenario.onActivity { b.requestFocus() }
    idle()
    assertEquals(setOf("a closed", "b open"), taken().toSet())
    scenario.onActivity { assertTrue("b is active", imm.isActive(b)) }
  }

  /** Flutter's text field gets the focus inside a view that has had it all along: restartInput says so. */
  @Test
  fun restartInputAsksAgain() = withEditors { scenario, imm ->
    scenario.onActivity { a.field = false; b.requestFocus(); a.requestFocus() }
    idle()
    log.clear()
    scenario.onActivity {
      assertFalse("no text field, no connection", imm.isAcceptingText)
      a.field = true
      imm.restartInput(b)  // not the one that has the focus
      assertFalse("still none", imm.isAcceptingText)
      imm.restartInput(a)
      assertTrue("one after restartInput", imm.isAcceptingText)
      imm.restartInput(a)
    }
    idle()
    assertEquals("the old one is closed", listOf("a open", "a open", "a closed"), taken().sortedDescending())
    scenario.onActivity { a.field = false; imm.restartInput(a); assertFalse("the field is gone", imm.isAcceptingText) }
    assertEquals(listOf("a closed"), taken())
  }

  @Test
  fun aDialogsEditorTakesTheConnectionAndGivesItBack() = withEditors { scenario, imm ->
    lateinit var dialog: Dialog
    lateinit var text: EditText
    scenario.onActivity {
      a.requestFocus()
      text = EditText(it)
      dialog = Dialog(it)
      dialog.setContentView(text)
      dialog.show()
      text.requestFocus()
    }
    idle()
    scenario.onActivity {
      assertTrue("the dialog's field is active", imm.isActive(text))
      assertTrue("and takes text", imm.isAcceptingText)
      assertEquals("a's last word", "a closed", taken().last())
      dialog.dismiss()
    }
    idle()
    scenario.onActivity {
      assertEquals(listOf("a open"), taken())
      assertTrue("the activity's view is active again", imm.isActive(a))
    }
  }

  @Test
  fun aViewThatGoesClosesItsConnection() = withEditors { scenario, imm ->
    scenario.onActivity { a.requestFocus(); imm.isActive }
    idle()
    log.clear()
    scenario.onActivity { a.field = false; b.field = false; (a.parent as LinearLayout).removeView(a) }
    idle()
    assertEquals(listOf("a closed"), taken())
    scenario.onActivity { assertFalse("nothing takes text", imm.isAcceptingText) }
  }

  private fun taken() = log.toList().also { log.clear() }

  private fun idle() = InstrumentationRegistry.getInstrumentation().waitForIdleSync()
}
