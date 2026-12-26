// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.SharedPreferences
import android.os.Bundle
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.withTestPolicies
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doCallRealMethod
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class AppBridgeTest {
  @Test
  fun nativeStateWriteDoesNotAcknowledgeFailedCommits() {
    val app = mock<App>()
    val prefs = mock<SharedPreferences>()
    val editor = mock<SharedPreferences.Editor>()
    whenever(app.getEncryptedPrefs()).thenReturn(prefs)
    whenever(prefs.edit()).thenReturn(editor)
    whenever(editor.putString("key", "value")).thenReturn(editor)
    whenever(editor.commit()).thenReturn(false, true)
    doCallRealMethod().whenever(app).encryptToPref("key", "value")
    assertThrows(IOException::class.java) { app.encryptToPref("key", "value") }
    app.encryptToPref("key", "value")
  }

  @Test
  fun managedStringListsReachNativeAsTypedJson() {
    val app = mock<App>()
    val bundle = mock<Bundle>()
    val key = "AllowedSuggestedExitNodes"
    whenever(app.getSyspolicyStringArrayJSONValue(any())).thenCallRealMethod()
    whenever(bundle.containsKey(key)).thenReturn(true)
    whenever(bundle.getStringArray(key)).thenReturn(arrayOf("node1", "node2"))
    val replacement = mock<Bundle>()
    whenever(replacement.containsKey(key)).thenReturn(true)
    whenever(replacement.getStringArray(key)).thenReturn(emptyArray())
    whenever(replacement.getStringArrayList(key)).thenReturn(arrayListOf("fallback"))
    withTestPolicies { policyPrefs ->
      MDMSettings.loadFrom(policyPrefs, null)
      assertTrue(MDMSettings.loadFrom(policyPrefs, bundle))
      assertEquals("""["node1","node2"]""", app.getSyspolicyStringArrayJSONValue(key))
      assertThrows(MDMSettings.NoSuchKeyException::class.java) {
        app.getSyspolicyStringArrayJSONValue("ForceEnabled")
      }
      assertTrue(MDMSettings.loadFrom(policyPrefs, replacement))
      assertEquals("[]", app.getSyspolicyStringArrayJSONValue(key))
      whenever(replacement.getStringArray(key)).thenReturn(null)
      assertTrue(MDMSettings.loadFrom(policyPrefs, replacement))
      assertEquals("""["fallback"]""", app.getSyspolicyStringArrayJSONValue(key))
      assertTrue(MDMSettings.loadFrom(policyPrefs, null))
      assertThrows(MDMSettings.NoSuchKeyException::class.java) {
        app.getSyspolicyStringArrayJSONValue(key)
      }
    }
  }
}
