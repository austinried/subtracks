package com.subtracks.data.download

import java.io.File

object DownloadStorage {
    private const val LEGACY_DIRECTORY = "downloads"
    private const val DIRECTORY = "offline"

    fun root(parent: File): File {
        val legacy = parent.resolve(LEGACY_DIRECTORY)
        val current = parent.resolve(DIRECTORY)
        if (current.exists()) return current
        if (!legacy.exists() || legacy.renameTo(current)) return current
        return legacy
    }
}
