// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import androidx.annotation.PluralsRes
import com.tailscale.ipn.R
import com.tailscale.ipn.util.TSLog
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Date

object TimeUtil {
  val TAG = "TimeUtil"

  fun keyExpiryFromGoTime(goTime: String?): ComposableStringFormatter {

    val time = goTime ?: return ComposableStringFormatter(R.string.empty)
    val expTime = epochMillisFromGoTime(time)
    val now = Instant.now().toEpochMilli()

    return expiryLabel(expTime - now)
  }

  // Null if control never reported a time, which Go encodes as year 1. Clocks can differ, so a
  // time slightly ahead of this phone still reads as past.
  fun lastSeenLabel(goTime: String?, now: Long = Instant.now().toEpochMilli()) =
      goTime
          ?.let { runCatching { epochMillisFromGoTime(it) }.getOrNull() }
          ?.takeIf { it > 0 }
          ?.let { expiryLabel(minOf(it - now, -1)) }

  internal fun expiryLabel(deltaMillis: Long): ComposableStringFormatter {
    val past = deltaMillis < 0
    val seconds = Duration.ofMillis(deltaMillis).abs().seconds
    fun units(@PluralsRes ago: Int, @PluralsRes future: Int, unit: Long) =
        ComposableStringFormatter(
            quantity =
                ComposableStringFormatter.Quantity(
                    if (past) ago else future,
                    (seconds / unit).toInt(),
                ),
        )
    return when {
      seconds < 60 ->
          ComposableStringFormatter(
              if (past) R.string.ago_under_a_minute else R.string.in_under_a_minute,
          )
      seconds < 3600 -> units(R.plurals.ago_x_minutes, R.plurals.in_x_minutes, 60)
      seconds < 86400 -> units(R.plurals.ago_x_hours, R.plurals.in_x_hours, 3600)
      seconds < 2592000 -> units(R.plurals.ago_x_days, R.plurals.in_x_days, 86400)
      seconds < 63072000 -> units(R.plurals.ago_x_months, R.plurals.in_x_months, 2592000)
      else ->
          ComposableStringFormatter(
              if (past) R.string.ago_x_years else R.string.in_x_years,
              seconds / 31536000.0,
          )
    }
  }

  fun epochMillisFromGoTime(goTime: String): Long {
    val ta = DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(goTime)
    val i = Instant.from(ta)
    return i.toEpochMilli()
  }

  fun dateFromGoString(goTime: String): Date {
    val ta = DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(goTime)
    val i = Instant.from(ta)
    return Date.from(i)
  }

  // Parses a Go duration string (e.g. "2h3.2m4s") and returns a Java Duration object.
  // Returns null if the input string is not a valid Go duration or contains
  // units other than y,w,d,h,m,s (ms and us are explicitly not supported).
  fun duration(goDuration: String): Duration? {
    // Go accepts a bare zero, but no other number without a unit.
    if (goDuration == "0") return Duration.ZERO
    if (goDuration.isBlank()) return null
    if (goDuration.contains("ms") || goDuration.contains("us")) {
      return null
    }

    var duration = 0.0
    var valStr = ""
    for (c in goDuration) {
      // Scan digits and decimal points
      if (c.isDigit() || c == '.') {
        valStr += c
      } else {
        try {
          val durationFragment = valStr.toDouble()
          duration +=
              when (c) {
                'y' -> durationFragment * 31536000.0 // 365 days
                'w' -> durationFragment * 604800.0
                'd' -> durationFragment * 86400.0
                'h' -> durationFragment * 3600.0
                'm' -> durationFragment * 60.0
                's' -> durationFragment
                else -> {
                  TSLog.e(TAG, "Invalid duration string: $goDuration")
                  return null
                }
              }
        } catch (e: NumberFormatException) {
          TSLog.e(TAG, "Invalid duration string: $goDuration")
          return null
        }
        valStr = ""
      }
    }
    if (valStr.isNotEmpty()) {
      TSLog.e(TAG, "Invalid duration string: $goDuration")
      return null
    }
    return Duration.ofSeconds(duration.toLong())
  }
}
