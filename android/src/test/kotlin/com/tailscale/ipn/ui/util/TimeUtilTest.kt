// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import com.tailscale.ipn.R
import com.tailscale.ipn.util.TSLog
import com.tailscale.ipn.util.TSLog.LibtailscaleWrapper
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.mock

class TimeUtilTest {

  private lateinit var libtailscaleWrapperMock: LibtailscaleWrapper
  private lateinit var originalWrapper: LibtailscaleWrapper

  @Before
  fun setUp() {
    libtailscaleWrapperMock = mock(LibtailscaleWrapper::class.java)
    doNothing().`when`(libtailscaleWrapperMock).sendLog(anyString(), anyString())

    // Store the original wrapper so we can reset it later
    originalWrapper = TSLog.libtailscaleWrapper
    // Inject mock into TSLog
    TSLog.libtailscaleWrapper = libtailscaleWrapperMock
  }

  @After
  fun tearDown() {
    // Reset TSLog after each test to avoid side effects
    TSLog.libtailscaleWrapper = originalWrapper
  }

  @Test
  fun expiryAtUnitBoundariesUsesSingularQuantities() {
    val boundaries =
        listOf(
            Triple(60L, R.plurals.ago_x_minutes, R.plurals.in_x_minutes),
            Triple(3600L, R.plurals.ago_x_hours, R.plurals.in_x_hours),
            Triple(86400L, R.plurals.ago_x_days, R.plurals.in_x_days),
            Triple(2592000L, R.plurals.ago_x_months, R.plurals.in_x_months),
        )
    for ((seconds, past, future) in boundaries) {
      val millis = seconds * 1000
      assertEquals(
          ComposableStringFormatter.Quantity(past, 1),
          TimeUtil.expiryLabel(-millis).quantity,
      )
      assertEquals(
          ComposableStringFormatter.Quantity(future, 1),
          TimeUtil.expiryLabel(millis).quantity,
      )
      assertEquals(
          ComposableStringFormatter.Quantity(future, 2),
          TimeUtil.expiryLabel(2 * millis).quantity,
      )
    }
  }

  @Test
  fun expiryUnderOneMinutePreservesDirection() {
    assertEquals(R.string.ago_under_a_minute, TimeUtil.expiryLabel(-1).stringRes)
    assertEquals(R.string.in_under_a_minute, TimeUtil.expiryLabel(59999).stringRes)
  }

  @Test
  fun durationInvalidMsUnits() {
    val input = "5s10ms"
    val actual = TimeUtil.duration(input)
    assertNull("Should return null", actual)
  }

  @Test
  fun durationInvalidUsUnits() {
    val input = "5s10us"
    val actual = TimeUtil.duration(input)
    assertNull("Should return null", actual)
  }

  @Test
  fun durationTestHappyPath() {
    val input = arrayOf("1.0y1.0w1.0d1.0h1.0m1.0s", "1s", "1m", "1h", "1d", "1w", "1y")
    val expectedSeconds =
        arrayOf((31536000 + 604800 + 86400 + 3600 + 60 + 1), 1, 60, 3600, 86400, 604800, 31536000)
    val expected = expectedSeconds.map { Duration.ofSeconds(it.toLong()) }
    val actual = input.map { TimeUtil.duration(it) }
    assertEquals("Incorrect conversion", expected, actual)
  }

  @Test
  fun lastSeenIsPastOrUnknown() {
    val now = TimeUtil.epochMillisFromGoTime("2026-03-01T12:00:00Z")
    fun quantity(time: String?) = TimeUtil.lastSeenLabel(time, now)?.quantity
    assertEquals(
        ComposableStringFormatter.Quantity(R.plurals.ago_x_hours, 3),
        quantity("2026-03-01T09:00:00Z"),
    )
    // Another clock can run ahead of this phone.
    assertEquals(
        TimeUtil.expiryLabel(-1).stringRes,
        TimeUtil.lastSeenLabel("2026-03-01T12:05:00Z", now)?.stringRes,
    )
    for (unknown in listOf(null, "", "0001-01-01T00:00:00Z")) {
      assertNull(TimeUtil.lastSeenLabel(unknown, now))
    }
  }

  @Test
  fun testBadDurationString() {
    val input = "1..0y1.0w1.0d1.0h1.0m1.0s"
    val actual = TimeUtil.duration(input)
    assertNull("Should return null", actual)
  }

  @Test
  fun testBadDInputString() {
    val libtailscaleWrapperMock = mock(LibtailscaleWrapper::class.java)
    doNothing().`when`(libtailscaleWrapperMock).sendLog(anyString(), anyString())

    val input = "1.0yy1.0w1.0d1.0h1.0m1.0s"
    val actual = TimeUtil.duration(input)
    assertNull("Should return null", actual)
  }

  @Test
  fun durationWithoutUnitIsInvalidExceptZero() {
    for (input in listOf("", " ", "24", "1h30")) assertNull(input, TimeUtil.duration(input))
    assertEquals(Duration.ZERO, TimeUtil.duration("0"))
  }

  @Test
  fun testIgnoreFractionalSeconds() {
    val input = "10.9s"
    val expectedSeconds = 10
    val expected = Duration.ofSeconds(expectedSeconds.toLong())
    val actual = TimeUtil.duration(input)
    assertEquals("Should return $expectedSeconds seconds", expected, actual)
  }
}
