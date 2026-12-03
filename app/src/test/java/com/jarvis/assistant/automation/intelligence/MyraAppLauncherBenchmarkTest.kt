package com.jarvis.assistant.automation.intelligence

import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.data.appintelligence.AppRegistryPersistence
import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import com.jarvis.assistant.data.appintelligence.InstalledAppRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprehensive verification & latency benchmark for the MYRA-style 7-stage intelligent
 * app discovery, multilingual matching, disabled-app handling, offline fast-launch,
 * and dynamic registry synchronization pipeline.
 */
class MyraAppLauncherBenchmarkTest {

    private class FakePersistence : AppRegistryPersistence {
        val store = linkedMapOf<String, InstalledAppRecord>()
        override suspend fun loadAll(): List<InstalledAppRecord> = store.values.filter { it.isInstalled }
        override suspend fun upsert(record: InstalledAppRecord) {
            store[record.packageName] = record
        }
        override suspend fun upsertAll(records: List<InstalledAppRecord>) {
            records.forEach { store[it.packageName] = it }
        }
        override suspend fun markUninstalled(packageName: String, updatedMs: Long) {
            store.remove(packageName)
        }
    }

    private class FakeAppDriver : PlatformAppLaunchDriver {
        val launchedPackages = mutableListOf<String>()
        var currentForeground: String? = null
        override fun launchPackage(record: InstalledAppRecord, appNumber: Int?): Boolean {
            if (!record.isEnabled) return false
            launchedPackages.add(record.packageName)
            currentForeground = record.packageName
            return true
        }
        override fun getForegroundPackageName(): String? = currentForeground
    }

    private class FakeBrowserDriver : BrowserLaunchDriver {
        val openedUrls = mutableListOf<String>()
        val openedPlayStore = mutableListOf<Pair<String?, String?>>()
        override fun openUrl(url: String, preferCustomTabs: Boolean): Boolean {
            openedUrls.add(url)
            return true
        }
        override fun openPlayStore(packageName: String?, fallbackQuery: String?): Boolean {
            openedPlayStore.add(packageName to fallbackQuery)
            return true
        }
    }

    private fun app(
        pkg: String,
        name: String,
        isEnabled: Boolean = true,
        isSystemApp: Boolean = false
    ) = InstalledAppRecord(
        packageName = pkg,
        appName = name,
        normalizedName = AppAliasResolver.normalizeToken(name),
        aliases = AppAliasResolver.buildAliasesForApp(name, pkg),
        launchActivity = "$pkg.MainActivity",
        category = "app",
        versionName = "1.0",
        isInstalled = true,
        isLaunchable = isEnabled,
        lastUpdatedMs = 1000L,
        isSystemApp = isSystemApp,
        isEnabled = isEnabled
    )

    private fun populatedRegistry(): InstalledAppRegistry {
        val reg = InstalledAppRegistry(persistence = FakePersistence())
        runBlocking {
            val base = mutableListOf(
                app("com.openai.chatgpt", "ChatGPT"),
                app("com.whatsapp", "WhatsApp"),
                app("com.whatsapp.w4b", "WhatsApp Business"),
                app("com.google.android.youtube", "YouTube"),
                app("com.facebook.katana", "Facebook"),
                app("com.facebook.orca", "Messenger"),
                app("com.instagram.android", "Instagram"),
                app("com.spotify.music", "Spotify"),
                app("org.telegram.messenger", "Telegram"),
                app("com.discord", "Discord"),
                app("com.bKash.customerapp", "bKash"),
                app("com.google.android.apps.nbu.files", "Files by Google"),
                app("com.android.chrome", "Chrome", isSystemApp = true),
                app("com.google.android.apps.maps", "Maps", isEnabled = false, isSystemApp = true)
            )
            // Populate 65 extra realistic apps (80 total) to test realistic device inventory speed
            for (i in 1..66) {
                base.add(app("com.vendor.utility$i", "Utility Tool $i"))
            }
            reg.syncFullInventory(base)
        }
        return reg
    }

