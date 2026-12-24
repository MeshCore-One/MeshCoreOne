package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import one.meshcore.billing.BillingClient
import one.meshcore.billing.EntitlementReconciler
import one.meshcore.billing.EntitlementStore
import one.meshcore.billing.PendingPurchase
import one.meshcore.billing.ProductDetails
import one.meshcore.billing.ProductQueryResult
import one.meshcore.billing.PurchaseErrorKind
import one.meshcore.billing.PurchaseQueryResult
import one.meshcore.billing.PurchaseResult
import one.meshcore.billing.SideloadDistribution
import one.meshcore.billing.StoreCatalog
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.settings.DemoModeStore
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.theme.AppTheme
import one.meshcore.theme.AppearancePreferencesStore
import one.meshcore.theme.ThemeAccess
import one.meshcore.theme.ThemeRegistry
import one.meshcore.theme.resolveAppIsDark
import one.meshcore.ui.ExpressiveSheetContent
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedScope
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.rememberAppHaptics

@Immutable
private sealed interface SupportSheet {
    @Immutable
    data class Preview(val theme: AppTheme) : SupportSheet

    data object ThankYou : SupportSheet
}

@Composable
fun SupportSettingsScreen(
    demoMode: DemoModeStore? = null,
    billing: BillingClient? = null,
    entitlements: EntitlementStore? = null,
    reconciler: EntitlementReconciler? = null,
    appearancePreferences: AppearancePreferencesStore? = null,
    onContactSupport: (() -> Unit)? = null,
    onRequestRefund: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    var activeSheet by remember { mutableStateOf<SupportSheet?>(null) }
    var purchasingId by remember { mutableStateOf<String?>(null) }
    var confirmingTip by remember { mutableStateOf<ConfirmingTip?>(null) }
    var catalog by remember { mutableStateOf<Map<String, ProductDetails>>(emptyMap()) }
    var catalogFailed by remember { mutableStateOf(false) }
    var catalogLoadToken by remember { mutableIntStateOf(0) }
    var storeError by remember { mutableStateOf<String?>(null) }
    val productsNotLoaded = stringResource(R.string.settings_support_error_products_not_loaded)
    val emptyOwned = remember { MutableStateFlow(emptySet<String>()) }
    val emptyPending = remember { MutableStateFlow<PendingPurchase?>(null) }
    val ownedProducts by (entitlements?.ownedProducts ?: emptyOwned).collectAsStateWithLifecycle()
    val pendingPurchase by (entitlements?.pendingPurchase ?: emptyPending).collectAsStateWithLifecycle()

    LaunchedEffect(billing, catalogLoadToken) {
        val ids = listOf(StoreCatalog.THEME_BUNDLE) + StoreCatalog.Tip.all
        val load = billing?.let { supportCatalogLoad(it.queryProductCatalog(ids)) }
            ?: supportCatalogLoad(ProductQueryResult.Available(emptyList()))
        catalog = load.products
        catalogFailed = load.failed
        storeError = productsNotLoaded.takeIf { load.failed } ?: storeError
    }

    var isRestoring by remember { mutableStateOf(false) }
    val purchaseErrorText = rememberPurchaseErrorText()

    LaunchedEffect(ownedProducts) {
        entitlements?.reconcilePendingPurchase()
        val preview = (activeSheet as? SupportSheet.Preview)?.theme
        if (preview != null &&
            purchasingId == null &&
            ThemeAccess.isAccessible(preview.id, entitlements, billing != null)
        ) {
            appearancePreferences?.setSelectedThemeId(preview.id)
            activeSheet = null
        }
    }

    // The purchaseUpdates -> reconciler.apply path owns grant/acknowledge/consume; success only shows the sheet.
    val reportPurchase = { result: PurchaseResult, displayName: String, applyThemeId: String? ->
        entitlements?.applyPurchaseResult(result, displayName)
        applySupportPurchaseFollowUp(
            result,
            onThanks = {
                if (applyThemeId != null) {
                    appearancePreferences?.setSelectedThemeId(applyThemeId)
                }
                storeError = null
                activeSheet = SupportSheet.ThankYou
            },
            onStatus = { storeError = purchaseErrorText(result) },
        )
    }

    val startPurchase: (String, String, String?) -> Unit = { productId, displayName, applyThemeId ->
        purchasingId = productId
        scope.launch {
            try {
                billing?.let {
                    val result = it.launchPurchase(productId)
                    reportPurchase(result, displayName, applyThemeId)
                }
            } finally {
                purchasingId = null
            }
        }
    }

    val restoreUnavailableMessage = stringResource(R.string.settings_support_error_network_unavailable)
    val purchaseEnabled = purchasingId == null && !catalogFailed

    SupportSettingsContent(
        state = SupportSettingsContentState(
            demoMode = demoMode,
            catalog = catalog,
            entitlements = entitlements,
            pendingPurchase = pendingPurchase,
            ownsThemeBundle = StoreCatalog.THEME_BUNDLE in ownedProducts,
            purchaseEnabled = purchaseEnabled,
            isRestoring = isRestoring,
        ),
        actions = SupportSettingsContentActions(
            onSelectTheme = { activeSheet = SupportSheet.Preview(it) },
            onPurchaseBundle = { displayName -> startPurchase(StoreCatalog.THEME_BUNDLE, displayName, null) },
            onLaunchTip = { tipId, displayName -> startPurchase(tipId, displayName, null) },
            onConfirmHighValue = { confirmingTip = it },
            onRestore = {
                if (!isRestoring) {
                    isRestoring = true
                    scope.launch {
                        try {
                            val result = billing?.let { client ->
                                reconciler?.reconcile { client.queryOwnedPurchases() }
                            }
                            applySupportRestore(
                                result,
                                onSuccess = { haptics.success() },
                                onUnavailable = { storeError = restoreUnavailableMessage },
                            )
                        } finally {
                            isRestoring = false
                        }
                    }
                }
            },
            onRequestRefund = onRequestRefund,
            onContactSupport = onContactSupport,
        ),
        modifier = modifier,
    )

    confirmingTip?.let { tip ->
        AlertDialog(
            onDismissRequest = { confirmingTip = null },
            title = {
                Text(stringResource(R.string.settings_support_contributions_high_value_confirm, tip.name))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingTip = null
                        val title = catalog[tip.id]?.title?.takeIf { it.isNotBlank() } ?: tip.name
                        startPurchase(tip.id, title, null)
                    },
                ) {
                    Text(stringResource(R.string.settings_support_contributions_confirm_button, tip.price))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingTip = null }) {
                    Text(stringResource(R.string.localizable_common_cancel))
                }
            },
        )
    }
    when (val sheet = activeSheet) {
        is SupportSheet.Preview -> {
            val bundleFallback = stringResource(R.string.settings_support_bundle_title)
            val bundlePrice = catalog[StoreCatalog.THEME_BUNDLE]?.formattedPrice?.takeIf { it.isNotBlank() }
            val schemePref = appearancePreferences?.colorScheme?.collectAsStateWithLifecycle()?.value
                ?: AppColorSchemePreference.SYSTEM
            val isOwned = ThemeAccess.isAccessible(sheet.theme.id, entitlements, billing != null)
            val isPending = pendingPurchase?.productId == StoreCatalog.THEME_BUNDLE
            ThemePreviewSheet(
                theme = sheet.theme,
                displayPrice = bundlePrice,
                isOwned = isOwned,
                isPurchasing = purchasingId == StoreCatalog.THEME_BUNDLE,
                isPending = isPending,
                purchaseEnabled = purchaseEnabled,
                useDark = resolveAppIsDark(schemePref, isSystemInDarkTheme(), sheet.theme.forceDark),
                onPurchaseBundle = {
                    val title = catalog[StoreCatalog.THEME_BUNDLE]?.title?.takeIf { it.isNotBlank() } ?: bundleFallback
                    startPurchase(StoreCatalog.THEME_BUNDLE, title, sheet.theme.id)
                },
                onDismiss = {
                    activeSheet = null
                },
            )
        }
        SupportSheet.ThankYou -> {
            PurchaseThankYouSheet(onDismiss = { activeSheet = null })
        }
        null -> Unit
    }
    if (activeSheet !is SupportSheet.ThankYou) {
        storeError?.let { message ->
            ThreadErrorDialog(
                message = message,
                onDismiss = { storeError = null },
                onRetry = { catalogLoadToken += 1 },
            )
        }
    }
}

