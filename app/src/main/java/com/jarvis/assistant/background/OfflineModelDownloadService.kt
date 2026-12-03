package com.jarvis.assistant.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.offline.OfflineAssetDownloadState
import com.jarvis.assistant.offline.OfflineBrainRouter
import com.jarvis.assistant.offline.OfflineModelCatalog
import com.jarvis.assistant.offline.OfflineModelRepository
import com.jarvis.assistant.security.AppIdentityVerifier
import com.jarvis.assistant.ui.offline.OfflineAiHubActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Persistent `dataSync` foreground service for downloading large offline AI models & voice packs.
 * Survives screen-off and Activity navigation/closing with live notification progress and HTTP Range resume.
 */
class OfflineModelDownloadService : Service() {

    companion object {
        private const val TAG = "OfflineDownloadSvc"

        const val ACTION_START_DOWNLOAD = "com.jarvis.assistant.offline.ACTION_START_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "com.jarvis.assistant.offline.ACTION_CANCEL_DOWNLOAD"
        const val EXTRA_MODEL_ID = "extra_model_id"

        const val CHANNEL_ID = "offline_model_download_channel"
        const val PROGRESS_NOTIFICATION_ID = 4309
        const val COMPLETE_NOTIFICATION_ID = 4310

        @Volatile
        private var isActiveRunning = false

        fun startDownload(context: Context, modelId: String) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, OfflineModelDownloadService::class.java).apply {
                action = ACTION_START_DOWNLOAD
                putExtra(EXTRA_MODEL_ID, modelId)
            }
            ContextCompat.startForegroundService(appCtx, intent)
        }

        fun cancelDownload(context: Context) {
            OfflineModelRepository.cancelDownload()
            if (isActiveRunning) {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, OfflineModelDownloadService::class.java).apply {
                    action = ACTION_CANCEL_DOWNLOAD
                }
                runCatching { appCtx.startService(intent) }
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var downloadWakeLock: PowerManager.WakeLock? = null
    private var currentModelTitle: String = ""

    override fun onCreate() {
        super.onCreate()
        isActiveRunning = true
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!AppIdentityVerifier.isTrustedRelease(this)) {
            Log.e(TAG, "Blocked download service: untrusted release signature")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        ensureChannel()

        if (intent?.action == ACTION_CANCEL_DOWNLOAD) {
            OfflineModelRepository.cancelDownload()
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val modelId = intent?.getStringExtra(EXTRA_MODEL_ID).orEmpty()
        val spec = OfflineModelCatalog.allModels.firstOrNull { it.id == modelId }
        currentModelTitle = spec?.titleBn ?: getString(R.string.offline_download_preparing_bn)

        promoteForegroundSync(
            buildProgressNotification(
                title = currentModelTitle,
                text = getString(R.string.offline_download_preparing_bn),
                progressPercent = 0,
                indeterminate = true
            )
        )

        if (spec == null) {
            Log.w(TAG, "Unknown offline model id '$modelId'; stopping service")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        acquireWakeLock()
        observeDownloadProgress()

        OfflineModelRepository.downloadAndInstall(
            context = applicationContext,
            spec = spec,
            scope = serviceScope
        ) { result ->
            result.onSuccess { asset ->
                OfflineBrainRouter.refreshStatus(applicationContext)
                postCompletionNotification(
                    title = asset.title,
                    message = getString(R.string.offline_download_complete_bn, asset.title),
                    isError = false
                )
            }.onFailure { err ->
                if (err !is kotlinx.coroutines.CancellationException) {
                    postCompletionNotification(
                        title = spec.titleBn,
                        message = getString(
                            R.string.offline_download_failed_bn,
                            err.message ?: "Error"
                        ),
                        isError = true
                    )
                }
            }
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isActiveRunning = false
        observerJob?.cancel()
        observerJob = null
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeDownloadProgress() {
        if (observerJob?.isActive == true) return
        observerJob = serviceScope.launch {
            OfflineModelRepository.downloadState.collect { st ->
                val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return@collect
                when (st) {
                    is OfflineAssetDownloadState.Downloading -> {
                        nm.notify(
                            PROGRESS_NOTIFICATION_ID,
                            buildProgressNotification(
                                title = getString(R.string.offline_download_title_bn, st.title),
                                text = String.format(
                                    "%d%% • %.1f MB / %.1f MB",
                                    st.progressPercent,
                                    st.downloadedMb,
                                    st.totalMb
                                ),
                                progressPercent = st.progressPercent,
                                indeterminate = st.totalMb <= 0f
                            )
                        )
                    }
                    is OfflineAssetDownloadState.Installing -> {
                        nm.notify(
                            PROGRESS_NOTIFICATION_ID,
                            buildProgressNotification(
                                title = getString(R.string.offline_download_installing_bn, st.title),
                                text = st.stageLabel,
                                progressPercent = 100,
                                indeterminate = true
                            )
                        )
                    }
                    OfflineAssetDownloadState.Idle,
                    is OfflineAssetDownloadState.Error -> Unit
                }
            }
        }
    }

    private fun promoteForegroundSync(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    PROGRESS_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(PROGRESS_NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "dataSync startForeground failed cleanly: ${t.message}")
            runCatching { startForeground(PROGRESS_NOTIFICATION_ID, notification) }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.offline_download_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.offline_download_channel_desc)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        progressPercent: Int,
        indeterminate: Boolean
    ): Notification {
        val openIntent = Intent(this, OfflineAiHubActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            901,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, OfflineModelDownloadService::class.java).apply {
            action = ACTION_CANCEL_DOWNLOAD
        }
        val cancelPending = PendingIntent.getService(
            this,
            902,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, progressPercent.coerceIn(0, 100), indeterminate)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.offline_download_cancel_bn),
                cancelPending
            )
            .build()
    }

    private fun postCompletionNotification(title: String, message: String, isError: Boolean) {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val openIntent = Intent(this, OfflineAiHubActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPending = PendingIntent.getActivity(
                this,
                903,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(openPending)
                .setAutoCancel(true)
                .setPriority(
                    if (isError) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_LOW
                )
                .build()
            nm.notify(COMPLETE_NOTIFICATION_ID, notif)
        }
    }

    private fun acquireWakeLock() {
        if (downloadWakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
            downloadWakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:OfflineModelDownload"
            ).apply {
                setReferenceCounted(false)
                acquire(45 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { downloadWakeLock?.takeIf { it.isHeld }?.release() }
        downloadWakeLock = null
    }
}