    @Test
    fun scenario01And02_exactAndCaseInsensitiveMatching() {
        val apps = populatedRegistry().getInstalledApps()

        val exact = AppNameMatcher.matchWithMetrics("Instagram", apps)
        assertTrue(exact.result is AppResolutionResult.ExactMatch)
        assertEquals("com.instagram.android", (exact.result as AppResolutionResult.ExactMatch).record.packageName)

        val lower = AppNameMatcher.matchWithMetrics("messenger", apps)
        assertTrue(lower.result is AppResolutionResult.ExactMatch)
        assertEquals("com.facebook.orca", (lower.result as AppResolutionResult.ExactMatch).record.packageName)

        val upper = AppNameMatcher.matchWithMetrics("YOUTUBE", apps)
        assertTrue(upper.result is AppResolutionResult.ExactMatch)
        assertEquals("com.google.android.youtube", (upper.result as AppResolutionResult.ExactMatch).record.packageName)

        val pkgExact = AppNameMatcher.matchWithMetrics("com.spotify.music", apps)
        assertEquals(AppMatchStage.EXACT_PACKAGE, pkgExact.stage)
    }

    @Test
    fun scenario03To06_typoInstgramAndBengaliMessengerWhatsappYoutube() {
        val apps = populatedRegistry().getInstalledApps()

        // 3. "instgram" typo -> Instagram
        val instgram = AppNameMatcher.matchWithMetrics("instgram", apps)
        assertTrue("Expected Fuzzy/Alias for 'instgram', got ${instgram.result}",
            instgram.result is AppResolutionResult.FuzzyMatch || instgram.result is AppResolutionResult.AliasMatch)
        val igPkg = when (val r = instgram.result) {
            is AppResolutionResult.FuzzyMatch -> r.record.packageName
            is AppResolutionResult.AliasMatch -> r.record.packageName
            else -> ""
        }
        assertEquals("com.instagram.android", igPkg)

        // 4. "মেসেনজার" -> Messenger
        val messengerBn = AppAliasResolver.resolveInstalled("মেসেনজার", apps)
        assertTrue(messengerBn is AppResolutionResult.AliasMatch || messengerBn is AppResolutionResult.FuzzyMatch)
        val msgPkg = when (messengerBn) {
            is AppResolutionResult.AliasMatch -> messengerBn.record.packageName
            is AppResolutionResult.FuzzyMatch -> messengerBn.record.packageName
            else -> ""
        }
        assertEquals("com.facebook.orca", msgPkg)

        // 5. "হোয়াটসাপ" -> WhatsApp
        val waBn = AppAliasResolver.resolveInstalled("হোয়াটসাপ", apps)
        assertTrue(waBn is AppResolutionResult.AliasMatch)
        assertEquals("com.whatsapp", (waBn as AppResolutionResult.AliasMatch).record.packageName)

        // 6. "ইউটুব" -> YouTube
        val ytBn = AppAliasResolver.resolveInstalled("ইউটুব", apps)
        assertTrue(ytBn is AppResolutionResult.AliasMatch)
        assertEquals("com.google.android.youtube", (ytBn as AppResolutionResult.AliasMatch).record.packageName)
    }

