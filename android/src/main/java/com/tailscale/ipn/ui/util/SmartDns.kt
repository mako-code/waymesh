// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import com.tailscale.ipn.ui.model.Tailcfg

// Only match names advertised by visible nodes. No platform DNS, display
// aliases, substring matches or fallback to a different network.
internal fun deviceHost(input: String): String? {
  val text = input.trim()
  if (text.isEmpty() || text.length > 260) return null
  val host = text.substringBefore(':').removeSuffix(".")
  if (':' in text) {
    val port = text.substringAfter(':')
    if (port.any { it !in '0'..'9' } || port.toIntOrNull() !in 1..65535) return null
  }
  if (host.length !in 1..253 || host.all { it == '.' || it.isDigit() }) return null
  if (
      host.split('.').any { label ->
        label.length !in 1..63 ||
            label.startsWith('-') ||
            label.endsWith('-') ||
            label.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it != '-' }
      }
  )
      return null
  return host.lowercase()
}

internal fun resolveDeviceNames(groups: List<PeerSet>, query: String): List<Tailcfg.Node> {
  val host = deviceHost(query) ?: return emptyList()
  val short = '.' !in host
  return groups
      .asSequence()
      .flatMap { it.nodes.asSequence() }
      .filter { node ->
        val name = node.nameWithoutTrailingDot
        node.StableID.isNotBlank() &&
            !node.Addresses.isNullOrEmpty() &&
            (name.equals(host, true) || (short && name.substringBefore('.').equals(host, true)))
      }
      .distinctBy { it.StableID }
      .toList()
}
