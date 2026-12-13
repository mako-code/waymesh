// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import kotlin.random.Random

// All points use a 400 × 420 artboard. Keep the sky and terrain in a separate layer so
// drawing the route never has to redraw the trees. The animation settles completely.
@Composable
internal fun WaymeshLandscape(modifier: Modifier = Modifier) {
  val night = isSystemInDarkTheme()
  val progress = sceneClock(1390)
  val trace = remember { Path() }
  val route = remember {
    PathMeasure().apply { setPath(path("M67 264 Q101 175 194 195 Q284 215 329 138"), false) }
  }
  Box(modifier.clipToBounds()) {
    Canvas(Modifier.matchParentSize().graphicsLayer()) {
      scale(size.width / 400, size.height / 420, Offset.Zero) { terrain(night) }
    }
    Canvas(Modifier.matchParentSize()) {
      scale(size.width / 400, size.height / 420, Offset.Zero) {
        val fraction =
            FastOutSlowInEasing.transform(
                ((progress.value * 1390f - 140f) / 1250f).coerceIn(0f, 1f),
            )
        trace.reset()
        route.getSegment(0f, route.length * fraction, trace)
        drawPath(trace, Color.White.copy(alpha = .94f), style = Stroke(1.7f, cap = StrokeCap.Round))
        for (index in 0..2) {
          val stop = index * .5f
          if (fraction >= stop) {
            val center = route.getPosition(route.length * stop)
            drawCircle(Color.White.copy(alpha = .27f), 15f, center)
            drawCircle(Color.White, 8f, center)
            drawCircle(Color(0xFF087666), 4.5f, center)
          }
        }
        if (fraction < 1f) drawCircle(Color.White, 3f, route.getPosition(route.length * fraction))
      }
    }
  }
}

private fun path(data: String) = PathParser().parsePathString(data).toPath()

private fun DrawScope.terrain(night: Boolean) {
  fun tone(day: Long, dark: Long) = Color(if (night) dark else day)
  fun shape(color: Color, data: String) = drawPath(path(data), color)
  val random = Random(31)
  val sky =
      if (night) listOf(Color(0xFF062632), Color(0xFF126263), Color(0xFF72C1AD))
      else listOf(Color(0xFFB7EBE2), Color(0xFFE0F5DB), Color(0xFFFFE6A2))
  drawRect(
      Brush.verticalGradient(sky, endY = 245f),
      size = androidx.compose.ui.geometry.Size(400f, 420f),
  )
  if (night)
      repeat(62) {
        drawCircle(
            Color.White.copy(alpha = random.nextFloat() * .65f),
            .45f + random.nextFloat() * .7f,
            Offset(random.nextFloat() * 400, random.nextFloat() * 165),
        )
      }
  val sun = Offset(259f, 148f)
  val light = tone(0xFFFFC45B, 0xFFE7FFED)
  for (r in listOf(72f, 55f)) drawCircle(light.copy(alpha = .16f), r, sun)
  drawCircle(light, 37f, sun)
  val haze = Color.White.copy(alpha = if (night) .12f else .62f)
  shape(
      haze,
      "M0 114 Q22 110 44 112 Q61 100 74 111 Q101 108 114 116 H0 Z M270 164 Q290 157 307 161 Q335 150 352 162 Q378 158 400 160 V167 H270 Z",
  )
  shape(haze, "M88 144 Q105 140 119 141 Q140 127 158 142 L187 145 H88 Z")
  val distant = tone(0xFF90C9B7, 0xFF358387)
  shape(
      distant,
      "M0 176 L35 159 84 190 135 162 169 184 197 164 211 169 234 155 262 179 289 174 341 218 400 181 V302 H0Z",
  )
  shape(
      tone(0xFF59ADA0, 0xFF20666F),
      "M0 173 L31 187 53 179 68 185 102 153 126 176 142 175 205 232 0 310 Z",
  )
  shape(
      tone(0xFF378E82, 0xFF185460),
      "M0 187 L51 207 102 153 84 187 91 186 70 220 132 191 207 240 0 278Z",
  )
  shape(
      tone(0xFFDAF2D9, 0xFF89C9C4),
      "M77 177 L102 153 126 176 115 172 114 177 100 164 98 171 94 168Z",
  )
  shape(
      tone(0xFF56A797, 0xFF20686C),
      "M94 266 L167 218 209 211 236 193 253 198 308 157 341 184 373 171 400 192 V282Z",
  )
  shape(
      tone(0xFF35897B, 0xFF104D56),
      "M252 230 L287 192 308 157 341 184 373 171 400 192 V279 L167 257Z",
  )
  shape(tone(0xFFEBF5CF, 0xFFB6E9CE), "M278 179 L308 157 331 176 314 169 301 178 304 168Z")
  val river = tone(0xFF91E5C8, 0xFF409992)
  shape(river, "M0 246 H400 V420 H0Z")
  shape(tone(0xFF116759, 0xFF103F46), "M0 187 Q84 211 110 233 L196 248 136 255 0 285Z")
  shape(
      tone(0xFF1F7662, 0xFF0F464D),
      "M400 190 Q344 196 302 226 Q274 236 213 247 L275 252 245 260 400 288 Z",
  )
  repeat(55) {
    val x = random.nextFloat() * 400
    val y = 248 + random.nextFloat() * 99
    drawLine(
        Color.White.copy(alpha = random.nextFloat() * .6f),
        Offset(x, y),
        Offset(x + random.nextFloat() * 34, y),
        1.2f,
    )
  }
  val forest = tone(0xFF075244, 0xFF093338)
  shape(forest, "M0 215 Q59 244 101 271 L152 281 187 282 116 296 0 345Z")
  shape(forest, "M400 234 Q355 240 329 263 Q294 281 228 297 L256 304 208 310 400 346Z")
  val pine =
      path(
          "M0 -100 L-12 -64 -7 -66 -19 -44 -12 -47 -24 -18 -14 -21 -26 -4 -3 -9 -3 0 3 0 3 -9 24 -4 15 -21 22 -18 13 -46 18 -44 8 -67 12 -64Z",
      )
  fun trees(
      color: Color,
      count: Int,
      start: Float,
      end: Float,
      base: Float,
      slope: Float,
      height: Float,
  ) {
    repeat(count) {
      val t = random.nextFloat()
      val h = height * (.18f + random.nextFloat() * .9f) * (1.2f - t)
      translate(start + (end - start) * t, base + slope * t) {
        scale(h / 100f, h / 100f, Offset.Zero) { drawPath(pine, color) }
      }
    }
  }
  trees(forest, 95, 0f, 143f, 239f, 44f, 36f)
  trees(forest, 105, 400f, 236f, 244f, 55f, 38f)
  val near = tone(0xFF073C35, 0xFF051F27)
  shape(near, "M0 279 Q75 284 140 325 L232 369 400 397 V420 H0Z")
  shape(near, "M400 268 Q319 332 205 326 L276 344 Q295 357 215 370 L400 408Z")
  trees(near, 66, 0f, 164f, 310f, 36f, 74f)
  trees(near, 88, 400f, 265f, 304f, 37f, 81f)
  shape(tone(0xFF052F2C, 0xFF041A22), "M0 307 Q87 317 156 363 Q246 409 400 322 V420 H0Z")
  for ((x, y) in listOf(142f to 110f, 161f to 119f, 173f to 98f)) {
    translate(x, y) {
      drawPath(
          path("M-6 0 Q-2 0 0 3 Q2 -1 7 -2"),
          near,
          style = Stroke(1.45f, cap = StrokeCap.Round),
      )
    }
  }
}
