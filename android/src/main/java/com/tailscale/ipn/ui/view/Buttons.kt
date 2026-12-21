// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.ui.theme.link

@Composable
fun PrimaryActionButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
  Button(
      onClick = onClick,
      enabled = enabled,
      contentPadding = PaddingValues(vertical = 12.dp),
      modifier = Modifier.fillMaxWidth(),
      content = content,
  )
}

// openUri throws on a malformed address or a device without a browser.
@Composable
internal fun rememberUrlOpener(): (String) -> Unit {
  val handler = LocalUriHandler.current
  val failure = rememberLaunchFailure()
  return { url -> runCatching { handler.openUri(url) }.onFailure { failure() } }
}

@Composable
fun OpenURLButton(title: String, url: String) {
  val open = rememberUrlOpener()

  LinkButton(title) { open(url) }
}

@Composable
internal fun LinkButton(title: String, onClick: () -> Unit) {
  TextButton(onClick = onClick) {
    Text(
        title,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.link,
        textDecoration = TextDecoration.Underline,
    )
  }
}
