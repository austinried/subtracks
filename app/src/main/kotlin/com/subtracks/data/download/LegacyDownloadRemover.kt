package com.subtracks.data.download

import android.app.DownloadManager
import android.content.Context

fun interface LegacyDownloadRemover {
    fun remove(ids: List<Long>)
}

class PlatformDownloadRemover(
    private val context: Context,
) : LegacyDownloadRemover {
    override fun remove(ids: List<Long>) {
        if (ids.isEmpty()) return
        context.getSystemService(DownloadManager::class.java).remove(*ids.toLongArray())
    }
}
