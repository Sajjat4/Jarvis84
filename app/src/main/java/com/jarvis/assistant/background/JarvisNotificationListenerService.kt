package com.jarvis.assistant.background

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class JarvisNotificationItem(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val postTimeMs: Long,
    val isOngoing: Boolean,
    val isClearable: Boolean,
    val hasReplyAction: Boolean,
    val actionTitles: List<String>
)

class JarvisNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "JarvisNotifListener"

        @Volatile
        private var instance: JarvisNotificationListenerService? = null

        private val cachedItems = CopyOnWriteArrayList<JarvisNotificationItem>()

        fun isConnected(): Boolean = instance != null

        fun isPermissionGranted(context: Context): Boolean =
            runCatching {
                NotificationManagerCompat.getEnabledListenerPackages(context)
                    .contains(context.packageName)
            }.getOrDefault(false)

        fun openSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            runCatching { context.startActivity(intent) }
        }

        fun getNotifications(filterAppOrQuery: String? = null, limit: Int = 15): List<JarvisNotificationItem> {
            instance?.refreshSnapshot()
            val q = filterAppOrQuery?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val filtered = if (q.isBlank()) {
                cachedItems.toList()
            } else {
                cachedItems.filter {
                    it.appName.lowercase(Locale.ROOT).contains(q) ||
                        it.packageName.lowercase(Locale.ROOT).contains(q) ||
                        it.title.lowercase(Locale.ROOT).contains(q) ||
                        it.text.lowercase(Locale.ROOT).contains(q)
                }
            }
            return filtered.sortedByDescending { it.postTimeMs }.take(limit.coerceIn(1, 30))
        }

        fun dismiss(key: String? = null, appFilter: String? = null): Pair<Boolean, String> {
            val svc = instance ?: return false to "Notification listener service is not connected."
            svc.refreshSnapshot()
            if (!key.isNullOrBlank()) {
                val target = cachedItems.firstOrNull { it.key == key }
                    ?: return false to "Notification with key '$key' was not found."
                if (!target.isClearable) {
                    return false to "${target.appName} notification is ongoing and cannot be dismissed."
                }
                return runCatching {
                    svc.cancelNotification(target.key)
                    true to "Dismissed ${target.appName} notification: ${target.title}"
                }.getOrElse { false to "Failed to dismiss notification: ${it.message}" }
            }

            val filter = appFilter?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (filter == "all") {
                val clearableCount = cachedItems.count { it.isClearable }
                return runCatching {
                    svc.cancelAllNotifications()
                    true to "Cleared $clearableCount dismissible notification(s)."
                }.getOrElse { false to "Failed to clear notifications: ${it.message}" }
            }

            val matches = cachedItems.filter {
                it.isClearable && (
                    filter.isBlank() ||
                        it.appName.lowercase(Locale.ROOT).contains(filter) ||
                        it.packageName.lowercase(Locale.ROOT).contains(filter) ||
                        it.title.lowercase(Locale.ROOT).contains(filter)
                    )
            }
            if (matches.isEmpty()) {
                return false to "No dismissible notifications matched '${appFilter.orEmpty()}'."
            }
            var count = 0
            matches.forEach { item ->
                runCatching {
                    svc.cancelNotification(item.key)
                    count++
                }
            }
            return (count > 0) to "Dismissed $count notification(s) matching '${appFilter ?: "recent"}'."
        }

        fun reply(key: String? = null, appOrSenderFilter: String? = null, replyText: String): Pair<Boolean, String> {
            val svc = instance ?: return false to "Notification listener service is not connected."
            if (replyText.isBlank()) return false to "Reply text cannot be empty."
            val sbn = svc.findMatchingSbn(key, appOrSenderFilter)
                ?: return false to "No matching active notification found to reply to."

            val actions = sbn.notification?.actions ?: emptyArray()
            for (action in actions) {
                val remoteInputs = action.remoteInputs ?: continue
                if (remoteInputs.isEmpty() || action.actionIntent == null) continue
                return runCatching {
                    val intent = Intent()
                    val bundle = Bundle()
                    for (ri in remoteInputs) {
                        bundle.putCharSequence(ri.resultKey, replyText)
                    }
                    RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
                    action.actionIntent.send(svc, 0, intent)
                    val appLabel = svc.resolveAppName(sbn.packageName)
                    true to "Replied via $appLabel notification: \"$replyText\""
                }.getOrElse {
                    false to "Failed to send notification reply: ${it.message}"
                }
            }
            return false to "This notification does not support inline reply."
        }

        fun triggerAction(key: String? = null, appOrSenderFilter: String? = null, actionName: String? = null): Pair<Boolean, String> {
            val svc = instance ?: return false to "Notification listener service is not connected."
            val sbn = svc.findMatchingSbn(key, appOrSenderFilter)
                ?: return false to "No matching active notification found."
            val notif = sbn.notification ?: return false to "Notification payload unavailable."
            if (actionName.isNullOrBlank() || actionName.equals("open", ignoreCase = true)) {
                val pi = notif.contentIntent ?: return false to "Notification has no open action."
                return runCatching {
                    pi.send()
                    true to "Opened ${svc.resolveAppName(sbn.packageName)} notification."
                }.getOrElse { false to "Failed to open notification: ${it.message}" }
            }
            val q = actionName.trim().lowercase(Locale.ROOT)
            val action = notif.actions?.firstOrNull {
                it.title?.toString()?.lowercase(Locale.ROOT)?.contains(q) == true
            } ?: return false to "No action matching '$actionName' found on this notification."
            val pi = action.actionIntent ?: return false to "Action '${action.title}' has no PendingIntent."
            return runCatching {
                pi.send()
                true to "Triggered '${action.title}' on ${svc.resolveAppName(sbn.packageName)} notification."
            }.getOrElse { false to "Failed to trigger '${action.title}': ${it.message}" }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        refreshSnapshot()
        Log.i(TAG, "NotificationListenerService connected (active=${cachedItems.size})")
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
        Log.i(TAG, "NotificationListenerService disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshSnapshot()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshSnapshot()
    }

    private fun refreshSnapshot() {
        val list = runCatching { activeNotifications }.getOrNull() ?: return
        val mapped = ArrayList<JarvisNotificationItem>(list.size)
        for (sbn in list) {
            if (sbn.packageName == packageName) continue
            val notif = sbn.notification ?: continue
            if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) continue
            val extras = notif.extras ?: Bundle.EMPTY
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
            if (title.isBlank() && text.isBlank()) continue
            val actions = notif.actions?.mapNotNull { it.title?.toString()?.trim()?.takeIf { t -> t.isNotBlank() } }.orEmpty()
            val hasReply = notif.actions?.any { !it.remoteInputs.isNullOrEmpty() && it.actionIntent != null } == true
            mapped.add(
                JarvisNotificationItem(
                    key = sbn.key,
                    packageName = sbn.packageName,
                    appName = resolveAppName(sbn.packageName),
                    title = title,
                    text = text,
                    postTimeMs = sbn.postTime,
                    isOngoing = sbn.isOngoing,
                    isClearable = sbn.isClearable,
                    hasReplyAction = hasReply,
                    actionTitles = actions
                )
            )
        }
        cachedItems.clear()
        cachedItems.addAll(mapped)
    }

    private fun findMatchingSbn(key: String?, filter: String?): StatusBarNotification? {
        val list = runCatching { activeNotifications }.getOrNull() ?: return null
        if (!key.isNullOrBlank()) {
            return list.firstOrNull { it.key == key }
        }
        val q = filter?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return list
            .filter { it.packageName != packageName }
            .sortedByDescending { it.postTime }
            .firstOrNull { sbn ->
                if (q.isBlank()) return@firstOrNull true
                val extras = sbn.notification?.extras ?: Bundle.EMPTY
                val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                val app = resolveAppName(sbn.packageName)
                app.lowercase(Locale.ROOT).contains(q) ||
                    sbn.packageName.lowercase(Locale.ROOT).contains(q) ||
                    title.lowercase(Locale.ROOT).contains(q) ||
                    text.lowercase(Locale.ROOT).contains(q)
            }
    }

    private fun resolveAppName(pkg: String): String =
        runCatching {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg)
}
