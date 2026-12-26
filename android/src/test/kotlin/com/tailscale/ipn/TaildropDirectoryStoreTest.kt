// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.ContentResolver
import android.content.Intent
import android.content.SharedPreferences
import android.content.UriPermission
import android.net.Uri
import android.provider.DocumentsContract
import com.tailscale.ipn.util.ShareFileHelper
import com.tailscale.ipn.util.TSLog
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class TaildropDirectoryStoreTest {
  private val tree = mock<Uri>()
  private val flags =
      Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

  @Test
  fun startupOnlyRestoresAContentTree() {
    val prefs = MemoryPreferences()
    val path = "content://files/tree/docs"
    prefs.edit().putString(TaildropDirectoryStore.PREF_KEY_SAF_URI, path).apply()
    mockStatic(Uri::class.java).use { uris ->
      uris.`when`<Uri> { Uri.parse(path) }.thenReturn(tree)
      mockStatic(DocumentsContract::class.java).use { contract ->
        whenever(tree.scheme).thenReturn("content")
        whenever(tree.authority).thenReturn("files")
        contract.`when`<Boolean> { DocumentsContract.isTreeUri(tree) }.thenReturn(false)
        assertNull(TaildropDirectoryStore.loadSavedDir(prefs))
        contract.`when`<Boolean> { DocumentsContract.isTreeUri(tree) }.thenReturn(true)
        assertEquals(tree, TaildropDirectoryStore.loadSavedDir(prefs))

        whenever(tree.authority).thenReturn("")
        assertNull(TaildropDirectoryStore.loadSavedDir(prefs))
        whenever(tree.authority).thenReturn("files")
        whenever(tree.scheme).thenReturn("file")
        assertNull(TaildropDirectoryStore.loadSavedDir(prefs))
      }
    }
  }

  @Test
  fun rejectedGrantDoesNotSelectTheFolder() {
    val resolver =
        mock<ContentResolver> {
          on { takePersistableUriPermission(tree, flags) } doThrow SecurityException()
        }
    assertFalse(TaildropDirectoryStore.persistAccess(resolver, tree))
  }

  @Test
  fun requiresBothPersistedPermissionsForTheSelectedTree() {
    fun grant(folder: Uri, read: Boolean, write: Boolean) =
        mock<UriPermission> {
          on { uri } doReturn folder
          on { isReadPermission } doReturn read
          on { isWritePermission } doReturn write
        }
    val grants = mutableListOf(grant(mock(), true, true))
    val resolver = mock<ContentResolver> { on { persistedUriPermissions } doReturn grants }

    assertFalse(TaildropDirectoryStore.persistAccess(resolver, tree))
    verify(resolver).takePersistableUriPermission(tree, flags)
    grants.add(grant(tree, true, false))
    assertFalse(TaildropDirectoryStore.persistAccess(resolver, tree))
    grants[1] = grant(tree, false, true)
    assertFalse(TaildropDirectoryStore.persistAccess(resolver, tree))
    grants[1] = grant(tree, true, true)
    assertTrue(TaildropDirectoryStore.persistAccess(resolver, tree))
  }

  @Test
  fun selectionIsCommittedBeforeTheWaitingTransferSeesIt() = withWaitingTransfer { gate, root ->
    val prefs = MemoryPreferences()
    val app = mock<App> { on { getEncryptedPrefs() } doReturn prefs }
    val path = "content://files/tree/new"
    whenever(tree.toString()).thenReturn(path)
    var persistedAtWake: String? = null
    var rootAtWake: String? = null
    gate.invokeOnCompletion {
      persistedAtWake = prefs.getString(TaildropDirectoryStore.PREF_KEY_SAF_URI, null)
      rootAtWake = root()
    }

    assertTrue(TaildropDirectoryStore.saveAndSelectDirectory(app, tree))
    assertTrue(gate.isCompleted)
    assertFalse(gate.isCancelled)
    assertEquals(path, persistedAtWake)
    assertEquals(path, rootAtWake)
  }

  @Test
  fun failedCommitRestoresThePreviousPreferenceAndFailsTheWaiter() =
      withWaitingTransfer { gate, root ->
        val key = TaildropDirectoryStore.PREF_KEY_SAF_URI
        val old = root()
        val memory = MemoryPreferences()
        memory.edit().putString(key, old).apply()
        val prefs =
            object : SharedPreferences by memory {
              override fun edit(): SharedPreferences.Editor {
                val editor = memory.edit()
                return object : SharedPreferences.Editor by editor {
                  override fun putString(key: String, value: String?) = apply {
                    editor.putString(key, value)
                  }

                  override fun commit(): Boolean {
                    assertFalse(gate.isCompleted)
                    // Android updates the in-process value even on disk failure.
                    editor.apply()
                    return false
                  }
                }
              }
            }
        val app = mock<App> { on { getEncryptedPrefs() } doReturn prefs }
        whenever(tree.toString()).thenReturn("content://files/tree/new")

        assertFalse(TaildropDirectoryStore.saveAndSelectDirectory(app, tree))
        assertTrue(gate.isCancelled)
        assertEquals(old, root())
        assertEquals(old, prefs.getString(key, null))
      }

  @Test
  fun openingEncryptedPreferencesCanAlsoFailTheWaiter() = withWaitingTransfer { gate, root ->
    val app = mock<App> { on { getEncryptedPrefs() } doThrow IOException() }
    val old = root()
    var failure: Throwable? = null
    gate.invokeOnCompletion { failure = it }
    assertFalse(TaildropDirectoryStore.saveAndSelectDirectory(app, tree))
    assertTrue(failure is IOException)
    assertEquals(old, root())
  }

  private fun withWaitingTransfer(test: (CompletableDeferred<Unit>, () -> String?) -> Unit) {
    val helper = ShareFileHelper::class.java
    val directory = helper.getDeclaredField("savedUri").apply { isAccessible = true }
    val ready = helper.getDeclaredField("directoryReady").apply { isAccessible = true }
    val previousDirectory = directory.get(null)
    val previousGate = ready.get(null)
    val previousLog = TSLog.libtailscaleWrapper
    val gate = CompletableDeferred<Unit>()
    try {
      TSLog.libtailscaleWrapper = mock()
      directory.set(null, "content://files/tree/old")
      ready.set(null, gate)
      test(gate) { directory.get(null) as String? }
    } finally {
      ready.set(null, previousGate)
      directory.set(null, previousDirectory)
      TSLog.libtailscaleWrapper = previousLog
    }
  }
}
