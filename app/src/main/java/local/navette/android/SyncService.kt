package local.navette.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import local.escale.theme.EscaleTheme

/**
 * Keeps Navette running, like the desktop's systemd service. A "special use" foreground
 * service: the "data sync" type is cut off after 6 hours a day on Android 15 and later.
 */
class SyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        Hub.init(this)
        EscaleTheme.load(this)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Sync", NotificationManager.IMPORTANCE_MIN).apply {
            description = "Shows that Navette is keeping your folders in sync"
            setShowBadge(false)
        })
        startForeground(ID, notification("Starting"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        Hub.startWatching()
        scope.launch {
            combine(Hub.status, Hub.online, ::summary).distinctUntilChanged().collect { manager.notify(ID, notification(it)) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        scope.cancel()
        Hub.stopWatching()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private fun summary(status: Map<String, PairStatus>, online: Boolean): String {
        val busy = status.entries.firstOrNull { it.value.state == PairStatus.State.Syncing }
        val failing = status.entries.filter { it.value.state == PairStatus.State.Error || it.value.state == PairStatus.State.Stopped }
        val active = status.values.count { it.state != PairStatus.State.Paused }
        return when {
            busy != null -> "Syncing ${busy.key}: ${busy.value.done} of ${busy.value.total}"
            !online -> "Offline: waiting for the network"
            failing.isNotEmpty() -> "Needs attention: ${failing.joinToString { it.key }}"
            active == 0 -> "No folders to watch"
            else -> "Up to date · watching $active ${if (active == 1) "folder" else "folders"}"
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(EscaleTheme.colorScheme(this, resources.configuration.isNightModeActive).primary.toArgb())
            .setContentTitle("Navette")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "sync"
        private const val ID = 1

        fun start(context: Context) {
            if (Store.load(context).account != null) context.startForegroundService(Intent(context, SyncService::class.java))
        }
    }
}

/** Starts the service after a reboot and after an update of the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            SyncService.start(context)
        }
    }
}
