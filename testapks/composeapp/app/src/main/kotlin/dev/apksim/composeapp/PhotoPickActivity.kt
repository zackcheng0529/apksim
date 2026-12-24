package dev.apksim.composeapp

import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * apksim://pick-photo asks the system's photo picker for one picture, as an app's "upload a photo" does, and shows
 * what came back: the picture's size in bytes and the SHA-256 of them, or "cancelled".
 */
class PhotoPickActivity : androidx.activity.ComponentActivity() {
  private var photo by mutableStateOf("waiting")

  private val pick = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
    photo = if (uri == null) "cancelled" else contentResolver.openInputStream(uri)!!.use { it.readBytes() }.let { bytes ->
      val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
      "${bytes.size} bytes, sha256 $sha"
    }
  }

  override fun onCreate(savedInstanceState: android.os.Bundle?) {
    super.onCreate(savedInstanceState)
    if (savedInstanceState == null) pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    setContent {
      MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
          Column(Modifier.fillMaxSize().padding(24.dp)) {
            Text("Photo pick", style = MaterialTheme.typography.titleLarge)
            Text("photo: $photo", Modifier.padding(top = 12.dp))
          }
        }
      }
    }
  }
}
