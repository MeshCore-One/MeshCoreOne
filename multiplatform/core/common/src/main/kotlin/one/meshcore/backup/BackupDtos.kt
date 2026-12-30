package one.meshcore.backup

import androidx.compose.runtime.Immutable
import one.meshcore.avatar.avatarMemoryCacheKey
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.ChannelFloodScopeStorage
import one.meshcore.model.ChannelKind
import one.meshcore.model.ContactType
import one.meshcore.model.FloodScope
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.RouteType
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.model.toFloodScope
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.SnapshotSampleKind
import one.meshcore.trace.TraceHashWidth

const val CHANNEL_DATA_MIN_FIRMWARE_VERSION = 11

@Immutable
data class DeviceDto(
    val radioID: Uuid,
    val publicKey: ByteArray,
    val nodeName: String,
    val firmwareVersion: Int,
    val firmwareVersionString: String,
    val manufacturerName: String,
    val buildDate: String,
    val maxContacts: Int,
    val maxChannels: Int,
    val frequency: Long,
    val bandwidth: Long,
    val spreadingFactor: Int,
    val codingRate: Int,
    val txPower: Int,
    val maxTxPower: Int,
    val latitude: Double,
    val longitude: Double,
    val blePin: Long,
    val clientRepeat: Boolean,
    val pathHashMode: Int,
    val manualAddContacts: Boolean,
    val autoAddConfig: Int,
    val autoAddMaxHops: Int,
    val multiAcks: Int,
    val telemetryModeBase: Int,
    val telemetryModeLoc: Int,
    val telemetryModeEnv: Int,
    val advertLocationPolicy: Int,
    val lastConnected: Double,
    val lastContactSync: Long,
    val pairingState: PairingState = PairingState.PAIRED,
    val endpoints: List<RadioEndpoint> = emptyList(),
    val knownRegions: List<String> = emptyList(),
    val defaultFloodScopeName: String? = null,
    val preRepeatFrequency: Long? = null,
    val preRepeatBandwidth: Long? = null,
    val preRepeatSpreadingFactor: Int? = null,
    val preRepeatCodingRate: Int? = null,
    val ocvPreset: String? = null,
    val customOCVArrayString: String? = null,
    val appliedRadioPresetID: String? = null,
) {
    val supportsChannelData: Boolean
        get() = firmwareVersion >= CHANNEL_DATA_MIN_FIRMWARE_VERSION

    @Suppress("CyclomaticComplexMethod")
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceDto) return false
        if (radioID != other.radioID || !publicKey.contentEquals(other.publicKey)) return false
        if (nodeName != other.nodeName || firmwareVersion != other.firmwareVersion) return false
        if (firmwareVersionString != other.firmwareVersionString || manufacturerName != other.manufacturerName) {
            return false
        }
        if (buildDate != other.buildDate || maxContacts != other.maxContacts || maxChannels != other.maxChannels) {
            return false
        }
        if (frequency != other.frequency || bandwidth != other.bandwidth) return false
        if (spreadingFactor != other.spreadingFactor || codingRate != other.codingRate) return false
        if (txPower != other.txPower || maxTxPower != other.maxTxPower) return false
        if (latitude != other.latitude || longitude != other.longitude || blePin != other.blePin) return false
        if (clientRepeat != other.clientRepeat || pathHashMode != other.pathHashMode) return false
        if (manualAddContacts != other.manualAddContacts || autoAddConfig != other.autoAddConfig) return false
        if (autoAddMaxHops != other.autoAddMaxHops || multiAcks != other.multiAcks) return false
        if (telemetryModeBase != other.telemetryModeBase || telemetryModeLoc != other.telemetryModeLoc) return false
        if (telemetryModeEnv != other.telemetryModeEnv || advertLocationPolicy != other.advertLocationPolicy) {
            return false
        }
        if (lastConnected != other.lastConnected || lastContactSync != other.lastContactSync) return false
        if (pairingState != other.pairingState || endpoints != other.endpoints) return false
        if (knownRegions != other.knownRegions || defaultFloodScopeName != other.defaultFloodScopeName) return false
        if (preRepeatFrequency != other.preRepeatFrequency || preRepeatBandwidth != other.preRepeatBandwidth) {
            return false
        }
        if (preRepeatSpreadingFactor != other.preRepeatSpreadingFactor) return false
        if (preRepeatCodingRate != other.preRepeatCodingRate || ocvPreset != other.ocvPreset) return false
        return customOCVArrayString == other.customOCVArrayString &&
            appliedRadioPresetID == other.appliedRadioPresetID
    }

    override fun hashCode(): Int {
        var r = radioID.hashCode()
        r = 31 * r + publicKey.contentHashCode()
        r = 31 * r + nodeName.hashCode()
        r = 31 * r + firmwareVersion
        r = 31 * r + firmwareVersionString.hashCode()
        r = 31 * r + manufacturerName.hashCode()
        r = 31 * r + buildDate.hashCode()
        r = 31 * r + maxContacts
        r = 31 * r + maxChannels
        r = 31 * r + frequency.hashCode()
        r = 31 * r + bandwidth.hashCode()
        r = 31 * r + spreadingFactor
        r = 31 * r + codingRate
        r = 31 * r + txPower
        r = 31 * r + maxTxPower
        r = 31 * r + latitude.hashCode()
        r = 31 * r + longitude.hashCode()
        r = 31 * r + blePin.hashCode()
        r = 31 * r + clientRepeat.hashCode()
        r = 31 * r + pathHashMode
        r = 31 * r + manualAddContacts.hashCode()
        r = 31 * r + autoAddConfig
        r = 31 * r + autoAddMaxHops
        r = 31 * r + multiAcks
        r = 31 * r + telemetryModeBase
        r = 31 * r + telemetryModeLoc
        r = 31 * r + telemetryModeEnv
        r = 31 * r + advertLocationPolicy
        r = 31 * r + lastConnected.hashCode()
        r = 31 * r + lastContactSync.hashCode()
        r = 31 * r + pairingState.hashCode()
        r = 31 * r + endpoints.hashCode()
        r = 31 * r + knownRegions.hashCode()
        r = 31 * r + defaultFloodScopeName.hashCode()
        r = 31 * r + preRepeatFrequency.hashCode()
        r = 31 * r + preRepeatBandwidth.hashCode()
        r = 31 * r + preRepeatSpreadingFactor.hashCode()
        r = 31 * r + preRepeatCodingRate.hashCode()
        r = 31 * r + ocvPreset.hashCode()
        r = 31 * r + customOCVArrayString.hashCode()
        return 31 * r + appliedRadioPresetID.hashCode()
    }

    override fun toString(): String =
        "DeviceDto(radioID=$radioID, nodeName=$nodeName, firmwareVersion=$firmwareVersion, " +
            "blePin=[REDACTED], pairingState=$pairingState)"
}

