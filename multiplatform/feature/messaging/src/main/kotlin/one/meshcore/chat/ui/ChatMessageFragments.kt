package one.meshcore.chat.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.size.Scale
import me.saket.telephoto.zoomable.DoubleClickToZoomListener
import me.saket.telephoto.zoomable.ZoomSpec
import me.saket.telephoto.zoomable.ZoomableState
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.rememberZoomableState
import me.saket.telephoto.zoomable.zoomable
import one.meshcore.chat.ImageReference
import one.meshcore.chat.InlineImage
import one.meshcore.chat.LinkPreviewFragmentState
import one.meshcore.chat.MapPreviewFragmentState
import one.meshcore.chat.text.LinkTarget
import one.meshcore.core.resources.R
import one.meshcore.map.MapSnapshotLayout
import one.meshcore.map.MapSnapshotRequest
import one.meshcore.map.formatFixedFraction
import one.meshcore.ui.IMAGE_OVERLAY_CONTENT_COLOR
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.LocalShareImageBytes
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.CloseIconButton
import one.meshcore.ui.rememberReduceMotion
import one.meshcore.urlsafety.UrlComponents
import kotlin.math.abs
import kotlin.math.roundToInt

private const val IMAGE_CORNER_DP = 12
private const val MIN_HERO_HEIGHT_DP = 100
private const val MAX_HERO_HEIGHT_DP = 250
private const val DEFAULT_ASPECT = 16.0 / 9.0
private const val GIF_PLAY_ICON_DP = 44
private const val RETRY_ICON_SPACING_DP = 8
internal const val GIF_PAUSED_SCRIM_ALPHA = 0.3f
private const val INLINE_IMAGE_MAX_PIXEL_SIZE = 900
private const val FULLSCREEN_IMAGE_MAX_PIXEL_SIZE = 2048

internal fun gifPausedScrim(scrim: Color) = scrim.copy(alpha = GIF_PAUSED_SCRIM_ALPHA)

private fun Modifier.heroFrame(aspect: Float): Modifier = fillMaxWidth().layout { measurable, constraints ->
    val width = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
    val minHeight = MIN_HERO_HEIGHT_DP.dp.roundToPx()
    val maxHeight = MAX_HERO_HEIGHT_DP.dp.roundToPx()
    val rawHeight = (width.toFloat() / aspect).roundToInt()
    val height = rawHeight.coerceIn(minHeight, maxHeight)
    val placeable = measurable.measure(Constraints.fixed(width, height))
    layout(width, height) { placeable.place(0, 0) }
}

@Composable
fun InlineImageFragment(
    image: InlineImage,
    onManualFetch: () -> Unit,
    modifier: Modifier = Modifier,
    onRetryFetch: () -> Unit = {},
    onLoadFailed: () -> Unit = {},
    imageBytesResolver: PreviewImageBytesResolver = { null },
) {
    val aspect = (image.cachedAspect ?: DEFAULT_ASPECT).toFloat().coerceIn(0.25f, 4f)
    var fullscreenMedia by remember { mutableStateOf<Pair<String, ByteArray>?>(null) }
    when (val state = image.state) {
        is InlineImage.LoadState.Disabled ->
            TapToLoadPreview(url = state.url, onTap = onManualFetch, modifier = modifier)

        is InlineImage.LoadState.Failed ->
            FailedImageRetry(aspect = aspect, onRetry = onRetryFetch, modifier = modifier)

        InlineImage.LoadState.Pending -> ReservedImageBox(aspect = aspect, modifier = modifier)

        is InlineImage.LoadState.Loading -> ReservedImageBox(aspect = aspect, modifier = modifier)

        is InlineImage.LoadState.Loaded -> {
            val bytes = imageBytesResolver(state.image)
            if (bytes == null) {
                ReservedImageBox(aspect = aspect, modifier = modifier)
            } else if (state.isGIF) {
                LoadedGif(
                    imageRef = state.image,
                    bytes = bytes,
                    autoPlayGIFs = image.autoPlayGIFs,
                    aspect = aspect,
                    onLoadFailed = onLoadFailed,
                    modifier = modifier,
                )
            } else {
                val platformContext = LocalPlatformContext.current
                val cacheKey = previewImageMemoryCacheKey(state.image)
                val request = remember(cacheKey, bytes) {
                    ImageRequest.Builder(platformContext)
                        .data(bytes)
                        .size(INLINE_IMAGE_MAX_PIXEL_SIZE)
                        .scale(Scale.FIT)
                        .memoryCacheKey(cacheKey)
                        .build()
                }
                val label = stringResource(R.string.chats_inline_image_image_accessibility)
                val tapHint = stringResource(R.string.chats_inline_image_tap_hint)
                var loadFailed by remember(state.image) { mutableStateOf(false) }
                LaunchedEffect(state.image, loadFailed) {
                    if (loadFailed) onLoadFailed()
                }
                AsyncImage(
                    model = request,
                    contentDescription = label,
                    contentScale = ContentScale.Crop,
                    onError = { loadFailed = true },
                    modifier = modifier
                        .heroFrame(aspect)
                        .clickable(onClick = { fullscreenMedia = cacheKey to bytes })
                        .semantics {
                            contentDescription = label
                            onClick(label = tapHint, action = null)
                        },
                )
            }
        }
    }
    fullscreenMedia?.let { (cacheKey, bytes) ->
        FullScreenBytesViewer(
            bytes = bytes,
            memoryCacheKey = cacheKey,
            onDismiss = { fullscreenMedia = null },
        )
    }
}

