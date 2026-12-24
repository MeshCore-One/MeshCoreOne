package one.meshcore.settings.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.runReportingException
import one.meshcore.settings.ConfigImportConfirmKind
import one.meshcore.settings.ConfigSections
import one.meshcore.settings.ImportPreview
import one.meshcore.settings.ImportProgress
import one.meshcore.settings.ImportStep
import one.meshcore.settings.MeshCoreNodeConfig
import one.meshcore.settings.NodeConfigDeviceDiff
import one.meshcore.settings.NodeConfigImportRuntime
import one.meshcore.settings.NodeConfigJson
import one.meshcore.settings.NodeConfigService
import one.meshcore.settings.autoSelectSections
import one.meshcore.settings.configImportConfirmKind
import one.meshcore.settings.formatRadioSettingsForDisplay
import one.meshcore.ui.AnnounceOnAppear
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedScope
import one.meshcore.ui.PreferenceHubValueRow
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubFill
import one.meshcore.ui.preferenceHubFormScroll
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberMeshBridgeErrorText

private val IMPORT_SUCCESS_HERO_SIZE = 44.dp

@Composable
fun NodeConfigImportScreen(
    nodeConfigService: () -> NodeConfigService?,
    radioId: () -> Uuid?,
    deviceNodeName: () -> String?,
    pickJsonFile: suspend () -> String?,
    onImportApplied: suspend () -> Unit = {},
    onDone: () -> Unit = {},
    workspace: NodeConfigImportWorkspace? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val importScope = workspace?.scope ?: scope
    val localState = remember { NodeConfigImportState() }
    val confirmedState = workspace?.confirmedStateFlow?.collectAsStateWithLifecycle()?.value
    val pendingState = workspace?.pendingStateFlow?.collectAsStateWithLifecycle()?.value
    val state = confirmedState ?: pendingState ?: localState
    val plannerErrorText = rememberNodeConfigErrorText()
    val bridgeErrorText = rememberMeshBridgeErrorText()
    val configErrorText: (Throwable) -> String? = { plannerErrorText(it) ?: bridgeErrorText(it) }
    val unmappedConfigError = stringResource(R.string.contacts_common_error_occurred)
    val service = nodeConfigService()
    val thisDeviceLabel = stringResource(R.string.settings_config_import_this_device)
    val cancelledMsg = stringResource(R.string.settings_config_import_cancelled)
    val cancelledPartialMsg = stringResource(R.string.settings_config_import_cancelled_partial)
    val failedPartialTemplate = stringResource(R.string.settings_config_import_failed_partial)
    val stepLabels = rememberImportStepLabels()

    ConfigImportPresentationEffect(workspace, state)

    val pickRequest = ConfigImportPickRequest(
        pickJsonFile = pickJsonFile,
        loadDeviceDiff = { readCurrentConfigImportDeviceDiff(nodeConfigService, radioId) },
        claim = { workspace?.claimPick(state) ?: !state.isParsing },
        isCurrent = { workspace?.isPickCurrent(state) ?: true },
        installJob = { workspace?.installPickJob(state, it) },
        configErrorText = configErrorText,
        unmappedConfigError = unmappedConfigError,
        state = state,
        workspace = workspace,
    )

    LaunchedEffect(workspace, state) {
        launchRecoveredConfigImportPick(workspace, state, pickRequest)
    }

    if (state.showConfirmation) {
        ConfigImportConfirmDialog(
            state = state,
            workspace = workspace,
            deviceNodeName = deviceNodeName,
            thisDeviceLabel = thisDeviceLabel,
            nodeConfigService = nodeConfigService,
            radioId = radioId,
            importScope = importScope,
            describeStep = stepLabels::describe,
            onImportApplied = onImportApplied,
            configErrorText = configErrorText,
            unmappedConfigError = unmappedConfigError,
            cancelledMsg = cancelledMsg,
            cancelledPartialMsg = cancelledPartialMsg,
            failedPartialTemplate = failedPartialTemplate,
        )
    }

    val startFilePick = { launchConfigImportPick(workspace?.scope ?: scope, pickRequest) }
    NodeConfigImportContent(
        state = state,
        serviceAvailable = service != null,
        nodeConfigService = nodeConfigService,
        radioId = radioId,
        deviceNodeName = deviceNodeName,
        thisDeviceLabel = thisDeviceLabel,
        scope = scope,
        configErrorText = configErrorText,
        unmappedConfigError = unmappedConfigError,
        onSelectFile = startFilePick,
        onDone = {
            state.resetToFileSelection(workspace)
            onDone()
        },
        onSelectAnotherFile = {
            state.resetToFileSelection(workspace)
            startFilePick()
        },
        modifier = modifier,
    )
}

