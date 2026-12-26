// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

@OptIn(ExperimentalCoroutinesApi::class)
class UseExitNodeWorkerTest {
  @Test
  fun callbackBridgeWaitsForCallback() = runTest {
    lateinit var callback: (Result<String>) -> Unit
    val result = async { awaitSingleCallback<String> { callback = it } }

    runCurrent()
    assertFalse(result.isCompleted)

    callback(Result.success("done"))
    runCurrent()
    assertEquals("done", result.await().getOrThrow())
  }

  @Test
  fun callbackBridgeReturnsFailure() = runTest {
    lateinit var callback: (Result<String>) -> Unit
    val error = IllegalStateException("failed")
    val result = async { awaitSingleCallback<String> { callback = it } }

    runCurrent()
    callback(Result.failure(error))
    runCurrent()

    assertSame(error, result.await().exceptionOrNull())
  }

  @Test
  fun callbackBridgeCanBeBoundedByTimeout() = runTest {
    val result = withTimeoutOrNull(100) { awaitSingleCallback<String> {} }

    assertNull(result)
  }

  @Test
  fun parentCancellationPropagates() = runTest {
    lateinit var callback: (Result<String>) -> Unit
    var resumed = false
    val job = launch {
      awaitSingleCallback<String> { callback = it }
      resumed = true
    }

    runCurrent()
    job.cancel()
    runCurrent()
    assertTrue(job.isCancelled)
    assertTrue(job.isCompleted)

    callback(Result.success("late"))
    runCurrent()
    assertFalse(resumed)
  }

  @Test
  fun duplicateCallbackUsesFirstResult() = runTest {
    lateinit var callback: (Result<String>) -> Unit
    val result = async { awaitSingleCallback<String> { callback = it } }

    runCurrent()
    callback(Result.success("first"))
    callback(Result.success("second"))
    runCurrent()

    assertEquals("first", result.await().getOrThrow())
  }

  @Test
  fun aColdStartWaitsForThePeerButNotForever() = runTest {
    val maps = MutableStateFlow<Netmap.NetworkMap?>(null)
    val found = launch { maps.awaitPeer("exit") }
    val unknown = launch { maps.awaitPeer("typo") }
    runCurrent()
    val empty = mock<Netmap.NetworkMap>()
    maps.value = empty
    runCurrent()
    assertFalse(found.isCompleted)
    val peer = mock<Tailcfg.Node> { on { displayName } doReturn "exit" }
    maps.value = mock<Netmap.NetworkMap> { on { Peers } doReturn listOf(peer) }
    runCurrent()
    assertTrue(found.isCompleted)
    assertFalse(unknown.isCompleted)
    advanceTimeBy(10_001)
    assertTrue(unknown.isCompleted)
  }

  @Test
  fun buildExitNodePrefsSetsExactMask() {
    val prefs = buildExitNodePrefs("node-1", true)

    assertEquals("node-1", prefs.ExitNodeID)
    assertEquals(true, prefs.ExitNodeAllowLANAccess)
    assertEquals(Ipn.MaskedPrefs(ExitNodeIDSet = true, ExitNodeAllowLANAccessSet = true), prefs)
  }

  @Test
  fun buildExitNodePrefsClearsWithSetBits() {
    val prefs = buildExitNodePrefs(null, false)

    assertNull(prefs.ExitNodeID)
    assertEquals(false, prefs.ExitNodeAllowLANAccess)
    assertEquals(Ipn.MaskedPrefs(ExitNodeIDSet = true, ExitNodeAllowLANAccessSet = true), prefs)
  }

  @Test
  fun returnedPrefsMustMatchRequestedValues() {
    val applied = Ipn.Prefs(ExitNodeID = "node-1", ExitNodeAllowLANAccess = true)

    assertTrue(exitNodePrefsMatch(applied, "node-1", true))
    assertFalse(exitNodePrefsMatch(applied, "node-2", true))
    assertFalse(exitNodePrefsMatch(applied, "node-1", false))
  }

  @Test
  fun returnedPrefsTreatsEmptyExitNodeAsCleared() {
    val applied = Ipn.Prefs(ExitNodeID = "", ExitNodeAllowLANAccess = false)

    assertTrue(exitNodePrefsMatch(applied, null, false))
  }
}
