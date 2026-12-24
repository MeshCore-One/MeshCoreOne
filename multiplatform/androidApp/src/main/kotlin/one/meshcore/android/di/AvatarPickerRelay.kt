package one.meshcore.android.di

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import one.meshcore.avatar.processAvatarImage
import one.meshcore.backup.MAX_BACKUP_COMPRESSED_BYTES
import one.meshcore.backup.readBounded
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.DefaultDispatcher
import one.meshcore.di.IoDispatcher
import one.meshcore.di.MainDispatcher

// Scalar-only relay across Activity recreation; never stores raw ByteArray in SavedState.
@Inject
@SingleIn(AppScope::class)
class AvatarPickerRelay(
    private val appContext: Context,
    @param:AppCoroutineScope val appScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:MainDispatcher val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val stateLock = Any()
    private var pendingContactId: String? = null
    private var pickedUriString: String? = null
    private val _pendingUri = MutableStateFlow<String?>(null)
    val pendingUri: StateFlow<String?> = _pendingUri.asStateFlow()

    fun recordPendingTarget(contactId: String?) {
        synchronized(stateLock) {
            pendingContactId = contactId
        }
    }

    fun recordPickedUri(uriString: String?) {
        synchronized(stateLock) {
            pickedUriString = uriString
            _pendingUri.value = uriString
        }
    }

    fun recordPicked(contactId: String?, uriString: String?) {
        synchronized(stateLock) {
            pendingContactId = contactId
            pickedUriString = uriString
            _pendingUri.value = uriString
        }
    }

    fun restoreSavedStateIfEmpty(contactId: String?, uriString: String?) {
        synchronized(stateLock) {
            if (pendingContactId == null && contactId != null) {
                pendingContactId = contactId
            }
            if (pickedUriString == null && uriString != null) {
                pickedUriString = uriString
                _pendingUri.value = uriString
            }
        }
    }

    fun currentPendingContactId(): String? = synchronized(stateLock) { pendingContactId }

    fun peekPickedUriString(): String? = synchronized(stateLock) { pickedUriString }

    fun takePickedUriForTarget(contactId: String?): String? = synchronized(stateLock) {
        val uri = pickedUriString ?: return@synchronized null
        if (pendingContactId != null && contactId != null && pendingContactId != contactId) {
            return@synchronized null
        }
        pickedUriString = null
        pendingContactId = null
        _pendingUri.value = null
        uri
    }

    fun clear() {
        synchronized(stateLock) {
            pendingContactId = null
            pickedUriString = null
            _pendingUri.value = null
        }
    }

    suspend fun loadScaledAvatarBytes(uriString: String): ByteArray? = withContext(ioDispatcher) {
        val contentResolver = appContext.contentResolver
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return@withContext null
        decodeAndBoundAvatar(contentResolver, uri, defaultDispatcher)
    }

    internal companion object {
        const val SAVED_STATE_CONTACT_ID = "avatar_picker_contact_id"
        const val SAVED_STATE_URI_STRING = "avatar_picker_uri"
        internal const val MAX_GIF_BYTES = 512 * 1024
        private const val GIF_HEADER = "GIF"

        suspend fun decodeAndBoundAvatar(
            contentResolver: ContentResolver,
            uri: Uri,
            computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ): ByteArray? {
            return try {
                val raw = contentResolver.openInputStream(uri)?.use { stream ->
                    readBounded(
                        read = { buffer -> stream.read(buffer) },
                        maxBytes = MAX_BACKUP_COMPRESSED_BYTES,
                    )
                } ?: return null
                if (raw.isEmpty()) return null
                val isGif = raw.size >= GIF_HEADER.length &&
                    raw.copyOfRange(0, GIF_HEADER.length).decodeToString() == GIF_HEADER
                if (isGif) return raw.takeIf { it.size <= MAX_GIF_BYTES }
                withContext(computeDispatcher) {
                    processAvatarImage(raw)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
}