@Immutable
data class ContactDto(
    val id: Uuid,
    val radioID: Uuid,
    val publicKey: ByteArray,
    val name: String,
    val typeRawValue: Int,
    val flags: Int,
    val outPathLength: Int,
    val outPath: ByteArray,
    val lastAdvertTimestamp: Long,
    val latitude: Double,
    val longitude: Double,
    val lastModified: Long,
    val lastHeardTimestamp: Long? = null,
    val isBlocked: Boolean,
    val isMuted: Boolean,
    val isFavorite: Boolean,
    val isPinned: Boolean = false,
    val unreadCount: Int,
    val unreadMentionCount: Int = 0,
    val lastReadWatermark: Long? = null,
    val hasUnreadReminder: Boolean = false,
    val nickname: String? = null,
    val lastMessageDate: Double? = null,
    val ocvPreset: String? = null,
    val customOCVArrayString: String? = null,
    val avatarImageData: ByteArray? = null,
    val isMyNode: Boolean = false,
    // Null means never checked; empty string is a checked reading with no version.
    val myNodeFirmwareVersion: String? = null,
    val isVirtualLocalCli: Boolean = false,
    val textRulesId: Uuid? = null,
    val avatarCacheKey: String? = avatarImageData?.takeIf { it.isNotEmpty() }?.let(::avatarMemoryCacheKey),
) {
    val type: ContactType
        get() = ContactType.fromRaw(typeRawValue) ?: ContactType.CHAT

    @Suppress("CyclomaticComplexMethod")
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ContactDto) return false
        if (id != other.id || radioID != other.radioID || !publicKey.contentEquals(other.publicKey)) return false
        if (name != other.name || typeRawValue != other.typeRawValue || flags != other.flags) return false
        if (outPathLength != other.outPathLength || !outPath.contentEquals(other.outPath)) return false
        if (lastAdvertTimestamp != other.lastAdvertTimestamp || lastModified != other.lastModified) return false
        if (latitude != other.latitude || longitude != other.longitude) return false
        if (lastHeardTimestamp != other.lastHeardTimestamp) return false
        if (!avatarImageData.contentEquals(other.avatarImageData)) return false
        if (isBlocked != other.isBlocked || isMuted != other.isMuted) return false
        if (isFavorite != other.isFavorite || isPinned != other.isPinned) return false
        if (unreadCount != other.unreadCount || unreadMentionCount != other.unreadMentionCount) return false
        if (lastReadWatermark != other.lastReadWatermark || hasUnreadReminder != other.hasUnreadReminder) return false
        if (nickname != other.nickname || lastMessageDate != other.lastMessageDate) return false
        if (ocvPreset != other.ocvPreset || customOCVArrayString != other.customOCVArrayString) return false
        if (isMyNode != other.isMyNode || myNodeFirmwareVersion != other.myNodeFirmwareVersion) return false
        if (isVirtualLocalCli != other.isVirtualLocalCli) return false
        return textRulesId == other.textRulesId &&
            avatarCacheKey == other.avatarCacheKey
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + radioID.hashCode()
        r = 31 * r + publicKey.contentHashCode()
        r = 31 * r + name.hashCode()
        r = 31 * r + typeRawValue
        r = 31 * r + flags
        r = 31 * r + outPathLength
        r = 31 * r + outPath.contentHashCode()
        r = 31 * r + lastAdvertTimestamp.hashCode()
        r = 31 * r + latitude.hashCode()
        r = 31 * r + longitude.hashCode()
        r = 31 * r + lastModified.hashCode()
        r = 31 * r + (lastHeardTimestamp?.hashCode() ?: 0)
        r = 31 * r + avatarImageData.contentHashCode()
        r = 31 * r + isBlocked.hashCode()
        r = 31 * r + isMuted.hashCode()
        r = 31 * r + isFavorite.hashCode()
        r = 31 * r + isPinned.hashCode()
        r = 31 * r + unreadCount
        r = 31 * r + unreadMentionCount
        r = 31 * r + (lastReadWatermark?.hashCode() ?: 0)
        r = 31 * r + hasUnreadReminder.hashCode()
        r = 31 * r + (nickname?.hashCode() ?: 0)
        r = 31 * r + (lastMessageDate?.hashCode() ?: 0)
        r = 31 * r + (ocvPreset?.hashCode() ?: 0)
        r = 31 * r + (customOCVArrayString?.hashCode() ?: 0)
        r = 31 * r + isMyNode.hashCode()
        r = 31 * r + (myNodeFirmwareVersion?.hashCode() ?: 0)
        r = 31 * r + isVirtualLocalCli.hashCode()
        r = 31 * r + (textRulesId?.hashCode() ?: 0)
        return 31 * r + (avatarCacheKey?.hashCode() ?: 0)
    }
}

