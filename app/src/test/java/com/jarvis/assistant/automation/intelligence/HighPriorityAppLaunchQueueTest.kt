package com.jarvis.assistant.automation.intelligence

import com.jarvis.assistant.data.appintelligence.AppRegistryPersistence
import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import com.jarvis.assistant.data.appintelligence.InstalledAppRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class HighPriorityAppLaunchQueueTest {

    private class InMemoryPersistence : AppRegistryPersistence {
        private val items = linkedMapOf<String, InstalledAppRecord>()
        override suspend fun loadAll(): List<InstalledAppRecord> = items.values.toList()
        override suspend fun upsert(record: InstalledAppRecord) {
            items[record.packageName] = record
        }
        override suspend fun upsertAll(records: List<InstalledAppRecord>) {
            records.forEach { items[it.packageName] = it }
        }
        override suspend fun markUninstalled(packageName: String, updatedMs: Long) {
            items.remove(packageName)
        }
    }

    private class RecordingAppDriver : PlatformAppLaunchDriver {
        val launched = mutableListOf<String>()
        override fun launchPackage(record: InstalledAppRecord, appNumber: Int?): Boolean {
            launched.add(record.packageName)
            return true
        }
        override fun getForegroundPackageName(): String? = launched.lastOrNull()
    }

    private class DummyBrowserDriver : BrowserLaunchDriver {
        override fun openUrl(url: String, preferCustomTabs: Boolean): Boolean = true
        override fun openPlayStore(packageName: String?, fallbackQuery: String?): Boolean = true
    }

    private fun app(pkg: String, name: String) = InstalledAppRecord(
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

    @Test
    fun `urgent queue launches installed app and deduplicates within 700ms window`() = runBlocking {
        val registry = InstalledAppRegistry(persistence = InMemoryPersistence())
        registry.syncFullInventory(listOf(app("com.whatsapp", "WhatsApp")))

        val clock = AtomicLong(10_000L)
        val driver = RecordingAppDriver()
        val launcher = DirectAppLauncher(registry, driver, DummyBrowserDriver())
        val router = AppFirstExecutionRouter(registry)
        val queue = HighPriorityAppLaunchQueue(
            router = router,
            directLauncher = launcher,
            dedupWindowMs = 700L,
            timeProvider = { clock.get() }
        )

        val first = queue.enqueueAndAwait(query = "WhatsApp")
        assertTrue(first is HighPriorityLaunchOutcome.Launched)
        assertFalse((first as HighPriorityLaunchOutcome.Launched).deduplicated)
        assertEquals(listOf("com.whatsapp"), driver.launched)

        // Second rapid trigger within 700ms deduplicates without duplicate startActivity
        clock.set(10_350L)
        val second = queue.enqueueAndAwait(query = "whatsapp")
        assertTrue(second is HighPriorityLaunchOutcome.Launched)
        assertTrue((second as HighPriorityLaunchOutcome.Launched).deduplicated)
        assertEquals(1, driver.launched.size)

        // After window elapses, launches again
        clock.set(10_800L)
        val third = queue.enqueueAndAwait(query = "WhatsApp")
        assertTrue(third is HighPriorityLaunchOutcome.Launched)
        assertFalse((third as HighPriorityLaunchOutcome.Launched).deduplicated)
        assertEquals(2, driver.launched.size)
    }

    @Test
    fun `fallback resolver prevents false NotInstalled when registry missed an installed app`() = runBlocking {
        val staleEmptyRegistry = InstalledAppRegistry(persistence = InMemoryPersistence())
        val driver = RecordingAppDriver()
        val fallbackApp = app("com.spotify.music", "Spotify")
        val fallbackResolver: (String) -> InstalledAppRecord? = { q ->
            if (q.contains("spotify", ignoreCase = true)) fallbackApp else null
        }

        val launcher = DirectAppLauncher(
            registry = staleEmptyRegistry,
            appDriver = driver,
            browserDriver = DummyBrowserDriver(),
            fallbackAppResolver = fallbackResolver
        )
        val router = AppFirstExecutionRouter(
            registry = staleEmptyRegistry,
            fallbackAppResolver = fallbackResolver
        )
        val queue = HighPriorityAppLaunchQueue(
            router = router,
            directLauncher = launcher
        )

        val outcome = queue.enqueueAndAwait(query = "Spotify")
        assertTrue("Expected Launched via fallback instead of NotInstalled, got $outcome", outcome is HighPriorityLaunchOutcome.Launched)
        assertEquals("com.spotify.music", (outcome as HighPriorityLaunchOutcome.Launched).app.packageName)
        assertEquals(listOf("com.spotify.music"), driver.launched)
    }
}