@Composable
private fun ConfigImportPresentationEffect(workspace: NodeConfigImportWorkspace?, state: NodeConfigImportState) {
    DisposableEffect(workspace, state) {
        val presentation = workspace?.acquirePresentation(state)
        onDispose { presentation?.let { workspace.release(it) } }
    }
}

private data class ImportStepLabels(
    val position: String,
    val otherParameters: String,
    val privateKey: String,
    val nodeName: String,
    val radioParameters: String,
    val txPower: String,
    val channelTemplate: String,
    val contactTemplate: String,
) {
    fun describe(step: ImportStep): String = when (step) {
        ImportStep.Position -> position
        ImportStep.OtherParameters -> otherParameters
        ImportStep.PrivateKey -> privateKey
        ImportStep.NodeName -> nodeName
        ImportStep.RadioParameters -> radioParameters
        ImportStep.TxPower -> txPower
        is ImportStep.Channel ->
            one.meshcore.ui.formatTemplate(channelTemplate, listOf(step.name))
        is ImportStep.Contact ->
            one.meshcore.ui.formatTemplate(contactTemplate, listOf(step.name))
    }
}

@Composable
private fun rememberImportStepLabels(): ImportStepLabels = ImportStepLabels(
    position = stringResource(R.string.settings_config_import_step_position),
    otherParameters = stringResource(R.string.settings_config_import_step_other_parameters),
    privateKey = stringResource(R.string.settings_config_import_step_private_key),
    nodeName = stringResource(R.string.settings_config_import_step_node_name),
    radioParameters = stringResource(R.string.settings_config_import_step_radio_parameters),
    txPower = stringResource(R.string.settings_config_import_step_tx_power),
    channelTemplate = stringResource(R.string.settings_config_import_step_channel),
    contactTemplate = stringResource(R.string.settings_config_import_step_contact),
)

