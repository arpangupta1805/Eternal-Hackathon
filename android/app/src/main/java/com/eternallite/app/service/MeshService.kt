package com.eternallite.app.service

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.eternallite.app.EternalLiteApp
import com.eternallite.app.MainActivity
import com.eternallite.app.data.Settings
import com.eternallite.app.mesh.NearbyTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Foreground service with a persistent notification (docs/05-android-app.md, "MeshService").
 * Keeps the process alive and owns the Nearby link. The relay switch only starts and stops
 * NearbyTransport; uploads, stock polls and the expiry timer live in AppContainer and keep running.
 */
class MeshService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var linkJob: Job? = null
    private var transport: NearbyTransport? = null
    @Volatile private var allowed: Set<String> = emptySet()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
        ServiceCompat.startForeground(
            this, NOTIFY_RELAY, relayNotification("Starting…"),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        val container = (application as EternalLiteApp).container
        container.notifier = { orderId -> notifyAnswered(orderId) }

        // Start or restart the Nearby link whenever the relay switch or the role label changes.
        scope.launch {
            combine(container.settings.relayEnabled, container.settings.flow(Settings.MESH_ROLE), container.settings.flow(Settings.ROLE)) { on, meshRole, role ->
                Triple(on, meshRole ?: role ?: "CUSTOMER", NearbyPermissions.granted(this@MeshService))
            }.distinctUntilChanged().collect { (on, role, permitted) ->
                stopLink()
                container.router.role = role
                when {
                    !on -> container.transportStatus.value = "Relay is off. Your own orders still upload when you have internet."
                    !permitted -> container.transportStatus.value = "Nearby permission missing. Open Relay and tap Allow."
                    else -> startLink(role)
                }
            }
        }
        scope.launch {
            container.settings.allowedPeers.collect {
                allowed = it
                transport?.enforceAllowedPeers()
            }
        }
        // Keep the notification text current.
        scope.launch {
            combine(container.router.connectedPeers, container.transportStatus) { peers, status -> peers.size to status }
                .collect { (n, status) ->
                    val text = if (n > 0) "Relay active, ${if (n == 1) "1 peer" else "$n peers"}" else status
                    getSystemService(NotificationManager::class.java).notify(NOTIFY_RELAY, relayNotification(text))
                }
        }
    }

    private fun startLink(role: String) {
        val container = (application as EternalLiteApp).container
        val t = NearbyTransport(
            context = this,
            nodeId = container.nodeId,
            role = { role },
            allowedPeers = { allowed },
            scope = scope,
            log = { container.router.note(it) },
        )
        transport = t
        container.relayStarted()
        linkJob = scope.launch {
            launch { t.status.collect { container.transportStatus.value = it } }
            t.start()
            container.router.run(t)
        }
    }

    private suspend fun stopLink() {
        transport?.stop()
        linkJob?.cancel()
        linkJob = null
        transport = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        val container = (application as EternalLiteApp).container
        container.notifier = null
        scope.launch { stopLink() }.invokeOnCompletion { scope.cancel() }
        super.onDestroy()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun relayNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_RELAY)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Eternal Lite relay")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .build()

    private fun notifyAnswered(orderId: String) {
        val container = (application as EternalLiteApp).container
        scope.launch {
            val order = container.orders.get(orderId) ?: return@launch
            val title = when (order.state) {
                "CONFIRMED" -> "Order confirmed"
                "CONFIRMED_MODIFIED" -> "Order confirmed with changes"
                "REJECTED" -> "Order not accepted"
                else -> return@launch
            }
            val n = NotificationCompat.Builder(this@MeshService, CHANNEL_ORDERS)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText("${order.storeName}. Tap to see the details.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build()
            runCatching { getSystemService(NotificationManager::class.java).notify(orderId.hashCode(), n) }
        }
    }

    companion object {
        private const val CHANNEL_RELAY = "relay"
        private const val CHANNEL_ORDERS = "orders"
        private const val NOTIFY_RELAY = 1

        fun createChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_RELAY, "Relay", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ORDERS, "Order updates", NotificationManager.IMPORTANCE_HIGH))
        }

        /** Starts the service. Call from the foreground (the activity), after enrollment. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, MeshService::class.java))
        }

        /** Restart so a permission change or a new role takes effect. */
        fun restart(context: Context) {
            context.stopService(Intent(context, MeshService::class.java))
            start(context)
        }
    }
}
