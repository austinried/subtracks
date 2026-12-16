package com.subtracks.e2e

import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Duration

class AddServerTest {
    private lateinit var device: Device

    @Before
    fun setUp() {
        device = Device()
    }

    @After
    fun tearDown() {
        device.close()
    }

    @Test
    fun addingANavidromeServerSyncsItsLibrary() {
        val server = checkNotNull(e2eProperty("e2eServerUrl")) { "e2eServerUrl is not set" }

        device.field("Name").sendKeys("Navidrome")
        device.field("Server address").sendKeys(server)
        device.field("Username").sendKeys("admin")
        device.field("Password").sendKeys("password")

        device.text("Test connection").click()
        device.text("Connection OK")

        device.text("Save and sync").click()
        for (album in listOf("Retroconnaissance", "Kosmonaut", "I Don't Know What I'm Doing")) {
            device.text(album, Duration.ofMinutes(2))
        }
    }
}