@Composable
private fun ReservedImageBox(aspect: Float, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .heroFrame(aspect)
            .clip(RoundedCornerShape(IMAGE_CORNER_DP.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    )
}

@Composable
private fun FailedImageRetry(aspect: Float, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val failedLabel = stringResource(R.string.chats_inline_image_failed_label)
    val retryHint = stringResource(R.string.chats_inline_image_retry_hint)
    Box(
        modifier = modifier
            .heroFrame(aspect)
            .clip(RoundedCornerShape(IMAGE_CORNER_DP.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onRetry)
            .semantics {
                contentDescription = failedLabel
                onClick(label = retryHint, action = null)
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(RETRY_ICON_SPACING_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(AppIcons.Refresh),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.chats_inline_image_tap_to_retry),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

internal fun shouldAutoPlayGif(autoPlayGIFs: Boolean, reduceMotion: Boolean): Boolean = autoPlayGIFs && !reduceMotion

@Composable
private fun LoadedGif(
    imageRef: ImageReference,
    bytes: ByteArray,
    autoPlayGIFs: Boolean,
    aspect: Float,
    onLoadFailed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    val label = stringResource(R.string.chats_inline_image_animated_accessibility)
    val tapHint = stringResource(inlineGifTapHintRes())
    var userToggled by remember { mutableStateOf<Boolean?>(null) }
    val playing = userToggled ?: shouldAutoPlayGif(autoPlayGIFs, reduceMotion)
    LaunchedEffect(reduceMotion) { if (reduceMotion) userToggled = false }
    var loadFailed by remember(imageRef) { mutableStateOf(false) }
    LaunchedEffect(imageRef, loadFailed) { if (loadFailed) onLoadFailed() }
    val platformContext = LocalPlatformContext.current
    val cacheKey = "${previewImageMemoryCacheKey(imageRef)}:${if (playing) "play" else "paused"}"
    val request = remember(cacheKey, bytes, playing) {
        ImageRequest.Builder(platformContext)
            .data(bytes)
            .size(INLINE_IMAGE_MAX_PIXEL_SIZE)
            .scale(Scale.FIT)
            .memoryCacheKey(cacheKey)
            .applyGifAutoplay(playing)
            .build()
    }
    Box(
        modifier = modifier
            .heroFrame(aspect)
            .clickable { userToggled = !playing }
            .semantics {
                contentDescription = label
                onClick(label = tapHint, action = null)
            },
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = request,
            contentDescription = label,
            contentScale = ContentScale.Crop,
            onError = { loadFailed = true },
            modifier = Modifier.fillMaxSize(),
        )
        if (!playing) {
            Box(
                modifier = Modifier.fillMaxSize().background(gifPausedScrim(MaterialTheme.colorScheme.scrim)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(AppIcons.PlayArrow),
                    contentDescription = null,
                    tint = IMAGE_OVERLAY_CONTENT_COLOR,
                    modifier = Modifier.size(GIF_PLAY_ICON_DP.dp),
                )
            }
        }
    }
}

internal fun inlineGifTapHintRes() = R.string.chats_inline_image_tap_hint

typealias PreviewImageBytesResolver = (ImageReference) -> ByteArray?

internal fun previewImageMemoryCacheKey(reference: ImageReference): String =
    "preview:${reference.role.name}:${reference.cacheKey.value}"

@Composable
fun LinkPreviewFragment(
    state: LinkPreviewFragmentState,
    imageBytesResolver: PreviewImageBytesResolver,
    onManualPreviewFetch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiBridge = LocalActivityUiHost.current
    when (val mode = state.mode) {
        is LinkPreviewFragmentState.Mode.Loaded -> {
            val url = state.primaryURL ?: return
            val heroBytes = mode.image?.let(imageBytesResolver)
            if (mode.image != null && heroBytes == null) {
                LinkPreviewLoadingCard(state, modifier)
            } else {
                LinkPreviewCard(
                    url = url,
                    title = mode.preview.title,
                    imageRef = mode.image,
                    imageBytes = heroBytes,
                    iconRef = mode.icon,
                    iconBytes = mode.icon?.let(imageBytesResolver),
                    imageWidth = mode.preview.imageWidth,
                    imageHeight = mode.preview.imageHeight,
                    onTap = { uiBridge.openExternalUrl(url) },
                    modifier = modifier,
                )
            }
        }

        is LinkPreviewFragmentState.Mode.Loading -> LinkPreviewLoadingCard(state, modifier)

        is LinkPreviewFragmentState.Mode.Disabled ->
            TapToLoadPreview(mode.url, onTap = onManualPreviewFetch, modifier = modifier)

        is LinkPreviewFragmentState.Mode.Legacy -> {
            val url = state.primaryURL ?: return
            LinkPreviewCard(
                url = url,
                title = mode.title,
                imageRef = mode.image,
                imageBytes = mode.image?.let(imageBytesResolver),
                iconRef = mode.icon,
                iconBytes = mode.icon?.let(imageBytesResolver),
                imageWidth = null,
                imageHeight = null,
                onTap = { uiBridge.openExternalUrl(url) },
                modifier = modifier,
            )
        }

        LinkPreviewFragmentState.Mode.Idle, LinkPreviewFragmentState.Mode.NoPreview -> Unit
    }
}

@Composable
private fun LinkPreviewCard(
    url: String,
    title: String?,
    imageRef: ImageReference?,
    imageBytes: ByteArray?,
    iconRef: ImageReference?,
    iconBytes: ByteArray?,
    imageWidth: Int?,
    imageHeight: Int?,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val domain = UrlComponents.parse(url)?.host ?: url
    val label = stringResource(R.string.chats_link_preview_accessibility_label, title ?: domain, domain)
    val hint = stringResource(R.string.chats_link_preview_accessibility_hint)
    val platformContext = LocalPlatformContext.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CARD_CORNER_DP.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClickLabel = null, role = Role.Button) { onTap() }
            .semantics(mergeDescendants = true) { contentDescription = "$label. $hint" },
    ) {
        if (imageRef != null && imageBytes != null) {
            val cacheKey = previewImageMemoryCacheKey(imageRef)
            val heroRequest = remember(cacheKey, imageBytes) {
                ImageRequest.Builder(platformContext)
                    .data(imageBytes)
                    .memoryCacheKey(cacheKey)
                    .build()
            }
            PreviewHero(aspect = heroAspect(imageWidth, imageHeight)) {
                AsyncImage(
                    model = heroRequest,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(HERO_FILL_DP.dp),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(CARD_PADDING_DP.dp),
            horizontalArrangement = Arrangement.spacedBy(HEADER_SPACING_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FaviconSlot(iconRef, iconBytes)
            Column(verticalArrangement = Arrangement.spacedBy(TITLE_HOST_SPACING_DP.dp)) {
                if (!title.isNullOrEmpty()) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = TITLE_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { hideFromAccessibility() },
                    )
                }
                Text(
                    text = domain,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = DOMAIN_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { hideFromAccessibility() },
                )
            }
        }
    }
}

@Composable
private fun LinkPreviewLoadingCard(state: LinkPreviewFragmentState, modifier: Modifier = Modifier) {
    val mode = state.mode
    val loadingUrl = (mode as? LinkPreviewFragmentState.Mode.Loading)?.url
    val loaded = mode as? LinkPreviewFragmentState.Mode.Loaded
    val host = loaded?.preview?.url?.let { UrlComponents.parse(it)?.host ?: it }
        ?: loadingUrl?.let { UrlComponents.parse(it)?.host }
        ?: ""
    val label = stringResource(R.string.chats_preview_loading_accessibility, host)
    val hint = stringResource(R.string.chats_preview_loading_hint)
    val aspect = heroAspect(loaded?.preview?.imageWidth, loaded?.preview?.imageHeight)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CARD_CORNER_DP.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .semantics(mergeDescendants = true) { contentDescription = "$label. $hint" },
    ) {
        PreviewHero(aspect = aspect) { PreviewShimmer(Modifier.fillMaxWidth().height(HERO_FILL_DP.dp)) }
        val title = loaded?.preview?.title
        if (title != null && title.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(CARD_PADDING_DP.dp),
                verticalArrangement = Arrangement.spacedBy(TITLE_HOST_SPACING_DP.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = TITLE_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { hideFromAccessibility() },
                )
                if (host.isNotEmpty()) {
                    Text(
                        text = host,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = DOMAIN_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { hideFromAccessibility() },
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().padding(CARD_PADDING_DP.dp),
                verticalArrangement = Arrangement.spacedBy(TEXT_ROW_SPACING_DP.dp),
            ) {
                PreviewShimmer(Modifier.fillMaxWidth(TITLE_ROW_WIDTH_FRACTION).height(TITLE_ROW_HEIGHT_DP.dp))
                PreviewShimmer(Modifier.fillMaxWidth(DOMAIN_ROW_WIDTH_FRACTION).height(DOMAIN_ROW_HEIGHT_DP.dp))
            }
        }
    }
}

@Composable
internal fun TapToLoadPreview(url: String, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val host = UrlComponents.parse(url)?.host ?: url
    val label = stringResource(R.string.chats_preview_tap_accessibility, host)
    val hint = stringResource(R.string.chats_preview_tap_hint)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(CARD_CORNER_DP.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClickLabel = null, role = Role.Button) { onTap() }
            .padding(horizontal = TAP_PADDING_H_DP.dp, vertical = TAP_PADDING_V_DP.dp)
            .semantics(mergeDescendants = true) { contentDescription = "$label. $hint" },
        horizontalArrangement = Arrangement.spacedBy(HEADER_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FaviconSlot(iconRef = null, iconBytes = null)
        Text(
            text = stringResource(R.string.chats_preview_tap_to_load),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { hideFromAccessibility() },
        )
    }
}

@Composable
private fun FaviconSlot(iconRef: ImageReference?, iconBytes: ByteArray?) {
    if (iconRef != null && iconBytes != null) {
        val platformContext = LocalPlatformContext.current
        val cacheKey = previewImageMemoryCacheKey(iconRef)
        val request = remember(cacheKey, iconBytes) {
            ImageRequest.Builder(platformContext)
                .data(iconBytes)
                .memoryCacheKey(cacheKey)
                .build()
        }
        AsyncImage(
            model = request,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(ICON_SIZE_DP.dp).clip(RoundedCornerShape(ICON_CORNER_DP.dp)),
        )
    } else {
        Box(
            Modifier.size(ICON_SIZE_DP.dp)
                .clip(RoundedCornerShape(ICON_CORNER_DP.dp))
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = FAVICON_PLACEHOLDER_ALPHA)),
        )
    }
}

@Composable
private fun PreviewHero(aspect: Float, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .heroFrame(aspect)
            .clip(RoundedCornerShape(topStart = CARD_CORNER_DP.dp, topEnd = CARD_CORNER_DP.dp)),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun PreviewShimmer(modifier: Modifier = Modifier) {
    val base = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = SHIMMER_BASE_ALPHA)
    if (rememberReduceMotion()) {
        Box(modifier.clip(RoundedCornerShape(SHIMMER_CORNER_DP.dp)).background(base))
        return
    }
    val transition = rememberInfiniteTransition(label = "previewShimmer")
    val progress = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(SHIMMER_PERIOD_MS), RepeatMode.Restart),
        label = "previewShimmerProgress",
    )
    val highlight = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = SHIMMER_HIGHLIGHT_ALPHA)
    val shimmerColors = remember(base, highlight) { listOf(base, highlight, base) }
    Box(
        modifier
            .clip(RoundedCornerShape(SHIMMER_CORNER_DP.dp))
            .drawWithCache {
                val bandWidth = (size.width * SHIMMER_BAND * 2).coerceAtLeast(1f)
                val brush = Brush.horizontalGradient(
                    colors = shimmerColors,
                    startX = 0f,
                    endX = bandWidth,
                )
                onDrawBehind {
                    val left = (progress.value * SHIMMER_SWEEP_SPAN - SHIMMER_SWEEP_SPAN) * size.width
                    drawRect(color = base)
                    translate(left = left) {
                        drawRect(brush = brush)
                    }
                }
            },
    )
}

