// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.tailscale.ipn.R

sealed class ConnectionMode {
  class NotConnected : ConnectionMode()

  class Derp(val relayName: String) : ConnectionMode()

  class Direct : ConnectionMode()

  class PeerRelay : ConnectionMode()

  @Composable
  fun titleString(): String {
    return when (this) {
      is NotConnected -> stringResource(id = R.string.not_connected)
      is Derp -> stringResource(R.string.relayed_connection, relayName)
      is Direct -> stringResource(R.string.direct_connection)
      is PeerRelay -> stringResource(R.string.peer_relayed_connection)
    }
  }
}