@Immutable
data class ChannelDto(
    val id: Uuid,
    val radioID: Uuid,
    val name: String,
    val secret: ByteArray,
    val isEnabled: Boolean,
    val unreadCount: Int,
    val unreadMentionCount: Int = 0,
    val lastReadWatermark: Long? = null,
    val hasUnreadReminder: Boolean = false,
    val notificationLevel: NotificationLevel = NotificationLevel.ALL,
    val isPinned: Boolean = false,
    val floodScopeModeRawValue: String? = null,
    val regionScope: String? = null,
    val lastMessageDate: Double? = null,
    val textRulesId: Uuid? = null,
    val slotIndex: Int? = null,
    val kind: ChannelKind = ChannelKind.classify(name, secret),
) {
    val isSlotted: Boolean
        get() = slotIndex != null

    val resolvedFloodScopeModeRawValue: String
        get() = floodScopeModeRawValue
            ?: if (regionScope != null) {
                ChannelFloodScopeStorage.MODE_SPECIFIC
            } else {
                ChannelFloodScopeStorage.MODE_INHERIT
            }

    val floodScope: ChannelFloodScope
        get() = ChannelFloodScopeStorage.recompose(resolvedFloodScopeModeRawValue, regionScope)

    val resolvedFloodScope: FloodScope
        get() = floodScope.toFloodScope()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChannelDto) return false
        if (id != other.id || radioID != other.radioID) return false
        if (slotIndex != other.slotIndex || kind != other.kind || name != other.name) return false
        if (!secret.contentEquals(other.secret) || isEnabled != other.isEnabled) return false
        if (unreadCount != other.unreadCount || unreadMentionCount != other.unreadMentionCount) return false
        if (lastReadWatermark != other.lastReadWatermark || hasUnreadReminder != other.hasUnreadReminder) return false
        if (notificationLevel != other.notificationLevel || isPinned != other.isPinned) return false
        if (floodScopeModeRawValue != other.floodScopeModeRawValue || regionScope != other.regionScope) return false
        return lastMessageDate == other.lastMessageDate &&
            textRulesId == other.textRulesId
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + radioID.hashCode()
        r = 31 * r + (slotIndex ?: 0)
        r = 31 * r + kind.hashCode()
        r = 31 * r + name.hashCode()
        r = 31 * r + secret.contentHashCode()
        r = 31 * r + isEnabled.hashCode()
        r = 31 * r + unreadCount
        r = 31 * r + unreadMentionCount
        r = 31 * r + (lastReadWatermark?.hashCode() ?: 0)
        r = 31 * r + hasUnreadReminder.hashCode()
        r = 31 * r + notificationLevel.hashCode()
        r = 31 * r + isPinned.hashCode()
        r = 31 * r + (floodScopeModeRawValue?.hashCode() ?: 0)
        r = 31 * r + (regionScope?.hashCode() ?: 0)
        r = 31 * r + (lastMessageDate?.hashCode() ?: 0)
        return 31 * r + (textRulesId?.hashCode() ?: 0)
    }

    override fun toString(): String =
        "ChannelDto(id=$id, radioID=$radioID, slotIndex=$slotIndex, kind=$kind, name=$name, secret=[REDACTED], " +
            "isEnabled=$isEnabled, unreadCount=$unreadCount, unreadMentionCount=$unreadMentionCount, " +
            "lastReadWatermark=$lastReadWatermark, hasUnreadReminder=$hasUnreadReminder, " +
            "notificationLevel=$notificationLevel, isPinned=$isPinned, " +
            "floodScopeModeRawValue=$floodScopeModeRawValue, regionScope=$regionScope, " +
            "lastMessageDate=$lastMessageDate, textRulesId=$textRulesId)"
}

