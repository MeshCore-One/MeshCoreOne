package one.meshcore.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle

// Non-exported trampoline queues notification navigation without exposing extra-driven
// navigation on the exported MainActivity.
class NotificationTapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appGraph = (application as? MeshCoreApplication)?.appGraph
        if (appGraph != null) {
            intent?.getStringExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY)?.let { key ->
                val messageId = intent.getStringExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID)
                appGraph.notificationActionsController.submitConversationOpen(key, messageId)
            }
            intent?.getStringExtra(NotificationActionReceiver.EXTRA_CONTACT_ID)?.let { contactId ->
                appGraph.notificationActionsController.submitContactOpen(contactId)
            }
        }
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
        )
        finish()
    }
}
