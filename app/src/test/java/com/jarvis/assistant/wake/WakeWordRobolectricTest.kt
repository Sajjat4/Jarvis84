package com.jarvis.assistant.wake

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.background.WakeWordBootReceiver
import com.jarvis.assistant.util.PermissionHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WakeWordRobolectricTest {

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WakeWordDiagnostics.clearForTesting()
    }

    @Test
    fun notifications_createStandbyMinAndAttentionHighChannelsAndRateLimit30MinPerCause() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        WakeWordNotifications.ensureChannels(context)

        val standbyCh = nm.getNotificationChannel(WakeWordNotifications.CHANNEL_STANDBY)
        val attentionCh = nm.getNotificationChannel(WakeWordNotifications.CHANNEL_ATTENTION)
        assertNotNull(standbyCh)
        assertNotNull(attentionCh)
        assertEquals(NotificationManager.IMPORTANCE_MIN, standbyCh!!.importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, attentionCh!!.importance)
        assertFalse(WakeWordNotifications.isStandbyChannelBlocked(context))

        // Grant POST_NOTIFICATIONS in Robolectric shadow
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val lastShownMap = mutableMapOf<String, Long>()
        val t0 = 1_700_000_000_000L

        assertTrue(
            WakeWordNotifications.postAttentionNotificationIfAllowed(
                context = context,
                cause = "blocked_bg_mic",
                title = "Tap to resume",
                message = "Background mic withheld",
                nowMs = t0,
                lastShownProvider = { lastShownMap[it] ?: 0L },
                lastShownRecorder = { c, ts -> lastShownMap[c] = ts }
            )
        )

        // Same cause within 30 min -> rate-limited
        assertFalse(
            WakeWordNotifications.postAttentionNotificationIfAllowed(
                context = context,
                cause = "blocked_bg_mic",
                title = "Tap to resume",
                message = "Background mic withheld",
                nowMs = t0 + 10 * 60 * 1000L,
                lastShownProvider = { lastShownMap[it] ?: 0L },
                lastShownRecorder = { c, ts -> lastShownMap[c] = ts }
            )
        )

        // Different cause -> allowed immediately
        assertTrue(
            WakeWordNotifications.postAttentionNotificationIfAllowed(
                context = context,
                cause = "standby_channel_blocked",
                title = "Channel disabled",
                message = "Enable notification channel",
                nowMs = t0 + 10 * 60 * 1000L,
                lastShownProvider = { lastShownMap[it] ?: 0L },
                lastShownRecorder = { c, ts -> lastShownMap[c] = ts }
            )
        )

        // Same cause after 31 min -> allowed again
        assertTrue(
            WakeWordNotifications.postAttentionNotificationIfAllowed(
                context = context,
                cause = "blocked_bg_mic",
                title = "Tap to resume",
                message = "Background mic withheld",
                nowMs = t0 + 31 * 60 * 1000L,
                lastShownProvider = { lastShownMap[it] ?: 0L },
                lastShownRecorder = { c, ts -> lastShownMap[c] = ts }
            )
        )
    }

    @Test
    fun watchdogScheduler_schedulesTaskRemovedAndKeepAliveAlarmsAndCancelsCleanly() {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(am)

        WakeWordWatchdogScheduler.scheduleTaskRemovedAlarms(context) { 100_000L }
        assertTrue(shadowAm.scheduledAlarms.size >= 2)

        WakeWordWatchdogScheduler.scheduleKeepAliveAlarm(
            context = context,
            delayMs = 5 * 60 * 1000L,
            reason = WakeStartReason.ALARM_WATCHDOG.wireName
        ) { 100_000L }
        assertTrue(shadowAm.scheduledAlarms.size >= 3)

        WakeWordWatchdogScheduler.cancelAllWatchdogs(context)
        assertTrue(shadowAm.scheduledAlarms.isEmpty())
    }

    @Test
    fun bootReceiver_schedulesAlarmAndDelegatesStartOnBootCompleted() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(am)

        val receiver = WakeWordBootReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertTrue(shadowAm.scheduledAlarms.isNotEmpty())
        assertTrue(
            WakeWordDiagnostics.getEntriesSnapshot().any {
                it.type == DiagnosticEventType.MODEL_CHECKED &&
                    it.message.contains("BOOT_COMPLETED")
            }
        )
    }

    @Test
    fun runtimeController_deniedPermissionEntersBlockedStateAndHandoffRecoveryUnwindsCleanly() {
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertFalse(PermissionHelper.hasRecordAudioPermission(context))

        WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
            context,
            reason = WakeStartReason.USER_TOGGLE.wireName
        )
        assertEquals(
            WakeWordRuntimeState.BLOCKED_PERMISSION,
            WakeWordRuntimeController.runtimeSnapshot.value.state
        )

        // Now grant mic permission and ensure notifyVoiceSessionEnded(resumeStandby = false) sets STOPPED_BY_USER
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        WakeWordRuntimeController.notifyVoiceSessionEnded(context, resumeStandby = false)
        assertEquals(
            WakeWordRuntimeState.STOPPED_BY_USER,
            WakeWordRuntimeController.runtimeSnapshot.value.state
        )
    }

    @Test
    fun callRecordingStore_prunesExpiredClipsWhileKeepingRecentClips() {
        val dir = WakeCallRecordingStore.getCaptureDirectory(context)
        dir.mkdirs()
        val nowMs = 1_700_000_000_000L
        val oldTs = nowMs - (10L * 86_400_000L) // 10 days old
        val recentTs = nowMs - (2L * 86_400_000L) // 2 days old

        val oldRec = WakeCallRecordingStore.recordCaptureSync(
            context = context,
            pcmBytes = ByteArray(320) { 1 },
            durationMs = 10L,
            recognizedText = "jarvis",
            outcome = WakeCallOutcome.ACCEPTED,
            reasonCode = "ok",
            reasonDetail = "old",
            confidence = 0.9,
            rawRms = 0.05f,
            boostedRms = 0.05f,
            peakNormalized = 0.2f,
            noiseFloor = 0.01f,
            gateThreshold = 0.02f,
            avgPreampGain = 1.0f,
            sensitivity = "Normal",
            modelId = "en-in-small",
            modelTitle = "Test",
            isModelLoaded = true,
            isDefaultAssistant = false,
            isVoiceInteractionActive = false,
            isAppClosed = false,
            isWakeWordEnabled = true,
            isScreenOff = false,
            audioRoute = "Built-in Mic",
            timestampMs = oldTs
        )
        val recentRec = WakeCallRecordingStore.recordCaptureSync(
            context = context,
            pcmBytes = ByteArray(320) { 2 },
            durationMs = 10L,
            recognizedText = "hey jarvis",
            outcome = WakeCallOutcome.ACCEPTED,
            reasonCode = "ok",
            reasonDetail = "recent",
            confidence = 0.92,
            rawRms = 0.06f,
            boostedRms = 0.06f,
            peakNormalized = 0.2f,
            noiseFloor = 0.01f,
            gateThreshold = 0.02f,
            avgPreampGain = 1.0f,
            sensitivity = "Normal",
            modelId = "en-in-small",
            modelTitle = "Test",
            isModelLoaded = true,
            isDefaultAssistant = false,
            isVoiceInteractionActive = false,
            isAppClosed = false,
            isWakeWordEnabled = true,
            isScreenOff = false,
            audioRoute = "Built-in Mic",
            timestampMs = recentTs
        )
        assertNotNull(oldRec)
        assertNotNull(recentRec)
        assertTrue(File(dir, oldRec!!.audioFileName).exists())
        assertTrue(File(dir, recentRec!!.audioFileName).exists())

        val pruned = WakeCallRecordingStore.pruneOlderThanDays(
            context = context,
            retentionDays = 7,
            nowMs = nowMs
        )
        assertTrue(pruned >= 1)
        assertFalse(File(dir, oldRec.audioFileName).exists())
        assertTrue(File(dir, recentRec.audioFileName).exists())
        assertNull(WakeCallRecordingStore.recordsFlow.value.firstOrNull { it.id == oldRec.id })
        assertNotNull(WakeCallRecordingStore.recordsFlow.value.firstOrNull { it.id == recentRec.id })
    }
}