@Immutable
sealed interface MessageContent {
    @Immutable
    data class Text(val text: String, val hasInlineMedia: Boolean = false) : MessageContent

    @Immutable
    class McoImageBytes(bytes: ByteArray) : MessageContent {
        private val rawBytes: ByteArray = bytes.copyOf()

        val bytes: ByteArray
            get() = rawBytes.copyOf()

        val size: Int
            get() = rawBytes.size

        override fun equals(other: Any?): Boolean =
            this === other || (other is McoImageBytes && rawBytes.contentEquals(other.rawBytes))

        override fun hashCode(): Int = rawBytes.contentHashCode()

        override fun toString(): String = "McoImageBytes(size=${rawBytes.size})"
    }

    @Immutable
    class MeshSeqBytes(bytes: ByteArray) : MessageContent {
        private val rawBytes: ByteArray = bytes.copyOf()

        val bytes: ByteArray
            get() = rawBytes.copyOf()

        val size: Int
            get() = rawBytes.size

        override fun equals(other: Any?): Boolean =
            this === other || (other is MeshSeqBytes && rawBytes.contentEquals(other.rawBytes))

        override fun hashCode(): Int = rawBytes.contentHashCode()

        override fun toString(): String = "MeshSeqBytes(size=${rawBytes.size})"
    }
}

enum class MessagePayloadKind {
    TEXT,
    MCO_IMAGE,
    MESH_SEQ,
}

enum class ReactionStatus(val raw: Int) {
    INCOMING(0),
    OUTGOING_PENDING(1),
    OUTGOING_SENT(2),
    OUTGOING_DELIVERED(3),
    OUTGOING_FAILED(4),
    ;

    val isOutgoing: Boolean get() = this != INCOMING
    val isFailed: Boolean get() = this == OUTGOING_FAILED
    val isPending: Boolean get() = this == OUTGOING_PENDING

    companion object {
        fun fromRaw(raw: Int): ReactionStatus? = entries.firstOrNull { it.raw == raw }
    }
}

@Immutable
data class ReactionSummary(val emoji: String, val count: Int)

@Immutable
data class OutgoingReactionRow(
    val id: Uuid,
    val targetMessageID: Uuid,
    val radioID: Uuid,
    val contactID: Uuid?,
    val emoji: String,
    val senderName: String,
    val status: ReactionStatus,
    val failureSeen: Boolean,
    val receivedAt: Double,
) {
    companion object {
        fun from(dto: ReactionDto): OutgoingReactionRow = OutgoingReactionRow(
            id = dto.id,
            targetMessageID = dto.messageID,
            radioID = dto.radioID,
            contactID = dto.contactID,
            emoji = dto.emoji,
            senderName = dto.senderName,
            status = dto.status,
            failureSeen = dto.failureSeen,
            receivedAt = dto.receivedAt,
        )
    }
}