@Composable
internal fun NodeConfigImportContent(
    state: NodeConfigImportState,
    serviceAvailable: Boolean,
    nodeConfigService: () -> NodeConfigService?,
    radioId: () -> Uuid?,
    deviceNodeName: () -> String?,
    thisDeviceLabel: String,
    scope: CoroutineScope,
    configErrorText: (Throwable) -> String?,
    unmappedConfigError: String,
    onSelectFile: () -> Unit,
    onDone: () -> Unit,
    onSelectAnotherFile: () -> Unit,
    modifier: Modifier,
) {
    if (state.importComplete && !state.isApplying) {
        NodeConfigImportCompletionPane(
            state = state,
            config = state.importedConfig,
            onDone = onDone,
            onSelectAnotherFile = onSelectAnotherFile,
            modifier = modifier,
        )
        return
    }

    if (!serviceAvailable && !state.hasFileContent) {
        SettingsNoDeviceEmpty(modifier.preferenceHubFill())
        return
    }

    Column(modifier.preferenceHubFill()) {
        val config = state.importedConfig
        if (config == null) {
            if (state.showsFilePicker(serviceAvailable)) {
                NodeConfigImportFilePicker(
                    state = state,
                    onSelectFile = onSelectFile,
                )
            } else {
                SettingsNoDeviceEmpty(Modifier.weight(1f))
            }
        } else {
            Column(preferenceHubFormScroll()) {
                val previewEnabled = !state.isApplying && !state.isPreparingConfirmation
                PreferenceHubSegmentedGroup {
                    importPreviewBody(
                        config = config,
                        sections = state.sections,
                        deviceDiff = state.currentDeviceDiff,
                        enabled = previewEnabled,
                        onSectionsChange = { state.sections = it },
                    )
                }
                NodeConfigCaption(
                    icon = AppIcons.CellTower,
                    text = stringResource(R.string.settings_config_import_proximity_warning),
                    color = gatedContentColor(previewEnabled, MaterialTheme.colorScheme.onSurfaceVariant),
                    modifier = Modifier
                        .padding(horizontal = PreferenceHubHorizontalPadding)
                        .padding(top = PreferenceHubSectionGap),
                )
            }
            Column(Modifier.padding(horizontal = PreferenceHubHorizontalPadding)) {
                NodeConfigImportActions(
                    state = state,
                    nodeConfigService = nodeConfigService,
                    radioId = radioId,
                    config = config,
                    deviceNodeName = deviceNodeName,
                    thisDeviceLabel = thisDeviceLabel,
                    scope = scope,
                    configErrorText = configErrorText,
                    unmappedConfigError = unmappedConfigError,
                )
            }
        }
        state.errorMessage?.let { message ->
            NodeConfigErrorLabel(
                message,
                modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
            )
        }
    }
}

internal data class AppliedConfigSectionSummary(
    @param:StringRes val labelRes: Int,
    val detail: String? = null,
    val trailingValue: Boolean = false,
)

internal fun appliedConfigSectionSummaries(
    config: MeshCoreNodeConfig,
    sections: ConfigSections,
): List<AppliedConfigSectionSummary> = buildList {
    val hasIdentityData = config.name != null || config.privateKey != null || config.publicKey != null
    if (sections.nodeIdentity && hasIdentityData) {
        add(
            AppliedConfigSectionSummary(
                labelRes = R.string.settings_config_export_node_identity,
                detail = config.name,
            ),
        )
    }
    config.radioSettings?.takeIf { sections.radioSettings }?.let { radio ->
        add(
            AppliedConfigSectionSummary(
                labelRes = R.string.settings_config_export_radio_settings,
                detail = formatRadioSettingsForDisplay(radio),
            ),
        )
    }
    config.positionSettings?.takeIf { sections.positionSettings }?.let { position ->
        add(
            AppliedConfigSectionSummary(
                labelRes = R.string.settings_config_export_position_settings,
                detail = "${position.latitude}, ${position.longitude}",
            ),
        )
    }
    if (sections.otherSettings && config.otherSettings != null) {
        add(
            AppliedConfigSectionSummary(
                labelRes = R.string.settings_config_export_other_settings,
            ),
        )
    }
    config.channels?.takeIf { sections.channels }?.let { channels ->
        add(
            AppliedConfigSectionSummary(
                labelRes = R.string.settings_config_export_channels,
                detail = channels.size.toString(),
                trailingValue = true,
            ),
        )
    }
    config.contacts?.takeIf { sections.contacts }?.let { contacts ->
        add(
            AppliedConfigSectionSummary(
                labelRes = R.string.settings_config_export_contacts,
                detail = contacts.size.toString(),
                trailingValue = true,
            ),
        )
    }
}

