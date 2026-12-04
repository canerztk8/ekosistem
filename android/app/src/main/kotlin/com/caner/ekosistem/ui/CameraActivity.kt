@file:OptIn(ExperimentalMaterial3Api::class)

package com.caner.ekosistem.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.Container
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.R
import com.caner.ekosistem.core.Discovery
import android.graphics.Bitmap
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.geometry.Size as DrawSize
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.style.TextOverflow
import com.caner.ekosistem.core.scan.Filters
import com.caner.ekosistem.core.scan.moveCorner
import com.caner.ekosistem.core.scan.EdgeDetector
import com.caner.ekosistem.core.scan.Pt
import com.caner.ekosistem.core.scan.Quad
import com.caner.ekosistem.core.scan.ScanDocument
import com.caner.ekosistem.core.scan.ScanFilter
import com.caner.ekosistem.core.scan.ScanPage
import com.caner.ekosistem.core.scan.ScanStore
import com.caner.ekosistem.core.scan.mapQuadToView
import com.caner.ekosistem.scan.PageRenderer
import com.caner.ekosistem.scan.ScanSaver
import com.caner.ekosistem.scan.SessionPage
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.roundToInt

/** Uygulama içi kamera: fotoğraf (çek → onayla → gönder) ya da belge tarama akışı. */
class CameraActivity : ComponentActivity() {
    private val container get() = (application as EkosistemApp).container
    private var discovery: Discovery? = null
    private val main = Handler(Looper.getMainLooper())

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Çekim sırasında ekran kapanmasın.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val mode = if (intent.getStringExtra(EXTRA_MODE) == MODE_SCAN) CameraMode.SCAN else CameraMode.PHOTO
        setContent {
            var hasPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
                )
            }
            val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasPermission = it }
            EkosistemTheme {
                CameraFlow(container, mode, hasPermission, { request.launch(Manifest.permission.CAMERA) }) { finish() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val d = Discovery(
            context = this,
            identity = container.identity,
            httpsPort = container.receivePort,
            peers = container.peers,
            onFound = { device -> main.post { container.upsertDevice(device) } },
            onLost = { device -> main.post { container.removeDevice(device.id) } },
            registerService = !container.backgroundReceiving(),
        )
        discovery = d
        d.start()
    }

    override fun onStop() {
        super.onStop()
        discovery?.stop()
        discovery = null
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_PHOTO = "photo"
        const val MODE_SCAN = "scan"

        fun start(context: Context, mode: String) {
            context.startActivity(Intent(context, CameraActivity::class.java).putExtra(EXTRA_MODE, mode))
        }
    }
}

enum class CameraMode { PHOTO, SCAN }

/** Akışın adımları: çekim → (fotoğraf) onay / (tarama) düzenleme → gözden geçirme. */
private sealed interface Step {
    data object Capture : Step
    data class PhotoConfirm(val file: File) : Step
    data class Edit(val index: Int) : Step
    data object Review : Step
}