private fun heroAspect(imageWidth: Int?, imageHeight: Int?): Float {
    val width = imageWidth?.takeIf { it > 0 }
    val height = imageHeight?.takeIf { it > 0 }
    return if (width != null && height != null) width.toFloat() / height.toFloat() else FALLBACK_ASPECT
}

private const val FALLBACK_ASPECT = 16f / 9f
private const val HERO_FILL_DP = MAX_HERO_HEIGHT_DP
private const val CARD_CORNER_DP = 12
private const val CARD_PADDING_DP = 10
private const val TITLE_MAX_LINES = 2
private const val DOMAIN_MAX_LINES = 1
private const val HEADER_SPACING_DP = 8
private const val TITLE_HOST_SPACING_DP = 2
private const val TEXT_ROW_SPACING_DP = 6
private const val ICON_SIZE_DP = 16
private const val ICON_CORNER_DP = 4
private const val FAVICON_PLACEHOLDER_ALPHA = 0.25f
private const val TAP_PADDING_H_DP = 12
private const val TAP_PADDING_V_DP = 8
private const val TITLE_ROW_HEIGHT_DP = 14
private const val DOMAIN_ROW_HEIGHT_DP = 10
private const val TITLE_ROW_WIDTH_FRACTION = 0.72f
private const val DOMAIN_ROW_WIDTH_FRACTION = 0.4f
private const val SHIMMER_PERIOD_MS = 1200
private const val SHIMMER_CORNER_DP = 4
private const val SHIMMER_BASE_ALPHA = 0.12f
private const val SHIMMER_HIGHLIGHT_ALPHA = 0.28f
private const val SHIMMER_SWEEP_SPAN = 2f
private const val SHIMMER_BAND = 0.2f

