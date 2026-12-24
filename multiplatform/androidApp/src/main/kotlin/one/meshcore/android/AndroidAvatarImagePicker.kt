package one.meshcore.android

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.GetContent
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.android.di.AvatarPickerRelay
import one.meshcore.contact.ui.AvatarImagePicker
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun rememberAndroidAvatarImagePicker(): AvatarImagePicker {
    val context = LocalContext.current
    val app = context.applicationContext as? MeshCoreApplication
    val fallbackScope = rememberCoroutineScope()
    val relay = remember(app, fallbackScope) {
        app?.appGraph?.avatarPickerRelay ?: AvatarPickerRelay(
            appContext = context.applicationContext,
            appScope = fallbackScope,
            ioDispatcher = app?.appGraph?.ioDispatcher ?: Dispatchers.IO,
        )
    }
    var pendingContactId by rememberSaveable { mutableStateOf(relay.currentPendingContactId()) }
    var pendingPickedUri by rememberSaveable { mutableStateOf(relay.peekPickedUriString()) }
    val pendingCallback = remember { mutableStateOf<((ByteArray) -> Unit)?>(null) }
    val active = remember { AtomicBoolean(true) }

    DisposableEffect(pendingContactId, pendingPickedUri) {
        relay.restoreSavedStateIfEmpty(pendingContactId, pendingPickedUri)
        onDispose {}
    }

    DisposableEffect(Unit) {
        onDispose { active.set(false) }
    }

    fun deliver(uri: Uri?) {
        val callback = pendingCallback.value
        pendingCallback.value = null
        val targetContactId = pendingContactId ?: relay.currentPendingContactId()
        if (uri == null) {
            relay.clear()
            pendingContactId = null
            pendingPickedUri = null
            return
        }
        val uriString = uri.toString()
        if (callback == null || !active.get()) {
            pendingContactId = targetContactId
            pendingPickedUri = uriString
            relay.recordPicked(targetContactId, uriString)
            return
        }
        relay.appScope.launch {
            val bytes = relay.loadScaledAvatarBytes(uriString)
            withContext(relay.mainDispatcher) {
                if (active.get()) {
                    relay.clear()
                    pendingContactId = null
                    pendingPickedUri = null
                    if (bytes != null && bytes.isNotEmpty()) {
                        callback(bytes)
                    }
                } else {
                    relay.recordPicked(targetContactId, uriString)
                }
            }
        }
    }

    fun start(contactId: String, onPicked: (ByteArray) -> Unit, open: () -> Unit) {
        val matchedSaved = pendingPickedUri?.takeIf {
            pendingContactId == null || pendingContactId == contactId
        }
        val leftoverUri = relay.takePickedUriForTarget(contactId) ?: matchedSaved
        if (leftoverUri != null) {
            pendingPickedUri = null
            pendingContactId = null
            relay.appScope.launch {
                val bytes = relay.loadScaledAvatarBytes(leftoverUri)
                withContext(relay.mainDispatcher) {
                    if (active.get() && bytes != null && bytes.isNotEmpty()) {
                        onPicked(bytes)
                    }
                }
            }
            return
        }
        pendingContactId = contactId
        pendingPickedUri = null
        relay.recordPendingTarget(contactId)
        pendingCallback.value = onPicked
        open()
    }

    val photoLauncher = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        deliver(uri)
    }
    val fileLauncher = rememberLauncherForActivityResult(GetContent()) { uri ->
        deliver(uri)
    }
    return remember(photoLauncher, fileLauncher, relay) {
        object : AvatarImagePicker {
            override val isSupported: Boolean = true
            override val isFilePickerSupported: Boolean = true

            override fun launch(contactId: String, onPicked: (ByteArray) -> Unit) {
                start(contactId, onPicked) {
                    photoLauncher.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                }
            }

            override fun launchFromFiles(contactId: String, onPicked: (ByteArray) -> Unit) {
                start(contactId, onPicked) {
                    fileLauncher.launch("image/*")
                }
            }

            @Composable
            override fun DeliverPendingPick(contactId: String, onPicked: (ByteArray) -> Unit) {
                val currentOnPicked by rememberUpdatedState(onPicked)
                LaunchedEffect(contactId, relay) {
                    snapshotFlow { pendingPickedUri }
                        .combine(relay.pendingUri) { saved, relayed -> relayed ?: saved }
                        .collect { candidateUri ->
                            if (candidateUri == null) return@collect
                            val matchedSaved = pendingPickedUri?.takeIf {
                                pendingContactId == null || pendingContactId == contactId
                            }
                            val claimedUri = relay.takePickedUriForTarget(contactId) ?: matchedSaved
                                ?: return@collect
                            pendingPickedUri = null
                            pendingContactId = null
                            val bytes = relay.loadScaledAvatarBytes(claimedUri)
                            if (bytes != null && bytes.isNotEmpty()) {
                                currentOnPicked(bytes)
                            }
                        }
                }
            }
        }
    }
}
