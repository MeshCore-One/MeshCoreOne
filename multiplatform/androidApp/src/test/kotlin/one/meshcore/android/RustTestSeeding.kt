package one.meshcore.android

import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageDto
import one.meshcore.testing.backup.writeCompressedBackupFixture
import java.io.File

internal suspend fun AndroidAppGraph.seedRustStore(
    devices: List<DeviceDto> = emptyList(),
    contacts: List<ContactDto> = emptyList(),
    channels: List<ChannelDto> = emptyList(),
    messages: List<MessageDto> = emptyList(),
) {
    rustRuntimeController.stagingDir.mkdirs()
    val archive = File.createTempFile("rust-seed-", ".mc1backup", rustRuntimeController.stagingDir)
    try {
        archive.writeCompressedBackupFixture(
            devices = devices,
            contacts = contacts,
            channels = channels,
            messages = messages,
        )
        val coordinator = rustRuntimeController.awaitBackupCoordinator()
        val staged = coordinator.stageHandleFromPath(archive.absolutePath)
        coordinator.commitHandle(staged, localUserDefaults = null)
    } finally {
        archive.delete()
    }
}
