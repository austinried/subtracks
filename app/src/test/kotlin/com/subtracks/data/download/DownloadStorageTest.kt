package com.subtracks.data.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadStorageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun aLegacyTreeIsRenamedWithItsContents() {
        val parent = temporaryFolder.newFolder()
        val legacy = File(parent, "downloads")
        val media = File(legacy, "1")
        media.mkdirs()
        File(media, "song").writeText("audio")
        File(legacy, ".nomedia").createNewFile()

        val root = DownloadStorage.root(parent)

        assertEquals(File(parent, "offline"), root)
        assertFalse(legacy.exists())
        assertEquals("audio", File(root, "1/song").readText())
        assertTrue(File(root, ".nomedia").exists())
    }

    @Test
    fun anExistingCurrentTreeIsKeptWhenTheProviderRecreatedTheLegacyPath() {
        val parent = temporaryFolder.newFolder()
        val legacy = File(parent, "downloads")
        val current = File(parent, "offline")
        legacy.mkdirs()
        current.mkdirs()
        File(legacy, "stale").writeText("stale")
        File(current, "current").writeText("current")

        val root = DownloadStorage.root(parent)

        assertEquals(current, root)
        assertTrue(legacy.exists())
        assertEquals("current", File(root, "current").readText())
    }

    @Test
    fun aFailedRenameKeepsUsingTheLegacyTree() {
        val parent = temporaryFolder.newFolder()
        val legacy = File(parent, "downloads")
        legacy.mkdirs()
        File(legacy, "song").writeText("audio")
        parent.setWritable(false)
        try {
            val root = DownloadStorage.root(parent)

            assertEquals(legacy, root)
            assertEquals("audio", File(root, "song").readText())
        } finally {
            parent.setWritable(true)
        }
    }

    @Test
    fun aFreshInstallUsesTheCurrentPath() {
        val parent = temporaryFolder.newFolder()

        assertEquals(File(parent, "offline"), DownloadStorage.root(parent))
    }
}
