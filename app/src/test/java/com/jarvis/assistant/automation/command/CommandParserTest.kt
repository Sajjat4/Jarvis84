package com.jarvis.assistant.automation.command

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserTest {

    @Test
    fun testFlashlightCommands() {
        val onRes = CommandParser.parse("Jarvis turn on the flashlight")
        assertEquals(JarvisCommand.Flash(true), onRes.command)

        val offRes = CommandParser.parse("turn off torch")
        assertEquals(JarvisCommand.Flash(false), offRes.command)
    }

    @Test
    fun testAutonomousModeAndApkCommands() {
        val autoBn = CommandParser.parse("নিজে থেকেই করে ফেলো")
        assertEquals(JarvisCommand.SetAutonomousExecutionMode(true), autoBn.command)

        val autoEn = CommandParser.parse("uninterrupted mode")
        assertEquals(JarvisCommand.SetAutonomousExecutionMode(true), autoEn.command)

        val autoBanglish = CommandParser.parse("nijeke nije theke kaj koro")
        assertEquals(JarvisCommand.SetAutonomousExecutionMode(true), autoBanglish.command)

        val downloadApk = CommandParser.parse("download apk NewPipe")
        assertTrue(downloadApk.command is JarvisCommand.DownloadApk)
        assertEquals("newpipe", (downloadApk.command as JarvisCommand.DownloadApk).appNameOrUrl)
    }

    @Test
    fun testCreateWebsiteAndMotionVideoCommands() {
        val web = CommandParser.parse("create website for Solar Agency")
        assertTrue(web.command is JarvisCommand.CreateWebsite)

        val video = CommandParser.parse("create video about Quantum Computing")
        assertTrue(video.command is JarvisCommand.CreateMotionVideo)
    }

    @Test
    fun testAmbiguousPlayQueryDetection() {
        assertTrue(CommandParser.isAmbiguousPlayQuery("it"))
        assertTrue(CommandParser.isAmbiguousPlayQuery("song"))
        assertFalse(CommandParser.isAmbiguousPlayQuery("Believer Imagine Dragons"))
    }

    @Test
    fun testStopAutomationPhrasesInBengaliAndEnglish() {
        assertTrue(CommandParser.isStopAutomationPhrase("এই অটোমেশনটা বাদ দাও"))
        assertTrue(CommandParser.isStopAutomationPhrase("অটোমেশন বন্ধ করো"))
        assertTrue(CommandParser.isStopAutomationPhrase("stop automation"))
        assertTrue(CommandParser.isStopAutomationPhrase("cancel the task"))
        assertFalse(CommandParser.isStopAutomationPhrase("open whatsapp and play music"))

        assertEquals(JarvisCommand.StopAutomation, CommandParser.parse("Jarvis এই অটোমেশনটা বাদ দাও").command)
        assertEquals(JarvisCommand.StopAutomation, CommandParser.parse("stop automation").command)
    }

    @Test
    fun testFixVideoErrorCommands() {
        assertTrue(CommandParser.parse("Jarvis fix video error").command is JarvisCommand.FixVideoError)
        assertTrue(CommandParser.parse("ভিডিও এরর ঠিক করো").command is JarvisCommand.FixVideoError)
        assertTrue(CommandParser.parse("ভিডিও বানানোর সমস্যা ঠিক করে দাও").command is JarvisCommand.FixVideoError)
        assertTrue(CommandParser.parse("8% এ আটকে থাকা ভিডিও এরর ফিক্স করো").command is JarvisCommand.FixVideoError)
    }

    @Test
    fun testDownloadableListUninstallAndAccessibilityCommands() {
        assertEquals(
            JarvisCommand.ListDownloadableApps,
            CommandParser.parse("কোন কোন অ্যাপ নামানো যাবে?").command
        )
        assertEquals(
            JarvisCommand.ListDownloadableApps,
            CommandParser.parse("what apps can you download directly").command
        )

        val uninstallBn = CommandParser.parse("Telegram আনইনস্টল করো").command as JarvisCommand.UninstallApp
        assertEquals("telegram", uninstallBn.appName.lowercase())

        val uninstallEn = CommandParser.parse("uninstall CapCut").command as JarvisCommand.UninstallApp
        assertEquals("capcut", uninstallEn.appName.lowercase())

        assertTrue(CommandParser.parse("অ্যাক্সেসিবিলিটি চালু করো").command is JarvisCommand.OpenAccessibilityPopup)
        assertTrue(CommandParser.parse("enable accessibility permission").command is JarvisCommand.OpenAccessibilityPopup)
    }
}
