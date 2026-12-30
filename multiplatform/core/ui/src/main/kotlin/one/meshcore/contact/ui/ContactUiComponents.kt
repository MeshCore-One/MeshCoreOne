package one.meshcore.contact.ui

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import one.meshcore.avatar.AvatarCategory
import one.meshcore.avatar.ContactAvatarKey
import one.meshcore.avatar.IdentityGamut
import one.meshcore.avatar.RgbColor
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ChatConstants
import one.meshcore.contact.AddContactError
import one.meshcore.contact.ContactDeviceException
import one.meshcore.contact.ContactListError
import one.meshcore.contact.ContactPingResult
import one.meshcore.contact.ContactRouteKind
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.NodeSegment
import one.meshcore.contact.NodeSortOrder
import one.meshcore.contact.PUBLIC_KEY_HEX_LENGTH
import one.meshcore.contact.ScanContactError
import one.meshcore.contact.UserLocation
import one.meshcore.contact.avatarInitials
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.distanceLabel
import one.meshcore.contact.hasLocation
import one.meshcore.contact.idPrefixHex
import one.meshcore.contact.recencyTimestamp
import one.meshcore.contact.relativeAgeLabel
import one.meshcore.contact.routeKind
import one.meshcore.core.resources.R
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.ContactNodeType
import one.meshcore.model.ContactType
import one.meshcore.model.toLowercaseHex
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.LPPDisplay
import one.meshcore.remotenode.formatFixed
import one.meshcore.settings.ui.DISABLED_CONTENT_ALPHA
import one.meshcore.theme.AppTheme
import one.meshcore.theme.LocalAppTheme
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.tools.storedDiscoveryName
import one.meshcore.tools.unknownDiscoveredNodeName
import one.meshcore.ui.FAVORITE_STAR_ROLE
import one.meshcore.ui.IconLeadEmptyColumn
import one.meshcore.ui.LocalHighContrast
import one.meshcore.ui.MeshBridgeErrorMessage
import one.meshcore.ui.durationMsLabel
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuSectionHeader
import one.meshcore.ui.rememberFallbackErrorText
import one.meshcore.ui.resolveMappedErrorText
import one.meshcore.ui.tint
import androidx.compose.material3.Text as MaterialText

@Composable
fun ContactAvatar(contact: ContactDto, size: Dp) {
    val avatarKey = contact.avatarCacheKey?.takeIf { it.isNotEmpty() }?.let {
        ContactAvatarKey(
            contactId = contact.id,
            avatarHash = it,
            publicKeyHex = contact.publicKey.takeIf { bytes -> bytes.isNotEmpty() }?.toLowercaseHex(),
        )
    }
    ContactAvatar(
        name = contact.displayNameForAvatar,
        size = size,
        imageData = contact.avatarImageData,
        cacheKey = contact.avatarCacheKey,
        avatarKey = avatarKey,
    )
}