    @Test
    fun scenario07And08_phoneticAndFuzzyMatching() {
        val apps = populatedRegistry().getInstalledApps()

        // Unseen Bengali phonetic transliteration ("স্পটিফাইই" / "ডিস্কর্ড") and English phonetics ("spotifai", "discrd")
        val phoneticBn = AppNameMatcher.matchWithMetrics("ডিসকর্ড", apps)
        assertTrue("Expected Discord resolution, got ${phoneticBn.result}",
            phoneticBn.result is AppResolutionResult.AliasMatch || phoneticBn.result is AppResolutionResult.FuzzyMatch)
        val discordPkg = when (val r = phoneticBn.result) {
            is AppResolutionResult.AliasMatch -> r.record.packageName
            is AppResolutionResult.FuzzyMatch -> r.record.packageName
            else -> ""
        }
        assertEquals("com.discord", discordPkg)

        val phoneticEn = AppNameMatcher.matchWithMetrics("spotifai", apps)
        assertTrue("Expected Spotify phonetic match, got ${phoneticEn.result}",
            phoneticEn.result is AppResolutionResult.FuzzyMatch)
        assertEquals("com.spotify.music", (phoneticEn.result as AppResolutionResult.FuzzyMatch).record.packageName)

        val fuzzy = AppNameMatcher.matchWithMetrics("cahtgpt", apps)
        assertTrue(fuzzy.result is AppResolutionResult.FuzzyMatch)
        assertEquals("com.openai.chatgpt", (fuzzy.result as AppResolutionResult.FuzzyMatch).record.packageName)

        // Token overlap
        val tokenMatch = AppNameMatcher.matchWithMetrics("files google", apps)
        assertTrue(tokenMatch.result is AppResolutionResult.AliasMatch || tokenMatch.result is AppResolutionResult.ExactMatch)
        val filesPkg = when (val r = tokenMatch.result) {
            is AppResolutionResult.AliasMatch -> r.record.packageName
            is AppResolutionResult.ExactMatch -> r.record.packageName
            else -> ""
        }
        assertEquals("com.google.android.apps.nbu.files", filesPkg)
    }

    @Test
    fun scenario09To11_notInstalledDisambiguationAndDisabledAppHandling() {
        val reg = populatedRegistry()
        val appDriver = FakeAppDriver()
        val browserDriver = FakeBrowserDriver()
        val launcher = DirectAppLauncher(reg, appDriver, browserDriver)

        // 9. Not installed -> 3 options (Play Store, Verified Website, Cancel)
        val missing = launcher.launch("Netflix")
        assertTrue(missing is DirectLaunchResult.NotInstalled)
        val prompt = (missing as DirectLaunchResult.NotInstalled).prompt
        assertEquals("https://www.netflix.com", prompt.verifiedWebsiteUrl)
        assertEquals(3, prompt.options.size)

        // 10. Ambiguous prefix -> DisambiguationRequired
        val ambig = launcher.launch("whats")
        assertTrue(ambig is DirectLaunchResult.DisambiguationRequired)
        assertEquals(2, (ambig as DirectLaunchResult.DisambiguationRequired).candidates.size)

        // 11. Disabled app -> clear DisabledApp result instead of false NotInstalled
        val disabledRes = launcher.launch("Maps")
        assertTrue("Expected DisabledApp for Maps, got $disabledRes", disabledRes is DirectLaunchResult.DisabledApp)
        val disabledPrompt = (disabledRes as DirectLaunchResult.DisabledApp).promptMessage
        assertTrue(disabledPrompt.contains("disabled", ignoreCase = true))
        assertFalse(appDriver.launchedPackages.contains("com.google.android.apps.maps"))
    }

