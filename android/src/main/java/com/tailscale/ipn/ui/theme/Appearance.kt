// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.theme

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.annotation.StringRes
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.tailscale.ipn.R

internal enum class Palette(@StringRes val title: Int) {
  Alpine(R.string.wm_alpine),
  Solstice(R.string.wm_solstice),
  Device(R.string.wm_device_palette);

  companion object {
    fun available(supportsDevice: Boolean) = entries.filter { it != Device || supportsDevice }

    fun restored(name: String?, deviceColors: Boolean = false, supportsDevice: Boolean): Palette {
      // Only a legacy switch explicitly set by the user can opt into device colors.
      // A retired palette always migrates to Alpine, even if an old switch remains.
      if (name == null && deviceColors && supportsDevice) return Device
      return available(supportsDevice).find { it.name == name } ?: Alpine
    }
  }
}

@Stable
class Appearance(context: Context) {
  private val prefs = context.getSharedPreferences("waymesh-ui", Context.MODE_PRIVATE)
  var mode by mutableIntStateOf(prefs.getInt("mode", 0))
    private set

  // Read the original switch until the user explicitly picks a palette.
  internal var palette by
      mutableStateOf(
          Palette.restored(
              prefs.getString("palette", null),
              prefs.getBoolean("deviceColors", false),
              Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
          ),
      )
    private set

  internal fun choose(value: Palette) {
    palette = value
    prefs.edit { putString("palette", value.name) }
  }

  var snowfall by mutableStateOf(prefs.getBoolean("snowfall", true))
    private set

  fun showSnow(value: Boolean) {
    snowfall = value
    prefs.edit { putBoolean("snowfall", value) }
  }

  private val lowRam =
      context.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true
  var motion by mutableStateOf(prefs.getBoolean("motion", !lowRam))
    private set

  fun select(value: Int) {
    mode = value
    prefs.edit { putInt("mode", value) }
  }

  fun animate(value: Boolean) {
    motion = value
    prefs.edit { putBoolean("motion", value) }
  }
}

val LocalAppearance = staticCompositionLocalOf<Appearance> { error("AppTheme required") }
val LocalNight = compositionLocalOf { false }
private val LocalSystemMotion = compositionLocalOf { true }

@Composable
internal fun rememberAppearance(): Appearance {
  val context = LocalContext.current.applicationContext
  return remember(context) { Appearance(context) }
}

@Composable
internal fun BatteryAware(content: @Composable () -> Unit) {
  val context = LocalContext.current
  val power = remember(context) { context.getSystemService(PowerManager::class.java) }
  fun allowed() =
      power?.isPowerSaveMode != true && android.animation.ValueAnimator.areAnimatorsEnabled()
  var systemMotion by remember(power) { mutableStateOf(allowed()) }
  LifecycleResumeEffect(power) {
    systemMotion = allowed()
    onPauseOrDispose {}
  }
  DisposableEffect(context) {
    val receiver =
        object : BroadcastReceiver() {
          override fun onReceive(context: Context, intent: Intent) {
            systemMotion = allowed()
          }
        }
    ContextCompat.registerReceiver(
        context,
        receiver,
        IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
        ContextCompat.RECEIVER_NOT_EXPORTED,
    )
    onDispose { context.unregisterReceiver(receiver) }
  }
  CompositionLocalProvider(LocalSystemMotion provides systemMotion, content = content)
}

@Composable
fun motionEnabled(): Boolean {
  val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
  return lifecycle == Lifecycle.State.RESUMED && motionAllowed()
}

// Navigation begins while the entering destination is still STARTED.
@Composable
internal fun motionAllowed(): Boolean = LocalAppearance.current.motion && LocalSystemMotion.current
