// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.mdm

import android.content.RestrictionsManager
import android.content.SharedPreferences
import android.content.res.AssetManager
import android.os.Bundle
import com.tailscale.ipn.App
import com.tailscale.ipn.MemoryPreferences
import com.tailscale.ipn.ui.view.debugValue
import java.io.File
import java.io.FileNotFoundException
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.isSubclassOf
import kotlin.reflect.jvm.jvmErasure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.w3c.dom.Element

private fun <T> MDMSetting<T>.snapshot(): () -> Unit {
  val state = flow.value
  return { flow.value = state }
}

// Loading a bundle resets every policy, including those absent from the bundle.
internal inline fun withTestPolicies(test: (Lazy<SharedPreferences>) -> Unit) {
  val original = if (MDMSettings.isMDMConfigured) mock<Bundle>() else null
  val restore = MDMSettings.allSettings.map { it.snapshot() }
  val prefs = lazy { MemoryPreferences() }
  try {
    test(prefs)
  } finally {
    MDMSettings.loadFrom(prefs, original)
    restore.forEach { it() }
  }
}

class MDMSettingsTest {
  @Test
  fun debugViewOnlyReportsWhetherAnAuthKeyIsSet() {
    val configured = SettingState("secret", isSet = true)
    assertEquals("[set]", MDMSettings.authKey.debugValue(configured))
    assertEquals("[not set]", MDMSettings.authKey.debugValue(SettingState(null, isSet = false)))
    assertEquals("phone", MDMSettings.hostname.debugValue(SettingState("phone", isSet = true)))
  }

  @Test
  fun policyReloadResyncsLoggingAfterUnenrollmentAndOnRepeatedBroadcast() {
    val app = mock<App>()
    val backend = mock<libtailscale.Application>()
    val assets = mock<AssetManager>()
    val prefs = mock<SharedPreferences>()
    whenever(app.assets).thenReturn(assets)
    whenever(assets.open(any())).thenThrow(FileNotFoundException())
    whenever(app.getLibtailscaleApp()).thenReturn(backend)
    whenever(app.getSharedPreferences(any(), any())).thenReturn(prefs)
    whenever(app.getIsClientLoggingEnabled()).thenCallRealMethod()

    val manager = mock<RestrictionsManager>()
    val managed = mock<Bundle>()
    val empty = mock<Bundle>()
    whenever(empty.isEmpty).thenReturn(true)
    whenever(manager.applicationRestrictions).thenReturn(managed, empty, empty)
    withTestPolicies { policyPrefs ->
      MDMSettings.loadFrom(policyPrefs, empty)
      for (expected in listOf(true, false, false)) {
        MDMSettings.update(app, manager)
        assertEquals(expected, MDMSettings.isMDMConfiguredFlow.value)
      }
      // An unmanaged device can also have a saved opt-in.
      whenever(prefs.getBoolean(any(), any())).thenReturn(true)
      MDMSettings.update(app, manager)
      val logging = argumentCaptor<Boolean>()
      verify(backend, times(4)).setClientLoggingEnabled(logging.capture())
      assertEquals(listOf(true, false, false, true), logging.allValues)
      verify(app, times(2)).notifyPolicyChanged()
    }
  }

  @Test
  fun everyDeclaredSettingIsLoaded() {
    val declared =
        MDMSettings::class
            .declaredMemberProperties
            .filter {
              it.visibility == KVisibility.PUBLIC &&
                  it.returnType.jvmErasure.isSubclassOf(MDMSetting::class)
            }
            .map { (it.call(MDMSettings) as MDMSetting<*>).key }
    assertTrue(declared.isNotEmpty())
    assertEquals(declared.sorted(), MDMSettings.allSettings.map { it.key }.sorted())
  }

  @Test
  fun consolesAreOfferedOnlyKnownPoliciesIncludingTheExpiryNotice() {
    val schema =
        DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(File("src/main/res/xml/app_restrictions.xml"))
    val restrictions = schema.getElementsByTagName("restriction")
    val offered =
        (0 until restrictions.length).mapTo(mutableSetOf()) { index ->
          (restrictions.item(index) as Element).getAttributeNS(
              "http://schemas.android.com/apk/res/android",
              "key",
          )
        }
    assertEquals(emptySet<String>(), offered - MDMSettings.allSettingsByKey.keys)
    assertTrue(MDMSettings.keyExpirationNotice.key in offered)
  }
}