@Immutable
data class MessageDto(
    val id: Uuid,
    val radioID: Uuid,
    val text: String,
    val timestamp: Long,
    val createdAt: Double,
    val direction: MessageDirection,
    val status: MessageStatus,
    val textType: TextType,
    val pathLength: Int,
    val admittedSeq: Long = 0L,
    val heardRepeats: Int,
    val sendCount: Int,
    val retryAttempt: Int,
    val maxRetryAttempts: Int,
    val linkPreviewFetched: Boolean,
    val containsSelfMention: Boolean,
    val mentionSeen: Boolean,
    val failureSeen: Boolean = false,
    val timestampCorrected: Boolean,
    val contactID: Uuid? = null,
    val channelID: Uuid? = null,
    val sortDateRaw: Double? = null,
    val ackCode: Long? = null,
    val snr: Double? = null,
    val pathNodes: ByteArray? = null,
    val senderKeyPrefix: ByteArray? = null,
    val senderNodeName: String? = null,
    val replyToID: Uuid? = null,
    val roundTripTime: Long? = null,
    val deduplicationKey: String? = null,
    val linkPreviewURL: String? = null,
    val linkPreviewTitle: String? = null,
    val linkPreviewImageData: ByteArray? = null,
    val linkPreviewIconData: ByteArray? = null,
    val senderTimestamp: Long? = null,
    val reactionSummary: String? = null,
    val routeType: RouteType? = null,
    val regionScope: String? = null,
    val regionScopeMatches: List<String> = emptyList(),
    val rssi: Int? = null,
    val payloadKind: MessagePayloadKind = MessagePayloadKind.TEXT,
    val mediaBlob: ByteArray? = null,
    val hasWireSendTime: Boolean = true,
    val hasInlineMedia: Boolean = true,
    val content: MessageContent = MessageContent.Text(text, hasInlineMedia),
    val reactionSummaries: List<ReactionSummary> = emptyList(),
) {
    val sortDate: Double get() = sortDateRaw ?: createdAt

    val isChannelMessage: Boolean get() = channelID != null

    val resolvedContent: MessageContent
        get() = when (val c = content) {
            is MessageContent.McoImageBytes, is MessageContent.MeshSeqBytes -> c
            is MessageContent.Text ->
                if (c.text == text && c.hasInlineMedia == hasInlineMedia) {
                    c
                } else {
                    MessageContent.Text(text, hasInlineMedia)
                }
        }

    @Suppress("CyclomaticComplexMethod")
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MessageDto) return false
        if (id != other.id || radioID != other.radioID || text != other.text) return false
        if (timestamp != other.timestamp || createdAt != other.createdAt) return false
        if (direction != other.direction || status != other.status || textType != other.textType) return false
        if (pathLength != other.pathLength || admittedSeq != other.admittedSeq) return false
        if (heardRepeats != other.heardRepeats) return false
        if (sendCount != other.sendCount || retryAttempt != other.retryAttempt) return false
        if (maxRetryAttempts != other.maxRetryAttempts || linkPreviewFetched != other.linkPreviewFetched) return false
        if (containsSelfMention != other.containsSelfMention || mentionSeen != other.mentionSeen) return false
        if (failureSeen != other.failureSeen || timestampCorrected != other.timestampCorrected) return false
        if (contactID != other.contactID || channelID != other.channelID) return false
        if (sortDateRaw != other.sortDateRaw || ackCode != other.ackCode || snr != other.snr) return false
        if (!pathNodes.contentEquals(other.pathNodes)) return false
        if (!senderKeyPrefix.contentEquals(other.senderKeyPrefix)) return false
        if (senderNodeName != other.senderNodeName || replyToID != other.replyToID) return false
        if (roundTripTime != other.roundTripTime || deduplicationKey != other.deduplicationKey) return false
        if (linkPreviewURL != other.linkPreviewURL || linkPreviewTitle != other.linkPreviewTitle) return false
        if (!linkPreviewImageData.contentEquals(other.linkPreviewImageData)) return false
        if (!linkPreviewIconData.contentEquals(other.linkPreviewIconData)) return false
        if (senderTimestamp != other.senderTimestamp || reactionSummary != other.reactionSummary) return false
        if (routeType != other.routeType || regionScope != other.regionScope) return false
        if (regionScopeMatches != other.regionScopeMatches) return false
        if (rssi != other.rssi) return false
        if (payloadKind != other.payloadKind || !mediaBlob.contentEquals(other.mediaBlob)) return false
        if (hasWireSendTime != other.hasWireSendTime || hasInlineMedia != other.hasInlineMedia) return false
        return content == other.content && reactionSummaries == other.reactionSummaries
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + radioID.hashCode()
        r = 31 * r + text.hashCode()
        r = 31 * r + timestamp.hashCode()
        r = 31 * r + createdAt.hashCode()
        r = 31 * r + direction.hashCode()
        r = 31 * r + status.hashCode()
        r = 31 * r + textType.hashCode()
        r = 31 * r + pathLength
        r = 31 * r + admittedSeq.hashCode()
        r = 31 * r + heardRepeats
        r = 31 * r + sendCount
        r = 31 * r + retryAttempt
        r = 31 * r + maxRetryAttempts
        r = 31 * r + linkPreviewFetched.hashCode()
        r = 31 * r + containsSelfMention.hashCode()
        r = 31 * r + mentionSeen.hashCode()
        r = 31 * r + failureSeen.hashCode()
        r = 31 * r + timestampCorrected.hashCode()
        r = 31 * r + contactID.hashCode()
        r = 31 * r + channelID.hashCode()
        r = 31 * r + sortDateRaw.hashCode()
        r = 31 * r + ackCode.hashCode()
        r = 31 * r + snr.hashCode()
        r = 31 * r + pathNodes.contentHashCode()
        r = 31 * r + senderKeyPrefix.contentHashCode()
        r = 31 * r + senderNodeName.hashCode()
        r = 31 * r + replyToID.hashCode()
        r = 31 * r + roundTripTime.hashCode()
        r = 31 * r + deduplicationKey.hashCode()
        r = 31 * r + linkPreviewURL.hashCode()
        r = 31 * r + linkPreviewTitle.hashCode()
        r = 31 * r + linkPreviewImageData.contentHashCode()
        r = 31 * r + linkPreviewIconData.contentHashCode()
        r = 31 * r + senderTimestamp.hashCode()
        r = 31 * r + reactionSummary.hashCode()
        r = 31 * r + routeType.hashCode()
        r = 31 * r + regionScope.hashCode()
        r = 31 * r + regionScopeMatches.hashCode()
        r = 31 * r + rssi.hashCode()
        r = 31 * r + payloadKind.hashCode()
        r = 31 * r + mediaBlob.contentHashCode()
        r = 31 * r + hasWireSendTime.hashCode()
        r = 31 * r + hasInlineMedia.hashCode()
        r = 31 * r + content.hashCode()
        return 31 * r + reactionSummaries.hashCode()
    }
}