@Composable
internal fun NodeConfigImportCompletionPane(
    state: NodeConfigImportState,
    config: MeshCoreNodeConfig?,
    onDone: () -> Unit,
    onSelectAnotherFile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberAppHaptics()
    LaunchedEffect(state) {
        if (!state.didSignalCompletionHaptics) {
            state.didSignalCompletionHaptics = true
            haptics.success()
        }
    }
    val successMessage = stringResource(R.string.settings_config_import_import_success)
    AnnounceOnAppear(announce = true, message = successMessage)
    val summaries = remember(config, state.sections) {
        if (config != null) appliedConfigSectionSummaries(config, state.sections) else emptyList()
    }
    Column(modifier.preferenceHubFill()) {
        Column(
            modifier = preferenceHubFormScroll(),
            verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding)
                    .padding(top = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(AppIcons.CheckCircle),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IMPORT_SUCCESS_HERO_SIZE),
                )
                Text(
                    text = stringResource(R.string.settings_backup_import_success_title),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = successMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            if (summaries.isNotEmpty()) {
                PreferenceHubSegmentedGroup {
                    summaries.forEach { entry ->
                        row { ConfigImportSummaryRow(entry) }
                    }
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PreferenceHubHorizontalPadding)
                .padding(top = PreferenceHubSectionGap),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onDone,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.localizable_common_done))
            }
            OutlinedButton(
                onClick = onSelectAnotherFile,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_config_import_select_file))
            }
        }
    }
}

@Composable
private fun ConfigImportSummaryRow(entry: AppliedConfigSectionSummary) {
    val label = stringResource(entry.labelRes)
    val detail = entry.detail
    if (detail != null) {
        PreferenceHubValueRow(
            label = label,
            value = detail,
            besideLabel = entry.trailingValue,
        )
    } else {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(label)
        }
    }
}

internal data class ConfigImportApplyRequest(
    val importConfig: suspend (onProgress: (ImportProgress) -> Unit) -> Unit,
    val onImportApplied: suspend () -> Unit,
    val describeStep: (ImportStep) -> String,
    val configErrorText: (Throwable) -> String?,
    val unmappedConfigError: String,
    val cancelledMsg: String,
    val cancelledPartialMsg: String,
    val failedPartialTemplate: String,
    val state: NodeConfigImportState,
    val workspace: NodeConfigImportWorkspace? = null,
)

@Suppress("TooGenericExceptionCaught")
internal fun launchConfigImportApply(scope: CoroutineScope, request: ConfigImportApplyRequest) {
    val state = request.state
    if (!state.claimApply(request.workspace)) return
    state.confirmationIsCurrent = { false }
    state.isApplying = true
    state.applyProgress = 0f
    state.errorMessage = null
    state.importComplete = false
    state.didSignalCompletionHaptics = false
    val job = scope.launch(start = CoroutineStart.LAZY) {
        var wroteAny = false
        try {
            request.importConfig { progress ->
                wroteAny = true
                state.applyProgress = progress.current.toFloat() / progress.total.coerceAtLeast(1).toFloat()
                state.applyStepDescription = request.describeStep(progress.step)
            }
            request.onImportApplied()
            state.isApplying = false
            state.importComplete = true
        } catch (cancelled: CancellationException) {
            state.isApplying = false
            state.errorMessage = if (wroteAny) request.cancelledPartialMsg else request.cancelledMsg
            throw cancelled
        } catch (error: Exception) {
            state.isApplying = false
            val base = nodeConfigUserFacingMessage(
                error,
                request.configErrorText,
                request.unmappedConfigError,
            )
            state.errorMessage = if (wroteAny) {
                formatTemplate(request.failedPartialTemplate, listOf(base))
            } else {
                base
            }
        }
    }
    state.importJob = job
    job.start()
}

internal data class ConfigImportPickRequest(
    val pickJsonFile: suspend () -> String?,
    val loadDeviceDiff: suspend () -> NodeConfigDeviceDiff?,
    val claim: () -> Boolean,
    val isCurrent: () -> Boolean,
    val installJob: (Job) -> Unit,
    val configErrorText: (Throwable) -> String?,
    val unmappedConfigError: String,
    val state: NodeConfigImportState,
    val workspace: NodeConfigImportWorkspace? = null,
)