@Composable
fun CameraFlow(
    container: Container,
    mode: CameraMode,
    hasPermission: Boolean,
    requestPermission: () -> Unit,
    onFinish: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    var step by remember { mutableStateOf<Step>(Step.Capture) }
    val pages = remember { mutableStateListOf<SessionPage>() }
    var busy by remember { mutableStateOf(false) }
    // Seçili kamera (arka/ön); çekim ekranından başka bir adıma geçilip dönülse de korunur.
    var lensFacing by rememberSaveable { mutableStateOf(CameraSelector.LENS_FACING_BACK) }

    fun discardPages() {
        pages.forEach { it.original.delete() }
        pages.clear()
    }

    BackHandler {
        when (val s = step) {
            is Step.PhotoConfirm -> {
                s.file.delete()
                step = Step.Capture
            }
            is Step.Edit, Step.Review -> step = Step.Capture
            Step.Capture -> {
                discardPages()
                onFinish()
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        when (val s = step) {
            Step.Capture -> CaptureScreen(
                mode = mode,
                lensFacing = lensFacing,
                onLensFacingChange = { lensFacing = it },
                hasPermission = hasPermission,
                requestPermission = requestPermission,
                busy = busy,
                pageCount = pages.size,
                snackbar = snackbar,
                onPhoto = { step = Step.PhotoConfirm(it) },
                onPage = {
                    pages.add(it)
                    step = Step.Edit(pages.lastIndex)
                },
                onBusy = { busy = it },
            )
            is Step.PhotoConfirm -> PhotoConfirmScreen(
                container = container,
                file = s.file,
                onRetake = {
                    s.file.delete()
                    step = Step.Capture
                },
                onDone = onFinish,
            )
            is Step.Edit -> ScanEditScreen(
                page = pages[s.index],
                onBack = { step = Step.Capture },
                onRetake = {
                    pages.removeAt(s.index).original.delete()
                    step = Step.Capture
                },
                onDone = { step = Step.Review },
            )
            Step.Review -> ScanReviewScreen(
                container = container,
                pages = pages,
                snackbar = snackbar,
                onBack = { step = Step.Capture },
                onEdit = { step = Step.Edit(it) },
                onDiscard = {
                    discardPages()
                    onFinish()
                },
                onSaved = onFinish,
            )
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

// ---- çekim ----

private class CameraHandle {
    var view: PreviewView? = null
    var capture: ImageCapture? = null
    var control: CameraControl? = null

    /** Cihazın ön/arka kamerası var mı; ön kamerada flaş genellikle yoktur. Bağlamadan sonra geçerlidir. */
    var frontAvailable = false
    var backAvailable = false
    var hasFlash = false

    /** Döndürülmemiş kameranın karesini dikey yapmak için gereken saat yönü dönüş (0, 90, 180, 270). */
    @Volatile
    var uprightRotation = 0
}

/**
 * Canlı kenar tespitinin sonucu: analiz karesindeki köşeler (normalleştirilmiş) ve kare bilgisi.
 * `mirrored`: önizleme bu karede yatay aynalanıyor (ön kamera); çizim de öyle çevrilir.
 */
private class LiveFrame(val quad: Quad?, val width: Int, val height: Int, val rotation: Int, val mirrored: Boolean)

@Composable
private fun CaptureScreen(
    mode: CameraMode,
    lensFacing: Int,
    onLensFacingChange: (Int) -> Unit,
    hasPermission: Boolean,
    requestPermission: () -> Unit,
    busy: Boolean,
    pageCount: Int,
    snackbar: SnackbarHostState,
    onPhoto: (File) -> Unit,
    onPage: (SessionPage) -> Unit,
    onBusy: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    val handle = remember { CameraHandle() }
    val live = remember { mutableStateOf<LiveFrame?>(null) }
    val viewSize = remember { mutableStateOf(IntSize.Zero) }
    // Kamera bağlı mı: geçiş sırasında ve bağlanma hatasında kapalıdır, çekim düğmeleri bunu bekler.
    var bound by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val captureExecutor = remember { Executors.newSingleThreadExecutor() }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    fun fail(message: String) {
        scope.launch { snackbar.showSnackbar(context.getString(R.string.camera_failed, message)) }
    }

    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        onBusy(true)
        scope.launch {
            val page = withContext(Dispatchers.Default) { runCatching { importImage(context, uri) } }
            onBusy(false)
            page.fold(onSuccess = onPage, onFailure = { fail(it.message ?: it.javaClass.simpleName) })
        }
    }

    fun shoot() {
        val capture = handle.capture ?: return
        onBusy(true)
        // Her iki modda da kare bellekte ve döndürülmemiş alınır (bkz. bindCamera); dönüşü kendimiz uygularız.
        // Dosyaya yazdıran çekim dönüşü kameranın EXIF'ine bırakır; bazı telefonlarda fotoğraf baş aşağı kaydedilir.
        capture.takePicture(
            captureExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val jpeg = image.use { proxy ->
                        val buffer = proxy.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    }
                    val rotation = handle.uprightRotation
                    if (mode == CameraMode.PHOTO) {
                        val file = File(File(context.cacheDir, "camera").apply { mkdirs() }, PageRenderer.photoFileName(System.currentTimeMillis()))
                        val saved = runCatching {
                            file.writeBytes(PageRenderer.normalizeCapture(jpeg, PageRenderer.PHOTO_LONG_SIDE, rotation))
                        }.onFailure { file.delete() }
                        mainExecutor.execute {
                            onBusy(false)
                            saved.fold(onSuccess = { onPhoto(file) }, onFailure = { fail(it.message ?: it.javaClass.simpleName) })
                        }
                    } else {
                        val page = runCatching { processScanCapture(context.cacheDir, jpeg, rotation) }
                        mainExecutor.execute {
                            onBusy(false)
                            page.fold(onSuccess = onPage, onFailure = { fail(it.message ?: it.javaClass.simpleName) })
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    mainExecutor.execute {
                        onBusy(false)
                        fail(exception.message ?: exception.javaClass.simpleName)
                    }
                }
            },
        )
    }

    if (!hasPermission) {
        CameraPermissionPane(requestPermission)
        return
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    handle.view = this
                }
            },
            modifier = Modifier.fillMaxSize().onSizeChanged { viewSize.value = it },
        )
        // Kamera ya da mod değişince yeniden bağlanır; bağlı olana dek çekim düğmeleri bekler.
        LaunchedEffect(mode, lensFacing) {
            bound = false
            cameraError = null
            try {
                bindCamera(context, lifecycleOwner, handle, mode, lensFacing, analysisExecutor) { live.value = it }
                bound = true
            } catch (e: Exception) {
                cameraError = e.message ?: e.javaClass.simpleName
            }
        }
        DisposableEffect(Unit) {
            onDispose {
                runCatching { ProcessCameraProvider.getInstance(context).get().unbindAll() }
                captureExecutor.shutdown()
                analysisExecutor.shutdown()
            }
        }

        if (mode == CameraMode.SCAN) {
            live.value?.let { frame -> frame.quad?.let { quad -> QuadOverlay(quad, frame, viewSize.value) } }
        }

        cameraError?.let { message ->
            Text(
                stringResource(R.string.camera_failed, message),
                color = Color.White,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
        }

        // Üst şerit: ipucu ve şu ana kadar eklenen sayfa sayısı; sağda ön/arka kamera geçişi.
        Row(
            modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().padding(top = 56.dp, start = 16.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                if (mode == CameraMode.SCAN) {
                    Text(stringResource(R.string.scan_hint), color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    if (pageCount > 0) {
                        Text(
                            stringResource(R.string.scan_pages_so_far, pageCount),
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
            // Tek kameralı cihazlarda düğme gösterilmez.
            if (handle.frontAvailable && handle.backAvailable) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        // Yeni kameranın flaşı kapalı başlar.
                        torchOn = false
                        onLensFacingChange(
                            if (lensFacing == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK,
                        )
                    },
                ) {
                    Text(stringResource(R.string.flip_camera), color = Color.White)
                }
            }
        }

        // Alt denetimler: galeri / deklanşör / flaş. Yan yuvalar eşit pay alır, deklanşör tam ortada kalır.
        Row(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                if (mode == CameraMode.SCAN) {
                    TextButton(onClick = { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                        Text(stringResource(R.string.gallery), color = Color.White)
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(5.dp, Color.White, CircleShape)
                    .clickable(enabled = !busy && bound) { shoot() },
            )
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                TextButton(
                    enabled = bound && handle.hasFlash,
                    onClick = {
                        torchOn = !torchOn
                        handle.control?.enableTorch(torchOn)
                    },
                ) {
                    Text(stringResource(if (torchOn) R.string.torch_off else R.string.torch_on), color = Color.White)
                }
            }
        }
        if (busy) CircularProgressIndicator(Modifier.align(Alignment.Center).size(48.dp), color = Color.White)
    }
}

@Composable
private fun CameraPermissionPane(requestPermission: () -> Unit) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.camera_permission_rationale), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(16.dp))
        Button(onClick = requestPermission) { Text(stringResource(R.string.camera_allow)) }
        TextButton(onClick = {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
            )
        }) { Text(stringResource(R.string.open_settings)) }
    }
}

/** Canlı kenar çizgisi: analiz karesindeki köşeler önizlemenin FILL_CENTER görüntüsüne taşınır. */
@Composable
private fun QuadOverlay(quad: Quad, frame: LiveFrame, view: IntSize) {
    if (view == IntSize.Zero || frame.width == 0 || frame.height == 0) return
    val mapped = mapQuadToView(quad, frame.width, frame.height, frame.rotation, view.width.toFloat(), view.height.toFloat())
    // Ön kamerada önizleme ortadan yatay aynalanır; köşeler de aynı eksende çevrilir.
    val shown = if (frame.mirrored) {
        fun flip(p: Pt) = Pt(view.width - p.x, p.y)
        Quad(flip(mapped.tl), flip(mapped.tr), flip(mapped.br), flip(mapped.bl))
    } else {
        mapped
    }
    Canvas(Modifier.fillMaxSize()) {
        val path = Path().apply {
            moveTo(shown.tl.x, shown.tl.y)
            lineTo(shown.tr.x, shown.tr.y)
            lineTo(shown.br.x, shown.br.y)
            lineTo(shown.bl.x, shown.bl.y)
            close()
        }
        drawPath(path, Color.White, style = Stroke(width = 3.dp.toPx()))
        for (p in shown.points) drawCircle(Color.White, radius = 5.dp.toPx(), center = Offset(p.x, p.y))
    }
}

/** Kamera kullanım durumlarını etkinliğe bağlar. Tarama modunda düşük çözünürlüklü analiz de eklenir. */
private suspend fun bindCamera(
    context: Context,
    owner: LifecycleOwner,
    handle: CameraHandle,
    mode: CameraMode,
    lensFacing: Int,
    analysisExecutor: Executor,
    onFrame: (LiveFrame) -> Unit,
) {
    val provider = ProcessCameraProvider.getInstance(context).await()
    handle.frontAvailable = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
    handle.backAvailable = provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
    val preview = Preview.Builder().build().also { it.surfaceProvider = handle.view?.surfaceProvider }
    val selector = if (mode == CameraMode.SCAN) {
        // Taramada dikey, yüksek çözünürlüklü kare: A4 sayfası için ~6 MP üstü.
        ResolutionSelector.Builder()
            .setResolutionStrategy(ResolutionStrategy(Size(1920, 2560), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()
    } else {
        ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
    }
    val capture = ImageCapture.Builder()
        .setResolutionSelector(selector)
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        .build()
    handle.capture = capture
    val analysis = if (mode == CameraMode.SCAN) {
        ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build(),
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            // Ön kameranın önizlemesi CameraX tarafından aynalanır; analiz karesi aynalanmaz, çizimde çevrilir.
            .also { it.setAnalyzer(analysisExecutor) { proxy -> onFrame(analyzeFrame(proxy, lensFacing == CameraSelector.LENS_FACING_FRONT)) } }
    } else {
        null
    }
    provider.unbindAll()
    val useCases = listOfNotNull<UseCase>(preview, capture, analysis)
    val camera = provider.bindToLifecycle(owner, CameraSelector.Builder().requireLensFacing(lensFacing).build(), *useCases.toTypedArray())
    handle.control = camera.cameraControl
    handle.hasFlash = camera.cameraInfo.hasFlashUnit()
    // Kameradan döndürülmemiş kare istenir: hedef dönüş, algılayıcı dönüşünün sıfır kaldığı yön seçilir;
    // böylece CameraX donanımdan JPEG'i döndürmesini istemez (bazı telefonlarda bu döndürme yanlıştır) ve
    // dönüşü çekimde kendimiz uygularız. Etkinlik dikey kilitlidir; dik görünüm `ROTATION_0` yönüne göredir.
    capture.targetRotation = (Surface.ROTATION_0..Surface.ROTATION_270).first { camera.cameraInfo.getSensorRotationDegrees(it) == 0 }
    handle.uprightRotation = camera.cameraInfo.getSensorRotationDegrees(Surface.ROTATION_0)
}

/** Analiz karesinin parlaklık kanalını kenar tespitine verir; köşe bulunamazsa boş kare yayınlanır (çizgi silinir). */
private fun analyzeFrame(image: ImageProxy, mirrored: Boolean): LiveFrame = try {
    image.use { proxy ->
        val plane = proxy.planes[0]
        val buffer = plane.buffer
        val width = proxy.width
        val height = proxy.height
        val rowStride = plane.rowStride
        // Canlı çizimde kare iki kat küçültülür (her ikinci piksel): algılayıcı telefonda tam çözünürlükte
        // yavaş kalır; asıl kırpma çekimden sonra 480 piksellik karede yapılır.
        val step = if (maxOf(width, height) > 400) 2 else 1
        val smallWidth = (width + step - 1) / step
        val smallHeight = (height + step - 1) / step
        val pixels = IntArray(smallWidth * smallHeight)
        for (y in 0 until smallHeight) {
            val rowStart = y * step * rowStride
            for (x in 0 until smallWidth) {
                val v = buffer.get(rowStart + x * step).toInt() and 0xFF
                pixels[y * smallWidth + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        LiveFrame(EdgeDetector.detect(pixels, smallWidth, smallHeight), smallWidth, smallHeight, proxy.imageInfo.rotationDegrees, mirrored)
    }
} catch (e: Exception) {
    LiveFrame(null, 0, 0, 0, false)
}

/** Taranmış çekimi işler: döndür, 2400 piksele küçült, önbelleğe yaz, kenarları bul. */
private fun processScanCapture(cacheDir: File, jpeg: ByteArray, rotation: Int): SessionPage =
    writeScanPage(cacheDir, PageRenderer.normalizeCapture(jpeg, PageRenderer.ORIGINAL_LONG_SIDE, rotation))

/** Galeriden seçilen görüntüyü tarama sayfası olarak hazırlar; dönüşünü EXIF'inden alır. */
private fun importImage(context: Context, uri: Uri): SessionPage {
    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException("cannot read image")
    return writeScanPage(context.cacheDir, PageRenderer.normalizeCapture(bytes, PageRenderer.ORIGINAL_LONG_SIDE, PageRenderer.exifRotation(bytes)))
}

private fun writeScanPage(cacheDir: File, normalizedJpeg: ByteArray): SessionPage {
    val file = File(File(cacheDir, "scans").apply { mkdirs() }, ScanStore.newId() + ".jpg")
    file.writeBytes(normalizedJpeg)
    val small = PageRenderer.decodeSampled(file, 480)
    val quad = try {
        val pixels = IntArray(small.width * small.height)
        small.getPixels(pixels, 0, small.width, 0, 0, small.width, small.height)
        EdgeDetector.detect(pixels, small.width, small.height)
    } finally {
        small.recycle()
    }
    return SessionPage(file, 0, quad, ScanFilter.ORIGINAL)
}

private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
    addListener(
        {
            try {
                cont.resume(get())
            } catch (e: Exception) {
                cont.resumeWithException(e)
            }
        },
        { it.run() },
    )
    cont.invokeOnCancellation { cancel(false) }
}

// ---- fotoğraf onayı ----

@Composable
private fun PhotoConfirmScreen(container: Container, file: File, onRetake: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) { PageRenderer.decodeSampled(file, 1600).asImageBitmap() }
    }
    val devices by container.devices.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        }
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                if (sending) {
                    UploadStatus(container, onDone = onDone, onClose = { sending = false })
                } else {
                    Text(stringResource(R.string.photo_confirm_hint), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(onClick = onRetake, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.retake)) }
                        Button(
                            onClick = {
                                val target = singlePairedDevice(devices)
                                if (target != null) {
                                    sending = true
                                    sendFile(context, target, file, file.name, "image/jpeg", deleteAfter = true)
                                } else {
                                    picking = true
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.send_photo)) }
                    }
                }
            }
        }
    }
    if (picking) {
        PickDeviceDialog(
            container,
            onPicked = { device ->
                picking = false
                sending = true
                sendFile(context, device, file, file.name, "image/jpeg", deleteAfter = true)
            },
            onDismiss = { picking = false },
        )
    }
}

