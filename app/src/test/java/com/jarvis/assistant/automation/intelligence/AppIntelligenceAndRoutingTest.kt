package com.jarvis.assistant.automation.intelligence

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

class AppIntelligenceAndRoutingTest {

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

    private class FakeAppDriver(
        private val foregroundAfterLaunch: String? = null,
        private val failLaunch: Boolean = false
    ) : PlatformAppLaunchDriver {
        val launchedPackages = mutableListOf<String>()
        var currentForeground: String? = null

        override fun launchPackage(record: InstalledAppRecord, appNumber: Int?): Boolean {
            if (failLaunch) return false
            launchedPackages.add(record.packageName)
            currentForeground = foregroundAfterLaunch ?: record.packageName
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

    private fun sampleApp(
        pkg: String,
        name: String
    ) = InstalledAppRecord(
        packageName = pkg,
        appName = name,
        normalizedName = AppAliasResolver.normalizeToken(name),
        aliases = AppAliasResolver.buildAliasesForApp(name, pkg),
        launchActivity = "$pkg.MainActivity",
        category = "app",
        versionName = "1.0",
        isInstalled = true,
        isLaunchable = true,
        lastUpdatedMs = 1000L
    )

    private fun seededRegistry(): InstalledAppRegistry {
        val reg = InstalledAppRegistry(persistence = FakePersistence())
        runBlocking {
            reg.syncFullInventory(
                listOf(
                    sampleApp("com.openai.chatgpt", "ChatGPT"),
                    sampleApp("com.whatsapp", "WhatsApp"),
                    sampleApp("com.google.android.youtube", "YouTube"),
                    sampleApp("com.facebook.katana", "Facebook"),
                    sampleApp("com.instagram.android", "Instagram"),
                    sampleApp("com.bKash.customerapp", "bKash")
                )
            )
        }
        return reg
    }

    @Test
    fun test01_exactEnglishAppNameMatching() {
        val apps = seededRegistry().getInstalledApps()
        val chatgpt = AppAliasResolver.resolveInstalled("ChatGPT", apps)
        assertTrue(chatgpt is AppResolutionResult.ExactMatch)
        assertEquals("com.openai.chatgpt", (chatgpt as AppResolutionResult.ExactMatch).record.packageName)

        val yt = AppAliasResolver.resolveInstalled("youtube", apps)
        assertTrue(yt is AppResolutionResult.ExactMatch)
        assertEquals("com.google.android.youtube", (yt as AppResolutionResult.ExactMatch).record.packageName)
    }

    @Test
    fun test02_bengaliScriptAndBanglishAliasResolution() {
        val apps = seededRegistry().getInstalledApps()

        val bnChatGpt = AppAliasResolver.resolveInstalled("চ্যাটজিপিটি", apps)
        assertTrue(bnChatGpt is AppResolutionResult.AliasMatch)
        assertEquals("com.openai.chatgpt", (bnChatGpt as AppResolutionResult.AliasMatch).record.packageName)

        val bnVariantChatGpt = AppAliasResolver.resolveInstalled("চেটজিপিটি খোলো", apps)
        assertTrue(bnVariantChatGpt is AppResolutionResult.AliasMatch)
        assertEquals("com.openai.chatgpt", (bnVariantChatGpt as AppResolutionResult.AliasMatch).record.packageName)

        val bnWa = AppAliasResolver.resolveInstalled("হোয়াটসঅ্যাপ", apps)
        assertTrue(bnWa is AppResolutionResult.AliasMatch)
        assertEquals("com.whatsapp", (bnWa as AppResolutionResult.AliasMatch).record.packageName)

        val bnBkash = AppAliasResolver.resolveInstalled("বিকাশ", apps)
        assertTrue(bnBkash is AppResolutionResult.AliasMatch)
        assertEquals("com.bKash.customerapp", (bnBkash as AppResolutionResult.AliasMatch).record.packageName)
    }

    @Test
    fun test03_abbreviationsFuzzyTypoAndDisambiguation() {
        val reg = seededRegistry()
        val apps = reg.getInstalledApps()

        // Abbreviations
        val wa = AppAliasResolver.resolveInstalled("wa", apps)
        assertTrue(wa is AppResolutionResult.AliasMatch)
        assertEquals("com.whatsapp", (wa as AppResolutionResult.AliasMatch).record.packageName)

        val ig = AppAliasResolver.resolveInstalled("ig", apps)
        assertTrue(ig is AppResolutionResult.AliasMatch)
        assertEquals("com.instagram.android", (ig as AppResolutionResult.AliasMatch).record.packageName)

        val gpt = AppAliasResolver.resolveInstalled("gpt", apps)
        assertTrue(gpt is AppResolutionResult.AliasMatch)
        assertEquals("com.openai.chatgpt", (gpt as AppResolutionResult.AliasMatch).record.packageName)

        // Prefix match ("whatsap" -> WhatsApp) + Typo tolerance ("cahtgpt" -> ChatGPT via Levenshtein)
        val prefix = AppAliasResolver.resolveInstalled("whatsap", apps)
        assertTrue(prefix is AppResolutionResult.AliasMatch)
        assertEquals("com.whatsapp", (prefix as AppResolutionResult.AliasMatch).record.packageName)

        val typo = AppAliasResolver.resolveInstalled("cahtgpt", apps)
        assertTrue(typo is AppResolutionResult.FuzzyMatch)
        assertEquals("com.openai.chatgpt", (typo as AppResolutionResult.FuzzyMatch).record.packageName)

        // Disambiguation when both WhatsApp and WhatsApp Business match word prefix
        runBlocking {
            reg.saveOrUpdate(sampleApp("com.whatsapp.w4b", "WhatsApp Business"))
        }
        val ambig = AppAliasResolver.resolveInstalled("whats", reg.getInstalledApps())
        assertTrue(ambig is AppResolutionResult.DisambiguationRequired)
        assertEquals(2, (ambig as AppResolutionResult.DisambiguationRequired).candidates.size)
    }

    @Test
    fun test04_installedAppRegistryPersistenceAndIncrementalSync() = runBlocking {
        val persistence = FakePersistence()
        val registry = InstalledAppRegistry(persistence = persistence)

        registry.syncFullInventory(
            listOf(
                sampleApp("com.whatsapp", "WhatsApp"),
                sampleApp("com.google.android.youtube", "YouTube")
            )
        )
        assertEquals(2, registry.getInstalledApps().size)
        assertEquals(2, persistence.store.size)

        // Incremental add
        registry.saveOrUpdate(sampleApp("com.openai.chatgpt", "ChatGPT"))
        assertNotNull(registry.findByPackage("com.openai.chatgpt"))
        assertEquals(3, persistence.store.size)

        // Incremental uninstall
        registry.onPackageRemoved("com.whatsapp")
        assertNull(registry.findByPackage("com.whatsapp"))
        assertFalse(persistence.store.containsKey("com.whatsapp"))

        // Reload into fresh registry instance from Room persistence
        val reloaded = InstalledAppRegistry(persistence = persistence)
        reloaded.warmUp()
        assertEquals(2, reloaded.getInstalledApps().size)
        assertNotNull(reloaded.findByPackage("com.openai.chatgpt"))
    }

    @Test
    fun test05_installedAppDirectLaunchAndForegroundVerification() {
        val registry = seededRegistry()
        val appDriver = FakeAppDriver()
        val browserDriver = FakeBrowserDriver()
        val launcher = DirectAppLauncher(registry, appDriver, browserDriver)

        val result = launcher.launch("চ্যাটজিপিটি")
        assertTrue(result is DirectLaunchResult.Launched)
        val launched = result as DirectLaunchResult.Launched
        assertEquals("com.openai.chatgpt", launched.app.packageName)
        assertTrue(launched.verifiedForeground)
        assertEquals(listOf("com.openai.chatgpt"), appDriver.launchedPackages)
        assertTrue(browserDriver.openedUrls.isEmpty())
    }

    @Test
    fun test06_missingAppExactThreeOptionFlowNoAutoDownloadOrFakeUrl() {
        val emptyRegistry = InstalledAppRegistry(persistence = FakePersistence())
        val appDriver = FakeAppDriver()
        val browserDriver = FakeBrowserDriver()
        val launcher = DirectAppLauncher(emptyRegistry, appDriver, browserDriver)

        // Known app not installed -> prompt with Play Store + verified official website + Cancel
        val res = launcher.launch("ChatGPT")
        assertTrue(res is DirectLaunchResult.NotInstalled)
        val prompt = (res as DirectLaunchResult.NotInstalled).prompt
        assertEquals(
            "I couldn't find ChatGPT installed on your device. Would you like to open its website or install the application?",
            prompt.promptMessage
        )
        assertEquals("https://chatgpt.com", prompt.verifiedWebsiteUrl)
        assertEquals("com.openai.chatgpt", prompt.knownPackageId)
        assertEquals(3, prompt.options.size)
        assertTrue(browserDriver.openedUrls.isEmpty())
        assertTrue(browserDriver.openedPlayStore.isEmpty())

        // Option 1: Open website
        val webReply = launcher.handleMissingAppChoice(prompt, MissingAppAction.OPEN_WEBSITE)
        assertTrue(webReply.contains("https://chatgpt.com"))
        assertEquals(listOf("https://chatgpt.com"), browserDriver.openedUrls)

        // Option 2: Install on Play Store
        val storeReply = launcher.handleMissingAppChoice(prompt, MissingAppAction.OPEN_PLAY_STORE)
        assertTrue(storeReply.contains("Play Store"))
        assertEquals(listOf("com.openai.chatgpt" to "ChatGPT"), browserDriver.openedPlayStore)

        // Option 3: Cancel
        val cancelReply = launcher.handleMissingAppChoice(prompt, MissingAppAction.CANCEL)
        assertTrue(cancelReply.lowercase().contains("cancel"))

        // Unknown app -> NEVER fabricates fake domain "<app>.com"
        val unknown = launcher.launch("ZyloPhantomUnknown")
        assertTrue(unknown is DirectLaunchResult.NotInstalled)
        val unknownPrompt = (unknown as DirectLaunchResult.NotInstalled).prompt
        assertNull(unknownPrompt.verifiedWebsiteUrl)
        val websiteOpt = unknownPrompt.options.first { it.action == MissingAppAction.OPEN_WEBSITE }
        assertFalse(websiteOpt.enabled)
    }

    @Test
    fun test07_websiteAndDeepLinkResolutionWithoutUnnecessaryGoogleSearch() {
        val explicit = WebsiteResolver.resolveExplicitWebsite("open chatgpt.com")
        assertNotNull(explicit)
        assertEquals("https://chatgpt.com", explicit?.url)

        val official = WebsiteResolver.resolveVerifiedOfficialWebsiteForApp("চ্যাটজিপিটি")
        assertNotNull(official)
        assertEquals("https://chatgpt.com", official?.url)

        // Never invents fake domain for unknown app names
        assertNull(WebsiteResolver.resolveVerifiedOfficialWebsiteForApp("RandomUnverifiedApp"))

        // Deep link builders
        val ytSearch = DeepLinkResolver.buildYouTubeSearchLink("Kotlin tutorials")
        assertEquals("com.google.android.youtube", ytSearch.targetPackage)
        assertTrue(ytSearch.uriString.contains("youtube.com/results?search_query="))

        val mapsLink = DeepLinkResolver.buildMapsNavigationLink("Dhaka")
        assertEquals("com.google.android.apps.maps", mapsLink.targetPackage)
        assertTrue(mapsLink.uriString.startsWith("geo:0,0?q="))

        val playMarket = WebsiteResolver.buildPlayStoreMarketUri("com.openai.chatgpt", "ChatGPT")
        assertEquals("market://details?id=com.openai.chatgpt", playMarket)
    }

    @Test
    fun test08_appFirstExecutionRouterPriority() {
        val registry = seededRegistry()
        val router = AppFirstExecutionRouter(registry)

        // 1. Installed app requested -> RouteInstalledApp (never skips to web!)
        val installedDecision = router.route(
            ExecutionRouteRequest(rawUserInput = "চ্যাটজিপিটি খোলো", targetQuery = "ChatGPT")
        )
        assertTrue(installedDecision is ExecutionRouteDecision.RouteInstalledApp)
        assertEquals(
            "com.openai.chatgpt",
            (installedDecision as ExecutionRouteDecision.RouteInstalledApp).app.packageName
        )

        // 2. Explicit website requested -> RouteWebsite
        val explicitWebDecision = router.route(
            ExecutionRouteRequest(
                rawUserInput = "open vercel.com",
                targetQuery = "vercel.com",
                explicitWebRequested = true
            )
        )
        assertTrue(explicitWebDecision is ExecutionRouteDecision.RouteWebsite)
        assertEquals("https://vercel.com", (explicitWebDecision as ExecutionRouteDecision.RouteWebsite).website.url)

        // 3. Explicit Google search requested -> RouteGoogleSearch
        val searchDecision = router.route(
            ExecutionRouteRequest(
                rawUserInput = "search on google Kotlin Coroutines",
                targetQuery = "Kotlin Coroutines",
                explicitGoogleSearchRequested = true
            )
        )
        assertTrue(searchDecision is ExecutionRouteDecision.RouteGoogleSearch)
        assertTrue((searchDecision as ExecutionRouteDecision.RouteGoogleSearch).searchUrl.contains("google.com/search"))
    }
}
