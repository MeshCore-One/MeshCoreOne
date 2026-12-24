package one.meshcore.pathedit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.setPath

suspend fun PathManagementViewModel.saveEditedPath(contact: ContactDto): Boolean {
    val service = writeService() ?: return false
    editState.update { it.copy(errorMessage = null) }
    val target = hashSize()
    val rejection = PathEditLogic.saveRejection(editState.value.editablePath, target, maxHopCount())
    if (rejection != null) {
        editState.update { it.copy(errorMessage = PathEditError.from(rejection)) }
        return false
    }
    editState.update { it.copy(isSettingPath = true) }
    return try {
        runPathWrite(
            failed = { message -> PathEditError.SaveFailed(message) },
            failedCause = PathEditError::SaveFailure,
        ) {
            val encoded = PathEditLogic.encodeEditablePath(editState.value.editablePath, target)
            service.setPath(contact.radioID, contact.publicKey, encoded.path, encoded.length)
        }
    } finally {
        editState.update { it.copy(isSettingPath = false) }
    }
}

suspend fun PathManagementViewModel.resetPath(contact: ContactDto): Boolean {
    val service = writeService() ?: return false
    editState.update { it.copy(isSettingPath = true, errorMessage = null) }
    return try {
        runPathWrite(
            failed = { message -> PathEditError.ResetFailed(message) },
            failedCause = PathEditError::ResetFailure,
        ) {
            service.resetPath(contact.radioID, contact.publicKey)
        }
    } finally {
        editState.update { it.copy(isSettingPath = false) }
    }
}

suspend fun PathManagementViewModel.setDirectRouting(contact: ContactDto): Boolean {
    val service = writeService() ?: return false
    editState.update { it.copy(isSettingPath = true, errorMessage = null) }
    return try {
        runPathWrite(
            failed = { message -> PathEditError.SetFailed(message) },
            failedCause = PathEditError::SetFailure,
        ) {
            service.setPath(
                contact.radioID,
                contact.publicKey,
                ByteArray(0),
                PathManagementViewModel.DIRECT_ROUTING_PATH_LENGTH,
            )
        }
    } finally {
        editState.update { it.copy(isSettingPath = false) }
    }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun PathManagementViewModel.runPathWrite(
    failed: (String) -> PathEditError,
    failedCause: (Throwable) -> PathEditError,
    block: suspend () -> Unit,
): Boolean {
    try {
        block()
        dependencies.onContactNeedsRefresh()
        return true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val mapped = dependencies.errorText?.let { failed(it(error)) } ?: failedCause(error)
        editState.update { it.copy(errorMessage = mapped) }
        return false
    }
}

internal fun PathManagementViewModel.writeService(): ContactService? =
    dependencies.contactService().takeIf { dependencies.isRadioConnected() }
