package com.jarvis.assistant.automation.apk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutonomousApkManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testIsValidApkHeader_validZipMagicBytes() {
        val validHeader = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        assertTrue(AutonomousApkManager.isValidApkHeader(validHeader))
    }

    @Test
    fun testIsValidApkHeader_rejectsHtmlAndEmptyPayloads() {
        val htmlHeader = "<!DOCTYPE html><html>".toByteArray(Charsets.UTF_8)
        assertFalse(AutonomousApkManager.isValidApkHeader(htmlHeader))
        assertFalse(AutonomousApkManager.isValidApkHeader(byteArrayOf(0x50, 0x4B)))
        assertFalse(AutonomousApkManager.isValidApkHeader(byteArrayOf()))
    }

    @Test
    fun testIsValidApkFile_distinguishesRealApkFromHtmlPage() {
        val realApk = tempFolder.newFile("valid.apk")
        realApk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x00))
        assertTrue(AutonomousApkManager.isValidApkFile(realApk))

        val fakeHtmlApk = tempFolder.newFile("fake.apk")
        fakeHtmlApk.writeText("<html><body>Ad redirect page</body></html>")
        assertFalse(AutonomousApkManager.isValidApkFile(fakeHtmlApk))

        val missingFile = tempFolder.newFile("missing.apk").apply { delete() }
        assertFalse(AutonomousApkManager.isValidApkFile(missingFile))
    }

    @Test
    fun testGetSupportedAppNames_containsExpandedAppsWithoutUrls() {
        val names = AutonomousApkManager.getSupportedAppNames()
        assertTrue(names.size >= 30)
        assertTrue(names.contains("NewPipe"))
        assertTrue(names.contains("Telegram"))
        assertTrue(names.contains("WhatsApp"))
        assertTrue(names.contains("CapCut"))
        assertTrue(names.contains("IMO"))
        assertTrue(names.contains("Messenger"))
        assertTrue(names.contains("Proton VPN"))
        assertTrue(names.none {
            it.contains("http", ignoreCase = true) ||
                it.contains(".net") ||
                it.contains(".org") ||
                it.contains(".apk", ignoreCase = true)
        })
    }

    @Test
    fun testPopularDirectPackages_includesDemoAliasAndExpandedCatalog() {
        assertTrue(AutonomousApkManager.POPULAR_DIRECT_PACKAGES.containsKey("demo"))
        assertTrue(AutonomousApkManager.POPULAR_DIRECT_PACKAGES.containsKey("demo app"))
        assertTrue(AutonomousApkManager.POPULAR_DIRECT_PACKAGES.containsKey("imo"))
        assertTrue(AutonomousApkManager.POPULAR_DIRECT_PACKAGES.containsKey("messenger"))
        assertTrue(AutonomousApkManager.POPULAR_DIRECT_PACKAGES.containsKey("discord"))
    }
}