@Composable
fun ContactAvatar(
    name: String,
    size: Dp,
    imageData: ByteArray? = null,
    cacheKey: String? = null,
    avatarKey: ContactAvatarKey? = null,
) {
    val theme = LocalAppTheme.current
    val dark = LocalUseDarkTheme.current
    val highContrast = LocalHighContrast.current
    val fill = remember(theme, dark, highContrast, name) {
        theme.identityGamut.colorForName(
            name = name,
            backgroundLuminances = theme.identitySurfaceLuminances(dark),
            highContrast = highContrast,
        )
    }
    val glyph = remember(name) { avatarInitials(name) }
    Box(modifier = Modifier.size(size).clip(CircleShape)) {
        AvatarCircle(
            fill = fill,
            glyph = glyph,
            glyphColor = if (IdentityGamut.glyphIsWhite(fill.luminance)) Color.White else NEAR_BLACK_GLYPH,
            glyphFontSize = (size.value * IDENTITY_GLYPH_RATIO).sp,
            size = size,
        )
        val hasBytes = imageData != null && imageData.isNotEmpty()
        if (hasBytes || avatarKey != null) {
            val platformContext = LocalPlatformContext.current
            val request = if (hasBytes) {
                val resolvedCacheKey = remember(imageData, cacheKey) { cacheKey ?: avatarMemoryCacheKey(imageData) }
                remember(resolvedCacheKey, platformContext) {
                    ImageRequest.Builder(platformContext)
                        .data(imageData)
                        .memoryCacheKey(resolvedCacheKey)
                        .build()
                }
            } else {
                remember(avatarKey, platformContext) {
                    ImageRequest.Builder(platformContext)
                        .data(avatarKey)
                        .memoryCacheKey(avatarKey!!.avatarHash)
                        .build()
                }
            }
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
fun NodeAvatar(category: AvatarCategory, size: Dp) {
    val theme = LocalAppTheme.current
    val dark = LocalUseDarkTheme.current
    val highContrast = LocalHighContrast.current
    val fill = theme.categoryColor(category, dark, highContrast)
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(fill.toComposeColor()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(nodeAvatarIcon(category)),
            contentDescription = null,
            tint = categoryAvatarGlyphTint(theme, fill),
            modifier = Modifier.size(size * CATEGORY_GLYPH_RATIO),
        )
    }
}

@Composable
fun SensorAvatar(size: Dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(AppIcons.Memory),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(size * CATEGORY_GLYPH_RATIO),
        )
    }
}

@DrawableRes
internal fun nodeAvatarIcon(category: AvatarCategory): Int = when (category) {
    AvatarCategory.REPEATER -> AppIcons.CellTower
    AvatarCategory.ROOM -> AppIcons.MeetingRoom
    AvatarCategory.CHANNEL -> AppIcons.Tag
}

fun categoryAvatarGlyphTint(theme: AppTheme, fill: RgbColor): Color =
    if (theme.avatarGlyphIsWhite(fill)) Color.White else NEAR_BLACK_GLYPH

@Composable
private fun AvatarCircle(fill: RgbColor, glyph: String, glyphColor: Color, glyphFontSize: TextUnit, size: Dp) {
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(fill.toComposeColor()),
        contentAlignment = Alignment.Center,
    ) {
        MaterialText(
            text = glyph,
            color = glyphColor,
            fontSize = glyphFontSize,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
    }
}

fun RgbColor.toComposeColor(): Color = Color(argb)

private val ContactDto.displayNameForAvatar: String get() = nickname ?: name

private val NEAR_BLACK_GLYPH = Color(red = 0.1f, green = 0.1f, blue = 0.1f)
private const val IDENTITY_GLYPH_RATIO = 0.4
private const val CATEGORY_GLYPH_RATIO = 0.45f

val CONTACT_ROW_AVATAR_SIZE: Dp = 44.dp

fun avatarMemoryCacheKey(bytes: ByteArray): String = one.meshcore.avatar.avatarMemoryCacheKey(bytes)

@Composable
fun NodeSegment.label(): String = stringResource(
    when (this) {
        NodeSegment.FAVORITES -> R.string.contacts_segment_favorites
        NodeSegment.CONTACTS -> R.string.contacts_segment_contacts
        NodeSegment.REPEATERS -> R.string.contacts_segment_repeaters
        NodeSegment.ROOMS -> R.string.contacts_segment_rooms
        NodeSegment.SENSORS -> R.string.contacts_segment_sensors
    },
)

@Composable
fun NodeSortOrder.label(): String = stringResource(
    when (this) {
        NodeSortOrder.LAST_HEARD -> R.string.contacts_sort_last_heard
        NodeSortOrder.NAME -> R.string.contacts_sort_name
        NodeSortOrder.DISTANCE -> R.string.contacts_sort_distance
        NodeSortOrder.HOPS -> R.string.contacts_sort_hops
    },
)

@Composable
fun ContactRouteKind.label(): String = when (this) {
    ContactRouteKind.Direct -> stringResource(R.string.contacts_route_direct)
    is ContactRouteKind.Hops -> hopCountLabel(count)
    ContactRouteKind.Flood -> stringResource(R.string.contacts_route_flood)
}

