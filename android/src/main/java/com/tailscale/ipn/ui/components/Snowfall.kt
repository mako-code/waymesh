// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.ui.theme.LocalAppearance
import com.tailscale.ipn.ui.theme.LocalNight
import com.tailscale.ipn.ui.theme.Palette
import com.tailscale.ipn.ui.theme.motionEnabled
import kotlin.math.*
import kotlin.random.Random

/** Decorative only. A single animation on its own layer leaves the globe and controls cached. */
@Composable
internal fun BoxScope.Snowfall() {
  val settings = LocalAppearance.current
  if (settings.palette != Palette.Solstice || !settings.snowfall) return
  val moving = motionEnabled()
  val drift = remember { Animatable(0f) }
  LaunchedEffect(moving) {
    if (moving && drift.value < 1f) drift.animateTo(1f, tween(9400, easing = LinearOutSlowInEasing))
  }
  val c = MaterialTheme.colorScheme
  val frost = if (LocalNight.current) c.onSurface else c.primary
  Spacer(
      Modifier.matchParentSize().graphicsLayer().drawWithCache {
        val random = Random(31)
        val count = if (size.height < 155.dp.toPx()) 24 else 42
        val particles = List(count) { Offset(random.nextFloat(), random.nextFloat()) }
        val wave = 7.dp.toPx()
        val stroke = .9.dp.toPx()
        val arms =
            List(3) {
              val a = it * PI / 3
              Offset(cos(a).toFloat(), sin(a).toFloat())
            }
        onDrawBehind {
          val phase = drift.value
          for (i in particles.indices) {
            val pos = particles[i]
            val depth = (i % 7) / 6f
            val y = (pos.y + phase * (.32f + depth * .49f)) % 1f
            val x = pos.x * size.width + sin(phase * 5 + i) * wave
            val edge = min(1f, min(y, 1 - y) * 9)
            val center = Offset(x, y * size.height)
            if (i % 6 == 0) {
              val tint =
                  when (i % 18) {
                    0 -> c.tertiary
                    6 -> c.secondary
                    else -> frost
                  }
              val color = tint.copy(alpha = .88f * edge)
              for (arm in arms) {
                val vector = arm * (wave * .56f)
                drawLine(color, center - vector, center + vector, stroke, StrokeCap.Round)
              }
            } else if (i % 5 == 1) {
              val tint = if (i % 2 == 0) c.secondary else c.tertiary
              drawCircle(tint.copy(alpha = .16f * edge), stroke * 4.8f, center)
              drawCircle(tint.copy(alpha = .94f * edge), stroke * 2.1f, center)
            } else
                drawCircle(
                    frost.copy(alpha = (.18f + .36f * depth) * edge),
                    stroke * (.8f + depth),
                    center,
                )
          }
        }
      },
  )
}
