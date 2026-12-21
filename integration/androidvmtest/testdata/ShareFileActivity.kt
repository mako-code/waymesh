// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.integrationprobe

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import java.io.File

class ShareFileActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val name = requireNotNull(intent.getStringExtra("name")) { "missing name extra" }
    val content = requireNotNull(intent.getStringExtra("content")) { "missing content extra" }
    val copies = intent.getIntExtra("copies", 1)
    val uris =
        ArrayList(
            List(copies) { i ->
              val file = if (copies == 1) name else "$i-$name"
              File(filesDir, file).writeText(content, Charsets.UTF_8)
              Uri.Builder().scheme("content").authority("$packageName.files").appendPath(file).build()
            })
    val send =
        Intent(if (copies == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE)
            .setType("application/octet-stream")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (copies == 1) send.putExtra(Intent.EXTRA_STREAM, uris[0])
    else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    send.clipData = ClipData.newRawUri(name, uris[0])
    for (uri in uris.drop(1)) send.clipData!!.addItem(ClipData.Item(uri))
    startActivity(Intent.createChooser(send, null))
    finish()
  }
}
