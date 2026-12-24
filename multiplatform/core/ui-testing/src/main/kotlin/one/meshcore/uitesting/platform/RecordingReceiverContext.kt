package one.meshcore.uitesting.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler

class RecordingReceiverContext(base: Context) : ContextWrapper(base) {
    var compatOnStack: Boolean = false
    var exportFlags: Int? = null
    var registrations: Int = 0
    var unregistrations: Int = 0

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?,
        broadcastPermission: String?,
        scheduler: Handler?,
        flags: Int,
    ): Intent? {
        noteCall(flags)
        return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
    }

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?,
        broadcastPermission: String?,
        scheduler: Handler?,
    ): Intent? {
        noteCall(exportFlags = null)
        return super.registerReceiver(receiver, filter, broadcastPermission, scheduler)
    }

    override fun unregisterReceiver(receiver: BroadcastReceiver) {
        unregistrations += 1
        super.unregisterReceiver(receiver)
    }

    private fun noteCall(exportFlags: Int?) {
        registrations += 1
        this.exportFlags = exportFlags
        compatOnStack = Thread.currentThread().stackTrace.any { frame ->
            frame.className.startsWith(CONTEXT_COMPAT)
        }
    }

    private companion object {
        const val CONTEXT_COMPAT = "androidx.core.content.ContextCompat"
    }
}