@Immutable
data class MessageRepeatDto(
    val id: Uuid,
    val messageID: Uuid,
    val receivedAt: Double,
    val pathNodes: ByteArray,
    val pathLength: Int = 0,
    val snr: Double? = null,
    val rssi: Int? = null,
    val rxLogEntryID: Uuid? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MessageRepeatDto) return false
        if (id != other.id || messageID != other.messageID || receivedAt != other.receivedAt) return false
        if (!pathNodes.contentEquals(other.pathNodes) || pathLength != other.pathLength) return false
        return snr == other.snr && rssi == other.rssi && rxLogEntryID == other.rxLogEntryID
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + messageID.hashCode()
        r = 31 * r + receivedAt.hashCode()
        r = 31 * r + pathNodes.contentHashCode()
        r = 31 * r + pathLength
        r = 31 * r + (snr?.hashCode() ?: 0)
        r = 31 * r + (rssi ?: 0)
        return 31 * r + (rxLogEntryID?.hashCode() ?: 0)
    }
}

@Immutable
data class ReactionDto(
    val id: Uuid,
    val messageID: Uuid,
    val emoji: String,
    val senderName: String,
    val messageHash: String,
    val rawText: String,
    val receivedAt: Double,
    val radioID: Uuid,
    val contactID: Uuid? = null,
    val status: ReactionStatus = ReactionStatus.INCOMING,
    val failureSeen: Boolean = false,
)

@Immutable
sealed interface RoomPostAuthor {
    @Immutable
    data object SelfLocal : RoomPostAuthor

    @Immutable
    data class Remote(val prefix: ByteArray? = null) : RoomPostAuthor {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Remote && prefix.contentEquals(other.prefix))

        override fun hashCode(): Int = prefix?.contentHashCode() ?: 0
    }

    val isFromSelf: Boolean get() = this is SelfLocal

    val remotePrefix: ByteArray? get() = (this as? Remote)?.prefix
}

@Immutable
data class RoomMessageDto(
    val id: Uuid,
    val roomMembershipID: Uuid,
    val author: RoomPostAuthor,
    val text: String,
    val timestamp: Long,
    val createdAt: Double,
    val deduplicationKey: String,
    val status: RoomMessageStatus = RoomMessageStatus.Received,
    val admittedSeq: Long = 0L,
    val retryAttempt: Int = 0,
    val maxRetryAttempts: Int = 0,
    val failureSeen: Boolean = false,
    val authorName: String? = null,
    val ackCode: Long? = null,
    val roundTripTime: Long? = null,
    val hasInlineMedia: Boolean = true,
) {
    val isFromSelf: Boolean get() = author.isFromSelf
}