// ---- sayfa düzenleme ----

/** Efekt şeridindeki küçük resimlerin uzun kenarı (piksel). */
private const val STRIP_LONG_SIDE = 160

/**
 * Döndürülmüş ama kırpılmamış görüntü üzerinde dört köşe sürüklenir; efektler, her birinin küçük
 * resmini gösteren kaydırılabilir şeritten seçilir ve sonucu önizlemede görülür.
 */
@Composable
private fun ScanEditScreen(page: SessionPage, onBack: () -> Unit, onRetake: () -> Unit, onDone: () -> Unit) {
    var quad by remember { mutableStateOf(page.corners ?: Quad.FULL) }
    var version by remember { mutableStateOf(0) }
    var filterVersion by remember { mutableStateOf(0) }
    var showResult by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(true) }
    var display by remember { mutableStateOf<ImageBitmap?>(null) }
    var result by remember { mutableStateOf<ImageBitmap?>(null) }
    val boxSize = remember { mutableStateOf(IntSize.Zero) }
    val displaySize = remember { mutableStateOf(IntSize.Zero) }
    var dragging by remember { mutableStateOf<Int?>(null) }
    var stripVersion by remember { mutableStateOf(0) }

    fun commit() {
        page.corners = quad
    }

    LaunchedEffect(version) {
        working = true
        display = null
        val rendered = withContext(Dispatchers.Default) {
            PageRenderer.render(page.model(), page.original, 1400, crop = false, applyFilter = false).asImageBitmap()
        }
        displaySize.value = IntSize(rendered.width, rendered.height)
        display = rendered
        working = false
    }
    LaunchedEffect(showResult, filterVersion, version) {
        if (showResult) {
            working = true
            result = withContext(Dispatchers.Default) { PageRenderer.render(page.model(), page.original, 1200).asImageBitmap() }
            working = false
        } else {
            result = null
        }
    }
    // Şeritteki küçük resimler: kırpılmış sayfa her efektyle bir kez işlenir; köşe ya da dönüş değişince yenilenir.
    val thumbs by produceState<Map<ScanFilter, ImageBitmap>>(emptyMap(), stripVersion, version) {
        value = withContext(Dispatchers.Default) {
            val base = PageRenderer.render(page.model(), page.original, STRIP_LONG_SIDE, crop = true, applyFilter = false)
            try {
                val w = base.width
                val h = base.height
                val px = IntArray(w * h)
                base.getPixels(px, 0, w, 0, 0, w, h)
                ScanFilter.entries.associateWith { f ->
                    Bitmap.createBitmap(Filters.apply(f, px, w, h), w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
                }
            } finally {
                base.recycle()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (showResult) R.string.scan_preview_title else R.string.scan_edit_title)) },
                navigationIcon = { TextButton(onClick = { commit(); onBack() }) { Text(stringResource(R.string.back)) } },
                actions = {
                    if (!showResult) {
                        TextButton(onClick = {
                            page.rotation = (page.rotation + 90) % 360
                            quad = quad.rotated90()
                            commit()
                            version++
                        }) { Text(stringResource(R.string.rotate)) }
                    }
                },
            )
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth()) {
                FilterStrip(thumbs, page.filter, showResult) { filter ->
                    page.filter = filter
                    showResult = true
                    filterVersion++
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val tight = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    TextButton(onClick = onRetake, modifier = Modifier.weight(1f), contentPadding = tight) {
                        Text(stringResource(R.string.retake), maxLines = 1)
                    }
                    if (!showResult) {
                        Button(onClick = { commit(); showResult = true }, modifier = Modifier.weight(1f), contentPadding = tight) {
                            Text(stringResource(R.string.scan_apply), maxLines = 1)
                        }
                    } else {
                        TextButton(onClick = { showResult = false }, modifier = Modifier.weight(1f), contentPadding = tight) {
                            Text(stringResource(R.string.scan_adjust), maxLines = 1)
                        }
                    }
                    Button(onClick = { commit(); onDone() }, enabled = !working, modifier = Modifier.weight(1f), contentPadding = tight) {
                        Text(stringResource(R.string.scan_page_done), maxLines = 1)
                    }
                }
            }
        },
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).background(Color.Black).onSizeChanged { boxSize.value = it },
            contentAlignment = Alignment.Center,
        ) {
            val shown = if (showResult) result else display
            shown?.let { bmp ->
                Image(bmp, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                val box = boxSize.value
                val img = displaySize.value
                if (!showResult && box != IntSize.Zero && img != IntSize.Zero) {
                    CornerEditor(quad, bmp, box, img, dragging, onDragging = {
                        // Köşe bırakılınca efekt küçük resimleri yeni kırpma bölgesiyle yenilenir.
                        if (it == null && dragging != null) stripVersion++
                        dragging = it
                    }) { moved ->
                        // Sürükleme sırasında köşe parmağı izler; geçersiz konumlar (iç bükeylik) Geometry'de reddedilir.
                        quad = moved
                        commit()
                    }
                    Text(
                        stringResource(R.string.scan_drag_hint),
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                    )
                }
            }
            if (working) CircularProgressIndicator()
        }
    }
}

