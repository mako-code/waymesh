// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

// NetprobeReceiver is embedded by integration/androidvmtest/android_test.go and compiled into a
// temporary helper APK during the emulator integration test.
//
// The receiver runs that APK's packaged Go netprobe binary from a real Android app process, then
// writes the probe output to the app's private files directory for the Go test to read with adb.
package com.tailscale.ipn.integrationprobe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

class NetprobeReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val pending = goAsync()
    val path = context.applicationInfo.nativeLibraryDir + "/libnetprobe.so"
    val url = intent.getStringExtra("url")
    Thread {
          try {
            val dir = context.filesDir
            val result =
                try {
                  runProbe(dir, path, requireNotNull(url) { "missing url extra" })
                } catch (e: Exception) {
                  "error=$e\n"
                }
            // The host polls for result. Publish only after the entire write succeeds.
            val tmp = File(dir, "result.tmp")
            tmp.writeText(result)
            check(tmp.renameTo(File(dir, "result"))) { "could not rename $tmp to result" }
          } catch (e: Exception) {
            Log.e("NetprobeReceiver", "Failed to write probe result", e)
          } finally {
            pending.finish()
          }
        }
        .start()
  }
}

// A pipe can fill before the child exits, or stay open forever. Redirect both streams to a
// regular file so waiting for the child never depends on draining a pipe or reaching EOF.
private fun runProbe(dir: File, path: String, url: String): String {
  val output = File.createTempFile("netprobe-", ".txt", dir)
  try {
    val proc = ProcessBuilder(path, url).redirectErrorStream(true).redirectOutput(output).start()
    val status =
        try {
          if (proc.waitFor(45, TimeUnit.SECONDS)) "exit=${proc.exitValue()}" else "timeout"
        } finally {
          if (proc.isAlive) proc.destroyForcibly()
        }
    return "$status\n${output.readText()}"
  } finally {
    output.delete()
  }
}