@Immutable
data class RoomMembershipDto(
    val id: Uuid,
    val radioID: Uuid,
    val publicKey: ByteArray,
    val name: String,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val isConnected: Boolean = false,
    val permissionLevel: RoomPermissionLevel = RoomPermissionLevel.GUEST,
    val unreadCount: Int = 0,
    val lastReadWatermark: Long? = null,
    val hasUnreadReminder: Boolean = false,
    val notificationLevel: NotificationLevel = NotificationLevel.ALL,
    val isPinned: Boolean = false,
    val lastSyncTimestamp: Long = 0L,
    val lastConnectedDate: Double? = null,
    val lastMessageDate: Double? = null,
    val textRulesId: Uuid? = id,
) {
    fun withResolvedLastMessageDate(): RoomMembershipDto = if (lastMessageDate != null || lastSyncTimestamp <= 0L) {
        this
    } else {
        copy(lastMessageDate = lastSyncTimestamp.toDouble())
    }

    @Suppress("CyclomaticComplexMethod")
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RoomMembershipDto) return false
        if (id != other.id || radioID != other.radioID || !publicKey.contentEquals(other.publicKey)) return false
        if (name != other.name || latitude != other.latitude || longitude != other.longitude) return false
        if (isConnected != other.isConnected || permissionLevel != other.permissionLevel) return false
        if (unreadCount != other.unreadCount || lastReadWatermark != other.lastReadWatermark) return false
        if (hasUnreadReminder != other.hasUnreadReminder || notificationLevel != other.notificationLevel) return false
        if (isPinned != other.isPinned || lastSyncTimestamp != other.lastSyncTimestamp) return false
        if (lastConnectedDate != other.lastConnectedDate || lastMessageDate != other.lastMessageDate) return false
        return textRulesId == other.textRulesId
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + radioID.hashCode()
        r = 31 * r + publicKey.contentHashCode()
        r = 31 * r + name.hashCode()
        r = 31 * r + latitude.hashCode()
        r = 31 * r + longitude.hashCode()
        r = 31 * r + isConnected.hashCode()
        r = 31 * r + permissionLevel.hashCode()
        r = 31 * r + unreadCount
        r = 31 * r + (lastReadWatermark?.hashCode() ?: 0)
        r = 31 * r + hasUnreadReminder.hashCode()
        r = 31 * r + notificationLevel.hashCode()
        r = 31 * r + isPinned.hashCode()
        r = 31 * r + lastSyncTimestamp.hashCode()
        r = 31 * r + (lastConnectedDate?.hashCode() ?: 0)
        r = 31 * r + (lastMessageDate?.hashCode() ?: 0)
        return 31 * r + (textRulesId?.hashCode() ?: 0)
    }
}

@Immutable
data class RemoteAdminTargetDto(
    val id: Uuid,
    val radioID: Uuid,
    val publicKey: ByteArray,
    val name: String,
    val role: RemoteNodeRole,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val isConnected: Boolean = false,
    val permissionLevel: RoomPermissionLevel = RoomPermissionLevel.GUEST,
    val lastConnectedDate: Double? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteAdminTargetDto) return false
        if (id != other.id || radioID != other.radioID || !publicKey.contentEquals(other.publicKey)) return false
        if (name != other.name || role != other.role) return false
        if (latitude != other.latitude || longitude != other.longitude || isConnected != other.isConnected) return false
        return permissionLevel == other.permissionLevel && lastConnectedDate == other.lastConnectedDate
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + radioID.hashCode()
        r = 31 * r + publicKey.contentHashCode()
        r = 31 * r + name.hashCode()
        r = 31 * r + role.hashCode()
        r = 31 * r + latitude.hashCode()
        r = 31 * r + longitude.hashCode()
        r = 31 * r + isConnected.hashCode()
        r = 31 * r + permissionLevel.hashCode()
        return 31 * r + (lastConnectedDate?.hashCode() ?: 0)
    }
}

@Immutable
data class SavedTracePathDto(
    val id: Uuid,
    val radioID: Uuid,
    val name: String,
    val pathBytes: ByteArray,
    val hashSize: Int = 1,
    val createdDate: Double,
    val runs: List<TracePathRunDto> = emptyList(),
    val isAutoReturn: Boolean = false,
) {
    val traceHashWidth: TraceHashWidth?
        get() = TraceHashWidth.fromByteCount(hashSize)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SavedTracePathDto) return false
        if (id != other.id || radioID != other.radioID || name != other.name) return false
        if (!pathBytes.contentEquals(other.pathBytes) || hashSize != other.hashSize) return false
        return createdDate == other.createdDate && runs == other.runs && isAutoReturn == other.isAutoReturn
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + radioID.hashCode()
        r = 31 * r + name.hashCode()
        r = 31 * r + pathBytes.contentHashCode()
        r = 31 * r + hashSize
        r = 31 * r + createdDate.hashCode()
        r = 31 * r + runs.hashCode()
        return 31 * r + isAutoReturn.hashCode()
    }
}

@Immutable
data class TracePathRunDto(
    val id: Uuid,
    val date: Double,
    val success: Boolean,
    val roundTripMs: Int,
    val hopsSNR: List<Double> = emptyList(),
    val endSnr: Double? = null,
)

@Immutable
data class BlockedChannelSenderDto(val id: Uuid, val name: String, val radioID: Uuid, val dateBlocked: Double)

