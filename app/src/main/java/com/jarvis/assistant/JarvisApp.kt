package com.jarvis.assistant

import android.app.Application
import com.jarvis.assistant.security.SecurityManager
import com.jarvis.assistant.audio.VoskModelManager
import android.content.Context
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import com.jarvis.assistant.automation.command.CommandExecutor
import com.jarvis.assistant.automation.contacts.ContactResolver
import com.jarvis.assistant.automation.intelligence.AndroidAppLaunchDriver
import com.jarvis.assistant.automation.intelligence.AndroidBrowserLaunchDriver
import com.jarvis.assistant.automation.intelligence.AppFirstExecutionRouter
import com.jarvis.assistant.automation.intelligence.ConversationContextManager
import com.jarvis.assistant.automation.intelligence.DirectAppLauncher
import com.jarvis.assistant.automation.intelligence.HighPriorityAppLaunchQueue
import com.jarvis.assistant.automation.intelligence.PendingNotInstalledPrompt
import com.jarvis.assistant.automation.intelligence.SelfRecoveryManager
import com.jarvis.assistant.automation.intelligence.SmartTypingEngine
import com.jarvis.assistant.automation.network.NetworkRecoveryManager
import com.jarvis.assistant.automation.phone.PhoneControlManager
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.whatsapp.WhatsAppAssistant
import com.jarvis.assistant.automation.youtube.YouTubeAutomationManager
import com.jarvis.assistant.background.VoiceSessionService
import com.jarvis.assistant.data.appintelligence.AppDiscoveryManager
import com.jarvis.assistant.data.appintelligence.InstalledAppRegistry
import com.jarvis.assistant.data.appintelligence.RoomAppRegistryPersistence
import com.jarvis.assistant.data.memory.MemoryDatabase
import com.jarvis.assistant.data.memory.MemoryManager
import com.jarvis.assistant.data.memory.MemoryRepository
import com.jarvis.assistant.data.memory.RoomTaskPersistenceDelegate
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.preferences.YouTubePreferences
import com.jarvis.assistant.data.repository.ChatRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class JarvisApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var preferences: AppPreferences
        private set

    lateinit var chatRepository: ChatRepository
        private set

    lateinit var memoryDatabase: MemoryDatabase
        private set

    lateinit var memoryRepository: MemoryRepository
        private set

    lateinit var memoryManager: MemoryManager
        private set

    lateinit var youTubePreferences: YouTubePreferences
        private set

    lateinit var youTubeAutomationManager: YouTubeAutomationManager
        private set

    lateinit var contactResolver: ContactResolver
        private set

    lateinit var phoneControlManager: PhoneControlManager
        private set

    lateinit var whatsAppAssistant: WhatsAppAssistant
        private set

    lateinit var commandExecutor: CommandExecutor
        private set

    lateinit var appDiscoveryManager: AppDiscoveryManager
        private set

    lateinit var installedAppRegistry: InstalledAppRegistry
        private set

    lateinit var directAppLauncher: DirectAppLauncher
        private set

    lateinit var appFirstExecutionRouter: AppFirstExecutionRouter
        private set

    lateinit var highPriorityAppLaunchQueue: HighPriorityAppLaunchQueue
        private set

    lateinit var conversationContextManager: ConversationContextManager
        private set

    lateinit var smartTypingEngine: SmartTypingEngine
        private set

    lateinit var selfRecoveryManager: SelfRecoveryManager
        private set

    lateinit var roomTaskPersistenceDelegate: RoomTaskPersistenceDelegate
        private set

    private val _missingAppPrompts = MutableSharedFlow<PendingNotInstalledPrompt>(extraBufferCapacity = 4)
    val missingAppPrompts: SharedFlow<PendingNotInstalledPrompt> = _missingAppPrompts.asSharedFlow()

    fun emitMissingAppPrompt(prompt: PendingNotInstalledPrompt) {
        conversationContextManager.setPendingNotInstalledPrompt(prompt)
        _missingAppPrompts.tryEmit(prompt)
    }

    override fun onCreate() {
        val coldStartBeginMs = android.os.SystemClock.elapsedRealtime()
        super.onCreate()
        SecurityManager.verify(this)
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.initialize(this)
        com.jarvis.assistant.diagnostics.AutonomousLearningManager.initialize(this)
        instance = this
        preferences = AppPreferences(this)

        // Memory & SQLite Conversation History System
        memoryDatabase = MemoryDatabase.getInstance(this)
        com.jarvis.assistant.diagnostics.AutonomousLearningManager.attachLearnedInstructionDao(
            memoryDatabase.learnedInstructionDao()
        )
        chatRepository = ChatRepository(
            preferences = preferences,
            historyStore = com.jarvis.assistant.data.repository.RoomConversationHistoryStore(
                memoryDatabase.conversationTurnDao()
            )
        )
        memoryRepository = MemoryRepository(memoryDatabase.memoryDao())
        memoryManager = MemoryManager(memoryRepository, preferences, chatRepository, appScope)

        // App Intelligence & Execution Engine
        appDiscoveryManager = AppDiscoveryManager(this)
        installedAppRegistry = InstalledAppRegistry(
            persistence = RoomAppRegistryPersistence(memoryDatabase.installedAppDao()),
            discoveryManager = appDiscoveryManager
        )
        val fallbackAppResolver: (String) -> com.jarvis.assistant.data.appintelligence.InstalledAppRecord? = { query ->
            val matched = com.jarvis.assistant.util.AppLauncher.findMatchingApps(this, query).firstOrNull()
            if (matched != null) {
                appDiscoveryManager.discoverPackage(matched.packageName)
                    ?: com.jarvis.assistant.data.appintelligence.InstalledAppRecord(
                        packageName = matched.packageName,
                        appName = matched.label,
                        normalizedName = com.jarvis.assistant.automation.intelligence.AppAliasResolver.normalizeToken(matched.label),
                        aliases = com.jarvis.assistant.automation.intelligence.AppAliasResolver.buildAliasesForApp(matched.label, matched.packageName),
                        launchActivity = matched.componentName?.className,
                        category = "other",
                        versionName = "",
                        isInstalled = true,
                        isLaunchable = true,
                        lastUpdatedMs = System.currentTimeMillis()
                    )
            } else {
                null
            }
        }
        directAppLauncher = DirectAppLauncher(
            registry = installedAppRegistry,
            appDriver = AndroidAppLaunchDriver(this),
            browserDriver = AndroidBrowserLaunchDriver(this),
            fallbackAppResolver = fallbackAppResolver
        )
        appFirstExecutionRouter = AppFirstExecutionRouter(
            registry = installedAppRegistry,
            fallbackAppResolver = fallbackAppResolver
        )
        conversationContextManager = ConversationContextManager()
        smartTypingEngine = SmartTypingEngine()
        selfRecoveryManager = SelfRecoveryManager()

        // Automation Systems
        youTubePreferences = YouTubePreferences(this)
        youTubeAutomationManager = YouTubeAutomationManager(this, youTubePreferences)
        contactResolver = ContactResolver(this)
        phoneControlManager = PhoneControlManager(this, contactResolver)
        whatsAppAssistant = WhatsAppAssistant(this, contactResolver)

        highPriorityAppLaunchQueue = HighPriorityAppLaunchQueue(
            router = appFirstExecutionRouter,
            directLauncher = directAppLauncher,
            contextManager = conversationContextManager,
            scope = appScope,
            onWebsiteFallback = { website ->
                phoneControlManager.openUrlsInChromeTabs(listOf(website.url))
            },
            onMissingAppPrompt = { prompt ->
                emitMissingAppPrompt(prompt)
            }
        )

        // Command Engine
        commandExecutor = CommandExecutor(
            context = this,
            phoneManager = phoneControlManager,
            youtubeManager = youTubeAutomationManager,
            whatsappAssistant = whatsAppAssistant,
            memoryManager = memoryManager
        )

        // Central Task State Store + Network Recovery Manager
        roomTaskPersistenceDelegate = RoomTaskPersistenceDelegate(memoryDatabase)
        CentralTaskStateManager.attachPersistenceDelegate(roomTaskPersistenceDelegate)
        NetworkRecoveryManager.initialize(this, memoryDatabase.pendingTaskDao(), preferences)
        NetworkRecoveryManager.attachTaskRunner { pendingEntity ->
            if (pendingEntity.isIrreversible) {
                false
            } else {
                val parsed = com.jarvis.assistant.automation.command.CommandParser.parse(pendingEntity.command)
                val cmd = parsed.command
                if (cmd != null) {
                    commandExecutor.execute(cmd)
                    true
                } else {
                    false
                }
            }
        }

        // Automatically keep Dynamic Island foreground service alive whenever an automation task becomes active
        appScope.launch(Dispatchers.Main) {
            CentralTaskStateManager.activeTask.collect { task ->
                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.syncActiveCentralTask(task)
                val inStandbyWithoutActiveWork =
                    com.jarvis.assistant.background.JarvisConversationService.isStandby.value &&
                        task?.state?.isActiveWork != true
                if (!inStandbyWithoutActiveWork &&
                    task != null && task.shouldDisplayInOverlay() &&
                    (!VoiceSessionService.isRunning() || !com.jarvis.assistant.ui.agent.FloatingVoiceController.hasActiveOverlay()) &&
                    (preferences.isDynamicIslandEnabled || preferences.isFloatingVoiceControlEnabled) &&
                    com.jarvis.assistant.util.PermissionHelper.hasOverlayPermission(this@JarvisApp)
                ) {
                    VoiceSessionService.start(this@JarvisApp, forTask = true)
                }
            }
        }

        // Feed real Room memories, chat context, and active model into the Living Orb Knowledge Graph
        appScope.launch(Dispatchers.IO) {
            try {
                preferences.awaitSecurePrefsReady()
            } catch (_: Exception) {}
            kotlinx.coroutines.flow.combine(
                memoryRepository.getAllMemoriesFlow(),
                chatRepository.turns
            ) { memories, turns ->
                memories to turns.size
            }.collect { (memories, turnCount) ->
                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.syncIndexedContext(
                    memories = memories,
                    chatTurnCount = turnCount,
                    userName = preferences.userName,
                    userLocation = preferences.userLocation,
                    language = preferences.language,
                    aiModel = preferences.aiModel
                )
            }
        }

        VoskModelManager.init(this, appScope)
        com.jarvis.assistant.wake.WakeWordRuntimeController.initialize(this)
        appScope.launch(Dispatchers.IO) {
            try {
                val restored = roomTaskPersistenceDelegate.restoreIntoCentralManager()
                if (!com.jarvis.assistant.background.JarvisConversationService.isStandby.value &&
                    restored != null && !restored.state.isTerminal &&
                    (preferences.isDynamicIslandEnabled || preferences.isFloatingVoiceControlEnabled) &&
                    com.jarvis.assistant.util.PermissionHelper.hasOverlayPermission(this@JarvisApp)
                ) {
                    VoiceSessionService.start(this@JarvisApp, forTask = true)
                }
            } catch (_: Exception) {}
            try {
                com.jarvis.assistant.offline.OfflineModelRepository.reloadFromStorage(this@JarvisApp)
                com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(this@JarvisApp)
            } catch (_: Exception) {}
            try {
                com.jarvis.assistant.wake.WakeCallRecordingStore.initialize(this@JarvisApp)
                com.jarvis.assistant.audio.OfflineVoiceModelManager.refreshStatus(this@JarvisApp)
                com.jarvis.assistant.wake.OfflineModelPersistenceManager.reconcileAndPersistMetadata(this@JarvisApp)
                com.jarvis.assistant.wake.WakeWordRuntimeController.refreshStatus(this@JarvisApp)
                val roleStatus = com.jarvis.assistant.wake.JarvisAssistantRoleManager.inspectStatus(this@JarvisApp)
                if (roleStatus.isVoiceInteractionServiceActive &&
                    com.jarvis.assistant.wake.WakeWordRuntimeController.isDesiredActive(this@JarvisApp) &&
                    !com.jarvis.assistant.background.JarvisConversationService.isSessionOn.value &&
                    !com.jarvis.assistant.background.JarvisWakeWordService.isRunning()
                ) {
                    com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                        this@JarvisApp,
                        reason = "app_cold_start_assistant_reconcile"
                    )
                }
            } catch (_: Exception) {}
            try {
                preferences.awaitSecurePrefsReady()
                com.jarvis.assistant.data.preferences.GeminiApiKeyManager.initialize(preferences)
                com.jarvis.assistant.network.GeminiLiveWebSocket.preWarmConnection()
            } catch (_: Exception) {}
            try {
                installedAppRegistry.warmUp()
                com.jarvis.assistant.util.AppLauncher.warmUpCache(this@JarvisApp)
                com.jarvis.assistant.diagnostics.AutonomousLearningManager.indexDeviceEnvironmentSilently(
                    apps = installedAppRegistry.getInstalledApps(),
                    manufacturer = android.os.Build.MANUFACTURER.orEmpty(),
                    sdkInt = android.os.Build.VERSION.SDK_INT
                )
            } catch (_: Exception) {}
        }

        // Dynamic PackageChangeReceiver registration (required on Android 8+ for system PACKAGE_* broadcasts)
        try {
            val pkgFilter = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_PACKAGE_ADDED)
                addAction(android.content.Intent.ACTION_PACKAGE_REMOVED)
                addAction(android.content.Intent.ACTION_PACKAGE_REPLACED)
                addAction(android.content.Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            }
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                com.jarvis.assistant.data.appintelligence.PackageChangeReceiver(),
                pkgFilter,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
        } catch (_: Exception) {}

        // Real-time package install/update/uninstall tracking via LauncherApps
        try {
            val launcherApps = getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            launcherApps?.registerCallback(object : LauncherApps.Callback() {
                override fun onPackageRemoved(packageName: String?, user: UserHandle?) {
                    if (packageName.isNullOrBlank()) return
                    appScope.launch(Dispatchers.IO) {
                        installedAppRegistry.onPackageRemoved(packageName)
                        com.jarvis.assistant.util.AppLauncher.warmUpCache(this@JarvisApp, force = true)
                    }
                }
                override fun onPackageAdded(packageName: String?, user: UserHandle?) {
                    if (packageName.isNullOrBlank()) return
                    appScope.launch(Dispatchers.IO) {
                        installedAppRegistry.onPackageInstalledOrUpdated(packageName)
                        com.jarvis.assistant.util.AppLauncher.warmUpCache(this@JarvisApp, force = true)
                    }
                }
                override fun onPackageChanged(packageName: String?, user: UserHandle?) {
                    if (packageName.isNullOrBlank()) return
                    appScope.launch(Dispatchers.IO) {
                        installedAppRegistry.onPackageInstalledOrUpdated(packageName)
                        com.jarvis.assistant.util.AppLauncher.warmUpCache(this@JarvisApp, force = true)
                    }
                }
                override fun onPackagesAvailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) {
                    appScope.launch(Dispatchers.IO) {
                        installedAppRegistry.warmUp()
                        com.jarvis.assistant.util.AppLauncher.warmUpCache(this@JarvisApp, force = true)
                    }
                }
                override fun onPackagesUnavailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) {
                    if (packageNames == null || replacing) return
                    appScope.launch(Dispatchers.IO) {
                        packageNames.forEach { installedAppRegistry.onPackageRemoved(it) }
                    }
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {}

        val coldStartMs = (android.os.SystemClock.elapsedRealtime() - coldStartBeginMs).coerceAtLeast(0L)
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessingStage(
            stage = "app_cold_start",
            waitReason = if (coldStartMs > 250L) "main_thread_init_overhead" else "fast_async_init",
            action = "application_on_create",
            durationMs = coldStartMs,
            detail = "JarvisApp.onCreate completed in ${coldStartMs}ms (YouTube & AppPreferences offloaded to IO)"
        )

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var startedActivities = 0
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                com.jarvis.assistant.util.ThemeManager.applyTheme(activity)
            }
            override fun onActivityStarted(activity: android.app.Activity) {
                startedActivities++
                if (startedActivities == 1) _isAppForeground.value = true
            }
            override fun onActivityResumed(activity: android.app.Activity) {
                currentResumedActivity = activity
            }
            override fun onActivityPaused(activity: android.app.Activity) {
                if (currentResumedActivity === activity) {
                    currentResumedActivity = null
                }
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) {
                    _isAppForeground.value = false
                    VoiceSessionService.ensureOverlayIfNeeded(this@JarvisApp)
                }
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {
                if (currentResumedActivity === activity) {
                    currentResumedActivity = null
                }
            }
        })

        startMainThreadWatchdog()
    }

    private fun startMainThreadWatchdog() {
        val mainHandler = Handler(Looper.getMainLooper())
        appScope.launch(Dispatchers.Default) {
            var lastLogAtMs = 0L
            while (true) {
                kotlinx.coroutines.delay(1_800L)
                if (!_isAppForeground.value || !com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.isEnabled) {
                    continue
                }
                val sentAt = android.os.SystemClock.elapsedRealtime()
                val pong = kotlinx.coroutines.CompletableDeferred<Long>()
                mainHandler.post {
                    pong.complete(android.os.SystemClock.elapsedRealtime() - sentAt)
                }
                val delayMs = pong.await()
                val now = System.currentTimeMillis()
                if (delayMs >= 180L && (now - lastLogAtMs) >= 5_000L && _isAppForeground.value) {
                    lastLogAtMs = now
                    val activeScreen = currentResumedActivity?.javaClass?.simpleName ?: "Unknown"
                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                        action = "ui_main_thread_stall",
                        durationMs = delayMs,
                        verified = false,
                        target = activeScreen,
                        detail = "Main looper blocked ${delayMs}ms on $activeScreen"
                    )
                }
            }
        }
    }

    var currentResumedActivity: android.app.Activity? = null
        private set

    fun moveAppToBack(): Boolean {
        val act = currentResumedActivity ?: return false
        return try {
            act.moveTaskToBack(true)
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        private val _isAppForeground = MutableStateFlow(false)
        val isAppForeground: StateFlow<Boolean> = _isAppForeground.asStateFlow()

        lateinit var instance: JarvisApp
            private set
    }
}

