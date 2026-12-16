import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
}

ktlint {
    version.set(libs.versions.ktlint.get())
}

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    testImplementation(libs.appium.java.client)
    testImplementation(libs.selenium.remote.driver)
    testImplementation(libs.selenium.support)
    testImplementation(libs.junit)
}

tasks.test {
    for (name in listOf("e2eGridUrl", "e2eApk", "e2eServerUrl", "e2eDevice")) {
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}
