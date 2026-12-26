// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.tailscale.ipn.ui.viewModel.BrowserLogin
import com.tailscale.ipn.ui.viewModel.LoginStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserLoginTest {
  @Test
  fun replayedTvUrlFinishesTheRetainedAttemptBeforeQrDismissal() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val owner =
        object : LifecycleOwner {
          override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
    val lifecycle = owner.lifecycle
    Dispatchers.setMain(dispatcher)
    try {
      var recoveries = 0
      val retained = BrowserLogin(this, recover = { recoveries++ })
      retained.start { it(Result.success(Unit)) }
      runCurrent()

      // The URL arrived between activities. Main.immediate can replay it during construction.
      val url = "https://example.com/login"
      val pending = MutableStateFlow<String?>(url)
      lateinit var login: BrowserLogin
      launch(dispatcher) { lifecycle.collectQrLogins(pending) { login.finish() } }
      assertEquals(LoginStatus.Waiting, retained.state.value)
      login = retained
      lifecycle.currentState = Lifecycle.State.CREATED
      assertEquals(LoginStatus.Idle, retained.state.value)
      assertTrue(pending.compareAndSet(url, null))

      advanceTimeBy(31_000)
      runCurrent()
      assertEquals(0, recoveries)
      assertEquals(LoginStatus.Idle, retained.state.value)
    } finally {
      lifecycle.currentState = Lifecycle.State.DESTROYED
      Dispatchers.resetMain()
    }
  }

  @Test
  fun defersUntilResumeWithoutReopeningOnReturn() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    try {
      val owner =
          object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
          }
      val lifecycle = owner.lifecycle
      val pending = MutableStateFlow<String?>(null)
      val opened = mutableListOf<String>()
      val url = "https://example.com/login"
      launch(dispatcher) { lifecycle.collectBrowserLogins(pending) { opened.add(it) } }

      lifecycle.currentState = Lifecycle.State.RESUMED
      lifecycle.currentState = Lifecycle.State.CREATED
      pending.value = url
      assertEquals(emptyList<String>(), opened)

      lifecycle.currentState = Lifecycle.State.RESUMED
      assertEquals(listOf(url), opened)
      lifecycle.currentState = Lifecycle.State.STARTED
      lifecycle.currentState = Lifecycle.State.RESUMED
      assertEquals(listOf(url), opened)

      // An explicit retry can deliver the same URL again.
      pending.value = url
      assertEquals(listOf(url, url), opened)
      lifecycle.currentState = Lifecycle.State.DESTROYED
    } finally {
      Dispatchers.resetMain()
    }
  }
}
