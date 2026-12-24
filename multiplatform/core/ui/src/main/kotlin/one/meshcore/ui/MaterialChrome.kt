package one.meshcore.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import one.meshcore.core.resources.R
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.LocationReportFormat
import one.meshcore.remotenode.Recency
import one.meshcore.remotenode.RecencyUnit
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.CloseIconButton
import one.meshcore.ui.icons.NavigateBackIconButton
import kotlin.time.Clock

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun shellTopBarColors() = TopAppBarDefaults.topAppBarColors(
    containerColor = MaterialTheme.colorScheme.surface,
    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
    titleContentColor = MaterialTheme.colorScheme.onSurface,
    actionIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
)

@Composable
private fun RowScope.ShellBarActions(actions: @Composable RowScope.() -> Unit) {
    actions()
    ShellConnectionAction()
}

fun interface ShellStatusBanner {
    @Composable
    @UiComposable
    fun Content()
}

val LocalShowShellStatusBanner = compositionLocalOf { true }

val LocalShellStatusBanner = compositionLocalOf<ShellStatusBanner?> { null }

const val THREAD_HEADER_AVATAR_DP = 30

const val THREAD_HEADER_TITLE_GAP_DP = 10

private const val TITLE_TAP_MIN_HEIGHT_DP = 48

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRootTopBar(
    title: String,
    modifier: Modifier = Modifier,
    scrollBehavior: TopAppBarScrollBehavior? = null,
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(modifier = modifier.fillMaxWidth()) {
        TopAppBar(
            title = {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            actions = { ShellBarActions(actions) },
            colors = shellTopBarColors(),
            windowInsets = windowInsets,
            scrollBehavior = scrollBehavior,
        )
        if (LocalShowShellStatusBanner.current) {
            LocalShellStatusBanner.current?.Content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppNestedTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    titleIcon: @Composable (() -> Unit)? = null,
    onTitleTap: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    backEnabled: Boolean = true,
    onClose: (() -> Unit)? = null,
    closeContentDescription: String? = null,
    scrollBehavior: TopAppBarScrollBehavior? = null,
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val showDockedBanner = LocalShellContentRole.current == ShellContentRole.CompactStacked
    Column(modifier = modifier.fillMaxWidth()) {
        TopAppBar(
            title = {
                val titleBlock: @Composable () -> Unit = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(THREAD_HEADER_TITLE_GAP_DP.dp),
                    ) {
                        titleIcon?.invoke()
                        if (subtitle.isNullOrEmpty()) {
                            Text(
                                text = title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            Column {
                                Text(
                                    text = title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (onTitleTap != null) {
                    Row(
                        modifier = Modifier
                            .defaultMinSize(minHeight = TITLE_TAP_MIN_HEIGHT_DP.dp)
                            .clickable(role = Role.Button, onClick = onTitleTap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) { titleBlock() }
                } else {
                    titleBlock()
                }
            },
            navigationIcon = {
                when {
                    onBack != null -> NavigateBackIconButton(onClick = onBack, enabled = backEnabled)
                    onClose != null && closeContentDescription != null -> CloseIconButton(
                        onClick = onClose,
                        contentDescription = closeContentDescription,
                    )
                    onClose != null -> CloseIconButton(onClick = onClose)
                }
            },
            actions = { ShellBarActions(actions) },
            colors = shellTopBarColors(),
            windowInsets = windowInsets,
            scrollBehavior = scrollBehavior,
        )
        if (showDockedBanner && LocalShowShellStatusBanner.current) {
            LocalShellStatusBanner.current?.Content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSearchField(
    state: androidx.compose.foundation.text.input.TextFieldState,
    placeholder: String,
    modifier: Modifier = Modifier,
    onClear: (() -> Unit)? = null,
) {
    val searchColors = SearchBarDefaults.colors()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val searchBarState = rememberSearchBarState()
    Surface(
        shape = SearchBarDefaults.inputFieldShape,
        color = searchColors.containerColor,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        SearchBarDefaults.InputField(
            textFieldState = state,
            searchBarState = searchBarState,
            onSearch = {
                keyboardController?.hide()
                focusManager.clearFocus()
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            leadingIcon = {
                Icon(
                    painter = painterResource(AppIcons.Search),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            trailingIcon = if (state.text.isNotEmpty()) {
                {
                    CloseIconButton(
                        onClick = {
                            state.clearText()
                            onClear?.invoke()
                        },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                null
            },
            colors = searchColors.inputFieldColors,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    val textFieldState = rememberTextFieldState(initialText = value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    var lastSynced by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        if (value != lastSynced) {
            lastSynced = value
            textFieldState.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }
            .distinctUntilChanged()
            .collect { text ->
                if (text != lastSynced) {
                    lastSynced = text
                    latestOnValueChange(text)
                }
            }
    }
    AppSearchField(
        state = textFieldState,
        placeholder = placeholder,
        modifier = modifier,
        onClear = {
            lastSynced = ""
            onValueChange("")
        },
    )
}

@Composable
fun filledFieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    errorContainerColor = MaterialTheme.colorScheme.errorContainer,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
    disabledIndicatorColor = Color.Transparent,
    errorIndicatorColor = Color.Transparent,
    cursorColor = MaterialTheme.colorScheme.primary,
    focusedTextColor = MaterialTheme.colorScheme.onSurface,
    unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
    focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unfocusedLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unfocusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
fun AppOutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    prefix: @Composable (() -> Unit)? = null,
    suffix: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    shape: Shape = MaterialTheme.shapes.medium,
    colors: TextFieldColors = appOutlinedTextFieldColors(),
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        readOnly = readOnly,
        textStyle = textStyle,
        label = label,
        placeholder = placeholder,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        prefix = prefix,
        suffix = suffix,
        supportingText = supportingText,
        isError = isError,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = maxLines,
        minLines = minLines,
        shape = shape,
        colors = colors,
    )
}

@Composable
fun AppOutlinedPasswordField(
    state: androidx.compose.foundation.text.input.TextFieldState,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visible: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: (() -> Unit)? = null,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    shape: Shape = MaterialTheme.shapes.medium,
    colors: TextFieldColors = appOutlinedTextFieldColors(),
) {
    OutlinedSecureTextField(
        state = state,
        modifier = modifier,
        enabled = enabled,
        textStyle = textStyle,
        label = label?.let { content -> { content() } },
        trailingIcon = trailingIcon,
        isError = isError,
        textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = onKeyboardAction?.let { action -> KeyboardActionHandler { action() } },
        shape = shape,
        colors = colors,
    )
}

@Composable
fun AppOutlinedPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visible: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: (() -> Unit)? = null,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    shape: Shape = MaterialTheme.shapes.medium,
    colors: TextFieldColors = appOutlinedTextFieldColors(),
) {
    val textFieldState = rememberTextFieldState(initialText = value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    var lastSynced by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        if (value != lastSynced) {
            lastSynced = value
            textFieldState.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }
            .distinctUntilChanged()
            .collect { text ->
                if (text != lastSynced) {
                    lastSynced = text
                    latestOnValueChange(text)
                }
            }
    }
    AppOutlinedPasswordField(
        state = textFieldState,
        modifier = modifier,
        enabled = enabled,
        label = label,
        trailingIcon = trailingIcon,
        isError = isError,
        visible = visible,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = onKeyboardAction,
        textStyle = textStyle,
        shape = shape,
        colors = colors,
    )
}

@Composable
fun appOutlinedTextFieldColors(
    focusedContainerColor: Color = MaterialTheme.colorScheme.surface,
    unfocusedContainerColor: Color = MaterialTheme.colorScheme.surface,
    errorContainerColor: Color = MaterialTheme.colorScheme.surface,
): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
    errorBorderColor = MaterialTheme.colorScheme.error,
    focusedLabelColor = MaterialTheme.colorScheme.primary,
    unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    cursorColor = MaterialTheme.colorScheme.primary,
    focusedContainerColor = focusedContainerColor,
    unfocusedContainerColor = unfocusedContainerColor,
    errorContainerColor = errorContainerColor,
)

@Composable
fun textFieldClearTrailingIcon(
    value: String,
    contentDescription: String,
    enabled: Boolean = true,
    onClear: () -> Unit,
): @Composable (() -> Unit)? {
    if (value.isEmpty()) return null
    return {
        AppIconButton(
            icon = AppIcons.Close,
            contentDescription = contentDescription,
            onClick = onClear,
            enabled = enabled,
            tint = gatedContentColor(enabled, LocalContentColor.current),
        )
    }
}

@Composable
fun ButtonIconLabel(title: String, @DrawableRes icon: Int, modifier: Modifier = Modifier) {
    Icon(
        painter = painterResource(icon),
        contentDescription = null,
        modifier = modifier.size(ButtonDefaults.IconSize),
    )
    Spacer(Modifier.size(ButtonDefaults.IconSpacing))
    Text(title)
}

@Composable
fun ButtonProgressIndicator(modifier: Modifier = Modifier, size: Dp = ButtonDefaults.IconSize) {
    CircularProgressIndicator(
        modifier = modifier.size(size),
        color = LocalContentColor.current,
        strokeWidth = 2.dp,
    )
}

@Composable
fun FilledButtonProgress(size: Dp = ButtonDefaults.IconSize) {
    ButtonProgressIndicator(size = size)
    Spacer(Modifier.size(ButtonDefaults.IconSpacing))
}

@Composable
fun CoachMarkBanner(title: String, message: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                FilledTonalButton(onClick = onDismiss) {
                    Text(stringResource(R.string.localizable_common_ok))
                }
            }
        }
    }
}

@Inject
@SingleIn(AppScope::class)
class CoachMarkStore(private val prefs: PreferencesStore) {
    suspend fun hasSeen(id: String): Boolean = prefs.getBoolean(key(id)) == true

    suspend fun markSeen(id: String) {
        prefs.putBoolean(key(id), true)
    }

    suspend fun reset(id: String) {
        prefs.putBoolean(key(id), false)
    }

    private fun key(id: String): String = "$PREFIX$id"

    companion object {
        private const val PREFIX = "coach_mark_seen_"

        const val DEVICE_MENU = "device_menu"

        const val LIVE_STATUS = "live_status"

        const val REPEATER_DRAG = "repeater_drag"
    }
}

val EMPTY_STATE_ICON_SIZE = 48.dp

@Composable
fun PlaceholderPane(
    title: String,
    subtitle: String? = null,
    @DrawableRes icon: Int? = null,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (icon != null) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
                )
            }
            Text(text = title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
fun EmptyMessageColumn(
    title: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    description: String? = null,
    titleColor: Color = Color.Unspecified,
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(8.dp),
    trailing: @Composable ColumnScope.() -> Unit = {},
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = verticalArrangement,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = titleColor,
            textAlign = TextAlign.Center,
        )
        if (description != null) {
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        trailing()
    }
}

private val IconLeadTitleGap = 12.dp
private val IconLeadDescriptionGap = 8.dp

@Composable
fun IconLeadEmptyColumn(
    title: String,
    description: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Unspecified,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = IconLeadTitleGap).size(EMPTY_STATE_ICON_SIZE),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = textAlign,
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = textAlign,
            modifier = Modifier.padding(top = IconLeadDescriptionGap),
        )
    }
}

@Composable
fun FormErrorRow(message: String, modifier: Modifier = Modifier) {
    ListItem(
        leadingContent = {
            Icon(
                painter = painterResource(AppIcons.Warning),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text = message,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
fun <T : Any> rememberMappedErrorText(
    resources: Set<Int>,
    select: (Throwable) -> T?,
    resource: (T) -> Int?,
    args: (T) -> List<Any>,
): (Throwable) -> String? {
    val templates = resources.associateWith { stringResource(it) }
    return remember(templates) { { error -> mappedErrorText(templates, error, select, resource, args) } }
}

@Composable
internal fun <T : Any> rememberFallbackErrorText(
    resources: Set<Int>,
    select: (Throwable) -> T?,
    resource: (T) -> Int?,
    args: (T) -> List<Any>,
    fallback: String,
): (Throwable) -> String {
    val map = rememberMappedErrorText(resources, select, resource, args)
    return remember(map, fallback) { { error -> map(error) ?: fallback } }
}

internal fun <T : Any> mappedErrorText(
    templates: Map<Int, String>,
    error: Throwable,
    select: (Throwable) -> T?,
    resource: (T) -> Int?,
    args: (T) -> List<Any>,
): String? = select(error)?.let { typed ->
    resource(typed)?.let(templates::get)?.let { formatTemplate(it, args(typed)) }
}

fun <T : Any> resolveMappedErrorText(
    context: Context,
    error: Throwable,
    select: (Throwable) -> T?,
    resource: (T) -> Int?,
    args: (T) -> List<Any>,
): String? = select(error)?.let { typed ->
    resource(typed)?.let(context::getString)?.let { formatTemplate(it, args(typed)) }
}

fun Context.localizedForAppLocale(): Context {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) return this
    val locales = androidx.core.app.LocaleManagerCompat.getApplicationLocales(this)
    if (locales.isEmpty) return this
    val config = android.content.res.Configuration(resources.configuration)
    config.setLocales(android.os.LocaleList.forLanguageTags(locales.toLanguageTags()))
    return createConfigurationContext(config)
}

@OptIn(kotlin.time.ExperimentalTime::class)
@Composable
fun rememberMinuteTickSeconds(): State<Long> {
    val now = remember { mutableLongStateOf(Clock.System.now().epochSeconds) }
    LaunchedEffect(Unit) {
        while (true) {
            val current = Clock.System.now().epochSeconds
            now.longValue = current
            delay((SECONDS_PER_MINUTE - current % SECONDS_PER_MINUTE) * MILLIS_PER_SECOND)
        }
    }
    return now
}

private const val SECONDS_PER_MINUTE = 60L
private const val MILLIS_PER_SECOND = 1_000L

val FilterChipRowHorizontalPadding = 16.dp

private val FilterChipGap = 8.dp

@Composable
fun <T> ScrollingFilterChips(
    entries: List<T>,
    selected: T,
    spokenLabel: String,
    onSelect: (T) -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = FilterChipRowHorizontalPadding),
    chipLabel: @Composable (T) -> String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(contentPadding)
            .semantics { contentDescription = spokenLabel },
        horizontalArrangement = Arrangement.spacedBy(FilterChipGap),
    ) {
        entries.forEach { entry ->
            val isSelected = entry == selected
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(entry) },
                leadingIcon = if (isSelected) {
                    {
                        Icon(
                            painter = painterResource(AppIcons.Check),
                            contentDescription = null,
                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                        )
                    }
                } else {
                    null
                },
                label = { Text(chipLabel(entry)) },
            )
        }
    }
}

@StringRes
fun namedRelativeResource(recency: Recency): Int = when (recency.unit) {
    RecencyUnit.SECONDS -> R.string.remotenodes_remote_nodes_status_seconds_ago
    RecencyUnit.MINUTES -> R.string.remotenodes_remote_nodes_status_minutes_ago
    RecencyUnit.HOURS -> R.string.remotenodes_remote_nodes_status_hours_ago
    RecencyUnit.DAYS -> R.string.android_remotenodes_remote_nodes_history_days_ago
}

@Composable
fun namedRelativeLabel(epochSeconds: Long, nowSeconds: Long): String {
    val recency = LocationReportFormat.relativeRecency((nowSeconds - epochSeconds).toDouble())
    return stringResource(namedRelativeResource(recency), recency.value)
}

@Composable
fun OptionalNestedScaffold(
    showAppBar: Boolean,
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (PaddingValues) -> Unit,
) {
    if (showAppBar) {
        Scaffold(
            modifier = modifier,
            topBar = { AppNestedTopBar(title = title, onBack = onBack) },
            content = content,
        )
    } else {
        Box(modifier) {
            content(PaddingValues())
        }
    }
}

@Composable
fun PathHopChipRow(hops: List<String>, modifier: Modifier = Modifier) {
    if (hops.isEmpty()) return
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PATH_CHIP_GAP),
    ) {
        hops.forEachIndexed { index, label ->
            if (index > 0) {
                Icon(
                    painter = painterResource(AppIcons.ChevronRight),
                    contentDescription = null,
                    modifier = Modifier.size(PATH_CHIP_ARROW_SIZE),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = PATH_CHIP_H_PADDING, vertical = PATH_CHIP_V_PADDING),
            )
        }
    }
}

fun pathHopChipLabels(pathDisplay: String): List<String> =
    pathDisplay.split(PATH_HOP_ARROW).map { it.trim() }.filter { it.isNotEmpty() }

fun truncatedPathHopLabels(labels: List<String>, threshold: Int, ends: Int): List<String> {
    if (labels.size <= threshold) return labels
    return labels.take(ends) + "…" + labels.takeLast(ends)
}

private val PATH_CHIP_GAP = 4.dp
private val PATH_CHIP_H_PADDING = 8.dp
private val PATH_CHIP_V_PADDING = 4.dp
private val PATH_CHIP_ARROW_SIZE = 12.dp
private const val PATH_HOP_ARROW = '\u2192'

private const val EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE"

fun plainTextClipEntry(text: String, isSensitive: Boolean = false): ClipEntry {
    val data = ClipData.newPlainText("plain text", text)
    if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val sensitiveKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription.EXTRA_IS_SENSITIVE
        } else {
            EXTRA_IS_SENSITIVE_COMPAT
        }
        data.description.extras = PersistableBundle().apply {
            putBoolean(sensitiveKey, true)
        }
    }
    return ClipEntry(data)
}

fun ClipEntry.plainText(): String? = clipData.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