/** Efekt şeridi: her efektin kırpılmış sayfadaki küçük resmi ve adı; seçili olan vurgulanır. */
@Composable
private fun FilterStrip(
    thumbs: Map<ScanFilter, ImageBitmap>,
    selected: ScanFilter,
    highlight: Boolean,
    onPick: (ScanFilter) -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(10.dp)
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        items(ScanFilter.entries) { filter ->
            val isOn = highlight && filter == selected
            Column(
                modifier = Modifier
                    .width(68.dp)
                    .clip(shape)
                    .background(if (isOn) accent.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceVariant)
                    .border(2.dp, if (isOn) accent else Color.Transparent, shape)
                    .clickable { onPick(filter) }
                    .padding(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.fillMaxWidth().height(76.dp).clip(RoundedCornerShape(7.dp)).background(Color.DarkGray)) {
                    thumbs[filter]?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                }
                Text(
                    filterLabel(filter),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/**
 * Kırpma düzenleyicisi: çizgiler ve köşe tutamaçları tuvalde çizilir; dokunma, görüntünün tamamını
 * kaplayan tek bir yüzeyde karşılanır (tutamaç kendisi hareket ettiği için ayrı düğümlere bölünmez).
 * Sürükleme başlarken parmağa en yakın köşe seçilir; sürükleme sırasında o köşenin çevresi büyütülmüş
 * olarak üstte gösterilir.
 */
@Composable
private fun CornerEditor(
    quad: Quad,
    display: ImageBitmap,
    box: IntSize,
    img: IntSize,
    dragging: Int?,
    onDragging: (Int?) -> Unit,
    onMove: (Quad) -> Unit,
) {
    // Görüntü Fit ile ortalanır; normalleştirilmiş köşeleri kutu koordinatına çevirir.
    fun screen(p: Pt): Offset {
        val scale = min(box.width.toFloat() / img.width, box.height.toFloat() / img.height)
        return Offset((box.width - img.width * scale) / 2f + p.x * img.width * scale, (box.height - img.height * scale) / 2f + p.y * img.height * scale)
    }
    val pts = quad.points.map(::screen)
    // Dokunma dinleyicisi yalnız kutu boyutu değişince yeniden başlar; güncel köşeler buradan okunur.
    val latestQuad by rememberUpdatedState(quad)

    Canvas(Modifier.fillMaxSize()) {
        val path = Path().apply {
            moveTo(pts[0].x, pts[0].y)
            lineTo(pts[1].x, pts[1].y)
            lineTo(pts[2].x, pts[2].y)
            lineTo(pts[3].x, pts[3].y)
            close()
        }
        val dim = Path().apply {
            addRect(Rect(0f, 0f, size.width, size.height))
            addPath(path)
            fillType = PathFillType.EvenOdd
        }
        drawPath(dim, Color(0x88000000))
        drawPath(path, Color(0xFF4CAF50), style = Stroke(width = 2.dp.toPx()))
        pts.forEachIndexed { i, c ->
            val radius = (if (i == dragging) 16 else 11).dp.toPx()
            drawCircle(Color(0xFF4CAF50), radius = radius, center = c)
            drawCircle(Color.White, radius = radius, center = c, style = Stroke(width = 2.dp.toPx()))
        }

        // Büyüteç: sürüklenen köşenin çevresi (görüntüde ±45 piksel) üstte büyütülmüş olarak çizilir.
        val index = dragging
        if (index != null) {
            val scale = min(box.width.toFloat() / img.width, box.height.toFloat() / img.height)
            val cx = ((pts[index].x - screen(Pt(0f, 0f)).x) / scale).coerceIn(0f, display.width.toFloat())
            val cy = ((pts[index].y - screen(Pt(0f, 0f)).y) / scale).coerceIn(0f, display.height.toFloat())
            val half = 45
            val side = min(half * 2, min(display.width, display.height))
            val sx = (cx.toInt() - side / 2).coerceIn(0, display.width - side)
            val sy = (cy.toInt() - side / 2).coerceIn(0, display.height - side)
            val loupe = 120.dp.roundToPx()
            val zoom = loupe.toFloat() / side
            val dst = IntOffset((size.width - loupe).roundToInt() / 2, 12.dp.roundToPx())
            val origin = Offset(dst.x.toFloat(), dst.y.toFloat())
            val loupeSize = DrawSize(loupe.toFloat(), loupe.toFloat())
            val circle = Path().apply { addOval(Rect(origin, loupeSize)) }
            clipPath(circle) {
                drawRect(Color(0xEE202020), topLeft = origin, size = loupeSize)
                drawImage(
                    image = display,
                    srcOffset = IntOffset(sx, sy),
                    srcSize = IntSize(side, side),
                    dstOffset = dst,
                    dstSize = IntSize(loupe, loupe),
                )
                // Köşenin büyüteçteki yeri: nişan işareti.
                val marker = Offset(origin.x + (cx - sx) * zoom, origin.y + (cy - sy) * zoom)
                drawLine(Color(0xFF4CAF50), marker - Offset(14f, 0f), marker + Offset(14f, 0f), strokeWidth = 2.dp.toPx())
                drawLine(Color(0xFF4CAF50), marker - Offset(0f, 14f), marker + Offset(0f, 14f), strokeWidth = 2.dp.toPx())
            }
            drawCircle(Color.White, radius = loupe / 2f, center = Offset(origin.x + loupe / 2f, origin.y + loupe / 2f), style = Stroke(width = 2.dp.toPx()))
        }
    }

    val touch = with(LocalDensity.current) { 36.dp.toPx() }
    var active by remember { mutableStateOf<Int?>(null) }
    var grabOffset by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(box, img) {
                detectDragGestures(
                    onDragStart = { pos ->
                        val current = latestQuad.points.map(::screen)
                        active = current.indices.minByOrNull { (current[it] - pos).getDistanceSquared() }
                            ?.takeIf { (current[it] - pos).getDistance() <= touch }
                        // Köşe, dokunulan noktaya atlamaz: sürükleme boyunca parmakla arasındaki başlangıç farkı korunur.
                        grabOffset = active?.let { current[it] - pos } ?: Offset.Zero
                        onDragging(active)
                    },
                    onDragEnd = {
                        active = null
                        onDragging(null)
                    },
                    onDragCancel = {
                        active = null
                        onDragging(null)
                    },
                ) { change, _ ->
                    change.consume()
                    val index = active ?: return@detectDragGestures
                    val origin = screen(Pt(0f, 0f))
                    val scale = min(box.width.toFloat() / img.width, box.height.toFloat() / img.height)
                    val nx = ((change.position.x + grabOffset.x - origin.x) / (img.width * scale)).coerceIn(0f, 1f)
                    val ny = ((change.position.y + grabOffset.y - origin.y) / (img.height * scale)).coerceIn(0f, 1f)
                    onMove(moveCorner(latestQuad, index, nx, ny))
                }
            },
    )
}

/** Oturum sayfasını işleyiciye (kırpma/dönüş/filtre) veren kayıt; kimlik geçicidir. */
private fun SessionPage.model(): ScanPage = ScanPage("session", corners?.toArray(), rotation, filter)

@Composable
private fun filterLabel(filter: ScanFilter): String = when (filter) {
    ScanFilter.ORIGINAL -> stringResource(R.string.filter_original)
    ScanFilter.ENHANCE -> stringResource(R.string.filter_enhance)
    ScanFilter.GRAYSCALE -> stringResource(R.string.filter_grayscale)
    ScanFilter.BLACK_WHITE -> stringResource(R.string.filter_black_white)
    ScanFilter.LIGHTEN -> stringResource(R.string.filter_lighten)
    ScanFilter.SEPIA -> stringResource(R.string.filter_sepia)
}

// ---- gözden geçirme ----

@Composable
private fun ScanReviewScreen(
    container: Container,
    pages: androidx.compose.runtime.snapshots.SnapshotStateList<SessionPage>,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onEdit: (Int) -> Unit,
    onDiscard: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices by container.devices.collectAsStateWithLifecycle()
    var title by remember { mutableStateOf(context.getString(R.string.scan_default_title, PageRenderer.defaultTitle(System.currentTimeMillis()))) }
    var saving by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var savedDoc by remember { mutableStateOf<ScanDocument?>(null) }
    var deleting by remember { mutableStateOf<Int?>(null) }

    fun send(doc: ScanDocument) {
        val target = singlePairedDevice(devices)
        if (target != null) {
            sending = true
            sendFile(context, target, container.scans.pdfFile(doc.id), container.scans.fileNameFor(doc.title), "application/pdf", deleteAfter = false)
        } else {
            savedDoc = doc
            picking = true
        }
    }

    fun save(send: Boolean) {
        saving = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    ScanSaver.save(container.scans, pages.toList(), title.trim(), context) { done, total ->
                        progress = context.getString(R.string.scan_saving_page, done, total)
                    }
                }
            }
            saving = false
            result.fold(
                onSuccess = { doc ->
                    container.bumpScans()
                    pages.clear()
                    if (send) send(doc) else onSaved()
                },
                onFailure = { snackbar.showSnackbar(context.getString(R.string.scan_save_failed, it.message ?: it.javaClass.simpleName)) },
            )
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.scan_review_title)) },
                navigationIcon = { TextButton(onClick = { if (!saving) onBack() }) { Text(stringResource(R.string.back)) } },
            )
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (sending) {
                    UploadStatus(container, onDone = onSaved, onClose = { sending = false; onSaved() })
                } else {
                    if (saving) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(progress, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
                    }
                    // Uzun etiketler dar ekrana sığsın diye iki satır: kaydetme seçenekleri üstte, silme altta.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { save(false) }, enabled = !saving && pages.isNotEmpty(), modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.save), maxLines = 1)
                        }
                        Button(onClick = { save(true) }, enabled = !saving && pages.isNotEmpty(), modifier = Modifier.weight(1.4f)) {
                            Text(stringResource(R.string.save_and_send), maxLines = 1)
                        }
                    }
                    TextButton(
                        onClick = onDiscard,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.discard), maxLines = 1)
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(stringResource(R.string.scan_title_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.scan_page_count, pages.size), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onBack) { Text(stringResource(R.string.scan_add_page)) }
            }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                itemsIndexed(pages) { index, page ->
                    PageCard(
                        index = index,
                        page = page,
                        onEdit = { onEdit(index) },
                        onMove = { delta ->
                            val to = index + delta
                            if (to in pages.indices) pages.add(to, pages.removeAt(index))
                        },
                        onDelete = { deleting = index },
                    )
                }
            }
        }
    }
    deleting?.let { index ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.scan_delete_page_title)) },
            text = { Text(stringResource(R.string.scan_delete_page_text, index + 1)) },
            confirmButton = {
                TextButton(onClick = {
                    pages.removeAt(index).original.delete()
                    deleting = null
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (picking) {
        val doc = savedDoc
        if (doc != null) {
            PickDeviceDialog(
                container,
                onPicked = { device ->
                    picking = false
                    sending = true
                    sendFile(context, device, container.scans.pdfFile(doc.id), container.scans.fileNameFor(doc.title), "application/pdf", deleteAfter = false)
                },
                onDismiss = {
                    picking = false
                    onSaved()
                },
            )
        }
    }
}

@Composable
private fun PageCard(index: Int, page: SessionPage, onEdit: () -> Unit, onMove: (Int) -> Unit, onDelete: () -> Unit) {
    val thumb by produceState<ImageBitmap?>(null, page, page.rotation, page.filter, page.corners) {
        value = withContext(Dispatchers.Default) { PageRenderer.render(page.model(), page.original, PageRenderer.THUMB_LONG_SIDE).asImageBitmap() }
    }
    Column(modifier = Modifier.width(120.dp)) {
        Box(Modifier.size(120.dp).clip(MaterialTheme.shapes.small).background(Color.DarkGray).clickable(onClick = onEdit)) {
            thumb?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            Text(
                (index + 1).toString(),
                color = Color.White,
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
                style = MaterialTheme.typography.labelMedium,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            IconButton(onClick = { onMove(-1) }, modifier = Modifier.size(40.dp)) { Text("◀") }
            IconButton(onClick = { onMove(1) }, modifier = Modifier.size(40.dp)) { Text("▶") }
            IconButton(onClick = onDelete, modifier = Modifier.size(40.dp)) { Icon(Icons.Default.Delete, stringResource(R.string.delete)) }
        }
    }
}
