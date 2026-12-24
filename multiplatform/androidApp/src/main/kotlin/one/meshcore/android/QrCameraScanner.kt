package one.meshcore.android

import android.util.Size
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.viewfinder.compose.MutableCoordinateTransformer
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BinaryBitmap
import com.google.zxing.ChecksumException
import com.google.zxing.DecodeHintType
import com.google.zxing.FormatException
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import one.meshcore.core.resources.R
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionController
import one.meshcore.ui.icons.AppIcons
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val ANALYSIS_TARGET_WIDTH = 1280
private const val ANALYSIS_TARGET_HEIGHT = 720
private val TORCH_BUTTON_PADDING = 16.dp
private val TORCH_MIN_TOUCH_TARGET = 48.dp

@Composable
fun QrCameraScanner(
    permissions: PermissionController,
    onDecoded: (String) -> Unit,
    onPermissionDenied: () -> Unit,
    onCameraUnavailable: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val permissionState by permissions.state.collectAsStateWithLifecycle()
    val granted = OnboardingPermission.CAMERA in permissionState.granted
    val determined = OnboardingPermission.CAMERA in permissionState.determined
    val latestOnPermissionDenied by rememberUpdatedState(onPermissionDenied)
    var requestDispatched by rememberSaveable { mutableStateOf(false) }
    var requestSettled by remember(permissions) { mutableStateOf(false) }

    LaunchedEffect(permissions) {
        permissions.awaitWarmup()
        permissions.refresh()
        val current = permissions.state.value
        if (OnboardingPermission.CAMERA !in current.granted &&
            OnboardingPermission.CAMERA !in current.determined &&
            !requestDispatched
        ) {
            requestDispatched = true
            permissions.request(OnboardingPermission.CAMERA)
        }
        requestSettled = true
    }
    LaunchedEffect(requestSettled, determined, granted) {
        if (requestSettled && determined && !granted) latestOnPermissionDenied()
    }

    if (granted) CameraPreview(onDecoded = onDecoded, onCameraUnavailable = onCameraUnavailable, modifier = modifier)
}

@Composable
private fun CameraPreview(
    onDecoded: (String) -> Unit,
    onCameraUnavailable: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnDecoded by rememberUpdatedState(onDecoded)
    val latestOnCameraUnavailable by rememberUpdatedState(onCameraUnavailable)
    var surfaceRequest by remember { mutableStateOf<SurfaceRequest?>(null) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var torchEnabled by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val active = AtomicBoolean(true)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val analyzer = QrCodeAnalyzer { decoded ->
            if (!active.get()) return@QrCodeAnalyzer
            mainExecutor.execute {
                if (active.get()) latestOnDecoded(decoded)
            }
        }
        val preview = Preview.Builder().build().apply {
            setSurfaceProvider(mainExecutor) { request ->
                if (active.get()) {
                    surfaceRequest = request
                } else {
                    request.willNotProvideSurface()
                }
            }
        }
        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(ANALYSIS_TARGET_WIDTH, ANALYSIS_TARGET_HEIGHT),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                ),
            )
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor, analyzer)
        var cameraProvider: ProcessCameraProvider? = null
        var cancelFuture: (() -> Unit)? = null
        val reportUnavailable = {
            if (active.compareAndSet(true, false)) latestOnCameraUnavailable()
        }
        runCatching { ProcessCameraProvider.getInstance(context.applicationContext) }
            .onSuccess { future ->
                cancelFuture = { future.cancel(false) }
                future.addListener({
                    if (!active.get()) return@addListener
                    if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.INITIALIZED)) {
                        return@addListener
                    }
                    runCatching {
                        val provider = future.get()
                        if (!active.get()) return@addListener
                        cameraProvider = provider
                        val selector = when {
                            provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) ->
                                CameraSelector.DEFAULT_BACK_CAMERA
                            provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) ->
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            else -> null
                        }
                        if (selector != null) {
                            provider.unbind(preview, analysis)
                            boundCamera = provider.bindToLifecycle(
                                lifecycleOwner,
                                selector,
                                preview,
                                analysis,
                            )
                        } else {
                            reportUnavailable()
                        }
                    }.onFailure { reportUnavailable() }
                }, mainExecutor)
            }
            .onFailure { reportUnavailable() }
        onDispose {
            active.set(false)
            cancelFuture?.invoke()
            torchEnabled = false
            boundCamera = null
            surfaceRequest = null
            analysis.clearAnalyzer()
            runCatching { cameraProvider?.unbind(preview, analysis) }
            analysisExecutor.shutdownNow()
        }
    }

    val coordinateTransformer = remember { MutableCoordinateTransformer() }
    val activeSurfaceRequest = surfaceRequest
    Box(modifier = modifier.fillMaxSize()) {
        if (activeSurfaceRequest != null) {
            CameraXViewfinder(
                surfaceRequest = activeSurfaceRequest,
                coordinateTransformer = coordinateTransformer,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(boundCamera, activeSurfaceRequest) {
                        detectTapGestures { offset ->
                            val camera = boundCamera ?: return@detectTapGestures
                            with(coordinateTransformer) {
                                val transformed = offset.transform()
                                val resolution = activeSurfaceRequest.resolution
                                val factory = SurfaceOrientedMeteringPointFactory(
                                    resolution.width.toFloat(),
                                    resolution.height.toFloat(),
                                )
                                val point = factory.createPoint(transformed.x, transformed.y)
                                val action = FocusMeteringAction.Builder(point).build()
                                camera.cameraControl.startFocusAndMetering(action)
                            }
                        }
                    },
            )
        }
        val hasFlash = boundCamera?.cameraInfo?.hasFlashUnit() == true
        if (hasFlash) {
            FilledTonalIconButton(
                onClick = {
                    val next = !torchEnabled
                    torchEnabled = next
                    boundCamera?.cameraControl?.enableTorch(next)
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(TORCH_BUTTON_PADDING)
                    .sizeIn(minWidth = TORCH_MIN_TOUCH_TARGET, minHeight = TORCH_MIN_TOUCH_TARGET),
            ) {
                Icon(
                    painter = painterResource(AppIcons.Bolt),
                    contentDescription = stringResource(
                        if (torchEnabled) {
                            R.string.android_qr_torch_turn_off
                        } else {
                            R.string.android_qr_torch_turn_on
                        },
                    ),
                )
            }
        }
    }
}

