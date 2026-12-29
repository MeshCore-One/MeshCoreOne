package one.meshcore.chat.ui

import android.content.res.Resources
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.chat.mcoimg.MCOImageRenderer
import one.meshcore.core.resources.R
import one.meshcore.mcoimg.MCOImageChannelDraft
import one.meshcore.meshseq.ChannelRichDraft
import one.meshcore.meshseq.MeshSeqChannelDraft
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.meshseq.MeshSeqPlaybackTarget
import one.meshcore.meshseq.MeshSeqSummary
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.meshseq.LocalMeshSeqPlayback
import one.meshcore.ui.meshseq.MeshSeqPlaybackState

private val STRIP_CORNER_RADIUS = 16.dp
private val THUMBNAIL_SIZE = 44.dp
private val THUMBNAIL_CORNER_RADIUS = 8.dp
private val THUMBNAIL_INSET = 2.dp
private val BORDER_WIDTH = 1.dp
private val CONTENT_SPACING = 12.dp
private val STATUS_SPACING = 2.dp
private val ERROR_ICON_SPACING = 4.dp
private val ERROR_ICON_SIZE = 16.dp
private val PLACEHOLDER_ICON_SIZE = 22.dp
private val CLEAR_TOUCH_TARGET = 44.dp
private val CLEAR_ICON_SIZE = 20.dp
private val HORIZONTAL_PADDING = 12.dp
private val VERTICAL_PADDING = 8.dp
private const val ERROR_CONTAINER_ALPHA = 0.25f
private const val ERROR_BORDER_ALPHA = 0.45f
private const val AUDITION_BORDER_ALPHA = 0.45f
private const val PRIMARY_MAX_LINES = 2

@Composable
fun ChannelRichDraftPreviewStrip(
    draft: ChannelRichDraft,
    playbackScope: MeshSeqPlaybackScope,
    isReady: Boolean,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val status = resolveRichDraftStatus(draft = draft, isReady = isReady, resources = resources)
    val shape = RoundedCornerShape(STRIP_CORNER_RADIUS)
    val containerColor = if (status.isError) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = ERROR_CONTAINER_ALPHA)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val borderColor = if (status.isError) {
        MaterialTheme.colorScheme.error.copy(alpha = ERROR_BORDER_ALPHA)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = containerColor,
        border = BorderStroke(BORDER_WIDTH, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = HORIZONTAL_PADDING,
                    top = VERTICAL_PADDING,
                    end = STATUS_SPACING,
                    bottom = VERTICAL_PADDING,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CONTENT_SPACING),
        ) {
            RichDraftLeadingSlot(
                draft = draft,
                playbackScope = playbackScope,
                isError = status.isError,
            )

            RichDraftStatusLabels(
                status = status,
                hasPreviewContent = draft.hasPreviewContent(),
                modifier = Modifier
                    .weight(1f)
                    .semantics(mergeDescendants = true) {
                        contentDescription = status.accessibilityLabel
                        if (status.accessibilityValue.isNotEmpty()) {
                            stateDescription = status.accessibilityValue
                        }
                    },
            )

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(CLEAR_TOUCH_TARGET)
                    .clip(RoundedCornerShape(THUMBNAIL_CORNER_RADIUS))
                    .clickable(role = Role.Button, onClick = onClear)
                    .semantics { contentDescription = status.clearLabel },
            ) {
                Icon(
                    painter = painterResource(AppIcons.Close),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(CLEAR_ICON_SIZE),
                )
            }
        }
    }
}

@Composable
private fun RichDraftLeadingSlot(draft: ChannelRichDraft, playbackScope: MeshSeqPlaybackScope, isError: Boolean) {
    val thumbShape = RoundedCornerShape(THUMBNAIL_CORNER_RADIUS)
    when (draft) {
        is ChannelRichDraft.McoImage -> {
            val content = draft.draft.previewContent
            if (content != null) {
                Box(
                    modifier = Modifier
                        .size(THUMBNAIL_SIZE)
                        .clip(thumbShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                        .border(BORDER_WIDTH, MaterialTheme.colorScheme.outlineVariant, thumbShape)
                        .padding(THUMBNAIL_INSET),
                ) {
                    MCOImageRenderer(
                        content = content,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            } else {
                RichDraftPlaceholderIcon(
                    icon = AppIcons.ImageNotSupported,
                    isError = isError,
                    shape = thumbShape,
                )
            }
        }

        is ChannelRichDraft.MeshSeq -> {
            val sequence = draft.draft.previewContent as? MeshSeqContent.Sequence
            if (sequence != null && sequence.summary.isPlayable) {
                MeshSeqDraftAuditionButton(
                    summary = sequence.summary,
                    target = MeshSeqPlaybackTarget.Draft(scope = playbackScope),
                    shape = thumbShape,
                )
            } else {
                RichDraftPlaceholderIcon(
                    icon = AppIcons.GraphicEq,
                    isError = isError,
                    shape = thumbShape,
                )
            }
        }
    }
}

@Composable
private fun RichDraftPlaceholderIcon(@DrawableRes icon: Int, isError: Boolean, shape: RoundedCornerShape) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(THUMBNAIL_SIZE)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .border(BORDER_WIDTH, MaterialTheme.colorScheme.outlineVariant, shape),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(PLACEHOLDER_ICON_SIZE),
        )
    }
}

