package com.subtracks.data.download

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlatformDownloadRemoverTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(DownloadManager::class.java)

    @Test
    fun aLegacyProviderEntryIsRemoved() {
        val id =
            manager.enqueue(
                DownloadManager
                    .Request(Uri.parse("https://server.example/track"))
                    .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_MUSIC, "downloads/1/s1"),
            )

        PlatformDownloadRemover(context).remove(listOf(id))

        assertFalse(manager.query(DownloadManager.Query().setFilterById(id)).use { it.moveToFirst() })
    }

    @Test
    fun noIdsIsANoOp() {
        PlatformDownloadRemover(context).remove(emptyList())
    }
}
