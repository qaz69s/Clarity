package com.follow.clash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.follow.clash.common.GlobalState
import kotlinx.coroutines.launch

/** Woken by the root Wi-Fi watcher, even while the app is not running. */
class RootSsidReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val start = when (intent.action) {
            ACTION_START -> true
            ACTION_STOP -> false
            else -> return
        }
        val pendingResult = goAsync()
        GlobalState.launch {
            try {
                if (start) ServiceState.handleStartAction() else ServiceState.handleStopAction()
            } catch (error: Exception) {
                GlobalState.log("Root Wi-Fi ${if (start) "start" else "stop"} failed: $error")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_START = "com.follow.clash.action.ROOT_SSID_START"
        const val ACTION_STOP = "com.follow.clash.action.ROOT_SSID_STOP"
    }
}