private const val PREVIEW_ASPECT = 16f / 9f
private const val PREVIEW_COORDINATE_DIGITS = 5
private const val RETRY_PAD_DP = 8
internal const val MAP_PREVIEW_RETRY_BUTTON_DP = 40
private const val RETRY_GLYPH_DP = 20

internal val MAP_PREVIEW_RETRY_ICON get() = AppIcons.Refresh

typealias MapSnapshotBytesResolver = (MapSnapshotRequest) -> ByteArray?

@Composable
fun MapPreviewFragment(
    state: MapPreviewFragmentState,
    onOpenMap: (LinkTarget.Coordinate) -> Unit,
    modifier: Modifier = Modifier,
    snapshotBytesResolver: MapSnapshotBytesResolver = { null },
    onRequestSnapshot: (MapSnapshotRequest) -> Unit = {},
    onRetry: (MapSnapshotRequest) -> Unit = {},
) {
    val a11yLabel = stringResource(R.string.map_preview_accessibility_label)
    val a11yHint = stringResource(R.string.map_preview_accessibility_hint)
    val retryA11y = stringResource(R.string.map_preview_retry_button_accessibility_label)
    val openLabel = stringResource(R.string.chats_message_action_open_map_link)
    val coordinateLabel = formatPreviewCoordinate(state.latitude, state.longitude)
    val request = MapSnapshotRequest.rounded(
        latitude = state.latitude,
        longitude = state.longitude,
        isDark = state.isDark,
        isOffline = state.isOffline,
    )
    val snapshotBytes = snapshotBytesResolver(request)
    val snapshotCacheKey = remember(request) {
        "map_snapshot:${request.latitude}:${request.longitude}:${request.isDark}:${request.isOffline}"
    }
    var decodeFailed by remember(snapshotCacheKey, snapshotBytes) { mutableStateOf(false) }
    val hasRenderableBytes = snapshotBytes != null && !decodeFailed
    val showingFallback = state.isReady && !hasRenderableBytes

    LaunchedEffect(request, state.isReady, snapshotBytes) {
        if (snapshotBytes == null) {
            onRequestSnapshot(request)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(PREVIEW_ASPECT)
            .clip(RoundedCornerShape(MapSnapshotLayout.CORNER_RADIUS_DP.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable {
                onOpenMap(LinkTarget.Coordinate(state.latitude, state.longitude))
            }
            .semantics {
                contentDescription = "$a11yLabel. $coordinateLabel. $a11yHint"
            },
    ) {
        when {
            snapshotBytes != null && !decodeFailed -> {
                val platformContext = LocalPlatformContext.current
                val imageRequest = remember(snapshotCacheKey, snapshotBytes) {
                    ImageRequest.Builder(platformContext)
                        .data(snapshotBytes)
                        .memoryCacheKey(snapshotCacheKey)
                        .build()
                }
                AsyncImage(
                    model = imageRequest,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    onError = { decodeFailed = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            state.isReady || decodeFailed -> {
                FallbackContent(
                    coordinateLabel = coordinateLabel,
                    openLabel = openLabel,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                )
            }
        }
        if (showingFallback || decodeFailed) {
            FilledTonalIconButton(
                onClick = { onRetry(request) },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(RETRY_PAD_DP.dp)
                    .size(MAP_PREVIEW_RETRY_BUTTON_DP.dp)
                    .semantics { contentDescription = retryA11y },
            ) {
                Icon(
                    painter = painterResource(MAP_PREVIEW_RETRY_ICON),
                    contentDescription = null,
                    modifier = Modifier.size(RETRY_GLYPH_DP.dp),
                )
            }
        }
    }
}

@Composable
private fun FallbackContent(coordinateLabel: String, openLabel: String, modifier: Modifier = Modifier) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.padding(12.dp),
    ) {
        Text(
            text = coordinateLabel,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = openLabel,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

private fun formatPreviewCoordinate(latitude: Double, longitude: Double): String =
    "${formatFixedFraction(latitude, PREVIEW_COORDINATE_DIGITS)}, " +
        formatFixedFraction(longitude, PREVIEW_COORDINATE_DIGITS)

internal const val FULLSCREEN_MIN_SCALE = 1f

internal const val FULLSCREEN_MAX_SCALE = 5f

internal const val FULLSCREEN_DOUBLE_TAP_SCALE = 3f

internal val DISMISS_DRAG = 150.dp

internal val DISMISS_VELOCITY = 1000.dp

internal val DRAG_FADE_RANGE = 300.dp

internal fun fullscreenImageScrim(scrim: Color, fade: Float) = scrim.copy(alpha = fade)

internal fun shouldDismissFullScreenImage(
    dragY: Float,
    velocityY: Float,
    scale: Float,
    thresholdPx: Float,
    velocityThresholdPxPerSec: Float,
): Boolean = scale <= FULLSCREEN_MIN_SCALE &&
    (abs(dragY) >= thresholdPx || abs(velocityY) >= velocityThresholdPxPerSec)

@Composable
fun FullScreenBitmapViewer(bitmap: ImageBitmap, onDismiss: () -> Unit) {
    val shareBytes = LocalShareImageBytes.current
    FullScreenImageDialog(
        onDismiss = onDismiss,
        onShare = { encodeImageBitmapPng(bitmap)?.let(shareBytes) },
    ) { onDragFadeChange ->
        FullScreenZoomableBitmapContent(
            bitmap = bitmap,
            onDismiss = onDismiss,
            onDragFadeChange = onDragFadeChange,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
    }
}

@Composable
fun FullScreenBytesViewer(bytes: ByteArray, memoryCacheKey: String, onDismiss: () -> Unit) {
    val shareBytes = LocalShareImageBytes.current
    val platformContext = LocalPlatformContext.current
    val request = remember(memoryCacheKey, bytes) {
        ImageRequest.Builder(platformContext)
            .data(bytes)
            .size(FULLSCREEN_IMAGE_MAX_PIXEL_SIZE)
            .scale(Scale.FIT)
            .memoryCacheKey(memoryCacheKey)
            .build()
    }
    FullScreenImageDialog(
        onDismiss = onDismiss,
        onShare = { shareBytes(bytes) },
    ) { onDragFadeChange ->
        FullScreenZoomableRequestContent(
            request = request,
            onDismiss = onDismiss,
            onDragFadeChange = onDragFadeChange,
            modifier = Modifier.fillMaxSize().padding(16.dp),
        )
    }
}

@Composable
private fun FullScreenImageDialog(
    onDismiss: () -> Unit,
    onShare: () -> Unit,
    content: @Composable (onDragFadeChange: (Float) -> Unit) -> Unit,
) {
    var fade by remember { mutableFloatStateOf(1f) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = fullScreenImageDialogProperties(),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(fullscreenImageScrim(MaterialTheme.colorScheme.scrim, fade)),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                content { fade = it }
            }
            CloseIconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .padding(8.dp),
                contentDescription = stringResource(R.string.chats_image_viewer_close),
                tint = IMAGE_OVERLAY_CONTENT_COLOR,
            )
            AppIconButton(
                icon = AppIcons.Share,
                contentDescription = stringResource(R.string.chats_image_viewer_share),
                onClick = onShare,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .padding(8.dp),
                tint = IMAGE_OVERLAY_CONTENT_COLOR,
            )
        }
    }
}

private const val ZOOM_AT_REST_EPSILON = 0.01f

private fun isAtMinZoom(zoomableState: ZoomableState): Boolean =
    (zoomableState.zoomFraction ?: 0f) <= ZOOM_AT_REST_EPSILON

internal fun fullScreenImageDialogProperties(): DialogProperties =
    DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)

@Composable
internal fun FullScreenZoomableBitmapContent(
    bitmap: ImageBitmap,
    onDismiss: () -> Unit,
    onDragFadeChange: (Float) -> Unit,
    modifier: Modifier,
) {
    val zoomableState = rememberZoomableState(zoomSpec = ZoomSpec(maxZoomFactor = FULLSCREEN_MAX_SCALE))
    DismissableZoomHost(
        zoomableState = zoomableState,
        onDismiss = onDismiss,
        onDragFadeChange = onDragFadeChange,
    ) { dismissModifier ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(dismissModifier)
                .zoomable(
                    state = zoomableState,
                    onDoubleClick = DoubleClickToZoomListener.cycle(maxZoomFactor = FULLSCREEN_DOUBLE_TAP_SCALE),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = modifier,
            )
        }
    }
}

@Composable
internal fun FullScreenZoomableRequestContent(
    request: ImageRequest,
    onDismiss: () -> Unit,
    onDragFadeChange: (Float) -> Unit,
    modifier: Modifier,
) {
    val zoomableState = rememberZoomableState(zoomSpec = ZoomSpec(maxZoomFactor = FULLSCREEN_MAX_SCALE))
    val imageState = rememberZoomableImageState(zoomableState)
    DismissableZoomHost(
        zoomableState = zoomableState,
        onDismiss = onDismiss,
        onDragFadeChange = onDragFadeChange,
    ) { dismissModifier ->
        ZoomableAsyncImage(
            model = request,
            contentDescription = null,
            state = imageState,
            contentScale = ContentScale.Fit,
            onDoubleClick = DoubleClickToZoomListener.cycle(maxZoomFactor = FULLSCREEN_DOUBLE_TAP_SCALE),
            modifier = modifier.then(dismissModifier),
        )
    }
}

@Composable
private fun DismissableZoomHost(
    zoomableState: ZoomableState,
    onDismiss: () -> Unit,
    onDragFadeChange: (Float) -> Unit,
    content: @Composable (dismissModifier: Modifier) -> Unit,
) {
    val density = LocalDensity.current
    val dismissPx = with(density) { DISMISS_DRAG.toPx() }
    val velocityPxPerSec = with(density) { DISMISS_VELOCITY.toPx() }
    val fadeRangePx = with(density) { DRAG_FADE_RANGE.toPx() }
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val currentDismiss by rememberUpdatedState(onDismiss)
    var dragY by remember { mutableFloatStateOf(0f) }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(dismissPx, velocityPxPerSec, fadeRangePx, touchSlop) {
                awaitEachGesture {
                    try {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                        if ((zoomableState.zoomFraction ?: 0f) > ZOOM_AT_REST_EPSILON) {
                            return@awaitEachGesture
                        }
                        val release = FullscreenReleaseTracker()
                        release.addDown(down)
                        var totalDx = 0f
                        var totalDy = 0f
                        var dragging = false
                        var cancelled = false
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val atMinZoom = (zoomableState.zoomFraction ?: 0f) <= ZOOM_AT_REST_EPSILON
                            if (!atMinZoom || event.changes.size > 1 || event.changes.any { it.isConsumed }) {
                                dragY = 0f
                                onDragFadeChange(1f)
                                return@awaitEachGesture
                            }
                            val change = event.changes.firstOrNull { it.id == down.id }
                            release.add(change, event.changes.size)
                            val delta = change?.positionChange() ?: Offset.Zero
                            totalDx += delta.x
                            totalDy += delta.y
                            if (!dragging && abs(totalDy) > touchSlop && abs(totalDy) > abs(totalDx)) {
                                dragging = true
                            }
                            if (dragging && change != null && change.pressed) {
                                dragY += delta.y
                                onDragFadeChange(1f - (abs(dragY) / fadeRangePx).coerceAtMost(1f) * 0.5f)
                                change.consume()
                            }
                            cancelled = event.changes.any { !it.changedToUpIgnoreConsumed() }
                            awaitPointerEvent(PointerEventPass.Final)
                        } while (event.changes.any { it.pressed })
                        val canDismiss = !cancelled && dragging && isAtMinZoom(zoomableState)
                        if (canDismiss) {
                            val shouldDismiss = release.shouldDismiss(
                                dragY = dragY,
                                scale = FULLSCREEN_MIN_SCALE,
                                thresholdPx = dismissPx,
                                velocityThresholdPxPerSec = velocityPxPerSec,
                            )
                            if (shouldDismiss) currentDismiss()
                        }
                    } finally {
                        dragY = 0f
                        onDragFadeChange(1f)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        content(Modifier.offset { IntOffset(0, dragY.roundToInt()) })
    }
}

private const val SINGLE_POINTER_COUNT = 1

internal class FullscreenReleaseTracker {
    private val velocity = VelocityTracker()
    private var eligible = true
    private var seenPointerCount = SINGLE_POINTER_COUNT

    fun addDown(change: PointerInputChange) {
        add(change, SINGLE_POINTER_COUNT)
    }

    fun add(change: PointerInputChange?, eventPointerCount: Int): Boolean {
        seenPointerCount = maxOf(seenPointerCount, eventPointerCount)
        if (!eligible || seenPointerCount != SINGLE_POINTER_COUNT || change == null) {
            eligible = false
            return false
        }
        velocity.addPointerInputChange(change)
        return true
    }

    fun shouldDismiss(dragY: Float, scale: Float, thresholdPx: Float, velocityThresholdPxPerSec: Float): Boolean =
        shouldDismissFullScreenImage(
            dragY = dragY,
            velocityY = if (eligible) velocity.calculateVelocity().y else 0f,
            scale = scale,
            thresholdPx = thresholdPx,
            velocityThresholdPxPerSec = velocityThresholdPxPerSec,
        )
}
