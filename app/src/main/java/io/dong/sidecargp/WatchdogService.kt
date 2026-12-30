package io.dong.sidecargp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * 独立进程看门狗（`:watchdog`）：主进程被 EMUI/系统杀掉时把 ProxyService 拉回来。
 * 与主进程同 uid，filesDir 共享，可直接写 proxy.log 便于诊断。
 */
class WatchdogService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel("wdog", "SidecarGo 看门狗", NotificationManager.IMPORTANCE_MIN)
            nm.createNotificationChannel(ch)
            val notif: Notification = android.app.Notification.Builder(this, "wdog")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .setContentTitle("SidecarGo")
                .setContentText("看门狗运行中")
                .build()
            startForeground(2, notif)
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Thread {
            while (true) {
                try {
                    Thread.sleep(30_000)
                    if (!ProxyService.serviceRunning) {
                        try {
                            startForegroundService(Intent(this, ProxyService::class.java))
                        } catch (_: Throwable) {
                        }
                    }
                    java.io.File(filesDir, "proxy.log").appendText(
                        java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date()) + " watch alive\n"
                    )
                } catch (_: Throwable) {
                    break
                }
            }
        }.apply { isDaemon = true; name = "wdog" }.start()
        return START_STICKY
    }
}