internal fun launchRecoveredConfigImportPick(
    workspace: NodeConfigImportWorkspace?,
    state: NodeConfigImportState,
    request: ConfigImportPickRequest,
) {
    val owner = workspace ?: return
    val reader = owner.takeRecoveredReader(state) ?: return
    state.isParsing = false
    launchConfigImportPick(
        owner.scope,
        request.copy(
            pickJsonFile = reader,
            claim = { owner.isPickCurrent(state) },
        ),
    )
}

internal fun launchConfigImportPick(scope: CoroutineScope, request: ConfigImportPickRequest) {
    val state = request.state
    if (state.isParsing || !request.claim()) return
    state.isParsing = true
    state.errorMessage = null
    val job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            runReportingException<Unit>(
                onFailure = { error ->
                    if (request.isCurrent()) {
                        state.errorMessage =
                            nodeConfigUserFacingMessage(error, request.configErrorText, request.unmappedConfigError)
                    }
                },
            ) {
                val text = request.pickJsonFile()
                currentCoroutineContext().ensureActive()
                if (!request.isCurrent()) return@runReportingException
                if (text == null) {
                    state.isParsing = false
                } else {
                    val decoded = NodeConfigJson.decode(text)
                    state.importedConfig = decoded
                    state.sections = autoSelectSections(decoded)
                    state.errorMessage = null
                    val diff = readConfigImportDeviceDiff(request.loadDeviceDiff)
                    currentCoroutineContext().ensureActive()
                    if (request.isCurrent() && diff != null) state.deviceDiff = diff
                }
            }
        } finally {
            if (request.isCurrent()) state.isParsing = false
        }
    }
    request.installJob(job)
    job.start()
}

internal data class ConfigImportPreviewRequest(
    val preview: suspend () -> ImportPreview,
    val configErrorText: (Throwable) -> String?,
    val unmappedConfigError: String,
    val state: NodeConfigImportState,
    val workspace: NodeConfigImportWorkspace? = null,
)

internal fun launchConfigImportPreview(scope: CoroutineScope, request: ConfigImportPreviewRequest) {
    val state = request.state
    if (state.isPreparingConfirmation || state.isApplying) return
    state.isPreparingConfirmation = true
    state.errorMessage = null
    scope.launch {
        try {
            runReportingException<Unit>(
                onFailure = { error ->
                    state.errorMessage =
                        nodeConfigUserFacingMessage(error, request.configErrorText, request.unmappedConfigError)
                },
            ) {
                val preview = request.preview()
                state.channelsWouldOverwrite = preview.channelsOverwriteExisting
                state.showConfirmation = true
            }
        } finally {
            state.isPreparingConfirmation = false
        }
    }
}

private data class ConfigImportConfirmCopy(val title: String, val applyLabel: String, val message: String)

@Composable
private fun configImportConfirmCopy(kind: ConfigImportConfirmKind, deviceLabel: String): ConfigImportConfirmCopy {
    val title = when (kind) {
        ConfigImportConfirmKind.ADD -> stringResource(R.string.settings_config_import_confirm_title_add)
        ConfigImportConfirmKind.OVERWRITE ->
            stringResource(R.string.settings_config_import_confirm_title_overwrite)
        ConfigImportConfirmKind.MIXED, ConfigImportConfirmKind.DEFAULT ->
            stringResource(R.string.settings_config_import_confirm_title)
    }
    val applyLabel = when (kind) {
        ConfigImportConfirmKind.ADD -> stringResource(R.string.settings_config_import_apply_button_add)
        ConfigImportConfirmKind.OVERWRITE ->
            stringResource(R.string.settings_config_import_apply_button_overwrite)
        ConfigImportConfirmKind.MIXED, ConfigImportConfirmKind.DEFAULT ->
            stringResource(R.string.settings_config_import_apply_button)
    }
    val message = when (kind) {
        ConfigImportConfirmKind.ADD ->
            stringResource(R.string.settings_config_import_confirm_message_add, deviceLabel)
        ConfigImportConfirmKind.OVERWRITE ->
            stringResource(R.string.settings_config_import_confirm_message_overwrite, deviceLabel)
        ConfigImportConfirmKind.MIXED ->
            stringResource(R.string.settings_config_import_confirm_message_mixed, deviceLabel)
        ConfigImportConfirmKind.DEFAULT ->
            stringResource(R.string.settings_config_import_confirm_message, deviceLabel)
    }
    return ConfigImportConfirmCopy(title, applyLabel, message)
}

