// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.SharedPreferences
import android.os.Bundle
import com.tailscale.ipn.mdm.MDMSettings
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
    whenever(bundle.getStringArray(key)).thenReturn(arrayOf("node1", "node2"), emptyArray())
    val prefs = lazy { MemoryPreferences() }
    try {
      MDMSettings.loadFrom(prefs, bundle)
      assertEquals("""["node1","node2"]""", app.getSyspolicyStringArrayJSONValue(key))
      assertThrows(MDMSettings.NoSuchKeyException::class.java) {
        app.getSyspolicyStringArrayJSONValue("ForceEnabled")
      }
      MDMSettings.loadFrom(prefs, bundle)
      assertEquals("[]", app.getSyspolicyStringArrayJSONValue(key))
    } finally {
      MDMSettings.loadFrom(prefs, null)
    }
    assertThrows(MDMSettings.NoSuchKeyException::class.java) {
      app.getSyspolicyStringArrayJSONValue(key)
    }
  }
}