@Composable
private fun MeshSeqDraftAuditionButton(
    summary: MeshSeqSummary,
    target: MeshSeqPlaybackTarget,
    shape: RoundedCornerShape,
) {
    val controller = LocalMeshSeqPlayback.current
    val playbackState = controller?.state?.collectAsStateWithLifecycle()?.value ?: MeshSeqPlaybackState()
    val isPlaying = playbackState.isPlaying(target)
    val playbackFailedCopy = stringResource(R.string.chats_meshseq_playback_failed)
    val actionLabel = stringResource(if (isPlaying) R.string.chats_meshseq_stop else R.string.chats_meshseq_play)

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(THUMBNAIL_SIZE)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .border(
                BORDER_WIDTH,
                MaterialTheme.colorScheme.primary.copy(alpha = AUDITION_BORDER_ALPHA),
                shape,
            )
            .clickable(role = Role.Button) {
                controller?.togglePlay(
                    target = target,
                    canonicalText = summary.canonicalText,
                    defaultLoop = false,
                    errorMessage = playbackFailedCopy,
                    payloadBytes = summary.playbackPayloadBytes(),
                )
            }
            .semantics { contentDescription = actionLabel },
    ) {
        Icon(
            painter = painterResource(if (isPlaying) AppIcons.StopCircle else AppIcons.PlayArrow),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(PLACEHOLDER_ICON_SIZE),
        )
    }
}