    @Test
    fun scenario12And13_dynamicSyncAndOfflineCommandExecutionWithoutLlm() = runBlocking {
        val persistence = FakePersistence()
        val reg = InstalledAppRegistry(persistence = persistence)
        reg.syncFullInventory(listOf(app("com.instagram.android", "Instagram"), app("com.facebook.orca", "Messenger")))

        val appDriver = FakeAppDriver()
        val browserDriver = FakeBrowserDriver()
        val launcher = DirectAppLauncher(reg, appDriver, browserDriver)
        val router = AppFirstExecutionRouter(reg)
        val queue = HighPriorityAppLaunchQueue(router = router, directLauncher = launcher)

        // 12. Dynamic install -> launch -> disable -> re-enable -> uninstall
        reg.saveOrUpdate(app("com.netflix.mediaclient", "Netflix"))
        assertNotNull(reg.findByPackage("com.netflix.mediaclient"))

        reg.onPackageEnabledStateChanged("com.netflix.mediaclient", enabled = false)
        val whenDisabled = queue.enqueueAndAwait("Netflix")
        assertTrue(whenDisabled is HighPriorityLaunchOutcome.DisabledApp)

        reg.onPackageEnabledStateChanged("com.netflix.mediaclient", enabled = true)
        val whenReEnabled = queue.enqueueAndAwait("Netflix")
        assertTrue(whenReEnabled is HighPriorityLaunchOutcome.Launched)

        reg.onPackageRemoved("com.netflix.mediaclient")
        assertNull(reg.findByPackage("com.netflix.mediaclient"))

        // 13. Offline zero-LLM CommandParser -> HighPriorityAppLaunchQueue dispatch
        val commands = listOf(
            "open instgram" to "com.instagram.android",
            "মেসেনজার খোলো" to "com.facebook.orca"
        )
        for ((spoken, expectedPkg) in commands) {
            val parsed = CommandParser.parse(spoken)
            assertTrue("Expected OpenApp for '$spoken', got ${parsed.command}", parsed.command is JarvisCommand.OpenApp)
            val query = (parsed.command as JarvisCommand.OpenApp).packageName
            val outcome = queue.enqueueAndAwait(query = query, rawUserInput = spoken)
            assertTrue("Expected Launched for '$spoken', got $outcome", outcome is HighPriorityLaunchOutcome.Launched)
            assertEquals(expectedPkg, (outcome as HighPriorityLaunchOutcome.Launched).app.packageName)
        }
    }

    @Test
    fun scenario14_measuredLatencyBenchmarkSub10MsResolutionAndLaunch() {
        val reg = populatedRegistry()
        val appDriver = FakeAppDriver()
        val browserDriver = FakeBrowserDriver()
        val launcher = DirectAppLauncher(reg, appDriver, browserDriver)

        val queries = listOf(
            "Instagram",
            "instgram",
            "মেসেনজার",
            "হোয়াটসাপ",
            "ইউটুব",
            "cahtgpt",
            "spotifai",
            "wa"
        )

        // Warm JIT
        repeat(40) { idx ->
            launcher.launch(queries[idx % queries.size])
        }

        val resolutionTimesNs = mutableListOf<Long>()
        val totalLaunchTimesNs = mutableListOf<Long>()

        val iterations = 400
        for (i in 0 until iterations) {
            val q = queries[i % queries.size]
            val t0 = System.nanoTime()
            val res = launcher.launch(q)
            val totalNs = System.nanoTime() - t0
            assertTrue("Expected Launched for '$q', got $res", res is DirectLaunchResult.Launched)
            val launched = res as DirectLaunchResult.Launched
            resolutionTimesNs.add(launched.resolutionTimeNs)
            totalLaunchTimesNs.add(totalNs)
        }

        val avgResolutionMs = resolutionTimesNs.average() / 1_000_000.0
        val sortedRes = resolutionTimesNs.sorted()
        val p95ResolutionMs = sortedRes[(sortedRes.size * 0.95).toInt()] / 1_000_000.0
        val avgLaunchMs = totalLaunchTimesNs.average() / 1_000_000.0

        println(
            "MYRA_BENCHMARK apps=80 iterations=$iterations " +
                "avgResolutionMs=${"%.3f".format(avgResolutionMs)} " +
                "p95ResolutionMs=${"%.3f".format(p95ResolutionMs)} " +
                "avgTotalLaunchMs=${"%.3f".format(avgLaunchMs)}"
        )

        assertTrue("Expected avg resolution < 10ms, got ${avgResolutionMs}ms", avgResolutionMs < 10.0)
        assertTrue("Expected p95 resolution < 15ms, got ${p95ResolutionMs}ms", p95ResolutionMs < 15.0)
    }
}