@Composable
private fun hopCountLabel(count: Int): String = hopCountPhrase(
    count,
    stringResource(R.string.contacts_path_discovery_hops_singular),
    stringResource(R.string.contacts_route_hops),
)

fun hopCountPhrase(count: Int, singular: String, countedTemplate: String): String = if (count == SINGULAR_HOP_COUNT) {
    singular
} else {
    formatTemplate(countedTemplate, listOf(count))
}

@Composable
fun ContactType.kindLabel(): String = stringResource(
    when (this) {
        ContactType.CHAT -> R.string.contacts_node_kind_chat
        ContactType.REPEATER -> R.string.contacts_node_kind_repeater
        ContactType.ROOM -> R.string.contacts_node_kind_room
        ContactType.SENSOR -> R.string.contacts_node_kind_sensor
    },
)

@Composable
fun ContactNodeType.kindLabel(): String = stringResource(
    when (this) {
        ContactNodeType.Chat -> R.string.contacts_node_kind_chat
        ContactNodeType.Repeater -> R.string.contacts_node_kind_repeater
        ContactNodeType.Room -> R.string.contacts_node_kind_room
        ContactNodeType.Sensor -> R.string.contacts_node_kind_sensor
        is ContactNodeType.Unknown -> R.string.settings_device_info_unknown
    },
)

@StringRes fun ContactListError.titleResource(): Int = when (this) {
    ContactListError.CannotRefresh -> R.string.contacts_list_cannot_refresh
    else -> R.string.contacts_common_error
}

@StringRes fun ContactListError.messageResource(): Int? = when (this) {
    ContactListError.ConnectToDelete -> R.string.contacts_view_model_connect_to_delete
    ContactListError.RemoveTimedOut -> R.string.contacts_view_model_remove_timed_out
    ContactListError.CannotRefresh -> R.string.contacts_list_connect_to_sync
    is ContactListError.ServiceMessage,
    is ContactListError.ServiceFailure,
    -> null
}

@Composable
fun ContactListError.title(): String = stringResource(titleResource())

@Composable
fun ContactListError.message(): String = when (this) {
    is ContactListError.ServiceMessage -> message
    is ContactListError.ServiceFailure -> rememberContactServiceErrorText()(cause)
    else -> stringResource(checkNotNull(messageResource()))
}

private const val SINGULAR_HOP_COUNT = 1

typealias ContactQrScanner = @Composable (
    onDecoded: (String) -> Unit,
    onPermissionDenied: () -> Unit,
    onCameraUnavailable: () -> Unit,
) -> Unit

@Composable
fun ContactServiceError.userFacingMessage(): String {
    val resource = messageResource() ?: R.string.contacts_common_error_occurred
    return formatTemplate(stringResource(resource), messageFormatArgs())
}

@StringRes
fun ContactServiceError.userFacingResource(): Int = messageResource() ?: R.string.contacts_common_error_occurred

@StringRes fun ContactServiceError.messageResource(): Int? = when (this) {
    is ContactServiceError.NotConnected -> R.string.localizable_error_contact_service_not_connected
    is ContactServiceError.SendFailed -> R.string.localizable_error_contact_service_send_failed
    is ContactServiceError.InvalidResponse -> R.string.localizable_error_contact_service_invalid_response
    is ContactServiceError.SyncInterrupted -> R.string.localizable_error_contact_service_sync_interrupted
    is ContactServiceError.ContactNotFound -> R.string.localizable_error_contact_service_contact_not_found
    is ContactServiceError.ContactTableFull -> R.string.localizable_error_contact_service_contact_table_full
    is ContactServiceError.ShareContactUnavailable ->
        R.string.localizable_error_contact_service_share_contact_unavailable
    is ContactServiceError.RemoveFromWatchlistBeforeUnfavorite ->
        R.string.localizable_error_contact_service_remove_from_watchlist_before_unfavorite
    is ContactServiceError.VirtualLocalCliNotAllowed ->
        R.string.localizable_error_contact_service_invalid_response
    is ContactServiceError.SessionError -> when (val cause = this.cause) {
        is MeshBridgeException -> MeshBridgeErrorMessage.resource(cause)
        is ContactDeviceException -> MeshBridgeErrorMessage.deviceResource(cause.firmwareCode)
        else -> null
    }
}

