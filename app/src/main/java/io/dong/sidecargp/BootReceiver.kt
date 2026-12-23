package io.dong.sidecargp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val f = java.io.File(context.filesDir, "boot.log")
        try {
            f.appendText("${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())} action=${intent.action}\n")
            context.startForegroundService(Intent(context, ProxyService::class.java))
            f.appendText("${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())} started\n")
        } catch (e: Throwable) {
            f.appendText("${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())} error ${e.javaClass.name}: ${e.message}\n")
        }
    }
}