@Composable
private fun RichDraftStatusLabels(status: RichDraftStatus, hasPreviewContent: Boolean, modifier: Modifier = Modifier) {
    val primaryColor = if (status.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val secondaryColor = if (status.isError) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(STATUS_SPACING),
    ) {
        if (status.isError && hasPreviewContent) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ERROR_ICON_SPACING),
            ) {
                Icon(
                    painter = painterResource(AppIcons.Error),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(ERROR_ICON_SIZE),
                )
                Text(
                    text = status.primaryText,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = primaryColor,
                    maxLines = PRIMARY_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Text(
                text = status.primaryText,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = primaryColor,
                maxLines = PRIMARY_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
        status.secondaryText?.let { secondary ->
            Text(
                text = secondary,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = secondaryColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun ChannelRichDraft.hasPreviewContent(): Boolean = when (this) {
    is ChannelRichDraft.McoImage -> draft.previewContent != null
    is ChannelRichDraft.MeshSeq -> draft.previewContent != null
}

private data class RichDraftStatus(
    val isError: Boolean,
    val primaryText: String,
    val secondaryText: String?,
    val accessibilityLabel: String,
    val accessibilityValue: String,
    val clearLabel: String,
)

private fun resolveRichDraftStatus(draft: ChannelRichDraft, isReady: Boolean, resources: Resources): RichDraftStatus =
    when (draft) {
        is ChannelRichDraft.McoImage -> resolveMcoImageStatus(draft.draft, isReady, resources)
        is ChannelRichDraft.MeshSeq -> resolveMeshSeqStatus(draft.draft, isReady, resources)
    }

private fun resolveMcoImageStatus(
    draft: MCOImageChannelDraft,
    isReady: Boolean,
    resources: Resources,
): RichDraftStatus {
    val clear = resources.getString(R.string.chats_mcoimg_clear_composer)
    return when (draft) {
        MCOImageChannelDraft.Damaged -> {
            val label = resources.getString(R.string.chats_mcoimg_damaged)
            RichDraftStatus(
                isError = true,
                primaryText = label,
                secondaryText = null,
                accessibilityLabel = label,
                accessibilityValue = "",
                clearLabel = clear,
            )
        }

        MCOImageChannelDraft.Unsupported -> {
            val label = resources.getString(R.string.chats_mcoimg_unsupported)
            RichDraftStatus(
                isError = true,
                primaryText = label,
                secondaryText = null,
                accessibilityLabel = label,
                accessibilityValue = "",
                clearLabel = clear,
            )
        }

        is MCOImageChannelDraft.RequiresChannelDataFirmware -> {
            val label = resources.getString(R.string.localizable_error_message_service_channel_data_unsupported)
            RichDraftStatus(
                isError = true,
                primaryText = label,
                secondaryText = null,
                accessibilityLabel = label,
                accessibilityValue = "",
                clearLabel = clear,
            )
        }

        is MCOImageChannelDraft.Oversized -> {
            val tooLarge = resources.getString(R.string.chats_mcoimg_too_large_inline)
            RichDraftStatus(
                isError = true,
                primaryText = tooLarge,
                secondaryText = "${draft.byteCount}/${draft.maxBytes}",
                accessibilityLabel = resources.getString(
                    R.string.chats_mcoimg_composer_budget,
                    draft.byteCount,
                    draft.maxBytes,
                ),
                accessibilityValue = tooLarge,
                clearLabel = clear,
            )
        }

        is MCOImageChannelDraft.Datagram -> resolveValidMcoImageStatus(
            byteCount = draft.byteCount,
            maxBytes = draft.maxBytes,
            isReady = isReady,
            clear = clear,
            resources = resources,
        )

        is MCOImageChannelDraft.GroupText -> resolveValidMcoImageStatus(
            byteCount = draft.byteCount,
            maxBytes = draft.maxBytes,
            isReady = isReady,
            clear = clear,
            resources = resources,
        )
    }
}

private fun resolveValidMcoImageStatus(
    byteCount: Int,
    maxBytes: Int,
    isReady: Boolean,
    clear: String,
    resources: Resources,
): RichDraftStatus {
    val isOverLimit = isReady && byteCount > maxBytes
    val tooLarge = resources.getString(R.string.chats_mcoimg_too_large_inline)
    val title = resources.getString(R.string.chats_mcoimg_composer_title)
    return RichDraftStatus(
        isError = isOverLimit,
        primaryText = if (isOverLimit) tooLarge else title,
        secondaryText = if (isReady) "$byteCount/$maxBytes" else null,
        accessibilityLabel = if (isReady) {
            resources.getString(R.string.chats_mcoimg_composer_budget, byteCount, maxBytes)
        } else {
            title
        },
        accessibilityValue = if (isOverLimit) tooLarge else "",
        clearLabel = clear,
    )
}

private fun resolveMeshSeqStatus(draft: MeshSeqChannelDraft, isReady: Boolean, resources: Resources): RichDraftStatus {
    val clear = resources.getString(R.string.chats_meshseq_clear_composer)
    return when (draft) {
        is MeshSeqChannelDraft.RequiresChannelDataFirmware -> {
            val label = resources.getString(R.string.localizable_error_message_service_channel_data_unsupported)
            RichDraftStatus(
                isError = true,
                primaryText = label,
                secondaryText = null,
                accessibilityLabel = label,
                accessibilityValue = "",
                clearLabel = clear,
            )
        }

        is MeshSeqChannelDraft.Oversized -> {
            val tooLarge = resources.getString(R.string.chats_meshseq_too_large_inline)
            RichDraftStatus(
                isError = true,
                primaryText = tooLarge,
                secondaryText = "${draft.byteCount}/${draft.maxBytes}",
                accessibilityLabel = resources.getString(
                    R.string.chats_meshseq_composer_budget,
                    draft.byteCount,
                    draft.maxBytes,
                ),
                accessibilityValue = tooLarge,
                clearLabel = clear,
            )
        }

        is MeshSeqChannelDraft.Datagram -> resolveValidMeshSeqStatus(
            content = draft.content,
            byteCount = draft.byteCount,
            maxBytes = draft.maxBytes,
            isReady = isReady,
            clear = clear,
            resources = resources,
        )

        is MeshSeqChannelDraft.GroupText -> resolveValidMeshSeqStatus(
            content = draft.content,
            byteCount = draft.byteCount,
            maxBytes = draft.maxBytes,
            isReady = isReady,
            clear = clear,
            resources = resources,
        )
    }
}

private fun resolveValidMeshSeqStatus(
    content: MeshSeqContent,
    byteCount: Int,
    maxBytes: Int,
    isReady: Boolean,
    clear: String,
    resources: Resources,
): RichDraftStatus {
    val isOverLimit = isReady && byteCount > maxBytes
    val tooLarge = resources.getString(R.string.chats_meshseq_too_large_inline)
    val sequenceTitle = when (content) {
        is MeshSeqContent.Sequence -> content.summary.message?.trim()?.ifEmpty { null }
    }
    val titleText = when {
        isOverLimit -> tooLarge
        sequenceTitle != null -> sequenceTitle
        else -> resources.getString(R.string.chats_meshseq_composer_title)
    }
    return RichDraftStatus(
        isError = isOverLimit,
        primaryText = titleText,
        secondaryText = if (isReady) "$byteCount/$maxBytes" else null,
        accessibilityLabel = if (isReady) {
            resources.getString(R.string.chats_meshseq_composer_budget, byteCount, maxBytes)
        } else {
            titleText
        },
        accessibilityValue = if (isOverLimit) tooLarge else "",
        clearLabel = clear,
    )
}