internal data class ConfirmingTip(val id: String, val name: String, val price: String)

internal enum class PurchaseRowA11yKind { Contribution, Bundle }

const val THEME_BUNDLE_REFUND_URL = "https://play.google.com/store/account/orderhistory"

const val SUPPORT_CONTACT_MAILTO = "mailto:info@meshcoreone.com"

@Immutable
internal data class SupportSettingsContentState(
    val demoMode: DemoModeStore?,
    val catalog: Map<String, ProductDetails>,
    val entitlements: EntitlementStore?,
    val pendingPurchase: PendingPurchase?,
    val ownsThemeBundle: Boolean,
    val purchaseEnabled: Boolean,
    val isRestoring: Boolean,
)

internal data class SupportSettingsContentActions(
    val onSelectTheme: (AppTheme) -> Unit = {},
    val onPurchaseBundle: (displayName: String) -> Unit,
    val onLaunchTip: (tipId: String, displayName: String) -> Unit,
    val onConfirmHighValue: (ConfirmingTip) -> Unit,
    val onRestore: () -> Unit,
    val onRequestRefund: (() -> Unit)?,
    val onContactSupport: (() -> Unit)?,
)

@Composable
internal fun SupportSettingsContent(
    state: SupportSettingsContentState,
    actions: SupportSettingsContentActions,
    modifier: Modifier = Modifier,
) {
    val bundleFallback = stringResource(R.string.settings_support_bundle_title)
    val ownedLabel = stringResource(R.string.settings_support_themes_owned)
    val pendingButton = stringResource(R.string.settings_support_pending_button)

    Column(
        modifier.preferenceHubScroll(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.settings_support_header_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(horizontal = PreferenceHubHorizontalPadding)
                .clickable { state.demoMode?.registerUnlockTap() },
        )
        state.demoMode?.let { DemoModeSection(it) }
        if (state.pendingPurchase != null) {
            PreferenceHubCard {
                ListItem(
                    leadingContent = {
                        Icon(
                            painter = painterResource(AppIcons.AccessTime),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                ) {
                    Text(
                        text = stringResource(R.string.settings_support_pending_banner),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        PreferenceHubCard(
            title = stringResource(R.string.settings_support_themes_title),
        ) {
            ThemeShowcaseSection(
                entitlements = state.entitlements,
                bundleDetails = state.catalog[StoreCatalog.THEME_BUNDLE],
                bundleFallback = bundleFallback,
                ownedLabel = ownedLabel,
                purchaseEnabled = state.purchaseEnabled,
                bundlePending = state.pendingPurchase?.productId == StoreCatalog.THEME_BUNDLE,
                pendingLabel = pendingButton,
                onSelectTheme = actions.onSelectTheme,
                onPurchaseBundle = {
                    val title = state.catalog[StoreCatalog.THEME_BUNDLE]?.title?.takeIf { it.isNotBlank() }
                        ?: bundleFallback
                    actions.onPurchaseBundle(title)
                },
            )
        }
        PreferenceHubFooter(
            stringResource(R.string.settings_support_themes_purchased_footer),
        )
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.settings_support_contributions_title),
        ) {
            tipsSection(
                catalog = state.catalog,
                entitlements = state.entitlements,
                ownedLabel = ownedLabel,
                purchaseEnabled = state.purchaseEnabled,
                onLaunchTip = { tipId ->
                    val title = state.catalog[tipId]?.title?.takeIf { it.isNotBlank() } ?: tipId
                    actions.onLaunchTip(tipId, title)
                },
                onConfirmHighValue = actions.onConfirmHighValue,
            )
        }
        OutlinedButton(
            onClick = actions.onRestore,
            enabled = !state.isRestoring,
            modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
        ) {
            if (state.isRestoring) {
                FilledButtonProgress()
                Text(stringResource(R.string.settings_support_restore_syncing))
            } else {
                Text(stringResource(R.string.settings_support_restore_button))
            }
        }
        if (state.ownsThemeBundle && actions.onRequestRefund != null) {
            OutlinedButton(
                onClick = actions.onRequestRefund,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
            ) {
                Text(stringResource(R.string.settings_support_refund_link))
            }
        }
        PreferenceHubFooter(
            stringResource(R.string.settings_support_contributions_footer),
        )
        actions.onContactSupport?.let { onContactSupport ->
            PreferenceHubSegmentedGroup {
                row {
                    ListItem(
                        trailingContent = {
                            Icon(
                                painter = painterResource(AppIcons.Link),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth().clickable(onClick = onContactSupport),
                    ) { Text(stringResource(R.string.settings_support_contact_link)) }
                }
            }
        }
    }
}

private const val PRICE_UNAVAILABLE = "—"

@Composable
private fun tipFallbackTitle(tipId: String): String = stringResource(
    when (tipId) {
        StoreCatalog.Tip.TIP_1 -> R.string.android_settings_support_tip_1
        StoreCatalog.Tip.TIP_2 -> R.string.android_settings_support_tip_2
        StoreCatalog.Tip.TIP_3 -> R.string.android_settings_support_tip_3
        StoreCatalog.Tip.TIP_4 -> R.string.android_settings_support_tip_4
        StoreCatalog.Tip.TIP_5 -> R.string.android_settings_support_tip_5
        else -> R.string.android_settings_support_tip_6
    },
)

internal fun PreferenceHubSegmentedScope.tipsSection(
    catalog: Map<String, ProductDetails>,
    entitlements: EntitlementStore?,
    ownedLabel: String,
    purchaseEnabled: Boolean,
    onLaunchTip: (String) -> Unit,
    onConfirmHighValue: (ConfirmingTip) -> Unit,
) {
    StoreCatalog.Tip.all.forEach { tipId ->
        row {
            val tipName = tipFallbackTitle(tipId)
            ProductPurchaseRow(
                details = catalog[tipId],
                fallbackTitle = tipName,
                fallbackSubtitle = null,
                owned = entitlements?.isOwned(tipId) == true,
                ownedLabel = ownedLabel,
                enabled = purchaseEnabled,
                pendingLabel = null,
                a11yKind = PurchaseRowA11yKind.Contribution,
                onPurchase = {
                    if (isHighValueTip(tipId)) {
                        onConfirmHighValue(
                            ConfirmingTip(
                                id = tipId,
                                name = tipName,
                                price = catalog[tipId]?.formattedPrice?.takeIf { it.isNotBlank() } ?: tipName,
                            ),
                        )
                    } else {
                        onLaunchTip(tipId)
                    }
                },
            )
        }
    }
}

private data class PurchaseRowSemantics(val label: String, val hint: String?, val rowEnabled: Boolean)

@Composable
private fun rememberPurchaseRowSemantics(
    a11yKind: PurchaseRowA11yKind,
    title: String,
    price: String?,
    pending: Boolean,
    owned: Boolean,
    enabled: Boolean,
): PurchaseRowSemantics {
    val contributionTemplate = stringResource(R.string.settings_support_accessibility_contribution_row_label)
    val bundleLoadingLabel = stringResource(R.string.settings_support_accessibility_bundle_card_loading_label)
    val bundleLockedTemplate = stringResource(R.string.settings_support_accessibility_bundle_card_locked_label)
    val contributionHint = stringResource(R.string.settings_support_accessibility_contribution_row_hint)
    val bundleLockedHint = stringResource(R.string.settings_support_accessibility_bundle_card_locked_hint)
    return when (a11yKind) {
        PurchaseRowA11yKind.Contribution -> PurchaseRowSemantics(
            label = contributionRowAccessibilityLabel(title, price ?: "", contributionTemplate),
            hint = contributionHint,
            rowEnabled = enabled && price != null && !owned,
        )
        PurchaseRowA11yKind.Bundle -> {
            val actionable = bundleCardIsActionable(pending, price)
            PurchaseRowSemantics(
                label = bundleCardAccessibilityLabel(pending, price, bundleLoadingLabel, bundleLockedTemplate),
                hint = if (actionable) bundleLockedHint else null,
                rowEnabled = enabled && actionable && !owned,
            )
        }
    }
}

@Composable
internal fun ProductPurchaseRow(
    details: ProductDetails?,
    fallbackTitle: String,
    fallbackSubtitle: String?,
    owned: Boolean,
    ownedLabel: String,
    enabled: Boolean,
    pendingLabel: String?,
    a11yKind: PurchaseRowA11yKind,
    onPurchase: () -> Unit,
) {
    val title = details?.title?.takeIf { it.isNotBlank() && it != details.productId } ?: fallbackTitle
    val price = details?.formattedPrice?.takeIf { it.isNotBlank() }
    val pending = pendingLabel != null
    val supportingStatus = when {
        owned -> ownedLabel
        pendingLabel != null -> pendingLabel
        else -> fallbackSubtitle?.takeIf { price == null }
    }
    val semantics = rememberPurchaseRowSemantics(a11yKind, title, price, pending, owned, enabled)
    val a11yLabel = semantics.label
    val rowEnabled = semantics.rowEnabled
    val a11yHint = semantics.hint
    ListItem(
        supportingContent = supportingStatus?.let { status ->
            {
                Text(
                    text = status,
                    color = if (owned) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        },
        trailingContent = if (!owned && !pending) {
            {
                FilledTonalButton(
                    onClick = onPurchase,
                    enabled = enabled && price != null,
                ) {
                    Text(price ?: PRICE_UNAVAILABLE)
                }
            }
        } else {
            null
        },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clearAndSetSemantics { contentDescription = a11yLabel }
            .then(
                if (rowEnabled) {
                    Modifier.clickable(
                        onClickLabel = a11yHint,
                        role = Role.Button,
                        onClick = onPurchase,
                    )
                } else {
                    Modifier
                },
            ),
    ) { Text(title) }
}

private val HEART_SIZE = 44.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PurchaseThankYouSheet(onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        ExpressiveSheetContent(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(top = 8.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Icon(
                    painter = painterResource(AppIcons.Favorite),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(HEART_SIZE),
                )
                Text(
                    text = stringResource(R.string.settings_support_thank_you_title),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.settings_support_thank_you_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Button(
                    onClick = sheetDismiss::dismiss,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    Text(stringResource(R.string.android_localizable_common_close))
                }
            }
        }
    }
}

@Immutable
internal data class SupportCatalogLoad(val products: Map<String, ProductDetails>, val failed: Boolean)

internal fun supportCatalogLoad(result: ProductQueryResult): SupportCatalogLoad = when (result) {
    is ProductQueryResult.Available -> SupportCatalogLoad(
        products = result.products.associateBy { it.productId },
        failed = result.products.isEmpty(),
    )
    ProductQueryResult.Unavailable -> SupportCatalogLoad(products = emptyMap(), failed = true)
}

internal fun applySupportPurchaseFollowUp(result: PurchaseResult, onThanks: () -> Unit, onStatus: () -> Unit) {
    if (shouldPresentPurchaseThanks(result)) onThanks() else onStatus()
}

internal fun applySupportRestore(result: PurchaseQueryResult?, onSuccess: () -> Unit, onUnavailable: () -> Unit) {
    when (result) {
        is PurchaseQueryResult.Available -> onSuccess()
        PurchaseQueryResult.Unavailable -> onUnavailable()
        null -> Unit
    }
}

val HIGH_VALUE_TIP_IDS: Set<String> = setOf(StoreCatalog.Tip.TIP_5, StoreCatalog.Tip.TIP_6)

fun isHighValueTip(tipId: String): Boolean = tipId in HIGH_VALUE_TIP_IDS

fun contributionRowAccessibilityLabel(displayName: String, displayPrice: String, template: String): String =
    formatTemplate(template, listOf(displayName, displayPrice))

fun bundleCardAccessibilityLabel(
    pending: Boolean,
    displayPrice: String?,
    loadingLabel: String,
    lockedTemplate: String,
): String {
    if (!pending && displayPrice == null) return loadingLabel
    return formatTemplate(lockedTemplate, listOf(displayPrice ?: ""))
}

fun bundleCardIsActionable(pending: Boolean, displayPrice: String?): Boolean = !pending && displayPrice != null

fun ownsEveryPurchasableTheme(
    entitlements: EntitlementStore?,
    billingEnabled: Boolean = SideloadDistribution.BILLING_ENABLED,
): Boolean = ThemeRegistry.all.filter { !it.isFree }.all { theme ->
    ThemeAccess.isAccessible(theme.id, entitlements, billingEnabled)
}

fun shouldPresentPurchaseThanks(result: PurchaseResult): Boolean = result is PurchaseResult.Success

fun storeErrorResource(kind: PurchaseErrorKind) = when (kind) {
    PurchaseErrorKind.PRODUCT_NOT_FOUND -> R.string.settings_support_error_product_not_found
    PurchaseErrorKind.VERIFICATION_FAILED -> R.string.settings_support_error_verification_failed
    PurchaseErrorKind.NOT_ENTITLED -> R.string.settings_support_error_not_entitled
    PurchaseErrorKind.NETWORK_UNAVAILABLE -> R.string.settings_support_error_network_unavailable
    PurchaseErrorKind.STOREFRONT_UNAVAILABLE -> R.string.settings_support_error_storefront_unavailable
    PurchaseErrorKind.UNSUPPORTED -> R.string.settings_support_error_unsupported
    PurchaseErrorKind.PURCHASE_FAILED -> R.string.settings_support_error_purchase_failed
}

fun storeErrorFormatArgs(error: PurchaseResult.Error): List<Any> =
    if (error.kind == PurchaseErrorKind.PURCHASE_FAILED) listOf(error.message) else emptyList()

@Composable
internal fun rememberPurchaseErrorText(): (PurchaseResult) -> String? {
    val templates = PurchaseErrorKind.entries.associateWith { stringResource(storeErrorResource(it)) }
    return remember(templates) {
        { result ->
            val error = result as? PurchaseResult.Error ?: return@remember null
            val template = templates[error.kind] ?: return@remember null
            formatTemplate(template, storeErrorFormatArgs(error))
        }
    }
}

private val ALL_UNLOCKED_HERO_SIZE = 44.dp
private const val THEME_GRID_COLUMNS = 2

@Composable
internal fun ThemeShowcaseSection(
    entitlements: EntitlementStore?,
    bundleDetails: ProductDetails?,
    bundleFallback: String,
    ownedLabel: String,
    purchaseEnabled: Boolean,
    bundlePending: Boolean,
    pendingLabel: String,
    onPurchaseBundle: () -> Unit,
    onSelectTheme: (AppTheme) -> Unit = {},
    billingEnabled: Boolean = true,
) {
    if (ownsEveryPurchasableTheme(entitlements, billingEnabled)) {
        AllUnlockedCard()
        return
    }
    val purchasableThemes = ThemeRegistry.all.filter { !it.isFree }
    purchasableThemes.chunked(THEME_GRID_COLUMNS).forEach { rowThemes ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            rowThemes.forEach { theme ->
                ThemePreviewCard(
                    theme = theme,
                    owned = ThemeAccess.isAccessible(theme.id, entitlements, billingEnabled),
                    onSelect = { onSelectTheme(theme) },
                    modifier = Modifier.weight(1f),
                )
            }
            repeat(THEME_GRID_COLUMNS - rowThemes.size) {
                Spacer(Modifier.weight(1f))
            }
        }
    }
    ProductPurchaseRow(
        details = bundleDetails,
        fallbackTitle = bundleFallback,
        fallbackSubtitle = stringResource(R.string.settings_support_bundle_subtitle),
        owned = entitlements?.isOwned(StoreCatalog.THEME_BUNDLE) == true,
        ownedLabel = ownedLabel,
        enabled = purchaseEnabled && !bundlePending,
        pendingLabel = if (bundlePending) pendingLabel else null,
        a11yKind = PurchaseRowA11yKind.Bundle,
        onPurchase = onPurchaseBundle,
    )
}

@Composable
private fun AllUnlockedCard() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            painter = painterResource(AppIcons.CheckCircle),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(ALL_UNLOCKED_HERO_SIZE),
        )
        Text(
            text = stringResource(R.string.settings_support_themes_all_unlocked),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun ThemePreviewCard(theme: AppTheme, owned: Boolean, onSelect: () -> Unit, modifier: Modifier = Modifier) {
    val label = appearanceThemeDisplayName(theme.id)
    val stateDescription = if (owned) {
        stringResource(R.string.settings_support_accessibility_theme_card_owned_label, label)
    } else {
        stringResource(R.string.settings_support_accessibility_theme_card_locked_label, label)
    }
    val clickHint = stringResource(R.string.settings_appearance_accessibility_theme_card_locked_hint)
    ElevatedCard(
        modifier = modifier
            .clearAndSetSemantics { contentDescription = stateDescription }
            .clickable(
                onClickLabel = clickHint,
                role = Role.Button,
                onClick = onSelect,
            ),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                ThemeSwatch(theme)
                if (!owned) {
                    Icon(
                        painter = painterResource(AppIcons.Lock),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
            )
            if (owned) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Check),
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.settings_support_themes_owned),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThemePreviewSheet(
    theme: AppTheme,
    displayPrice: String?,
    isOwned: Boolean,
    isPurchasing: Boolean,
    isPending: Boolean,
    purchaseEnabled: Boolean,
    useDark: Boolean,
    onPurchaseBundle: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val themeName = appearanceThemeDisplayName(theme.id)
    val modeLabel = stringResource(
        if (theme.isDualMode) {
            R.string.settings_appearance_preview_dual_mode
        } else {
            R.string.settings_appearance_preview_dark_only
        },
    )
    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        ExpressiveSheetContent(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(top = 8.dp, bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ThemeColorSwatch(
                    theme = theme,
                    diameter = PREVIEW_SHEET_SWATCH_DIAMETER,
                    dotSize = PREVIEW_SHEET_SWATCH_DOT,
                    borderWidth = SUPPORT_THEME_SWATCH_BORDER,
                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(text = themeName, style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = modeLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            AppearanceChatPreviewCard(
                theme = theme,
                useDark = useDark,
                isAuditioning = false,
                themeDisplayName = themeName,
            )
            Spacer(Modifier.height(16.dp))
            ThemePreviewSheetFooter(
                displayPrice = displayPrice,
                isOwned = isOwned,
                isPurchasing = isPurchasing,
                isPending = isPending,
                purchaseEnabled = purchaseEnabled,
                onPurchaseBundle = onPurchaseBundle,
                onClose = sheetDismiss::dismiss,
            )
        }
    }
}

@Composable
private fun ThemePreviewSheetFooter(
    displayPrice: String?,
    isOwned: Boolean,
    isPurchasing: Boolean,
    isPending: Boolean,
    purchaseEnabled: Boolean,
    onPurchaseBundle: () -> Unit,
    onClose: () -> Unit,
) {
    when {
        isOwned -> OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.android_localizable_common_close))
        }
        isPurchasing -> Button(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
            FilledButtonProgress()
        }
        isPending -> Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(AppIcons.AccessTime),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.settings_support_pending_button),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        else -> Button(
            onClick = onPurchaseBundle,
            enabled = purchaseEnabled && displayPrice != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (displayPrice != null) {
                    stringResource(R.string.settings_appearance_preview_unlock_button, displayPrice)
                } else {
                    stringResource(R.string.settings_appearance_preview_unlock_button_no_price)
                },
            )
        }
    }
    if (!isOwned) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.settings_appearance_preview_footnote),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private val PREVIEW_SHEET_SWATCH_DIAMETER = 52.dp
private val PREVIEW_SHEET_SWATCH_DOT = 13.dp
private val SUPPORT_THEME_SWATCH_DIAMETER = 44.dp
private val SUPPORT_THEME_SWATCH_DOT = 11.dp
private val SUPPORT_THEME_SWATCH_BORDER = 1.dp

@Composable
private fun ThemeSwatch(theme: AppTheme) {
    ThemeColorSwatch(
        theme = theme,
        diameter = SUPPORT_THEME_SWATCH_DIAMETER,
        dotSize = SUPPORT_THEME_SWATCH_DOT,
        borderWidth = SUPPORT_THEME_SWATCH_BORDER,
        borderColor = MaterialTheme.colorScheme.outlineVariant,
    )
}