fun ContactServiceError.messageFormatArgs(): List<Any> = when (this) {
    is ContactServiceError.SessionError -> when (val cause = this.cause) {
        is MeshBridgeException -> MeshBridgeErrorMessage.formatArgs(cause)
        is ContactDeviceException -> {
            val unknown = MeshBridgeErrorMessage.deviceResource(cause.firmwareCode) ==
                R.string.localizable_error_device_unknown
            if (unknown) listOf(cause.firmwareCode) else emptyList()
        }
        else -> emptyList()
    }
    else -> emptyList()
}

private val CONTACT_ERROR_RESOURCES: Set<Int> = setOf(
    R.string.localizable_error_contact_service_not_connected,
    R.string.localizable_error_contact_service_send_failed,
    R.string.localizable_error_contact_service_invalid_response,
    R.string.localizable_error_contact_service_sync_interrupted,
    R.string.localizable_error_contact_service_contact_not_found,
    R.string.localizable_error_contact_service_contact_table_full,
    R.string.localizable_error_contact_service_share_contact_unavailable,
    R.string.localizable_error_contact_service_remove_from_watchlist_before_unfavorite,
)

@Composable
fun rememberContactServiceErrorText(): (Throwable) -> String {
    val unmapped = stringResource(R.string.contacts_common_error_occurred)
    return rememberFallbackErrorText(
        CONTACT_ERROR_RESOURCES + MeshBridgeErrorMessage.allResources,
        { it as? ContactServiceError },
        ContactServiceError::messageResource,
        ContactServiceError::messageFormatArgs,
        unmapped,
    )
}

fun resolveContactServiceErrorText(context: Context, error: Throwable): String = resolveMappedErrorText(
    context = context,
    error = error,
    select = { it as? ContactServiceError },
    resource = ContactServiceError::messageResource,
    args = ContactServiceError::messageFormatArgs,
) ?: context.getString(R.string.contacts_common_error_occurred)

fun discoveryAddedSpokenRes() = R.string.contacts_discovery_added_accessibility

@Composable
fun DiscoveryAddTrailing(isAdded: Boolean, isAdding: Boolean, onAdd: (() -> Unit)?) {
    when {
        isAdded -> {
            val addedSpoken = stringResource(discoveryAddedSpokenRes())
            Text(
                text = stringResource(R.string.contacts_discovery_added),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_CONTENT_ALPHA),
                modifier = Modifier.semantics { contentDescription = addedSpoken },
            )
        }
        isAdding -> CircularProgressIndicator(modifier = Modifier.size(DISCOVERY_ADDING_INDICATOR))
        onAdd != null -> FilledTonalButton(onClick = onAdd) {
            Text(stringResource(R.string.contacts_discovery_add))
        }
    }
}

private val DISCOVERY_ADDING_INDICATOR = 20.dp

fun discoveryHeadlineText(name: String, unknownLabel: String, publicKey: ByteArray): String =
    storedDiscoveryName(name) ?: unknownDiscoveredNodeName(unknownLabel, publicKey)

@DrawableRes
fun discoveryEmptyIcon(isSearch: Boolean): Int = if (isSearch) AppIcons.Search else AppIcons.CellTower

@Composable
fun ContactRowContent(
    contact: ContactDto,
    showTypeLabel: Boolean,
    hashSize: Int,
    isTogglingFavorite: Boolean,
    inboundHopCount: Int?,
    userLocation: UserLocation?,
    nowSeconds: Long,
    ageTimestamp: Long? = contact.recencyTimestamp,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
) {
    ListItem(
        modifier = modifier,
        colors = ListItemDefaults.colors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        ),
        leadingContent = { Avatar(contact) },
        supportingContent = { SecondaryLine(contact, showTypeLabel, inboundHopCount, userLocation) },
        trailingContent = {
            TrailingMeta(
                contact = contact,
                isTogglingFavorite = isTogglingFavorite,
                ageTimestamp = ageTimestamp,
                nowSeconds = nowSeconds,
            )
        },
    ) { Headline(contact, hashSize) }
}

