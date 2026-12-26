// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import androidx.core.net.toUri

/** Converts a SAF URI string to a more human-friendly folder display name. */
fun friendlyDirName(uriStr: String): String {
  val uri = uriStr.toUri()
  val segment = uri.lastPathSegment ?: return uriStr
  return friendlyTreeName(uri.authority, segment)
}

internal fun friendlyTreeName(authority: String?, id: String): String {
  // Tree IDs are provider-specific. Even a storage volume ID can't distinguish USB from SD.
  if (authority != "com.android.externalstorage.documents" || ':' !in id) return id
  val volume = id.substringBefore(':')
  val label = if (volume == "primary") "Internal storage" else volume
  val folder = id.substringAfter(':')
  return if (folder.isEmpty()) label else "$label › $folder"
}
