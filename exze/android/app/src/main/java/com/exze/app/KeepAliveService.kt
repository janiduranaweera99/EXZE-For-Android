package com.exze.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo

/** Keeps downloads alive while the app is in the background. */
class KeepAliveService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("exze", "Downloads", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "exze").setContentTitle("EXZE").setContentText("Downloading…")
            .setSmallIcon(android.R.drawable.stat_sys_download).setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        return START_NOT_STICKY
    }
}
