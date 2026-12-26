// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.integrationprobe

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

class FilesProvider : ContentProvider() {
  override fun onCreate(): Boolean = true

  private fun file(uri: Uri): File =
      File(requireNotNull(context).filesDir, requireNotNull(uri.lastPathSegment))

  override fun query(
      uri: Uri,
      projection: Array<String>?,
      selection: String?,
      selectionArgs: Array<String>?,
      sortOrder: String?
  ): Cursor {
    val f = file(uri)
    return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
      addRow(arrayOf<Any?>(f.name, f.length()))
    }
  }

  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    val f = file(uri)
    // Hold Waymesh's first open until the host sees ShareActivity exit. The system chooser
    // can open a preview before the user has even picked Waymesh.
    if (
        f.name.startsWith("0-taildrop-slow-") &&
            callingPackage in listOf("app.waymesh.android", "app.waymesh.android.debug")
    ) {
      val pending = File(f.path + ".pending")
      check(pending.createNewFile())
      val deadline = SystemClock.elapsedRealtime() + 60_000
      while (pending.exists()) {
        if (SystemClock.elapsedRealtime() >= deadline) {
          pending.delete()
          throw FileNotFoundException("Timed out waiting to release ${f.name}")
        }
        Thread.sleep(100)
      }
    }
    return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
  }

  override fun getType(uri: Uri): String = "application/octet-stream"

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

  override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<String>?
  ): Int = 0
}
