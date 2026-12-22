package io.dong.sidecargp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val i = Intent(context, ProxyService::class.java)
        try {
            context.startForegroundService(i)
        } catch (_: Exception) {
        }
    }
}