@Composable
private fun Avatar(contact: ContactDto) {
    when (contact.contactType) {
        ContactType.CHAT -> ContactAvatar(contact, CONTACT_ROW_AVATAR_SIZE)
        ContactType.REPEATER -> NodeAvatar(AvatarCategory.REPEATER, CONTACT_ROW_AVATAR_SIZE)
        ContactType.ROOM -> NodeAvatar(AvatarCategory.ROOM, CONTACT_ROW_AVATAR_SIZE)
        ContactType.SENSOR -> SensorAvatar(CONTACT_ROW_AVATAR_SIZE)
    }
}

@Composable
private fun Headline(contact: ContactDto, hashSize: Int) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .weight(1f)
                .semantics {
                    contentDescription = contact.displayName
                },
        ) {
            Text(
                text = contact.idPrefixHex(hashSize),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { hideFromAccessibility() },
            )
            Text(
                text = contact.displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).semantics { hideFromAccessibility() },
            )
        }
        if (contact.isBlocked) {
            val blockedLabel = stringResource(R.string.contacts_row_blocked)
            Icon(
                painter = painterResource(AppIcons.FrontHand),
                contentDescription = blockedLabel,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(ROW_STATUS_ICON_SIZE),
            )
        }
    }
}

@Composable
private fun TrailingMeta(contact: ContactDto, isTogglingFavorite: Boolean, ageTimestamp: Long?, nowSeconds: Long) {
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (isTogglingFavorite) {
                CircularProgressIndicator(modifier = Modifier.size(FAVORITE_SPINNER_SIZE), strokeWidth = 2.dp)
            } else if (contact.isFavorite) {
                val favoriteLabel = stringResource(R.string.contacts_row_favorite)
                Icon(
                    painter = painterResource(AppIcons.Star),
                    contentDescription = favoriteLabel,
                    tint = FAVORITE_STAR_ROLE.tint(),
                    modifier = Modifier.size(ROW_STATUS_ICON_SIZE),
                )
            }
            if (ageTimestamp != null) {
                Text(
                    text = relativeAgeLabel(ageTimestamp, nowSeconds),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SecondaryLine(
    contact: ContactDto,
    showTypeLabel: Boolean,
    inboundHopCount: Int?,
    userLocation: UserLocation?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showTypeLabel) {
            Text(
                text = contact.contactType.kindLabel(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = contact.routeKind(inboundHopCount).label(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (contact.hasLocation) {
            val locationLabel = stringResource(R.string.contacts_row_location)
            Icon(
                painter = painterResource(AppIcons.LocationOn),
                contentDescription = locationLabel,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(ROW_STATUS_ICON_SIZE),
            )
            contact.distanceLabel(
                userLocation,
                LPPDisplay.currentMeasurementSystem(),
                LPPDisplay.currentLengthSymbols(),
            )?.let { distance ->
                Text(
                    text = stringResource(R.string.contacts_row_away, distance),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private val FAVORITE_SPINNER_SIZE = 16.dp
private val ROW_STATUS_ICON_SIZE = 16.dp

@Composable
fun PingResultRow(result: ContactPingResult, modifier: Modifier = Modifier) {
    when (result) {
        is ContactPingResult.Success -> PingSuccessLine(
            latencyMs = result.latencyMs,
            snrThere = result.snrThere,
            snrBack = result.snrBack,
            spoken = stringResource(
                R.string.contacts_detail_ping_success_label,
                result.latencyMs,
                result.snrThere.toInt(),
                result.snrBack.toInt(),
            ),
            modifier = modifier,
        )
        is ContactPingResult.Failure -> PingResultLine(
            text = result.message,
            spoken = stringResource(R.string.contacts_detail_ping_failure_label, result.message),
            icon = AppIcons.Error,
            iconTint = MaterialTheme.colorScheme.error,
            textColor = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier,
        )
        ContactPingResult.SendFailed -> {
            val message = stringResource(R.string.contacts_trace_error_send_failed)
            PingResultLine(
                text = message,
                spoken = stringResource(R.string.contacts_detail_ping_failure_label, message),
                icon = AppIcons.Error,
                iconTint = MaterialTheme.colorScheme.error,
                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier,
            )
        }
        ContactPingResult.NoResponse -> {
            val message = stringResource(R.string.contacts_detail_ping_no_response)
            PingResultLine(
                text = message,
                spoken = stringResource(R.string.contacts_detail_ping_failure_label, message),
                icon = AppIcons.Error,
                iconTint = MaterialTheme.colorScheme.error,
                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun PingSuccessLine(
    latencyMs: Int,
    snrThere: Double,
    snrBack: Double,
    spoken: String,
    modifier: Modifier = Modifier,
) {
    val parts = pingSuccessVisibleParts(latencyMs, snrThere, snrBack)
    val lineColor = MaterialTheme.colorScheme.onSurface
    val lineStyle = MaterialTheme.typography.bodyMedium
    Row(
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = spoken },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PING_RESULT_ICON_GAP),
    ) {
        Icon(
            painter = painterResource(AppIcons.CheckCircle),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(PING_RESULT_ICON_SIZE),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PING_SNR_CLUSTER_GAP),
        ) {
            Text(text = durationMsLabel(parts.latencyMs), style = lineStyle, color = lineColor)
            Text(
                text = stringResource(R.string.remotenodes_remote_nodes_history_snr),
                style = lineStyle,
                color = lineColor,
            )
            Icon(
                painter = painterResource(AppIcons.KeyboardArrowUp),
                contentDescription = null,
                tint = lineColor,
                modifier = Modifier.size(PING_SNR_ARROW_SIZE),
            )
            Text(
                text = pingSnrReadingVisibleText(
                    parts.snrThere,
                    stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit),
                ),
                style = lineStyle,
                color = lineColor,
            )
            Icon(
                painter = painterResource(AppIcons.KeyboardArrowDown),
                contentDescription = null,
                tint = lineColor,
                modifier = Modifier.size(PING_SNR_ARROW_SIZE),
            )
            Text(
                text = pingSnrReadingVisibleText(
                    parts.snrBack,
                    stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit),
                ),
                style = lineStyle,
                color = lineColor,
            )
        }
    }
}

@Composable
private fun PingResultLine(
    text: String,
    spoken: String,
    @DrawableRes icon: Int,
    iconTint: Color,
    textColor: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = spoken },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PING_RESULT_ICON_GAP),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(PING_RESULT_ICON_SIZE),
        )
        Text(text = text, style = MaterialTheme.typography.bodyMedium, color = textColor)
    }
}

data class PingSuccessVisibleParts(val latencyMs: Int, val snrThere: String, val snrBack: String)

fun pingSuccessVisibleParts(latencyMs: Int, snrThere: Double, snrBack: Double): PingSuccessVisibleParts =
    PingSuccessVisibleParts(
        latencyMs = latencyMs,
        snrThere = formatTwoDecimal(snrThere),
        snrBack = formatTwoDecimal(snrBack),
    )

fun pingSnrReadingVisibleText(snrFormatted: String, unit: String): String = "$snrFormatted $unit"

private fun formatTwoDecimal(value: Double): String = formatFixed(value, 2, FixedRoundingMode.HALF_EVEN)

private val PING_RESULT_ICON_SIZE = 18.dp
private val PING_SNR_ARROW_SIZE = 16.dp
private val PING_RESULT_ICON_GAP = 8.dp
private val PING_SNR_CLUSTER_GAP = 2.dp

interface AvatarImagePicker {
    val isSupported: Boolean

    fun launch(contactId: String, onPicked: (ByteArray) -> Unit)

    val isFilePickerSupported: Boolean get() = false

    fun launchFromFiles(contactId: String, onPicked: (ByteArray) -> Unit) = Unit

    @Composable
    fun DeliverPendingPick(contactId: String, onPicked: (ByteArray) -> Unit)
}

object UnsupportedAvatarImagePicker : AvatarImagePicker {
    override val isSupported: Boolean = false

    override fun launch(contactId: String, onPicked: (ByteArray) -> Unit) = Unit

    @Composable
    override fun DeliverPendingPick(contactId: String, onPicked: (ByteArray) -> Unit) = Unit
}

val LocalAvatarImagePicker = staticCompositionLocalOf<AvatarImagePicker> { UnsupportedAvatarImagePicker }

@Composable
fun BlockedEmptyPane(title: String, description: String, modifier: Modifier = Modifier) {
    IconLeadEmptyColumn(
        title = title,
        description = description,
        icon = AppIcons.DoNotTouch,
        modifier = modifier,
    )
}

@DrawableRes
fun blockToggleIcon(isBlocked: Boolean): Int = if (isBlocked) AppIcons.DoNotTouch else AppIcons.FrontHand

@Composable
fun AddContactError.message(): String = when (this) {
    AddContactError.NotConnected -> stringResource(R.string.contacts_add_error_not_connected)
    AddContactError.InvalidFormat -> stringResource(R.string.contacts_add_error_invalid_format)
    AddContactError.InvalidSize -> stringResource(
        R.string.contacts_add_error_invalid_size,
        ChatConstants.PUBLIC_KEY_SIZE_BYTES,
        PUBLIC_KEY_HEX_LENGTH,
    )
    is AddContactError.NodeListFull -> nodeListFullMessage(maxContacts)
    is AddContactError.ServiceMessage -> "${stringResource(R.string.contacts_common_error)}: $message"
}

@Composable
fun ScanContactError.message(): String = when (this) {
    ScanContactError.InvalidFormat -> stringResource(R.string.contacts_scan_error_invalid_format)
    ScanContactError.NotConnected -> stringResource(R.string.contacts_add_error_not_connected)
    is ScanContactError.NodeListFull -> nodeListFullMessage(maxContacts)
    is ScanContactError.ImportFailed -> stringResource(R.string.contacts_scan_error_import_failed, message)
}

@Composable
private fun nodeListFullMessage(maxContacts: Int?): String = if (maxContacts != null) {
    stringResource(R.string.contacts_add_error_node_list_full, maxContacts)
} else {
    stringResource(R.string.contacts_add_error_node_list_full_simple)
}

@Composable
fun NodeSortMenuItems(sortOrder: NodeSortOrder, onSortSelect: (NodeSortOrder) -> Unit, onDismiss: () -> Unit) {
    McMenuSectionHeader(text = stringResource(R.string.contacts_list_sort))
    NodeSortOrder.entries.forEach { order ->
        McMenuItem(
            text = order.label(),
            leadingIcon = AppIcons.Sort,
            selected = order == sortOrder,
            onClick = {
                onDismiss()
                onSortSelect(order)
            },
        )
    }
}

val QrCodeEncoder: QrEncoder = { payload, correctionLevel ->
    try {
        val qr = Encoder.encode(
            payload,
            correctionLevel.toLibraryLevel(),
            mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"),
        )
        val matrix = qr.matrix
        val size = matrix.width
        val modules = BooleanArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                modules[y * size + x] = matrix.get(x, y).toInt() != 0
            }
        }
        QrMatrix(size, modules)
    } catch (_: WriterException) {
        null
    }
}

private fun QrCorrectionLevel.toLibraryLevel(): ErrorCorrectionLevel = when (this) {
    QrCorrectionLevel.L -> ErrorCorrectionLevel.L
    QrCorrectionLevel.M -> ErrorCorrectionLevel.M
    QrCorrectionLevel.Q -> ErrorCorrectionLevel.Q
    QrCorrectionLevel.H -> ErrorCorrectionLevel.H
}
