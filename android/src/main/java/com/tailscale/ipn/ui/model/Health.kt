// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.model

import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import com.tailscale.ipn.ui.theme.onWarningContainer
import com.tailscale.ipn.ui.theme.warningContainer
import kotlinx.serialization.Serializable

class Health {
  @Serializable
  data class State(
      // WarnableCode -> UnhealthyState or null
      var Warnings: Map<String, UnhealthyState?>? = null,
  )

  @Serializable
  data class UnhealthyState(
      var WarnableCode: String,
      var Severity: Severity,
      var Title: String,
      var Text: String,
      var BrokenSince: String? = null,
      var Args: Map<String, String>? = null,
      var ImpactsConnectivity: Boolean? = false,
      var DependsOn: List<String>? = null, // an array of WarnableCodes this depends on
  ) : Comparable<UnhealthyState> {
    fun hiddenByDependencies(currentWarnableCodes: Set<String>): Boolean {
      return this.DependsOn?.let {
        it.any { depWarnableCode -> currentWarnableCodes.contains(depWarnableCode) }
      } == true
    }

    /** Hydrated value copied to the clipboard for debugging. */
    val clipboardText: String
      get() = "$WarnableCode: $Title" + if (Text.isNotEmpty()) "\n$Text" else ""

    override fun compareTo(other: UnhealthyState): Int {
      // Compare by severity first
      val severityComparison = other.Severity.compareTo(Severity)
      if (severityComparison != 0) {
        return severityComparison
      }

      // If severities are equal, connectivity impacting issues first
      val connectivityComparison =
          (other.ImpactsConnectivity ?: false).compareTo(ImpactsConnectivity ?: false)
      if (connectivityComparison != 0) {
        return connectivityComparison
      }

      // Otherwise, alphabetical by WarnableCode
      return WarnableCode.compareTo(other.WarnableCode)
    }
  }

  @Serializable
  enum class Severity : Comparable<Severity> {
    low,
    medium,
    high;

    @Composable
    fun listItemColors(): ListItemColors {
      val scheme = MaterialTheme.colorScheme
      val (background, foreground) =
          when (this) {
            low -> scheme.surface to scheme.onSurface
            medium -> scheme.warningContainer to scheme.onWarningContainer
            high -> scheme.errorContainer to scheme.onErrorContainer
          }
      return ListItemDefaults.colors(
          containerColor = background,
          headlineColor = foreground,
          supportingColor = foreground,
      )
    }
  }
}
