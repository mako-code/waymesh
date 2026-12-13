// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.*
import com.tailscale.ipn.ui.components.Snowfall
import com.tailscale.ipn.ui.theme.motionAllowed
import com.tailscale.ipn.ui.theme.motionEnabled
import kotlin.math.*

// One persistent earth, with a far and a near arc. The near arc has its own layer
// so a travelling node doesn't need to re-project the earth or remeasure the page.
@Composable
internal fun SetupGlobe(step: SetupStep, busy: Boolean) {
  val colors = MaterialTheme.colorScheme
  val motion = motionAllowed()
  val resumed = motionEnabled()
  val arrival = sceneClock(1000)
  val turn = rememberGlobeRotation(resumed, step.ordinal, busy)
  val sweep = eventClock(2700, resumed, true, step to busy)
  val tilt =
      animateFloatAsState(
          when (step) {
            SetupStep.Welcome -> -23f
            SetupStep.Permission -> 17f
            SetupStep.SignIn -> -14f
            SetupStep.Approval -> 8f
            SetupStep.Ready -> -28f
            else -> -5f
          },
          tween(if (motion) 880 else 0, easing = WaymeshGlide),
          label = "Orbit inclination",
      )
  val icon =
      when (step) {
        SetupStep.Permission,
        SetupStep.Approval -> R.drawable.wm_shield
        SetupStep.SignIn -> R.drawable.wm_phone
        SetupStep.Ready -> R.drawable.check_circle
        else -> null
      }
  val density =
      animateFloatAsState(
          if (icon == null) .94f else .62f,
          tween(if (motion) 420 else 0),
          label = "Globe contrast",
      )
  val scale =
      animateFloatAsState(
          if (icon != null) .88f else 1f,
          tween(if (motion) 660 else 0, easing = WaymeshEase),
          label = "Earth scale",
      )
  Box(
      Modifier.widthIn(max = 394.dp)
          .fillMaxWidth()
          .aspectRatio(1.34f)
          .rotateGlobe(turn, motion)
          .graphicsLayer {
            val p = arrival.value.stage(0f, .88f)
            scaleX = (.8f + .2f * p) * scale.value
            scaleY = scaleX
            alpha = p
          },
      contentAlignment = Alignment.Center,
  ) {
    Snowfall()
    val ring = Modifier.matchParentSize().graphicsLayer { rotationZ = tilt.value }
    Spacer(
        ring.drawWithCache {
          val radius = size.height * GlobeDiameterFraction * .5f
          val halo =
              Brush.radialGradient(
                  listOf(colors.primary.copy(alpha = .14f), Color.Transparent),
                  radius = radius * 1.42f,
              )
          val pos = Offset(size.width * .047f, size.height * .326f)
          val orbit = Size(size.width * .906f, size.height * .348f)
          val line = Stroke(1.dp.toPx())
          onDrawBehind {
            drawArc(colors.primary.copy(alpha = .43f), 180f, 180f, false, pos, orbit, style = line)
            drawCircle(colors.background, radius)
            drawCircle(halo, radius * 1.4f)
            drawCircle(colors.primary.copy(.12f), radius + 1.dp.toPx(), style = line)
          }
        },
    )
    DottedEarth(
        Modifier.fillMaxHeight(GlobeDiameterFraction)
            .aspectRatio(1f, matchHeightConstraintsFirst = true)
            .graphicsLayer { alpha = density.value },
        turn,
    )
    Spacer(
        ring.drawWithCache {
          val pos = Offset(size.width * .047f, size.height * .326f)
          val orbit = Size(size.width * .906f, size.height * .348f)
          val edge =
              Brush.horizontalGradient(
                  listOf(colors.primary.copy(.55f), colors.primary, colors.primary.copy(.68f)),
              )
          val stroke = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round)
          val shadow = Stroke(3.6.dp.toPx(), cap = StrokeCap.Round)
          val dot = 4.dp.toPx()
          onDrawBehind {
            val span = arrival.value.stage(.10f, .77f) * 180f
            drawArc(colors.background.copy(.82f), 180f, -span, false, pos, orbit, style = shadow)
            drawArc(edge, 180f, -span, false, pos, orbit, style = stroke)
            val time = sweep.value
            for (i in 0..2) {
              val start = i * .12f
              val progress = ((time - start) / .76f).coerceIn(0f, 1f)
              val angle = PI * (1f - FastOutSlowInEasing.transform(progress))
              val at =
                  center +
                      Offset(
                          cos(angle).toFloat() * orbit.width / 2,
                          sin(angle).toFloat() * orbit.height / 2,
                      )
              val strength = sin(progress * PI).toFloat()
              if (i > 0 && strength < .002f) continue
              val r = dot * (if (i == 0) 1f else strength * .64f)
              drawCircle(colors.primary.copy(.18f), r * (2f + strength), at)
              drawCircle(colors.background, r * 1.45f, at)
              drawCircle(colors.primary, r, at)
            }
            drawCircle(colors.primary.copy(.16f), dot * 2.4f, Offset(pos.x, center.y))
            drawCircle(colors.primary, dot, Offset(pos.x, center.y))
          }
        },
    )
    if (icon != null)
        key(icon) {
          val appear = sceneClock(640)
          Box(
              Modifier.size(76.dp)
                  .graphicsLayer {
                    val t = appear.value
                    alpha = (t * 3f).coerceAtMost(1f)
                    scaleX = popScale(t)
                    scaleY = scaleX
                  }
                  .drawWithCache {
                    val border = Stroke(1.dp.toPx())
                    onDrawBehind {
                      val r = size.minDimension / 2
                      val t = appear.value
                      drawCircle(colors.primary.copy(.48f * (1 - t)), r * (1 + t), style = border)
                      drawCircle(colors.background, r)
                      drawCircle(colors.primary, r - 3.dp.toPx())
                    }
                  },
              contentAlignment = Alignment.Center,
          ) {
            Icon(painterResource(icon), null, Modifier.size(36.dp), tint = colors.onPrimary)
          }
        }
  }
}
