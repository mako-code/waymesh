// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.util

import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable

// Wire format:
//   <md5-of-content-hex>.txt   raw UTF-8 text
//   <md5-of-content-hex>.url   Windows Internet Shortcut INI (CRLF)
data class InlineShare(
    val kind: Kind,
    val content: String,
) {
  @Serializable
  enum class Kind(val extension: String) {
    URL("url"),
    TEXT("txt"),
  }

  fun encoded(): ByteArray =
      when (kind) {
        Kind.TEXT -> content.toByteArray(Charsets.UTF_8)
        // CRLF: Windows-native format; some third-party parsers reject LF-only.
        Kind.URL -> "[InternetShortcut]\r\nURL=$content\r\n".toByteArray(Charsets.UTF_8)
      }

  companion object {
    // Anything larger is not decoded on receipt and stays an ordinary file.
    const val MAX_BYTES = 64 * 1024

    private val finalNameRegex = Regex("^[0-9a-f]{32}\\.(txt|url)$", RegexOption.IGNORE_CASE)

    fun matches(filename: String): Boolean = finalNameRegex.matches(filename)

    fun decode(filename: String, data: ByteArray): InlineShare? {
      val text =
          try {
            data.decodeToString(throwOnInvalidSequence = true)
          } catch (_: CharacterCodingException) {
            return null
          }
      return when (filename.substringAfterLast('.', "").lowercase()) {
        "txt" -> if (text.isEmpty()) null else InlineShare(Kind.TEXT, text)
        "url" -> parseInternetShortcut(text)?.let { InlineShare(Kind.URL, it) }
        else -> null
      }
    }

    private fun parseInternetShortcut(text: String): String? {
      var inShortcut = false
      for (line in text.removePrefix("\uFEFF").lineSequence()) {
        val field = line.trim()
        if (field.startsWith('[')) {
          inShortcut = field.equals("[InternetShortcut]", ignoreCase = true)
        } else if (
            inShortcut && field.substringBefore('=', "").trimEnd().equals("URL", ignoreCase = true)
        ) {
          return field.substringAfter('=').trim().takeIf { it.isNotEmpty() }
        }
      }
      return null
    }

    fun suggestedFilename(kind: Kind, content: String): String =
        "${md5Hex(content)}.${kind.extension}"

    private fun md5Hex(input: String): String {
      val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
      return digest.joinToString(separator = "") { b -> "%02x".format(b) }
    }
  }
}

@Serializable
data class PendingInlineShare(
    val id: String = UUID.randomUUID().toString(),
    val kind: InlineShare.Kind,
    val content: String,
    val received: Long = System.currentTimeMillis(),
    // SAF URI of the saved file: backs the open-file fallback and delete-on-open for URLs.
    val uri: String? = null,
    // Absent on inbox entries saved before notifications were keyed by their full ID.
    val taggedNotification: Boolean = false,
)
