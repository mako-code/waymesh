// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.*
import com.tailscale.ipn.ui.theme.motionEnabled
import com.tailscale.ipn.ui.util.ConnectionMode
import com.tailscale.ipn.ui.viewModel.PING_PROBE_COUNT
import com.tailscale.ipn.ui.viewModel.PingViewModel

@Composable
fun PingView(model: PingViewModel) {
  val node by model.peer.collectAsStateWithLifecycle()
  val peer = node ?: return
  val running by model.running.collectAsStateWithLifecycle()
  LifecycleStartEffect(model) { onStopOrDispose { model.stopProbing() } }
  Column(
      Modifier.fillMaxWidth()
          .navigationBarsPadding()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 20.dp, vertical = 18.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Text(
        stringResource(R.string.pinging_node_name, peer.displayName),
        style = MaterialTheme.typography.titleLarge,
    )
    RouteDiagram(
        listOf(
            R.drawable.wm_phone to stringResource(R.string.wm_this_device),
            peer.deviceIcon() to peer.displayName,
        ),
        running,
    )
    PingMeasurements(model)
    FilledTonalButton(
        onClick = { if (running) model.stopProbing() else model.startPing(peer) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
    ) {
      Text(stringResource(if (running) R.string.stop else R.string.wm_again))
    }
  }
}

// A reply updates only this panel. The diagram, controls and scrolling
// container stay composed for the duration of a probe series.
@Composable
private fun PingMeasurements(model: PingViewModel) {
  val values by model.latencyValues.collectAsStateWithLifecycle()
  val error by model.errorMessage.collectAsStateWithLifecycle()
  val mode by model.connectionMode.collectAsStateWithLifecycle()
  val animate = motionEnabled()
  Panel {
    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
      // Keep a line for the route so the first reply doesn't move the sheet
      // while it is still animating into place.
      Text(
          if (mode is ConnectionMode.NotConnected) stringResource(R.string.wm_connection)
          else mode.titleString(),
          color = MaterialTheme.colorScheme.primary,
      )
      PingChart(values, animate)
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Metric(
            R.string.wm_latest,
            values.lastOrNull()?.let { "%.1f ms".format(it) } ?: "—",
            animate,
        )
        Metric(
            R.string.wm_average,
            if (values.isEmpty()) "—" else "%.1f ms".format(values.average()),
            animate,
        )
        Metric(R.string.wm_replies, values.size.toString(), animate)
      }
      if (error != null) Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
    }
  }
}

@Composable
private fun Metric(id: Int, value: String, animate: Boolean) {
  Column {
    Text(
        stringResource(id),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // Animate opacity only. Animating each metric's width forces the other
    // columns and the sheet to be measured on every frame of every reply.
    if (animate) {
      Crossfade(value, animationSpec = tween(220), label = "Ping measurement") {
        Text(it, style = MaterialTheme.typography.titleMedium)
      }
    } else Text(value, style = MaterialTheme.typography.titleMedium)
  }
}

// Bounded to one probe series. No chart engine, axes layout, scrolling or synthetic samples.
@Composable
private fun PingChart(values: List<Double>, animate: Boolean) {
  val colors = MaterialTheme.colorScheme
  val stroke = colors.primary
  val shade =
      remember(stroke) {
        Brush.verticalGradient(listOf(stroke.copy(alpha = .2f), Color.Transparent))
      }
  // Discard the previous run's animation at reset. Otherwise the next
  // series can briefly draw backwards from the last probe's position.
  val index =
      if (animate && values.isNotEmpty())
          animateFloatAsState(values.lastIndex.toFloat(), tween(320), label = "New reply")
      else null
  val max = remember(values) { (values.maxOrNull() ?: 1.0).coerceAtLeast(1.0) * 1.15 }
  val path = remember { Path() }
  val density = LocalDensity.current
  val line = remember(density) { with(density) { Stroke(2.dp.toPx(), cap = StrokeCap.Round) } }
  Canvas(Modifier.fillMaxWidth().height(104.dp).graphicsLayer()) {
    repeat(3) {
      val y = size.height * (it + .5f) / 3
      drawLine(colors.outlineVariant, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
    }
    if (values.isEmpty()) return@Canvas
    fun y(i: Int) = size.height * (1 - values[i] / max).toFloat()
    path.reset()
    path.moveTo(0f, y(0))
    // Keep the spacing fixed as replies arrive, even if the series stops early.
    val dx = size.width / (PING_PROBE_COUNT - 1)
    val pos = index?.value?.coerceIn(0f, values.lastIndex.toFloat()) ?: values.lastIndex.toFloat()
    val end = pos.toInt()
    for (i in 1..end) path.lineTo(i * dx, y(i))
    val lastY = y(end) + (y((end + 1).coerceAtMost(values.lastIndex)) - y(end)) * (pos - end)
    path.lineTo(pos * dx, lastY)
    drawPath(path, stroke, style = line)
    path.lineTo(pos * dx, size.height)
    path.lineTo(0f, size.height)
    path.close()
    drawPath(path, shade)
    drawCircle(stroke, 4.dp.toPx(), Offset(pos * dx, lastY))
  }
}
