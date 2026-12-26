// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.SharedPreferences
import android.os.Bundle
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.withTestPolicies
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doCallRealMethod
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class AppBridgeTest {
  @Test
  fun failedProfileDeletionKeepsTheSavedAccount() {
    val prefs = MemoryPreferences()
    val app = appWithPreferences(prefs)
    val profile = "statestore-profile-a"
    app.encryptToPref(profile, "saved")
    prefs.commitResult = false
    // The Go store encodes a deletion as the empty string.
    assertThrows(IOException::class.java) { app.encryptToPref(profile, "") }
    prefs.commitResult = true
    app.encryptToPref("statestore-other", "unrelated")
    assertEquals("saved", app.decryptFromPref(profile))
    app.encryptToPref(profile, "")
    assertEquals("", app.decryptFromPref(profile))
  }

  @Test
  fun failedIdentityDeletionRestoresTheKeyAndReportsTheOriginalError() {
    val prefs = MemoryPreferences()
    val app = appWithPreferences(prefs)
    val key = "statestore-_machinekey"
    app.encryptToPref(key, "original")
    val failure = IllegalStateException("write failed")
    prefs.commitError = failure
    assertSame(
        failure,
        assertThrows(IllegalStateException::class.java) { app.encryptToPref(key, "") },
    )
    assertEquals("original", app.decryptFromPref(key))
  }

  @Test
  fun unreadableProfileCanStillBeRemoved() {
    val profile = "statestore-profile-a"
    val prefs = MemoryPreferences()
    prefs.edit().putString(profile, "unreadable").apply()
    val damaged =
        object : SharedPreferences by prefs {
          override fun getString(key: String?, defValue: String?): String? =
              throw SecurityException("unreadable account")
        }
    appWithPreferences(damaged).encryptToPref(profile, "")
    assertEquals("", prefs.getString(profile, null))
  }

  private fun appWithPreferences(prefs: SharedPreferences): App {
    val app = mock<App>()
    whenever(app.getEncryptedPrefs()).thenReturn(prefs)
    doCallRealMethod().whenever(app).encryptToPref(any(), any())
    doCallRealMethod().whenever(app).decryptFromPref(any())
    return app
  }

  @Test
  fun nativeStateWriteDoesNotAcknowledgeFailedCommits() {
    val prefs = MemoryPreferences()
    val app = appWithPreferences(prefs)
    val profile = "statestore-profile-a"
    app.encryptToPref(profile, "running")
    prefs.commitResult = false
    assertThrows(IOException::class.java) { app.encryptToPref(profile, "stopped") }
    // The engine keeps a manual stop in effect even if it cannot save it immediately.
    assertEquals("stopped", app.decryptFromPref(profile))
    prefs.commitResult = true
    app.encryptToPref(profile, "stopped")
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
