// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.update

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
  private val sha = "11c994dea59a31969c043e61313e39b597f15b9ea907069b5d15a03b8bc687cd"

  private fun body(
      tag: String = "v1.2.0",
      name: String = "Waymesh-1.2.0.apk",
      digest: String? = "sha256:$sha",
      url: String = "https://github.com/mako-code/waymesh/releases/download/v1.2.0/$name",
      size: Long = 42,
      prerelease: Boolean = false,
  ) =
      """{"tag_name":"$tag","prerelease":$prerelease,"id":7,"assets":[
        {"name":"SHA256SUMS","size":1,"digest":"sha256:$sha","browser_download_url":"https://x"},
        {"name":"$name","size":$size,"digest":${digest?.let { "\"$it\"" }},
         "browser_download_url":"$url"}]}"""

  @Test
  fun aPublishedReleaseIsRead() {
    assertEquals(
        Release(
            "1.2.0",
            "https://github.com/mako-code/waymesh/releases/download/v1.2.0/Waymesh-1.2.0.apk",
            42,
            sha,
        ),
        parseLatest(body()).release,
    )
  }

  @Test
  fun aReleaseThatCannotBeVerifiedIsNotOffered() {
    // Not a final release, so there is no newer version.
    for (other in listOf(body(prerelease = true), body(tag = "nightly"))) assertEquals(
        Latest(null, null),
        parseLatest(other),
    )
    // A newer version exists, but nothing about it can be trusted yet.
    for (unverified in
        listOf(
            body(digest = null),
            body(digest = "sha256:1234"),
            body(size = 0),
            body(name = "Waymesh-1.1.0.apk"),
            body(url = "https://example.com/Waymesh-1.2.0.apk"),
        )) assertEquals(Latest("1.2.0", null), parseLatest(unverified))
  }

  @Test
  fun versionsCompareByNumber() {
    assertTrue(isNewer("1.10.0", "1.9.9"))
    assertTrue(isNewer("2.0.0", "1.99.99"))
    assertFalse(isNewer("1.1.0", "1.1.0"))
    assertFalse(isNewer("1.0.9", "1.1.0"))
    assertFalse(isNewer("latest", "1.1.0"))
  }

  @Test
  fun downloadsStayOnGitHub() {
    for (trusted in
        listOf(
            "https://github.com/a",
            "https://api.github.com/a",
            "https://release-assets.githubusercontent.com/a?b=c",
        )) assertTrue(trusted, isTrustedUrl(URL(trusted)))
    for (other in
        listOf(
            "http://github.com/a",
            "https://github.com.example.com/a",
            "https://examplegithubusercontent.com/a",
            "https://github.com:8443/a",
            "https://github.com@example.com/a",
        )) assertFalse(other, isTrustedUrl(URL(other)))
  }

  @Test
  fun checksAreAtMostDaily() {
    val day = 24 * 60 * 60 * 1000L
    assertTrue(isCheckDue(now = 5 * day, last = 0))
    assertFalse(isCheckDue(now = 5 * day, last = 5 * day - 1))
    assertTrue(isCheckDue(now = 5 * day, last = 4 * day))
    // The clock was set back after the last check.
    assertTrue(isCheckDue(now = 5 * day, last = 9 * day))
  }

  @Test
  fun onlyTheExactFileIsAccepted() {
    val file = ByteArray(200_000) { it.toByte() }
    val hash =
        MessageDigest.getInstance("SHA-256").digest(file).joinToString("") { "%02x".format(it) }
    val output = ByteArrayOutputStream()
    var progress = 0L
    copyVerified(ByteArrayInputStream(file), output, file.size.toLong(), hash) { progress = it }
    assertArrayEquals(file, output.toByteArray())
    assertEquals(file.size.toLong(), progress)

    fun copy(bytes: ByteArray, size: Int = file.size) =
        copyVerified(ByteArrayInputStream(bytes), ByteArrayOutputStream(), size.toLong(), hash) {}
    val changed = file.clone().also { it[100_000] = 0 }
    assertThrows(ChecksumException::class.java) { copy(changed) }
    assertThrows(ChecksumException::class.java) { copy(file + 1) }
    val short = assertThrows(IOException::class.java) { copy(file.copyOf(1000)) }
    assertFalse(short is ChecksumException)
  }
}
