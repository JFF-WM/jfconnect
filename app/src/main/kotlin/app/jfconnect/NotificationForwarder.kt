package app.jfconnect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
 *
 * With the words go the sender's photo (or the app's icon) and the photo in the message, see
 * [NotificationPictures].
 *
 * While the switch is on the service also runs in the foreground, with a small, silent
 * notification ("jfconnect is sending your notifications to the PC"): that is what keeps
 * phones that stop background apps (MIUI and the like) from killing it, and what shows that it
 * is running. Switching it off removes that notification.
 */
class NotificationForwarder : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One request at a time, in the order the notifications came. */
    private val gate = Mutex()

    /** What was last sent for each notification key, so an update that says the same is not sent again. */
    private val sent = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 100
    }

    override fun onListenerConnected() {
        val app = application as? JfconnectApp ?: return
        running = this
        Log.i(TAG, "connected: forwarding=${app.settings.value.forwardNotifications}, paired=${app.settings.value.configured}")
        // in the foreground exactly while forwarding is on (and follows the switch)
        scope.launch {
            app.settings.map { it.forwardNotifications && it.configured }.distinctUntilChanged().collect { on ->
                if (on) showForeground() else hideForeground()
            }
        }
    }

    /** Whether the status bar notification is up (as a foreground service, or as a plain one when Android refused that). */
    @Volatile
    private var shown = false

    private fun showForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        val notification = try {
            // default importance, so phones that hide the icon of silent notifications (MIUI) show it, but
            // without sound or vibration: it never makes a noise
            manager.deleteNotificationChannel(OLD_CHANNEL)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Notifications to the PC", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                    setShowBadge(false)
                },
            )
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .setContentTitle("jfconnect")
                .setContentText("Sending this phone's notifications to the PC")
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "notification not built: ${e.message}")
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(FOREGROUND_ID, notification)
            }
            shown = true
            Log.i(TAG, "foreground notification up")
        } catch (e: Exception) {
            // Android refused the foreground state (a background start): a plain ongoing notification still
            // shows that the forwarder is on, and the system keeps the listener bound by itself
            Log.w(TAG, "no foreground service (${e.message}): showing a plain notification")
            try {
                manager.notify(FOREGROUND_ID, notification)
                shown = true
            } catch (e2: Exception) {
                Log.w(TAG, "notification not shown (are notifications allowed for jfconnect?): ${e2.message}")
            }
        }
    }

    private fun hideForeground() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).cancel(FOREGROUND_ID)
            shown = false
        } catch (e: Exception) {
            Log.d(TAG, "notification not removed: ${e.message}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val app = application as? JfconnectApp ?: return
        val settings = app.settings.value
        if (!settings.forwardNotifications || !settings.configured) {
            Log.i(TAG, "skip ${sbn.packageName}: forwarding off=${!settings.forwardNotifications}, not paired=${!settings.configured}")
            return
        }
        if (sbn.packageName == packageName) return
        if (!worthSending(sbn)) {
            Log.i(TAG, "skip ${sbn.packageName}: not worth sending (${skipReason})")
            return
        }

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.lastOrNull()
            )?.toString().orEmpty().trim()
        if (title.isEmpty() && text.isEmpty()) {
            Log.i(TAG, "skip ${sbn.packageName}: no title and no text")
            return
        }
        // the same words again (a progress update, a counter): nothing new to tell
        val digest = 31 * title.hashCode() + text.hashCode()
        synchronized(sent) {
            if (sent[sbn.key] == digest) {
                Log.i(TAG, "skip ${sbn.packageName}: same text as the last one")
                return
            }
            sent[sbn.key] = digest
        }
        val info = appInfo(sbn)
        val label = appLabel(sbn, info)
        scope.launch {
            gate.withLock {
                try {
                    val icon = NotificationPictures.icon(this@NotificationForwarder, sbn.notification, info)
                    val picture = NotificationPictures.picture(this@NotificationForwarder, sbn.notification)
                    app.api.phoneNotification(label, title, text, icon, picture)
                    Log.i(TAG, "sent: $label (icon ${icon?.size ?: 0} bytes, picture ${picture?.size ?: 0} bytes)")
                } catch (e: Exception) {
                    // the PC is off, away or says no: there is nobody to tell, and the next one may get through
                    Log.w(TAG, "notification not sent: ${e.message}")
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // gone from the phone: if it comes back it is a new one
        sbn?.key?.let { key -> synchronized(sent) { sent.remove(key) } }
    }

    override fun onListenerDisconnected() {
        if (running === this) running = null
        // Android unbinds a listener now and then (low memory, an update): ask to be bound again
        requestRebind(ComponentName(this, NotificationForwarder::class.java))
    }

    override fun onDestroy() {
        if (running === this) running = null
        scope.cancel()
        super.onDestroy()
    }

    /** Why [worthSending] said no last time, for the log. */
    private var skipReason = ""

    /** Whether the user would have been interrupted by this notification, and the app wants it seen elsewhere. */
    private fun worthSending(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        val ongoing = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE
        if (n.flags and (ongoing or Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_LOCAL_ONLY) != 0) {
            skipReason = "flags 0x${n.flags.toString(16)} (ongoing, group summary or local only)"
            return false
        }
        if (n.visibility == Notification.VISIBILITY_SECRET) {
            skipReason = "secret on the lock screen"
            return false
        }
        when (n.category) {
            Notification.CATEGORY_TRANSPORT,
            Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_STATUS,
            -> {
                skipReason = "category ${n.category}"
                return false
            }
        }
        // silent notifications (the importance the user or the app gave the channel) stay on the phone
        val ranking = NotificationListenerService.Ranking()
        val importance = try {
            if (currentRanking.getRanking(sbn.key, ranking)) ranking.importance else NotificationManager.IMPORTANCE_DEFAULT
        } catch (e: Exception) {
            NotificationManager.IMPORTANCE_DEFAULT
        }
        skipReason = "silent channel, importance $importance"
        return importance >= NotificationManager.IMPORTANCE_DEFAULT
    }

    /** The app that posted it: Android hands its info along with the notification. */
    private fun appInfo(sbn: StatusBarNotification): ApplicationInfo? {
        val extras = sbn.notification.extras
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(APP_INFO_EXTRA, ApplicationInfo::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable<ApplicationInfo>(APP_INFO_EXTRA)
        }
    }

    private fun appLabel(sbn: StatusBarNotification, info: ApplicationInfo?): String {
        val name = try {
            info?.loadLabel(packageManager)?.toString()
        } catch (e: Exception) {
            null
        }
        return name?.takeIf { it.isNotBlank() } ?: sbn.packageName
    }

    companion object {
        /** The bound service, if Android has bound it: lets the settings screen ask it to show its notification again. */
        @Volatile
        private var running: NotificationForwarder? = null

        /** What the settings screen shows: whether Android has bound the service, and whether its notification is up. */
        fun status(): String = when {
            running == null -> "not running (Android has not bound it: allow notification access, then reopen the app)"
            running?.shown == true -> "running, notification shown"
            else -> "running, but its notification is not shown (allow notifications for jfconnect)"
        }

        @Volatile
        private var lastRebind = 0L

        /**
         * Android often leaves a notification listener unbound although the access is on (after the app
         * was reinstalled or updated, or killed by a battery manager) and does not try again by itself.
         * Switching the component off and on, and asking to rebind, makes it bind now.
         */
        fun ensureBound(context: android.content.Context) {
            if (running != null || !accessGranted(context)) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastRebind < 15_000) return
            lastRebind = now
            val component = ComponentName(context, NotificationForwarder::class.java)
            try {
                val pm = context.packageManager
                pm.setComponentEnabledSetting(
                    component, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP,
                )
                pm.setComponentEnabledSetting(
                    component, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP,
                )
                NotificationListenerService.requestRebind(component)
                Log.i(TAG, "access is on but the service was not bound: asked Android to bind it")
            } catch (e: Exception) {
                Log.w(TAG, "could not ask Android to bind the service: ${e.message}")
            }
        }

        /** Whether the user has allowed notification access to jfconnect. */
        fun accessGranted(context: android.content.Context) =
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

        /** Opens Android's notification access screen, straight on jfconnect's entry where the system has one. */
        fun openAccessSettings(context: android.content.Context) {
            val list = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    context.startActivity(
                        Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                            .putExtra(
                                android.provider.Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                                ComponentName(context, NotificationForwarder::class.java).flattenToString(),
                            )
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } else {
                    context.startActivity(list)
                }
            } catch (e: Exception) {
                // some phones have no detail screen: the list has jfconnect in it
                context.startActivity(list)
            }
        }

        /** Called after the user allowed notifications: puts the foreground notification up again. */
        fun refresh() {
            val service = running ?: return
            val app = service.application as? JfconnectApp ?: return
            val s = app.settings.value
            if (s.forwardNotifications && s.configured) service.showForeground()
        }

        private const val TAG = "NotificationForwarder"
        private const val CHANNEL = "notifications_to_pc_quiet"
        private const val OLD_CHANNEL = "notifications_to_pc"
        private const val FOREGROUND_ID = 7

        /** `Notification.EXTRA_BUILDER_APPLICATION_INFO`, which the SDK does not publish. */
        private const val APP_INFO_EXTRA = "android.appInfo"
    }
}
