package one.meshcore.settings.ui

import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackupPreviewRowsTest {
    @Test
    fun everyKindTheEnvelopeCarriesGetsARow() {
        val rows = backupPreviewRows(preview())

        assertEquals(
            KINDS_CARRIED_BY_THE_PREVIEW,
            rows.size,
            "a kind the envelope counts is missing from the preview, so the import looks smaller than it is",
        )
    }

    @Test
    fun everyRowShowsItsOwnCount() {
        val rows = backupPreviewRows(preview())

        assertEquals(rows.size, rows.map { it.count }.toSet().size)
        assertEquals(21, rows.first { it.count == 21 }.count)
    }

    @Test
    fun aKindWithNothingInItIsOmitted() {
        val rows = backupPreviewRows(preview().copy(roomMessageCount = 0, savedTracePathCount = 0))

        assertEquals(KINDS_CARRIED_BY_THE_PREVIEW - 2, rows.size)
        assertTrue(rows.none { it.count == 0 })
    }

    @Test
    fun anEmptyEnvelopeListsNothing() {
        assertTrue(backupPreviewRows(empty()).isEmpty())
    }

    @Test
    fun importSuccessListsEveryInsertedFamily() {
        val rows = backupImportInsertedRows(
            BackupImportResult(
                devicesInserted = 1,
                contactsInserted = 2,
                channelsInserted = 3,
                roomMembershipsInserted = 4,
                remoteAdminTargetsInserted = 13,
                messagesInserted = 5,
                reactionsInserted = 6,
                messageRepeatsInserted = 7,
                roomMessagesInserted = 8,
                savedTracePathsInserted = 9,
                blockedChannelSendersInserted = 10,
                nodeStatusSnapshotsInserted = 11,
                discoveredNodesInserted = 12,
            ),
        )
        assertEquals(KINDS_CARRIED_BY_THE_PREVIEW, rows.size)
        assertEquals(rows.size, rows.map { it.count }.toSet().size)
        assertTrue(rows.any { it.count == 17 })
    }

    @Test
    fun importSuccessOmitsAFamilyWithNoInserts() {
        val rows = backupImportInsertedRows(BackupImportResult(messagesInserted = 3))
        assertEquals(1, rows.size)
        assertEquals(3, rows.single().count)
    }

    @Test
    fun alreadyHereListsSkippedKindsInBackupModelOrderAndOmitsMerges() {
        val allSkipped = backupImportAlreadyHereRows(
            BackupImportResult(
                messagesSkipped = 1,
                contactsSkipped = 2,
                channelsSkipped = 3,
                devicesSkipped = 4,
                roomMessagesSkipped = 5,
                reactionsSkipped = 6,
                messageRepeatsSkipped = 7,
                savedTracePathsSkipped = 8,
                roomMembershipsSkipped = 9,
                remoteAdminTargetsSkipped = 14,
                blockedChannelSendersSkipped = 10,
                nodeStatusSnapshotsSkipped = 11,
                discoveredNodesSkipped = 12,
            ),
        )
        assertEquals(KINDS_CARRIED_BY_THE_PREVIEW, allSkipped.size)
        assertEquals(allSkipped.size, allSkipped.map { it.count }.toSet().size)
        assertEquals(1, allSkipped.first().count)
        assertEquals(12, allSkipped.last().count)
        assertTrue(allSkipped.any { it.count == 23 })

        val partial = backupImportAlreadyHereRows(
            BackupImportResult(messagesSkipped = 4, devicesSkipped = 2, contactsMerged = 2, devicesMerged = 1),
        )
        assertEquals(listOf(4, 2), partial.map { it.count })

        assertTrue(
            backupImportAlreadyHereRows(
                BackupImportResult(
                    contactsMerged = 2,
                    channelsMerged = 1,
                    roomMembershipsMerged = 1,
                    remoteAdminTargetsMerged = 1,
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun droppedListsNonZeroKindsInBackupModelOrder() {
        val rows = backupImportDroppedRows(
            BackupImportResult(
                messagesDropped = 1,
                channelsDropped = 2,
                reactionsDropped = 3,
                discoveredNodesDropped = 4,
            ),
        )
        assertEquals(listOf(1, 2, 3, 4), rows.map { it.count })

        val partial = backupImportDroppedRows(BackupImportResult(channelsDropped = 2, messagesDropped = 5))
        assertEquals(listOf(5, 2), partial.map { it.count })
    }

    private fun preview() = BackupImportPreview(
        version = 1,
        exportDateEpochSeconds = 0.0,
        appVersion = "1",
        appBuild = "1",
        deviceCount = 1,
        contactCount = 2,
        channelCount = 3,
        messageCount = 4,
        messageRepeatCount = 5,
        reactionCount = 6,
        roomMessageCount = 7,
        roomMembershipCount = 8,
        remoteAdminTargetCount = 13,
        savedTracePathCount = 9,
        blockedChannelSenderCount = 10,
        nodeStatusSnapshotCount = 11,
        discoveredNodeCount = 12,
        manifestValid = true,
    )

    private fun empty() = preview().copy(
        deviceCount = 0,
        contactCount = 0,
        channelCount = 0,
        messageCount = 0,
        messageRepeatCount = 0,
        reactionCount = 0,
        roomMessageCount = 0,
        roomMembershipCount = 0,
        remoteAdminTargetCount = 0,
        savedTracePathCount = 0,
        blockedChannelSenderCount = 0,
        nodeStatusSnapshotCount = 0,
        discoveredNodeCount = 0,
    )

    private companion object {
        const val KINDS_CARRIED_BY_THE_PREVIEW = 12
    }
}
