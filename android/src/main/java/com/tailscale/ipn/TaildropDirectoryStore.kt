// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.ContentResolver
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import com.tailscale.ipn.util.ShareFileHelper
import com.tailscale.ipn.util.TSLog
import java.io.IOException
import java.security.GeneralSecurityException

object TaildropDirectoryStore {
  // Key to store the SAF URI in EncryptedSharedPreferences.
  val PREF_KEY_SAF_URI = "saf_directory_uri"

  internal fun persistAccess(resolver: ContentResolver, uri: Uri): Boolean =
      try {
        resolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        // A temporary picker grant can pass checkUriPermission but disappear on restart.
        resolver.persistedUriPermissions.any {
          it.uri == uri && it.isReadPermission && it.isWritePermission
        }
      } catch (_: RuntimeException) {
        false
      }

  // Serialize the preference write and publication so overlapping results cannot disagree
  // about the active tree. Both outcomes must resolve any transfers waiting on the picker.
  @Synchronized
  internal fun saveAndSelectDirectory(app: App, directoryUri: Uri): Boolean {
    val path: String
    try {
      path = directoryUri.toString()
      saveFileDirectory(app.getEncryptedPrefs(), path)
    } catch (e: Exception) {
      ShareFileHelper.cancelDirectoryPicker()
      TSLog.e("TaildropDirectoryStore", "Failed to save Taildrop folder: ${e.javaClass.simpleName}")
      return false
    }
    ShareFileHelper.setUri(path)
    return true
  }

  @android.annotation.SuppressLint("UseKtx") // The KTX editor discards the commit result.
  private fun saveFileDirectory(prefs: SharedPreferences, path: String) {
    val previous = prefs.getString(PREF_KEY_SAF_URI, null)
    try {
      if (!prefs.edit().putString(PREF_KEY_SAF_URI, path).commit()) {
        throw IOException("Could not save Taildrop folder")
      }
    } catch (e: Exception) {
      // SharedPreferences can publish to memory before a disk write fails. Restore the
      // previous selection so folder fallback and later preference writes still use it.
      prefs.edit {
        if (previous == null) remove(PREF_KEY_SAF_URI) else putString(PREF_KEY_SAF_URI, previous)
      }
      throw e
    }
  }

  @Throws(IOException::class, GeneralSecurityException::class)
  fun loadSavedDir(): Uri? {
    val prefs = App.get().getEncryptedPrefs()
    val uriString = prefs.getString(PREF_KEY_SAF_URI, null) ?: return null

    return try {
      uriString.toUri()
    } catch (e: Exception) {
      // Malformed URI in prefs ‑‑ log and wipe the bad value
      TSLog.w("MainActivity", "Clearing invalid saved folder URI")
      prefs.edit { remove(PREF_KEY_SAF_URI) }
      null
    }
  }
}
