package app.jfconnect

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Sends the phone's notifications to the PC, where jfremote shows them on the desktop.
 *
 * Android starts and keeps this service by itself once the user has allowed notification access
 * to jfconnect (Settings > Notifications > Notification access), the app does not have to be open.
 * The switch on the Settings screen ([Settings.forwardNotifications]) decides whether anything is
 * sent: off, the service stays bound and ignores every notification.
 *
 * Not sent: what the user does not get interrupted by (silent notifications), ongoing ones (a
 * playing song, a running service, a download's progress), group summaries, what the app marked
 * as local only or secret on the lock screen, and jfconnect's own. A notification that is posted
 * again with the same text (a progress bar, a counter) is sent once. Whether the PC is on is not
 * a problem: a request that does not get through in a few seconds is dropped.
 */
class NotificationForwarder : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One request at a time, in the order the notifications came. */
    private val gate = Mutex()

    /** What was last sent for each notification key, so an update that says the same is not sent again. */
    private val sent = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 100
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val app = application as? JfconnectApp ?: return
        val settings = app.settings.value
        if (!settings.forwardNotifications || !settings.configured) return
        if (sbn.packageName == packageName || !worthSending(sbn)) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.lastOrNull()
            )?.toString().orEmpty().trim()
        if (title.isEmpty() && text.isEmpty()) return
        // the same words again (a progress update, a counter): nothing new to tell
        val digest = 31 * title.hashCode() + text.hashCode()
        synchronized(sent) {
            if (sent[sbn.key] == digest) return
            sent[sbn.key] = digest
        }
        val label = appLabel(sbn)
        scope.launch {
            gate.withLock {
                try {
                    app.api.phoneNotification(label, title, text)
                } catch (e: Exception) {
                    // the PC is off, away or says no: there is nobody to tell, and the next one may get through
                    Log.d(TAG, "notification not sent: ${e.message}")
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // gone from the phone: if it comes back it is a new one
        sbn?.key?.let { key -> synchronized(sent) { sent.remove(key) } }
    }

    override fun onListenerDisconnected() {
        // Android unbinds a listener now and then (low memory, an update): ask to be bound again
        requestRebind(ComponentName(this, NotificationForwarder::class.java))
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** Whether the user would have been interrupted by this notification, and the app wants it seen elsewhere. */
    private fun worthSending(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        val ongoing = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE
        if (n.flags and (ongoing or Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_LOCAL_ONLY) != 0) return false
        if (n.visibility == Notification.VISIBILITY_SECRET) return false
        when (n.category) {
            Notification.CATEGORY_TRANSPORT,
            Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_STATUS,
            -> return false
        }
        // silent notifications (the importance the user or the app gave the channel) stay on the phone
        val ranking = NotificationListenerService.Ranking()
        val importance = try {
            if (currentRanking.getRanking(sbn.key, ranking)) ranking.importance else NotificationManager.IMPORTANCE_DEFAULT
        } catch (e: Exception) {
            NotificationManager.IMPORTANCE_DEFAULT
        }
        return importance >= NotificationManager.IMPORTANCE_DEFAULT
    }

    /** The name of the app that posted it. Android hands the app's info along with the notification. */
    private fun appLabel(sbn: StatusBarNotification): String {
        val extras = sbn.notification.extras
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(APP_INFO_EXTRA, ApplicationInfo::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable<ApplicationInfo>(APP_INFO_EXTRA)
        }
        val name = try {
            info?.loadLabel(packageManager)?.toString()
        } catch (e: Exception) {
            null
        }
        return name?.takeIf { it.isNotBlank() } ?: sbn.packageName
    }

    private companion object {
        const val TAG = "NotificationForwarder"

        /** `Notification.EXTRA_BUILDER_APPLICATION_INFO`, which the SDK does not publish. */
        const val APP_INFO_EXTRA = "android.appInfo"
    }
}
