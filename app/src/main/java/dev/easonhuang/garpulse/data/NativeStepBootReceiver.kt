package dev.easonhuang.garpulse.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Restarts phone step counting after a reboot or an app update if the source is still enabled. */
class NativeStepBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (MetricSourcePreferences(context.applicationContext).snapshot().nativeEnabled) {
                    NativeStepService.start(context.applicationContext)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
