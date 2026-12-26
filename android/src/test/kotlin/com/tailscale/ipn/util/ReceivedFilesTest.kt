// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.util

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.tailscale.ipn.App
import com.tailscale.ipn.MemoryPreferences
import com.tailscale.ipn.TaildropDirectoryStore
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers
import org.mockito.Mock
import org.mockito.MockedConstruction
import org.mockito.MockedStatic
import org.mockito.junit.MockitoJUnitRunner
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@RunWith(MockitoJUnitRunner::class)
class ReceivedFilesTest {
  @Mock private lateinit var documents: MockedStatic<DocumentsContract>
  @Mock private lateinit var uris: MockedStatic<Uri>
  @Mock(answer = Answers.RETURNS_SELF) private lateinit var intents: MockedConstruction<Intent>

  private val previousLog = TSLog.libtailscaleWrapper
  private val instance =
      App::class.java.getDeclaredField("appInstance").apply { isAccessible = true }
  private val previousApp = instance.get(null)
  private val resolver = mock<ContentResolver>()
  private val context = mock<Context> { on { contentResolver } doReturn resolver }
  private val saved = mock<Uri>()
  private val currentFolder = mock<Uri>()

  @Before
  fun setUp() {
    TSLog.libtailscaleWrapper = mock()
    val prefs = MemoryPreferences()
    val path = "content://files/tree/current"
    prefs.edit().putString(TaildropDirectoryStore.PREF_KEY_SAF_URI, path).apply()
    val app = mock<App> { on { getEncryptedPrefs() } doReturn prefs }
    App::class
        .java
        .getDeclaredField("isInitialized")
        .apply { isAccessible = true }
        .setBoolean(app, true)
    instance.set(null, app)
    uris.`when`<Uri> { Uri.parse(path) }.thenReturn(saved)
    tree(saved, "current", currentFolder)
    doThrow(ActivityNotFoundException()).doNothing().whenever(context).startActivity(any())
  }

  @After
  fun tearDown() {
    instance.set(null, previousApp)
    TSLog.libtailscaleWrapper = previousLog
  }

  private fun tree(uri: Uri, id: String, directory: Uri) {
    whenever(uri.scheme).thenReturn("content")
    whenever(uri.authority).thenReturn("files")
    documents.`when`<Boolean> { DocumentsContract.isTreeUri(uri) }.thenReturn(true)
    documents.`when`<String> { DocumentsContract.getTreeDocumentId(uri) }.thenReturn(id)
    documents
        .`when`<Uri> { DocumentsContract.buildDocumentUriUsingTree(uri, id) }
        .thenReturn(directory)
  }

  @Test
  fun failedViewerOpensTheOriginalTreeAfterChangingTheSavedFolder() {
    val file = mock<Uri>()
    val originalFolder = mock<Uri>()
    tree(file, "original", originalFolder)
    assertFalse(ReceivedFiles.open(context, file))
    val (viewer, folder) = intents.constructed()
    verify(viewer).setDataAndType(file, "*/*")
    verify(folder).setDataAndType(originalFolder, DocumentsContract.Document.MIME_TYPE_DIR)
    verify(folder).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    verify(context).startActivity(folder)
  }

  @Test
  fun failedViewerWithoutATreeStillOpensTheSavedFolder() {
    val file =
        mock<Uri> {
          on { scheme } doReturn "content"
          on { authority } doReturn "files"
        }
    assertSavedFolderFallback(file)
  }

  @Test
  fun malformedTreeDoesNotReuseTheFileAsADirectory() {
    val file = mock<Uri>()
    tree(file, "broken", mock())
    documents
        .`when`<String> { DocumentsContract.getTreeDocumentId(file) }
        .thenThrow(IllegalArgumentException())
    assertSavedFolderFallback(file)
  }

  @Test
  fun nonContentUriCannotSupplyTheFolderGrant() {
    val file = mock<Uri>()
    tree(file, "other", mock())
    whenever(file.scheme).thenReturn("file")
    assertSavedFolderFallback(file)
  }

  private fun assertSavedFolderFallback(file: Uri) {
    assertFalse(ReceivedFiles.open(context, file))
    val folder = intents.constructed().last()
    verify(folder).setDataAndType(currentFolder, DocumentsContract.Document.MIME_TYPE_DIR)
    verify(context).startActivity(folder)
  }
}
