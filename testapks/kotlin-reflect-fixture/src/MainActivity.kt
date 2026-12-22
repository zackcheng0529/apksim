package dev.apksim.kotlinreflectfixture

import android.app.Activity
import android.os.Bundle
import android.util.Log
import kotlin.reflect.full.primaryConstructor

interface Enumerable

enum class PlayerStatus(val value: String) : Enumerable { IDLE("idle"), LOADING("loading") }

/** Reads its enum's Kotlin metadata as Expo's modules do, through kotlin-reflect, and as the annotation; then finishes. */
class MainActivity : Activity() {
  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    val status: Enum<*> = PlayerStatus.LOADING
    val constructor = status::class.primaryConstructor
    say("primary constructor's parameters: " + constructor?.parameters?.joinToString { "${it.name}: ${it.type}" })
    say("annotation: " + (status.javaClass.getAnnotation(Metadata::class.java) != null))
    finish()
  }

  private fun say(line: String) {
    Log.i("kotlinreflect", line)
  }
}
