package one.meshcore.android

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import dev.zacsweers.metrox.viewmodel.LocalMetroViewModelFactory
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.android.di.AndroidActivityUiHost
import one.meshcore.contact.ui.LocalAvatarImagePicker
import one.meshcore.map.LocalPathPreviewSnapshotRenderer
import one.meshcore.map.rememberMapLibrePathPreviewSnapshotRenderer
import one.meshcore.map.ui.AndroidMapLibreHostRenderer
import one.meshcore.map.ui.LocalMapLibreHostRenderer
import one.meshcore.navigation.LaunchRoute
import one.meshcore.navigation.applyLaunchRoute
import one.meshcore.navigation.setActiveRadioId
import one.meshcore.navigation.stageSharedText
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.suspendRunCatchingException
import one.meshcore.ui.AppRoot
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionController

class MainActivity : AppCompatActivity() {
    private val appGraph get() = (application as MeshCoreApplication).appGraph

    internal var initialOnboardingComplete by mutableStateOf<Boolean?>(null)
        private set
    private var offlineDataReady by mutableStateOf(false)
    private var lastHandledIntentToken: String? = null

    private lateinit var bridges: AndroidSystemBridges
    private lateinit var permissions: PermissionController

    private val companionChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        appGraph.androidCompanionDeviceRegistry.onChooserResult(result.resultCode, result.data)
    }

    private val companionCancellationLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) {}

    private val documentStreams: AndroidDocumentStreams by lazy {
        AndroidDocumentStreams(
            context = applicationContext,
            ioDispatcher = appGraph.ioDispatcher,
            contentResolver = applicationContext.contentResolver,
        )
    }

    private val openBackupDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        appGraph.documentResultCoordinator.onBackupDocumentPicked(uri, documentStreams)
    }

    private val createBackupDocument = registerForActivityResult(
        ActivityResultContracts.CreateDocument(AndroidSystemBridges.BACKUP_MIME_TYPE),
    ) { uri ->
        appGraph.documentResultCoordinator.onBackupDocumentCreated(uri, documentStreams)
    }

    private val openNodeConfigDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        appGraph.documentResultCoordinator.onNodeConfigDocumentPicked(uri, documentStreams)
    }

    private val documents: MainActivityDocuments by lazy {
        MainActivityDocuments(
            context = applicationContext,
            relays = appGraph.documentRelays,
            ioDispatcher = appGraph.ioDispatcher,
            contentResolver = applicationContext.contentResolver,
            createBackupDocument = createBackupDocument,
            openBackupDocument = openBackupDocument,
            openNodeConfigDocument = openNodeConfigDocument,
            streams = documentStreams,
            stagingDirProvider = { appGraph.rustRuntimeController.stagingDir },
            backupCoordinatorProvider = { appGraph.rustRuntimeController.awaitBackupCoordinator() },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState?.containsKey(KEY_INITIAL_ONBOARDING_COMPLETE) == true) {
            initialOnboardingComplete = savedInstanceState.getBoolean(KEY_INITIAL_ONBOARDING_COMPLETE)
        }
        offlineDataReady = appGraph.appSessionCoordinator.isInitialOfflineDataLoaded
        val splashScreen = installSplashScreen()
        splashScreen.setKeepOnScreenCondition { initialOnboardingComplete == null || !offlineDataReady }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        bridges = AndroidSystemBridges(this, appGraph.ioDispatcher, appGraph.mainDispatcher)
        permissions = AndroidPermissionController(
            activity = this,
            cache = appGraph.askedPermissionsCache,
            onLocationPermissionResult = { appGraph.locationService.refreshAuthorization() },
        )
        val uiBridge = AndroidActivityUiHost(this, bridges, permissions, documents)
        appGraph.activityBridge.attach(
            activity = this,
            requestLocationPermission = {
                permissions.request(OnboardingPermission.LOCATION)
                true
            },
            launchCompanionChooser = companionChooserLauncher::launch,
            launchCompanionCancellation = companionCancellationLauncher::launch,
        )

        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> {
                        appGraph.billingStartupCoordinator.reconcileEntitlements()
                        lifecycleScope.launch(appGraph.ioDispatcher) {
                            appGraph.companionDeviceRegistry.refreshAssociationSnapshot()
                            appGraph.appSessionCoordinator.syncCompanionPresence()
                        }
                    }
                    Lifecycle.Event.ON_RESUME -> {
                        permissions.refresh()
                        appGraph.locationService.refreshAuthorization()
                        val appContext = applicationContext
                        appGraph.appScope.launch(appGraph.ioDispatcher) {
                            AndroidSystemBridges.scrubExpiredExportCaches(appContext)
                        }
                    }
                    else -> Unit
                }
            },
        )

        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        lastHandledIntentToken = savedInstanceState?.getString(KEY_HANDLED_INTENT_TOKEN)
        val launchedFromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val debugLaunchArgs = extractDebugLaunchArgs(intent, isDebuggable, launchedFromHistory)
        if (shouldSubmitNavigationIntent(intentNavigationToken(intent), lastHandledIntentToken, launchedFromHistory)) {
            submitNavigationIntent(intent)
        }

        setContent {
            CompositionLocalProvider(
                LocalMetroViewModelFactory provides appGraph.metroViewModelFactory,
                LocalActivityUiHost provides uiBridge,
                LocalAvatarImagePicker provides rememberAndroidAvatarImagePicker(),
                LocalMapLibreHostRenderer provides AndroidMapLibreHostRenderer,
                LocalPathPreviewSnapshotRenderer provides rememberMapLibrePathPreviewSnapshotRenderer(
                    mainDispatcher = appGraph.mainDispatcher,
                    computeDispatcher = appGraph.defaultDispatcher,
                ),
            ) {
                ReportDrawnWhen { initialOnboardingComplete != null && offlineDataReady }
                AppRoot(
                    initialOnboardingComplete = initialOnboardingComplete,
                    waitForExternalOnboardingState = true,
                )
            }
        }

        lifecycleScope.launch {
            if (debugLaunchArgs != null) {
                prepareDebugLaunch(debugLaunchArgs)
                return@launch
            }
            when (initialOnboardingComplete) {
                null -> {
                    val onboardingComplete = resolveSplashOnboardingComplete(
                        awaitOfflineData = { appGraph.appSessionCoordinator.awaitInitialOfflineData() },
                        readOnboardingComplete = { appGraph.appSessionCoordinator.hasCompletedOnboarding() },
                        hasAnyDevice = { appGraph.deviceStore.fetchDevices().isNotEmpty() },
                        onOfflineDataFailure = { error ->
                            appGraph.appLoggers.connectionLogger.warning(
                                "Initial offline data refresh failed on launch: ${error.message ?: error}",
                            )
                        },
                        timeoutMs = SPLASH_INIT_TIMEOUT_MS,
                    )
                    if (!onboardingComplete) {
                        seedOnboardingResumeBestEffort()
                    }
                    offlineDataReady = true
                    initialOnboardingComplete = onboardingComplete
                }
                false -> {
                    seedOnboardingResumeBestEffort()
                    offlineDataReady = true
                }
                true -> if (!offlineDataReady) {
                    suspendRunCatchingException {
                        withTimeoutOrNull(SPLASH_INIT_TIMEOUT_MS) {
                            appGraph.appSessionCoordinator.awaitInitialOfflineData()
                        }
                    }
                    offlineDataReady = true
                }
            }
        }
    }

    private suspend fun prepareDebugLaunch(args: DebugLaunchArgs) {
        suspendRunCatchingException {
            withTimeoutOrNull(SPLASH_INIT_TIMEOUT_MS) { appGraph.appSessionCoordinator.awaitInitialOfflineData() }
        }
        suspendRunCatchingException {
            appGraph.preferencesStore.putBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING, true)
        }
        appGraph.whatsNewStore.markShown()
        offlineDataReady = true
        initialOnboardingComplete = true
        runDebugLaunchActions(args)
    }

    private fun runDebugLaunchActions(args: DebugLaunchArgs) {
        appGraph.appScope.launch {
            args.wifiTarget?.let { wifiTarget ->
                suspendRunCatchingException {
                    appGraph.appSessionCoordinator.connectViaWiFi(wifiTarget.host, wifiTarget.port)
                }.onFailure { error ->
                    appGraph.appLoggers.connectionLogger.warning(
                        "Debug Wi-Fi launch connect to ${wifiTarget.host}:${wifiTarget.port} failed: " +
                            (error.message ?: error),
                    )
                }
            }
            args.route?.let { applyDebugLaunchRoute(it) }
        }
    }

    private suspend fun applyDebugLaunchRoute(route: LaunchRoute) {
        if (appGraph.radioTransport.radioId == null) {
            suspendRunCatchingException { appGraph.activePartitionTracker.refresh() }
        }
        val activeRadioId = appGraph.radioTransport.radioId
            ?: appGraph.activePartitionTracker.currentRadioId()
        val isDeviceConnected = appGraph.radioTransport.state.value.isConnected
        appGraph.navigationCoordinator.setActiveRadioId(activeRadioId)
        suspendRunCatchingException {
            appGraph.navigationCoordinator.applyLaunchRoute(
                route = route,
                activeRadioId = activeRadioId,
                fetchChannels = appGraph.conversationListStore::fetchChannels,
                fetchContacts = appGraph.contactStore::fetchContacts,
                fetchRoomSessions = appGraph.conversationListStore::fetchRoomMemberships,
                isDeviceConnected = isDeviceConnected,
                onWarning = { warning -> appGraph.appLoggers.connectionLogger.warning(warning) },
            )
        }.onFailure { error ->
            appGraph.appLoggers.connectionLogger.warning(
                "Debug launch route failed: ${error.message ?: error}",
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_HANDLED_INTENT_TOKEN, lastHandledIntentToken)
        initialOnboardingComplete?.let { outState.putBoolean(KEY_INITIAL_ONBOARDING_COMPLETE, it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        extractDebugLaunchArgs(intent, isDebuggable)?.let { args ->
            lifecycleScope.launch { prepareDebugLaunch(args) }
        }
        submitNavigationIntent(intent)
    }

    private fun submitNavigationIntent(intent: Intent?) {
        lastHandledIntentToken = intentNavigationToken(intent)
        deepLinkUrl(intent)?.let {
            appGraph.notificationActionsController.submitDeepLink(it)
            return
        }
        extractIncomingTextShare(intent, this)?.let { shared ->
            val shortcutId = extractIncomingDirectShareShortcutId(intent)
            if (shortcutId != null) {
                appGraph.notificationActionsController.submitDirectShare(shortcutId, shared)
            } else if (isMeshCoreDeepLinkText(shared)) {
                appGraph.notificationActionsController.submitDeepLink(shared.trim())
            } else {
                appGraph.navigationCoordinator.stageSharedText(shared)
            }
        }
    }

    internal fun intentNavigationToken(intent: Intent?): String? {
        deepLinkUrl(intent)?.let { url ->
            return listOf(intent?.action.orEmpty(), url).joinToString(separator = "|")
        }
        extractIncomingTextShare(intent, this)?.let { shared ->
            val shortcutId = extractIncomingDirectShareShortcutId(intent).orEmpty()
            return listOf(intent?.action.orEmpty(), shortcutId, shared).joinToString(separator = "|")
        }
        return null
    }

    override fun onDestroy() {
        appGraph.activityBridge.detach(this)
        super.onDestroy()
    }

    private suspend fun seedOnboardingResumeBestEffort() {
        suspendRunCatchingException {
            withTimeoutOrNull(SPLASH_INIT_TIMEOUT_MS) { seedOnboardingResume() }
        }
    }

    private suspend fun seedOnboardingResume() {
        permissions.awaitWarmup()
        val determined = permissions.state.value.determined
        val path = appGraph.appSessionCoordinator.suggestedOnboardingPath(
            locationPermissionDetermined = OnboardingPermission.LOCATION in determined,
            notificationPermissionDetermined = OnboardingPermission.NOTIFICATIONS in determined,
            bluetoothPermissionDetermined = OnboardingPermission.BLUETOOTH in determined,
            regionAlreadySet = appGraph.appSessionCoordinator.regionAlreadySet(),
        )
        appGraph.onboardingStateStore.seedResume(path)
    }

    private fun deepLinkUrl(intent: Intent?): String? {
        val raw = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.dataString ?: return null
        if (!raw.startsWith("meshcore://send")) return raw
        val extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
            ?: intent.getCharSequenceExtra("message.text")?.toString()?.takeIf { it.isNotBlank() }
            ?: intent.getCharSequenceExtra("text")?.toString()?.takeIf { it.isNotBlank() }
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.takeIf { it.isNotBlank() }
        return mergeSendMessageText(raw, extraText)
    }

    internal companion object {
        const val MILLIS_PER_SECOND = 1000L
        const val SPLASH_INIT_TIMEOUT_MS = 5_000L
        const val SPLASH_DEVICE_FALLBACK_TIMEOUT_MS = 1_500L
        const val KEY_HANDLED_INTENT_TOKEN = "one.meshcore.android.handled_intent_token"
        const val KEY_INITIAL_ONBOARDING_COMPLETE = "one.meshcore.android.initial_onboarding_complete"
    }
}

internal fun extractIncomingTextShare(intent: Intent?, context: Context? = null): String? {
    if (intent?.action != Intent.ACTION_SEND) return null
    if (intent.type?.startsWith("text/plain") != true) return null
    val extra = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
    if (extra != null) return extra
    val item = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return null
    val text = if (context != null) item.coerceToText(context) else item.text
    return text?.toString()?.takeIf { it.isNotBlank() }
}

internal fun extractIncomingDirectShareShortcutId(intent: Intent?): String? {
    if (intent?.action != Intent.ACTION_SEND) return null
    if (intent.type?.startsWith("text/plain") != true) return null
    return intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)?.takeIf { it.isNotBlank() }
}

internal fun isMeshCoreDeepLinkText(text: String): Boolean {
    val trimmed = text.trim()
    return trimmed.startsWith("meshcore://", ignoreCase = true) ||
        trimmed.startsWith("meshcoreone://", ignoreCase = true)
}

internal fun shouldSubmitNavigationIntent(
    intentToken: String?,
    lastHandledToken: String?,
    launchedFromHistory: Boolean,
): Boolean = !launchedFromHistory && intentToken != null && intentToken != lastHandledToken

internal suspend fun resolveSplashOnboardingComplete(
    awaitOfflineData: suspend () -> Unit,
    readOnboardingComplete: suspend () -> Boolean,
    hasAnyDevice: suspend () -> Boolean = { false },
    onOfflineDataFailure: (Throwable) -> Unit,
    timeoutMs: Long,
    fallbackTimeoutMs: Long = MainActivity.SPLASH_DEVICE_FALLBACK_TIMEOUT_MS,
): Boolean {
    suspendRunCatchingException {
        withTimeoutOrNull(timeoutMs) { awaitOfflineData() }
    }.onFailure(onOfflineDataFailure)
    val stored = suspendRunCatchingException {
        withTimeoutOrNull(timeoutMs) { readOnboardingComplete() }
    }.getOrNull()
    if (stored != null) return stored
    return suspendRunCatchingException {
        withTimeoutOrNull(fallbackTimeoutMs) { hasAnyDevice() } ?: false
    }.getOrDefault(false)
}
