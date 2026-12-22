// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.components

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.theme.LocalAppearance
import com.tailscale.ipn.ui.theme.LocalNight
import com.tailscale.ipn.ui.theme.Palette
import com.tailscale.ipn.ui.theme.motionEnabled
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Both layers use the same viewport. Their transparent coastlines also
// preserve the silhouette when Android reduces the icon to a single tint.
@Composable
internal fun WaymeshLogo(modifier: Modifier) {
  val colors = MaterialTheme.colorScheme
  Box(modifier) {
    Icon(
        painterResource(R.drawable.waymesh_earth),
        null,
        Modifier.fillMaxSize(),
        tint = colors.primary,
    )
    Icon(
        painterResource(R.drawable.waymesh_satellite),
        null,
        Modifier.fillMaxSize(),
        tint = colors.tertiary,
    )
  }
}

@Composable
internal fun WaymeshProgress(modifier: Modifier, animate: Boolean = true) {
  val colors = MaterialTheme.colorScheme
  Box(
      modifier.progressSemantics().background(colors.surface, CircleShape),
      contentAlignment = Alignment.Center,
  ) {
    WaymeshLogo(Modifier.fillMaxSize(.64f))
    if (animate && motionEnabled()) {
      CircularProgressIndicator(Modifier.fillMaxSize(), color = colors.primary, strokeWidth = 2.dp)
    }
  }
}

@Composable
fun WaymeshWordmark(modifier: Modifier = Modifier) {
  Row(
      modifier = modifier,
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(7.dp),
  ) {
    WaymeshLogo(Modifier.size(29.dp))
    Text(
        stringResource(R.string.app_name),
        style = MaterialTheme.typography.titleLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
  }
}

internal fun Tailcfg.Node.deviceIcon() =
    when (Hostinfo.OS?.lowercase()) {
      "android",
      "ios",
      "iphone",
      "ipad" -> R.drawable.wm_phone
      "linux",
      "freebsd" -> R.drawable.wm_server
      "windows" -> R.drawable.computer
      else -> R.drawable.wm_laptop
    }

// A single unqualified resource, independent of theme and device density.
// Keep only the coordinates, never the Resources object or an Activity.
private object EarthSamples {
  @Volatile
  var loaded: GlobeSamples? = null
    private set

  @Synchronized
  fun get(resources: android.content.res.Resources): GlobeSamples =
      loaded
          ?: resources.openRawResource(R.raw.waymesh_latitudes).bufferedReader().use {
            GlobeSamples(it.readLines()).also { samples -> loaded = samples }
          }
}

// Motion is event driven. The final display list stays on screen without a timer.
@Composable
internal fun DottedEarth(modifier: Modifier, rotation: GlobeRotation) {
  val resources = androidx.compose.ui.platform.LocalResources.current
  val night = LocalNight.current
  val colors = MaterialTheme.colorScheme
  val festive = LocalAppearance.current.palette == Palette.Solstice
  val ink = colors.onSurface
  // Returning from Settings should not show a blank frame while waiting
  // for a dispatcher. Only the first decode needs a worker.
  val samples by
      produceState(EarthSamples.loaded, resources) {
        if (value == null) value = withContext(Dispatchers.Default) { EarthSamples.get(resources) }
      }
  val earth = remember(samples) { samples?.let { GlobeProjection(it) } } ?: return
  Spacer(
      modifier.drawWithCache {
        val paint =
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
              strokeCap = android.graphics.Paint.Cap.ROUND
              color = ink.toArgb()
            }
        val opacity =
            if (night) intArrayOf(100, 75, 64, 54, 151, 179, 201, 211)
            else intArrayOf(69, 63, 54, 46, 137, 156, 177, 193)
        val ocean = (if (festive) colors.tertiary else ink).toArgb()
        val land = (if (festive) colors.primary else ink).toArgb()
        val diameter =
            FloatArray(8) { i ->
              size.minDimension * .5f * (if (i < 4) .0115f else .023f) * (.58f + .14f * (i % 4))
            }
        onDrawBehind {
          earth.project(size.minDimension, -.17453f + rotation.longitude, rotation.tilt)
          val canvas = drawContext.canvas.nativeCanvas
          for (i in 0..7) {
            paint.color = if (i < 4) ocean else land
            paint.alpha = opacity[i]
            paint.strokeWidth = diameter[i]
            if (earth.sizes[i] > 0) canvas.drawPoints(earth.batches[i], 0, earth.sizes[i], paint)
          }
        }
      },
  )
}

