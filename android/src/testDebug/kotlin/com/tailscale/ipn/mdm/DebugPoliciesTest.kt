// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.mdm

import android.content.Context
import android.content.res.AssetManager
import android.os.Bundle
import android.util.Log
import com.tailscale.ipn.util.TSLog
import java.io.IOException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class DebugPoliciesTest {
  @Test
  fun credentialsStayOutOfSuccessfulLoadsAndDiagnostics() {
    val secret = "sensitive-policy-input"
    val context = mock<Context>()
    val assets = mock<AssetManager>()
    whenever(context.assets).thenReturn(assets)
    whenever(assets.open("debug_policies.json"))
        .thenReturn("""{"policies":{"AuthKey":"$secret"}}""".byteInputStream())
        .thenReturn(
            """{"policies":{"AuthKey":["$secret"],"OnboardingFlow":"$secret","$secret":true}}"""
                .byteInputStream(),
        )
        .thenReturn("""{"policies":{"AuthKey":"$secret""".byteInputStream())
        .thenThrow(IOException(secret))

    val original = TSLog.libtailscaleWrapper
    val logs = mock<TSLog.LibtailscaleWrapper>()
    mockStatic(Log::class.java).use {
      mockConstruction(Bundle::class.java).use {
        TSLog.libtailscaleWrapper = logs
        try {
          val bundle = checkNotNull(DebugPolicies.overrideBundle(context))
          verify(bundle).putString("AuthKey", secret)
          checkNotNull(DebugPolicies.overrideBundle(context))
          assertNull(DebugPolicies.overrideBundle(context))
          assertNull(DebugPolicies.overrideBundle(context))
        } finally {
          TSLog.libtailscaleWrapper = original
        }
      }
    }
    val messages = argumentCaptor<String>()
    verify(logs, atLeastOnce()).sendLog(eq("syspolicy"), messages.capture())
    assertTrue(messages.allValues.any { "applied AuthKey" in it })
    assertFalse(messages.allValues.any { secret in it })
  }
}