@Composable
internal fun ConfigImportConfirmDialog(
    state: NodeConfigImportState,
    workspace: NodeConfigImportWorkspace?,
    deviceNodeName: () -> String?,
    thisDeviceLabel: String,
    nodeConfigService: () -> NodeConfigService?,
    radioId: () -> Uuid?,
    importScope: CoroutineScope,
    describeStep: (ImportStep) -> String,
    onImportApplied: suspend () -> Unit,
    configErrorText: (Throwable) -> String?,
    unmappedConfigError: String,
    cancelledMsg: String,
    cancelledPartialMsg: String,
    failedPartialTemplate: String,
) {
    val deviceLabel = deviceNodeName()?.takeIf { it.isNotBlank() } ?: thisDeviceLabel
    val copy = configImportConfirmCopy(
        configImportConfirmKind(state.sections, state.channelsWouldOverwrite),
        deviceLabel,
    )
    AlertDialog(
        onDismissRequest = { if (!state.isApplying) state.showConfirmation = false },
        title = { Text(copy.title) },
        text = { Text(copy.message) },
        confirmButton = {
            TextButton(
                onClick = {
                    state.showConfirmation = false
                    if (!state.confirmationIsCurrent()) {
                        state.errorMessage = unmappedConfigError
                        return@TextButton
                    }
                    val config = state.importedConfig ?: return@TextButton
                    val service = nodeConfigService() ?: return@TextButton
                    val id = radioId() ?: return@TextButton
                    if (state.isApplying) return@TextButton
                    val selected = state.sections
                    var completedRuntime: NodeConfigImportRuntime? = null
                    launchConfigImportApply(
                        importScope,
                        ConfigImportApplyRequest(
                            importConfig = { onProgress ->
                                completedRuntime = service.importConfig(config, selected, id, onProgress)
                            },
                            onImportApplied = {
                                val runtime = requireNotNull(completedRuntime)
                                runtime.requireCurrent()
                                if (nodeConfigService() !== runtime.service) {
                                    throw CancellationException()
                                }
                                onImportApplied()
                                runtime.requireCurrent()
                            },
                            describeStep = describeStep,
                            configErrorText = configErrorText,
                            unmappedConfigError = unmappedConfigError,
                            cancelledMsg = cancelledMsg,
                            cancelledPartialMsg = cancelledPartialMsg,
                            failedPartialTemplate = failedPartialTemplate,
                            state = state,
                            workspace = workspace,
                        ),
                    )
                },
            ) {
                Text(copy.applyLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = { state.showConfirmation = false }) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}

@Composable
internal fun ColumnScope.NodeConfigImportFilePicker(state: NodeConfigImportState, onSelectFile: () -> Unit) {
    Box(Modifier.weight(1f).fillMaxWidth())
    Button(
        onClick = onSelectFile,
        enabled = !state.isParsing,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubHorizontalPadding),
    ) {
        if (state.isParsing) {
            FilledButtonProgress()
        }
        Text(stringResource(R.string.settings_config_import_select_file))
    }
}

@Composable
internal fun NodeConfigImportActions(
    state: NodeConfigImportState,
    nodeConfigService: () -> NodeConfigService?,
    radioId: () -> Uuid?,
    config: MeshCoreNodeConfig,
    deviceNodeName: () -> String?,
    thisDeviceLabel: String,
    scope: CoroutineScope,
    configErrorText: (Throwable) -> String?,
    unmappedConfigError: String,
) {
    val deviceLabel = deviceNodeName()?.takeIf { it.isNotBlank() } ?: thisDeviceLabel
    val sections = state.sections
    val applyLabel = configImportConfirmCopy(
        configImportConfirmKind(sections, state.channelsWouldOverwrite),
        deviceLabel,
    ).applyLabel
    if (state.isApplying) {
        LinearProgressIndicator(
            progress = { state.applyProgress },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
        Text(
            text = state.applyStepDescription,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            onClick = { state.importJob?.cancel() },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.localizable_common_cancel))
        }
    } else if (!state.importComplete) {
        Button(
            onClick = {
                val service = nodeConfigService() ?: return@Button
                val id = radioId() ?: return@Button
                val targetMatches = { nodeConfigService() === service && radioId() == id }
                state.confirmationIsCurrent = targetMatches
                val selected = state.sections
                launchConfigImportPreview(
                    scope,
                    ConfigImportPreviewRequest(
                        preview = {
                            service.previewImport(config, selected).also {
                                if (!targetMatches()) throw CancellationException()
                            }
                        },
                        configErrorText = configErrorText,
                        unmappedConfigError = unmappedConfigError,
                        state = state,
                    ),
                )
            },
            enabled = nodeConfigService() != null &&
                !state.isPreparingConfirmation &&
                sections.anySectionSelected,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        ) {
            if (state.isPreparingConfirmation) {
                FilledButtonProgress()
            }
            Text(applyLabel)
        }
    }
}

private const val EM_DASH = "\u2014"

internal fun PreferenceHubSegmentedScope.importPreviewBody(
    config: MeshCoreNodeConfig,
    sections: ConfigSections,
    deviceDiff: NodeConfigDeviceDiff?,
    enabled: Boolean,
    onSectionsChange: (ConfigSections) -> Unit,
) {
    importPreviewIdentity(config, sections, deviceDiff, enabled, onSectionsChange)
    importPreviewRadio(config, sections, deviceDiff, enabled, onSectionsChange)

    config.positionSettings?.let { position ->
        row {
            SectionToggle(
                title = stringResource(R.string.settings_config_export_position_settings),
                checked = sections.positionSettings,
                enabled = enabled,
                onCheckedChange = { onSectionsChange(sections.copy(positionSettings = it)) },
            ) {
                DiffRow(
                    current = deviceDiff?.position?.let { "${it.latitude}, ${it.longitude}" } ?: EM_DASH,
                    new = "${position.latitude}, ${position.longitude}",
                    enabled = enabled,
                )
            }
        }
    }

    if (config.otherSettings != null) {
        row {
            SectionToggle(
                title = stringResource(R.string.settings_config_export_other_settings),
                checked = sections.otherSettings,
                enabled = enabled,
                onCheckedChange = { onSectionsChange(sections.copy(otherSettings = it)) },
            )
        }
    }

    config.channels?.let { channels ->
        row {
            SectionToggle(
                title = stringResource(R.string.settings_config_export_channels),
                checked = sections.channels,
                enabled = enabled,
                onCheckedChange = { onSectionsChange(sections.copy(channels = it)) },
            ) {
                Text(
                    text = stringResource(
                        R.string.settings_config_import_channel_count,
                        channels.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant),
                )
            }
        }
    }

    config.contacts?.let { contacts ->
        row {
            SectionToggle(
                title = stringResource(R.string.settings_config_export_contacts),
                checked = sections.contacts,
                enabled = enabled,
                onCheckedChange = { onSectionsChange(sections.copy(contacts = it)) },
            ) {
                Text(
                    text = stringResource(
                        R.string.settings_config_import_contact_count,
                        contacts.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant),
                )
            }
        }
    }
}

private fun PreferenceHubSegmentedScope.importPreviewIdentity(
    config: MeshCoreNodeConfig,
    sections: ConfigSections,
    deviceDiff: NodeConfigDeviceDiff?,
    enabled: Boolean,
    onSectionsChange: (ConfigSections) -> Unit,
) {
    if (config.name != null || config.privateKey != null || config.publicKey != null) {
        row {
            SectionToggle(
                title = stringResource(R.string.settings_config_export_node_identity),
                checked = sections.nodeIdentity,
                enabled = enabled,
                onCheckedChange = { onSectionsChange(sections.copy(nodeIdentity = it)) },
            ) {
                val configName = config.name
                if (configName != null) {
                    DiffRow(
                        current = deviceDiff?.name ?: EM_DASH,
                        new = configName,
                        enabled = enabled,
                    )
                }
                if (config.privateKey != null) {
                    NodeConfigCaption(
                        icon = AppIcons.Shield,
                        text = stringResource(R.string.settings_config_import_private_key_warning),
                        color = gatedContentColor(enabled, MaterialTheme.colorScheme.tertiary),
                    )
                }
            }
        }
    }
}

private fun PreferenceHubSegmentedScope.importPreviewRadio(
    config: MeshCoreNodeConfig,
    sections: ConfigSections,
    deviceDiff: NodeConfigDeviceDiff?,
    enabled: Boolean,
    onSectionsChange: (ConfigSections) -> Unit,
) {
    config.radioSettings?.let { radio ->
        row {
            SectionToggle(
                title = stringResource(R.string.settings_config_export_radio_settings),
                checked = sections.radioSettings,
                enabled = enabled,
                onCheckedChange = { onSectionsChange(sections.copy(radioSettings = it)) },
            ) {
                DiffRow(
                    current = deviceDiff?.radio?.let { formatRadioSettingsForDisplay(it) } ?: EM_DASH,
                    new = formatRadioSettingsForDisplay(radio),
                    enabled = enabled,
                )
                if (deviceDiff?.radio != null && deviceDiff.radio != radio) {
                    NodeConfigCaption(
                        icon = AppIcons.Warning,
                        text = stringResource(R.string.settings_config_import_radio_warning),
                        color = gatedContentColor(enabled, MaterialTheme.colorScheme.tertiary),
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionToggle(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    content: @Composable (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        SettingsToggleRow(
            label = title,
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
        if (content != null) {
            Column(
                Modifier.fillMaxWidth().padding(
                    start = PreferenceHubCardPadding,
                    end = PreferenceHubCardPadding,
                    bottom = PreferenceHubCardPadding,
                ),
            ) {
                content()
            }
        }
    }
}

@Composable
private fun DiffRow(current: String, new: String, enabled: Boolean) {
    val changed = current != new
    val currentInk = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant)
    val newInk = gatedContentColor(
        enabled,
        if (changed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        text = stringResource(R.string.settings_config_import_current, current),
        style = MaterialTheme.typography.bodySmall,
        color = currentInk,
    )
    Text(
        text = stringResource(R.string.settings_config_import_new, new),
        style = MaterialTheme.typography.bodySmall,
        color = newInk,
    )
}

private val NODE_CONFIG_CAPTION_ICON_SIZE = 18.dp
private val NODE_CONFIG_CAPTION_ICON_GAP = 8.dp
private val NODE_CONFIG_ERROR_TOP_PADDING = 8.dp

@Composable
internal fun NodeConfigCaption(text: String, @DrawableRes icon: Int, color: Color, modifier: Modifier = Modifier) {
    NodeConfigCaptionRow(text, icon, color, modifier.fillMaxWidth())
}

@Composable
internal fun NodeConfigErrorLabel(
    message: String,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int = AppIcons.Warning,
) {
    NodeConfigCaptionRow(
        text = message,
        icon = icon,
        color = MaterialTheme.colorScheme.error,
        modifier = modifier.fillMaxWidth().padding(top = NODE_CONFIG_ERROR_TOP_PADDING),
    )
}

@Composable
private fun NodeConfigCaptionRow(text: String, @DrawableRes icon: Int, color: Color, modifier: Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NODE_CONFIG_CAPTION_ICON_GAP),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(NODE_CONFIG_CAPTION_ICON_SIZE),
            tint = color,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
    }
}