@Immutable
data class NodeStatusSnapshotDto(
    val id: Uuid,
    val timestamp: Double,
    val nodePublicKey: ByteArray,
    val batteryMillivolts: Int? = null,
    val lastSNR: Double? = null,
    val lastRSSI: Int? = null,
    val noiseFloor: Int? = null,
    val uptimeSeconds: Long? = null,
    val rxAirtimeSeconds: Long? = null,
    val packetsSent: Long? = null,
    val packetsReceived: Long? = null,
    val receiveErrors: Long? = null,
    val sentDirect: Long? = null,
    val sentFlood: Long? = null,
    val receivedDirect: Long? = null,
    val receivedFlood: Long? = null,
    val directDuplicates: Long? = null,
    val floodDuplicates: Long? = null,
    val postedCount: Int? = null,
    val postPushCount: Int? = null,
    val neighborSnapshots: List<NeighborSnapshotEntry>? = null,
    val telemetryEntries: List<TelemetrySnapshotEntry>? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val altitude: Double? = null,
    val selfRadioID: Uuid? = null,
    val sampleKind: SnapshotSampleKind = SnapshotSampleKind.STATUS,
) {
    @Suppress("CyclomaticComplexMethod")
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NodeStatusSnapshotDto) return false
        if (id != other.id || timestamp != other.timestamp) return false
        if (!nodePublicKey.contentEquals(other.nodePublicKey)) return false
        if (batteryMillivolts != other.batteryMillivolts || lastSNR != other.lastSNR) return false
        if (lastRSSI != other.lastRSSI || noiseFloor != other.noiseFloor) return false
        if (uptimeSeconds != other.uptimeSeconds || rxAirtimeSeconds != other.rxAirtimeSeconds) return false
        if (packetsSent != other.packetsSent || packetsReceived != other.packetsReceived) return false
        if (receiveErrors != other.receiveErrors || sentDirect != other.sentDirect) return false
        if (sentFlood != other.sentFlood || receivedDirect != other.receivedDirect) return false
        if (receivedFlood != other.receivedFlood || directDuplicates != other.directDuplicates) return false
        if (floodDuplicates != other.floodDuplicates || postedCount != other.postedCount) return false
        if (postPushCount != other.postPushCount || neighborSnapshots != other.neighborSnapshots) return false
        if (telemetryEntries != other.telemetryEntries || latitude != other.latitude) return false
        return longitude == other.longitude &&
            altitude == other.altitude &&
            selfRadioID == other.selfRadioID &&
            sampleKind == other.sampleKind
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + timestamp.hashCode()
        r = 31 * r + nodePublicKey.contentHashCode()
        r = 31 * r + batteryMillivolts.hashCode()
        r = 31 * r + lastSNR.hashCode()
        r = 31 * r + lastRSSI.hashCode()
        r = 31 * r + noiseFloor.hashCode()
        r = 31 * r + uptimeSeconds.hashCode()
        r = 31 * r + rxAirtimeSeconds.hashCode()
        r = 31 * r + packetsSent.hashCode()
        r = 31 * r + packetsReceived.hashCode()
        r = 31 * r + receiveErrors.hashCode()
        r = 31 * r + sentDirect.hashCode()
        r = 31 * r + sentFlood.hashCode()
        r = 31 * r + receivedDirect.hashCode()
        r = 31 * r + receivedFlood.hashCode()
        r = 31 * r + directDuplicates.hashCode()
        r = 31 * r + floodDuplicates.hashCode()
        r = 31 * r + postedCount.hashCode()
        r = 31 * r + postPushCount.hashCode()
        r = 31 * r + neighborSnapshots.hashCode()
        r = 31 * r + telemetryEntries.hashCode()
        r = 31 * r + latitude.hashCode()
        r = 31 * r + longitude.hashCode()
        r = 31 * r + altitude.hashCode()
        r = 31 * r + selfRadioID.hashCode()
        return 31 * r + sampleKind.hashCode()
    }
}

@Immutable
data class NeighborSnapshotEntry(val publicKeyPrefix: ByteArray, val snr: Double, val secondsAgo: Int) {
    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is NeighborSnapshotEntry &&
                publicKeyPrefix.contentEquals(other.publicKeyPrefix) &&
                snr == other.snr &&
                secondsAgo == other.secondsAgo
            )

    override fun hashCode(): Int {
        var r = publicKeyPrefix.contentHashCode()
        r = 31 * r + snr.hashCode()
        return 31 * r + secondsAgo
    }
}

@Immutable
data class TelemetrySnapshotEntry(
    val channel: Int,
    val sensorType: LPPSensorType,
    val value: Double,
    val isMcuTemperature: Boolean = false,
) {
    val type: String get() = sensorType.wireName
}
