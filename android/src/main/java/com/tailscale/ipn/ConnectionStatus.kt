// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn

// Track the underlying session even while the user has the timer disabled.
// Pref changes and updates to exit-node names must not reset elapsed time.
internal fun connectionStart(previous: Long?, state: Ipn.State, active: Boolean, now: Long): Long? =
    if (active && state == Ipn.State.Running) previous ?: now else null

// Null while the engine has not reported yet. Keep the stored answer then, because a service
// restart
// after process death reads it before the first real state arrives.
internal fun ableToStartVpn(state: Ipn.State): Boolean? =
    if (state == Ipn.State.NoState) null else state > Ipn.State.NeedsMachineAuth

internal enum class StatusUpdate {
  None,
  Clear,
  Approval,
  Approved,
  Starting,
  Connected,
}

// The engine can run without anything starting a tunnel. Only a requested one is "Starting".
internal fun statusUpdate(
    state: Ipn.State,
    active: Boolean,
    requested: Boolean,
    awaitingApproval: Boolean,
): StatusUpdate =
    when (state) {
      Ipn.State.NoState,
      Ipn.State.Stopping -> StatusUpdate.None
      Ipn.State.InUseOtherUser,
      Ipn.State.NeedsLogin,
      Ipn.State.Stopped -> StatusUpdate.Clear
      Ipn.State.NeedsMachineAuth -> StatusUpdate.Approval
      Ipn.State.Starting,
      Ipn.State.Running ->
          when {
            active && state == Ipn.State.Running -> StatusUpdate.Connected
            active || requested -> StatusUpdate.Starting
            awaitingApproval && state == Ipn.State.Running -> StatusUpdate.Approved
            awaitingApproval -> StatusUpdate.None
            else -> StatusUpdate.Clear
          }
    }

internal enum class StatusOption(val preference: String) {
  Timer("liveStatus"),
  Chip("statusChip"),
}

// The timer and the chip are separate choices. An existing timer preference
// must never silently opt a user into a promoted notification.
internal data class ConnectionDisplay(val timer: Boolean = false, val chip: Boolean = false) {
  fun withOption(option: StatusOption, enabled: Boolean) =
      when (option) {
        StatusOption.Chip -> copy(chip = enabled)
        StatusOption.Timer -> copy(timer = enabled)
      }

  fun forSession(
      since: Long?,
      supportsChip: Boolean,
      dismissedSession: Long? = null,
  ): ConnectionDisplay =
      if (since == null || since == dismissedSession) ConnectionDisplay()
      else copy(chip = chip && supportsChip)
}
