// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import com.tailscale.ipn.ui.model.Ipn.State

internal enum class SetupStep(val progress: Int) {
  Welcome(0),
  Permission(1),
  SignIn(2),
  Approval(2),
  Connecting(2),
  Paused(2),
  Ready(3),
}

// Save only whether the person started. Re-read authorization, approval and the actual
// tunnel on each resume. A server session can be valid while the VPN is still down.
internal fun setupStep(
    started: Boolean,
    prepared: Boolean,
    state: State,
    active: Boolean,
    signedIn: Boolean,
    otherVpn: Boolean = false,
): SetupStep =
    when {
      state == State.NeedsMachineAuth -> SetupStep.Approval
      state == State.Running && active -> SetupStep.Ready
      !started -> SetupStep.Welcome
      !prepared -> SetupStep.Permission
      state == State.Stopped && signedIn -> SetupStep.Paused
      // Nothing connects on its own while another VPN is active.
      state == State.Running && otherVpn -> SetupStep.Paused
      state == State.Starting || state == State.Running || state == State.Stopping ->
          SetupStep.Connecting
      else -> SetupStep.SignIn
    }
