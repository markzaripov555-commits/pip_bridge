package app.pipbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** После перезагрузки телефона и после обновления приложения поднимает службу, если мост был включён. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (PipBridge.isEnabled(context) && PipBridge.hasConnectPermission(context)) {
            PipService.start(context)
            PipBridge.start(context)
        }
    }
}
