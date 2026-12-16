package com.subtracks.e2e

import io.appium.java_client.AppiumBy
import io.appium.java_client.android.AndroidDriver
import io.appium.java_client.android.options.UiAutomator2Options
import org.junit.Assume.assumeTrue
import org.openqa.selenium.By
import org.openqa.selenium.WebElement
import org.openqa.selenium.support.ui.ExpectedConditions
import org.openqa.selenium.support.ui.WebDriverWait
import java.io.File
import java.net.URI
import java.time.Duration

const val APP_PACKAGE = "com.subtracks.nightly"
private const val REMOTE_APK = "/data/local/tmp/subtracks-e2e.apk"

fun e2eProperty(name: String): String? = System.getProperty(name)?.takeIf { it.isNotBlank() }

/** A fresh install of the APK under test on a device-farm phone, reached through Selenium Grid. */
class Device : AutoCloseable {
    val driver: AndroidDriver

    init {
        val grid = e2eProperty("e2eGridUrl")
        val apk = e2eProperty("e2eApk")
        assumeTrue("e2eGridUrl and e2eApk are not set; run tools/e2e-test.nu", grid != null && apk != null)
        val options =
            UiAutomator2Options()
                .setNewCommandTimeout(Duration.ofMinutes(5))
                .setAutoGrantPermissions(true)
        e2eProperty("e2eDevice")?.let { options.setDeviceName(it) }
        driver = AndroidDriver(URI(grid!!).toURL(), options)
        try {
            install(File(apk!!))
        } catch (e: Throwable) {
            driver.quit()
            throw e
        }
    }

    private fun install(apk: File) {
        driver.terminateApp(APP_PACKAGE)
        driver.removeApp(APP_PACKAGE)
        driver.pushFile(REMOTE_APK, apk)
        shell("pm", "install", "-r", "-g", REMOTE_APK)
        shell("rm", REMOTE_APK)
        driver.activateApp(APP_PACKAGE)
    }

    fun shell(
        command: String,
        vararg args: String,
    ): Any? = driver.executeScript("mobile: shell", mapOf("command" to command, "args" to args.toList()))

    fun text(
        value: String,
        timeout: Duration = Duration.ofSeconds(20),
    ): WebElement = waitFor(AppiumBy.xpath("//*[@text=${quote(value)}]"), timeout)

    fun field(label: String): WebElement = waitFor(AppiumBy.xpath("//android.widget.EditText[.//*[@text=${quote(label)}]]"))

    private fun waitFor(
        locator: By,
        timeout: Duration = Duration.ofSeconds(20),
    ): WebElement = WebDriverWait(driver, timeout).until(ExpectedConditions.visibilityOfElementLocated(locator))

    override fun close() {
        driver.quit()
    }

    private fun quote(value: String) = if ("'" in value) "\"$value\"" else "'$value'"
}