private val anchors =
    listOf(Offset(.32f, .315f), Offset(.694f, .397f), Offset(.37f, .73f), Offset(.653f, .715f))
private val labelY = listOf(.19f, .24f, .815f, .79f)

@Composable
fun DeviceGlobe(
    modifier: Modifier = Modifier,
    nodes: List<Tailcfg.Node> = emptyList(),
    selected: String? = null,
    connected: Boolean = false,
    onDevice: (Tailcfg.Node) -> Unit = {},
    onSelf: (() -> Unit)? = null,
    seeking: Boolean = false,
) {
  val motion = motionEnabled()
  val shown = remember(nodes) { nodes.take(4) }
  // A list tap can change the selected device as Home is leaving.
  // Restoring that highlight is not a new globe gesture. Only a tap on a
  // different globe label should start a fresh turn and pulse train.
  var globeTaps by rememberSaveable { mutableIntStateOf(0) }
  val rotation = rememberGlobeRotation(motion, globeTaps, seeking)
  val phase = eventClock(4400, motion, connected && shown.any { it.Online == true }, globeTaps)
  val arrive = sceneClock(1140)
  val colors = MaterialTheme.colorScheme
  // Use measured pixel bounds rather than subcomposing an entire globe
  // inside the lazy list on the first frame of a predictive Back gesture.
  Box(
      modifier
          .fillMaxWidth()
          .heightIn(max = 286.dp)
          .aspectRatio(1.48f)
          .rotateGlobe(rotation, motion),
      contentAlignment = Alignment.Center,
  ) {
    Snowfall()
    DottedEarth(
        Modifier.fillMaxHeight(GlobeDiameterFraction)
            .aspectRatio(1f, matchHeightConstraintsFirst = true)
            .graphicsLayer {
              val f = arrive.value.stage(0f, .84f)
              rotationZ = -11f * (1 - f)
              val zoom = .72f + .28f * f
              scaleX = zoom
              scaleY = zoom
              alpha = f * (if (!connected && onSelf != null) .5f else 1f)
            },
        rotation,
    )
    if (onSelf != null) {
      Spacer(
          Modifier.matchParentSize().graphicsLayer().drawWithCache {
            val center = Offset(size.width / 2, size.height / 2)
            val paths = shown.mapIndexed { i, _ ->
              val end = Offset(anchors[i].x * size.width, anchors[i].y * size.height)
              val p =
                  Path().apply {
                    moveTo(center.x, center.y)
                    quadraticTo(
                        (center.x + end.x) / 2 + (if (i % 2 == 0) -1 else 1) * size.width * .034f,
                        (center.y + end.y) / 2 - size.height * .087f,
                        end.x,
                        end.y,
                    )
                  }
              PathMeasure().apply { setPath(p, false) } to end
            }
            val line = Path()
            val halo = Stroke(4.dp.toPx(), cap = StrokeCap.Round)
            val fine = Stroke(1.3.dp.toPx(), cap = StrokeCap.Round)
            val bold = Stroke(1.85.dp.toPx(), cap = StrokeCap.Round)
            onDrawBehind {
              val t = arrive.value
              paths.forEachIndexed { i, (curve, end) ->
                val hot = shown[i].StableID == selected
                val online = connected && shown[i].Online == true
                val ink = if (hot && online) colors.primary else colors.onSurfaceVariant
                val lead =
                    Offset(size.width * if (i % 2 == 0) .11f else .89f, size.height * labelY[i])
                val leadIn = t.stage(.31f + i * .078f, .34f)
                drawLine(ink.copy(alpha = .65f), end, end + (lead - end) * leadIn, 1.dp.toPx())
                if (online) {
                  val extend = t.stage(.13f + i * .082f, .49f)
                  line.reset()
                  curve.getSegment(0f, curve.length * extend, line)
                  drawPath(line, colors.background.copy(alpha = .84f), style = halo)
                  drawPath(line, ink, style = if (hot) bold else fine)
                }
                val point = t.stage(.26f + i * .078f, .34f)
                if (hot) drawCircle(ink.copy(alpha = .18f), 12.dp.toPx() * point, end)
                drawCircle(colors.background, 7.dp.toPx() * point, end)
                drawCircle(ink, (if (hot) 5.6.dp else 4.dp).toPx() * point, end)
                drawCircle(colors.background, (if (online) 1.55.dp else 2.5.dp).toPx() * point, end)
              }
            }
          },
      )
      // Animate only tiny layers along the same quadratic curves. Once drawn, the
      // routes and globe stay in their display lists for the entire pulse train.
      if (connected && motion)
          shown.forEachIndexed { i, node ->
            if (node.Online == true) {
              Box(
                  Modifier.pulseAlongRoute(i, phase, node.StableID == selected)
                      .size(12.dp)
                      .background(colors.primary.copy(alpha = .17f), CircleShape)
                      .padding(3.dp)
                      .background(colors.primary, CircleShape)
                      .padding(2.dp)
                      .background(colors.surface, CircleShape),
              )
            }
          }
      Surface(
          onClick = onSelf,
          shape = CircleShape,
          color = colors.onSurface,
          contentColor = colors.surface,
          modifier =
              Modifier.size(40.dp).graphicsLayer {
                val p = (arrive.value - .1f) / .36f
                scaleX = popScale(p)
                scaleY = scaleX
                alpha = (p * 3).coerceIn(0f, 1f)
              },
          border = androidx.compose.foundation.BorderStroke(2.dp, colors.background),
      ) {
        Icon(
            painterResource(R.drawable.wm_phone),
            stringResource(R.string.wm_this_device),
            Modifier.padding(9.dp),
        )
      }
      shown.forEachIndexed { i, node ->
        val picked = selected == node.StableID
        val strong = picked && node.Online == true && connected
        val ink =
            when {
              strong -> colors.onPrimary
              picked -> colors.onPrimaryContainer
              node.Online == true -> colors.onSurface
              else -> colors.onSurfaceVariant
            }
        Box(
            Modifier.align(
                    if (i % 2 == 0) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight,
                )
                .layout { child, bounds ->
                  val label =
                      child.measure(bounds.copy(maxWidth = (bounds.maxWidth * .34f).roundToInt()))
                  val dy = (bounds.maxHeight * (labelY[i] - .5f)).roundToInt()
                  layout(label.width, label.height) { label.place(0, dy) }
                }
                .heightIn(min = 48.dp),
            contentAlignment = Alignment.Center,
        ) {
          Surface(
              onClick = {
                if (selected != node.StableID) globeTaps++
                onDevice(node)
              },
              modifier =
                  Modifier.semantics { this.selected = picked }
                      .graphicsLayer {
                        val p = arrive.value.stage(.36f + i * .077f, .36f)
                        val focus = if (strong) (phase.value * 10).coerceAtMost(1f) else 1f
                        alpha = p
                        translationY = (1 - p) * 9.dp.toPx()
                        scaleX = popScale(focus)
                        scaleY = scaleX
                      },
              shape = CircleShape,
              color =
                  when {
                    strong -> colors.primary
                    picked -> colors.primaryContainer
                    else -> colors.surface
                  },
              contentColor = ink,
              shadowElevation = 1.dp,
          ) {
            Row(
                Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
              Icon(painterResource(node.deviceIcon()), null, Modifier.size(15.dp))
              Text(
                  node.displayName,
                  fontSize = 12.sp,
                  lineHeight = 16.sp,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }
    }
  }
}

// Position only the six-dp pulse layer on each tick. The route and label
// share the same absolute coordinate system even in right-to-left layouts.
private fun Modifier.pulseAlongRoute(index: Int, phase: State<Float>, selected: Boolean) =
    layout { child, bounds ->
      val pulse = child.measure(bounds)
      val x = bounds.maxWidth * (anchors[index].x - .5f)
      val y = bounds.maxHeight * (anchors[index].y - .5f)
      val bx = bounds.maxWidth * (if (index % 2 == 0) -.034f else .034f)
      val by = bounds.maxHeight * -.087f
      layout(pulse.width, pulse.height) {
        pulse.placeWithLayer(0, 0) {
          val progress = phase.value * 3.85f - .42f - index * .11f
          val u = progress.coerceAtLeast(0f) % 1f
          alpha = if (progress in 0f..3f) min(1f, min(u, 1 - u) * 7f) else 0f
          // A gentle crest halfway along the route, fading before each endpoint.
          val crest = 4f * u * (1f - u)
          scaleX = if (selected) .86f + .62f * crest else .72f + .24f * crest
          scaleY = scaleX
          translationX = x * u + 2f * (1 - u) * u * bx
          translationY = y * u + 2f * (1 - u) * u * by
        }
      }
    }

internal val LocalPeerTransition =
    compositionLocalOf<Pair<SharedTransitionScope, AnimatedVisibilityScope>?> { null }

// Match only the glyph. The badge, online dot and page stay at their own
// coordinates. With no corresponding row, Compose simply fades the page.
@Composable
internal fun Modifier.sharedDevice(id: String?): Modifier {
  if (id.isNullOrBlank()) return this
  val (layout, visibility) = LocalPeerTransition.current ?: return this
  if (!com.tailscale.ipn.ui.theme.motionAllowed()) return this
  return with(layout) {
    this@sharedDevice.sharedElement(
        rememberSharedContentState("device:$id"),
        animatedVisibilityScope = visibility,
        boundsTransform = { _, _ -> tween(220, easing = WaymeshGlide) },
    )
  }
}

@Composable
fun NetworkHero(icon: Int, modifier: Modifier = Modifier, deviceId: String? = null) {
  val phase = sceneClock(3450)
  val festive =
      icon == R.drawable.waymesh_mark && LocalAppearance.current.palette == Palette.Solstice
  val colors = MaterialTheme.colorScheme
  Box(modifier.fillMaxWidth().height(146.dp), contentAlignment = Alignment.Center) {
    if (icon == R.drawable.waymesh_mark) Snowfall()
    // Sample the same moving curves for both the dotted strands and their travelling highlights.
    Spacer(
        Modifier.matchParentSize().graphicsLayer().drawWithCache {
          val n = (size.width / 6.dp.toPx()).toInt().coerceIn(24, 128)
          val points = FloatArray(2 * (n + 1))
          // Factor the wave into depth, sine and cosine terms. The horizontal
          // coordinates and per-column weights don't change with time.
          val depthWeight = FloatArray(n + 1)
          val sineWeight = FloatArray(n + 1)
          val cosineWeight = FloatArray(n + 1)
          for (j in 0..n) {
            val x = j.toFloat() / n
            val v = abs(2f * x - 1f)
            val direction = if (x < .5f) -1f else 1f
            val bend = v * (1f - v)
            points[j * 2] = size.width * x
            depthWeight[j] = size.height * (.36f * v + 3.1f * .4f * bend * direction)
            sineWeight[j] = size.height * .085f * (v * direction + 1.4f * bend)
            cosineWeight[j] = size.height * .12f * 3.1f * bend * direction
          }
          val paint =
              android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeWidth = 1.65.dp.toPx()
              }
          val base = colors.onSurfaceVariant.copy(alpha = .32f).toArgb()
          val accent = colors.primary.copy(alpha = .68f).toArgb()
          val gold = colors.tertiary.copy(alpha = .8f).toArgb()
          val berry = colors.secondary.copy(alpha = .8f).toArgb()
          onDrawBehind {
            val t = phase.value
            val w = size.width
            val middle = size.height * .5f
            val canvas = drawContext.canvas.nativeCanvas
            for (i in 0..18) {
              val depth = (i - 9) / 9f
              val a = 2f * PI.toFloat() * t + i * .12f
              val sine = sin(a)
              val cosine = cos(a)
              for (j in 0..n) {
                points[j * 2 + 1] =
                    middle +
                        depthWeight[j] * depth +
                        sineWeight[j] * sine +
                        cosineWeight[j] * cosine
              }
              paint.color =
                  when {
                    i == 9 -> accent
                    festive && i == 3 -> berry
                    festive && i == 15 -> gold
                    else -> base
                  }
              canvas.drawPoints(points, paint)
              if (i % 6 == 3 && t < 1f) {
                val p = (t * 2.35f - i * .019f).coerceIn(0f, 2f) % 1f
                val x = p * n
                val left = x.toInt().coerceAtMost(n - 1)
                val y =
                    points[2 * left + 1] +
                        (x - left) * (points[2 * left + 3] - points[2 * left + 1])
                drawCircle(
                    (if (festive) Color(paint.color) else colors.primary).copy(
                        alpha = min(1f, 10f * min(p, 1f - p)),
                    ),
                    2.1.dp.toPx(),
                    Offset(w * p, y),
                )
              }
            }
          }
        },
    )
    Surface(
        modifier =
            if (deviceId != null) Modifier.size(82.dp)
            else
                Modifier.size(82.dp).graphicsLayer {
                  scaleX = popScale((phase.value - .024f) * 8.4f)
                  scaleY = scaleX
                },
        shape = RoundedCornerShape(26.dp),
        color = colors.surface,
        shadowElevation = 1.dp,
    ) {
      Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (icon == R.drawable.waymesh_mark) WaymeshLogo(Modifier.size(54.dp))
        else
            Icon(
                painterResource(icon),
                null,
                Modifier.sharedDevice(deviceId).size(42.dp),
                tint = colors.primary,
            )
      }
    }
  }
}

@Composable
fun RouteDiagram(stations: List<Pair<Int, String>>, active: Boolean = true) {
  val colors = MaterialTheme.colorScheme
  val scene = sceneClock(820)
  if (stations.isEmpty()) return
  val flow = eventClock(3200, motionEnabled(), active, stations)
  Box(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
    Spacer(
        Modifier.fillMaxWidth().height(55.dp).graphicsLayer().drawWithCache {
          val start = Offset(size.width / (2 * stations.size), size.height / 2f)
          val end = Offset(size.width - start.x, size.height / 2f)
          val dash = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 5.dp.toPx()))
          onDrawBehind {
            drawLine(colors.outline, start, end, 1.5.dp.toPx(), pathEffect = dash)
            if (flow.value < 1f)
                drawCircle(
                    colors.primary,
                    3.dp.toPx(),
                    Offset(start.x + (end.x - start.x) * (flow.value * 2 % 1), size.height / 2f),
                )
          }
        },
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      stations.forEachIndexed { index, (icon, label) ->
        Column(
            Modifier.weight(1f).liftIn(scene, .09f + index * .094f, 22),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          Surface(
              Modifier.size(55.dp),
              shape = RoundedCornerShape(18.dp),
              color = if (index == 1 && active) colors.primaryContainer else colors.surface,
              border = BorderStroke(1.dp, colors.outlineVariant),
          ) {
            Icon(
                painterResource(icon),
                null,
                Modifier.padding(14.dp),
                tint = if (index == 1 && active) colors.primary else colors.onSurface,
            )
          }
          Text(
              label,
              Modifier.padding(top = 6.dp),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              style = MaterialTheme.typography.bodySmall,
          )
        }
      }
    }
  }
}
