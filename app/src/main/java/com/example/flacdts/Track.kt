package com.example.flacdts

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns

data class Track(val uri: Uri, val title: String) {
    companion object {
        fun from(context: Context, uri: Uri): Track {
            var name: String? = null
            if (uri.scheme == "content") {
                runCatching {
                    context.contentResolver.query(
                        uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                    )?.use { c ->
                        if (c.moveToFirst()) name = c.getString(0)
                    }
                }
            }
            return Track(uri, name ?: uri.lastPathSegment ?: uri.toString())
        }
    }
}
