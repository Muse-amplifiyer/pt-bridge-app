package local.ptbridge.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the server after a reboot if it was left running. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        val prefs = Prefs(context)
        if (prefs.enabled && prefs.autostart) {
            LogBuffer.add("Boot: restarting server")
            BridgeService.start(context)
        }
    }
}
