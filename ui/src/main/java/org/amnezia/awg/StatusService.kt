/*
 * Copyright © 2026 Intuition. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.launch
import org.amnezia.awg.activity.MainActivity
import org.amnezia.awg.activity.TunnelToggleActivity
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.util.ErrorMessages
import org.amnezia.awg.util.applicationScope

/**
 * The permanent notification: shows whether a tunnel is connected, with Connect / Disconnect and Close app.
 * Running in the foreground keeps the app, and so the tunnel, alive when it is swiped away from recent apps.
 * Close app is the one way to stop it: tunnels go down, the notification goes and the app exits.
 */
class StatusService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_CONNECT -> connect()
            ACTION_DISCONNECT -> disconnect()
            ACTION_CLOSE -> {
                close()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (running === this) running = null
        super.onDestroy()
    }

    private fun goForeground(): Boolean = try {
        val n = build(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else
            startForeground(NOTIFICATION_ID, n)
        true
    } catch (e: Exception) {
        // Android refuses a foreground start while the app is in the background; the next app open starts it.
        Log.w(TAG, "Couldn't show the status notification: $e")
        false
    }

    private fun connect() {
        val tunnel = Application.getTunnelManager().lastUsedTunnel ?: return
        applicationScope.launch {
            try {
                tunnel.setStateAsync(Tunnel.State.UP)
            } catch (e: Throwable) {
                Toast.makeText(this@StatusService, getString(R.string.toggle_error, ErrorMessages[e]), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun disconnect() {
        applicationScope.launch {
            for (t in Application.getTunnelManager().getTunnels().filter { it.state == Tunnel.State.UP }) {
                try {
                    t.setStateAsync(Tunnel.State.DOWN)
                } catch (e: Throwable) {
                    Log.e(TAG, "disconnect", e)
                }
            }
        }
    }

    private fun close() {
        closing = true
        applicationScope.launch {
            for (t in Application.getTunnelManager().getTunnels().filter { it.state == Tunnel.State.UP }) {
                try {
                    t.setStateAsync(Tunnel.State.DOWN)
                } catch (e: Throwable) {
                    Log.e(TAG, "close", e)
                }
            }
            getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            // Ending the process also ends "block internet when no tunnel is connected" until the app is opened again.
            Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, 400)
        }
    }

    companion object {
        private const val TAG = "SZTunnel/StatusService"
        private const val CHANNEL = "tunnel"
        private const val NOTIFICATION_ID = 7302
        private const val ACTION_CONNECT = "org.amnezia.awg.status.CONNECT"
        private const val ACTION_DISCONNECT = "org.amnezia.awg.status.DISCONNECT"
        private const val ACTION_CLOSE = "org.amnezia.awg.status.CLOSE"

        @Volatile private var running: StatusService? = null
        @Volatile private var closing = false
        private val main = Handler(Looper.getMainLooper())
        private val refresher = Runnable { refreshNow() }

        /** Shows the notification, or updates it. Safe to call from anywhere, any number of times. */
        fun start(context: Context) {
            if (closing) return
            val c = context.applicationContext
            if (running != null) {
                refresh()
                return
            }
            try {
                c.startForegroundService(Intent(c, StatusService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't start the status notification: $e")
            }
        }

        /** Redraws the notification after a tunnel changed. */
        fun refresh() {
            main.removeCallbacks(refresher)
            main.postDelayed(refresher, 150)
        }

        private fun refreshNow() {
            val s = running ?: return
            s.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(s))
        }

        private fun build(c: Context): Notification {
            val nm = c.getSystemService(NotificationManager::class.java)
            // Normal importance so it isn't folded away with silent notifications, but never a sound or vibration.
            nm.deleteNotificationChannel("status")
            nm.createNotificationChannel(NotificationChannel(CHANNEL, c.getString(R.string.status_channel),
                NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            })

            val manager = Application.getTunnelManager()
            val up = runCatching { manager.lastUsedTunnel }.getOrNull()?.takeIf { it.state == Tunnel.State.UP }
                ?: findUp()
            val last = manager.lastUsedTunnel
            val title = when {
                up == null -> c.getString(R.string.status_not_connected)
                up.connectionStatus == ObservableTunnel.ConnectionStatus.CONNECTED -> c.getString(R.string.status_connected, up.name)
                else -> c.getString(R.string.status_connecting, up.name)
            }
            val routing = Application.getAppRouting()
            val text = when {
                up != null -> null
                routing.blockWhenDisconnected() && routing.blockAllWhenDisconnected() -> c.getString(R.string.status_blocked_all)
                routing.blockWhenDisconnected() -> c.getString(R.string.status_blocked_chosen)
                last != null -> c.getString(R.string.status_last, last.name)
                else -> null
            }

            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
            val b = Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_status)
                .setContentTitle(title)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setGroup(CHANNEL) // its own group, so Android never bundles it with the update notification
            if (text != null) b.setContentText(text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)

            if (up != null) {
                b.addAction(Notification.Action.Builder(null, c.getString(R.string.status_disconnect), service(c, ACTION_DISCONNECT)).build())
            } else if (last != null) {
                // Without VPN permission, connecting needs a screen that can ask for it.
                val connect = if (GoBackend.VpnService.prepare(c) != null)
                    PendingIntent.getActivity(c, 3, Intent(c, TunnelToggleActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
                else service(c, ACTION_CONNECT)
                b.addAction(Notification.Action.Builder(null, c.getString(R.string.status_connect), connect).build())
            }
            b.addAction(Notification.Action.Builder(null, c.getString(R.string.status_close), service(c, ACTION_CLOSE)).build())
            return b.build()
        }

        private fun findUp(): ObservableTunnel? = runCatching {
            Application.getTunnelManager().tunnelsNow().firstOrNull { it.state == Tunnel.State.UP }
        }.getOrNull()

        private fun service(c: Context, action: String): PendingIntent =
            PendingIntent.getService(c, action.hashCode(), Intent(c, StatusService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