internal class QrCodeAnalyzer(private val onDecoded: (String) -> Unit) : ImageAnalysis.Analyzer {
    private val reader = QRCodeReader()
    private var yBuffer = ByteArray(0)

    override fun analyze(imageProxy: ImageProxy) {
        try {
            val width = imageProxy.width
            val height = imageProxy.height
            val plane = imageProxy.planes.firstOrNull() ?: return
            val yBytes = extractLuminance(plane, width, height) ?: return
            val source = PlanarYUVLuminanceSource(
                yBytes,
                width,
                height,
                0,
                0,
                width,
                height,
                false,
            )
            val decoded = decodeOrNull(BinaryBitmap(HybridBinarizer(source)))
                ?: decodeOrNull(BinaryBitmap(GlobalHistogramBinarizer(source)))
            if (decoded != null) onDecoded(decoded)
        } finally {
            imageProxy.close()
        }
    }

    internal fun extractLuminance(plane: ImageProxy.PlaneProxy, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0) return null
        val rowStride = plane.rowStride
        if (rowStride < width) return null
        val buffer = plane.buffer
        buffer.rewind()
        val requiredBufferBytes = (height - 1).toLong() * rowStride.toLong() + width.toLong()
        if (requiredBufferBytes > buffer.remaining().toLong()) return null
        val requiredSize = width * height
        if (yBuffer.size < requiredSize) {
            yBuffer = ByteArray(requiredSize)
        }
        if (rowStride == width) {
            buffer.get(yBuffer, 0, requiredSize)
        } else {
            var dstOffset = 0
            for (row in 0 until height) {
                buffer.position(row * rowStride)
                buffer.get(yBuffer, dstOffset, width)
                dstOffset += width
            }
        }
        return yBuffer
    }

    private fun decodeOrNull(bitmap: BinaryBitmap): String? = try {
        reader.decode(bitmap, DECODE_HINTS).text
    } catch (_: NotFoundException) {
        null
    } catch (_: ChecksumException) {
        null
    } catch (_: FormatException) {
        null
    } finally {
        reader.reset()
    }

    private companion object {
        val DECODE_HINTS: Map<DecodeHintType, Any> = mapOf(DecodeHintType.ALSO_INVERTED to true)
    }
}
