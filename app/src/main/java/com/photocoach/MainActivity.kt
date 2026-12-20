package com.photocoach

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Range
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { Root() } }
    }
}

@Composable
fun Root() {
    val ctx = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    if (granted) CameraScreen() else Box(Modifier.fillMaxSize(), Alignment.Center) { Text("Camera permission is needed") }
}

/** Keeps the latest auto-exposure values so manual settings can match the scene brightness. */
class LiveExposure {
    @Volatile var iso = 100
    @Volatile var timeNs = 10_000_000L
    val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            res.get(CaptureResult.SENSOR_SENSITIVITY)?.let { iso = it }
            res.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { timeNs = it }
        }
    }
}

data class ManualSettings(val iso: Int, val timeNs: Long)

@OptIn(ExperimentalCamera2Interop::class)
fun computeManual(camera: Camera, live: LiveExposure, adv: Advice): ManualSettings {
    val info = Camera2CameraInfo.from(camera.cameraInfo)
    val isoRange = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 1600)
    val tRange = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    // Keep overall brightness the same as auto (ISO x time), apply EV bias,
    // then pick the shutter the subject needs and let ISO compensate.
    val total = live.iso.toDouble() * live.timeNs * 2.0.pow(adv.ev.toDouble())
    var t = adv.shutterSec * 1e9
    val iso = (total / t).coerceIn(isoRange.lower.toDouble(), isoRange.upper.toDouble())
    t = total / iso
    if (tRange != null) t = t.coerceIn(tRange.lower.toDouble(), tRange.upper.toDouble())
    return ManualSettings(iso.roundToInt(), t.toLong())
}

@OptIn(ExperimentalCamera2Interop::class)
fun applyManual(camera: Camera, s: ManualSettings) {
    Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(
        CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, s.iso)
            .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, s.timeNs)
            .build()
    )
}

@OptIn(ExperimentalCamera2Interop::class)
fun clearManual(camera: Camera) {
    Camera2CameraControl.from(camera.cameraControl).clearCaptureRequestOptions()
}

fun takePhoto(ctx: Context, capture: ImageCapture, grade: Grade?, done: (Boolean) -> Unit) {
    val main = Handler(Looper.getMainLooper())
    capture.takePicture(Executors.newSingleThreadExecutor(), object : ImageCapture.OnImageCapturedCallback() {
        override fun onCaptureSuccess(image: ImageProxy) {
            val ok = try {
                val raw = image.toBitmap()
                val m = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
                var bmp: Bitmap = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                if (grade != null) bmp = ColorGrader.apply(bmp, grade)
                ColorGrader.save(ctx, bmp)
            } catch (e: Exception) { false } finally { image.close() }
            main.post { done(ok) }
        }
        override fun onError(e: ImageCaptureException) { main.post { done(false) } }
    })
}

@OptIn(ExperimentalCamera2Interop::class)
@Composable
fun CameraScreen() {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var analysis by remember { mutableStateOf<Analysis?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var manualOn by remember { mutableStateOf(false) }
    var applyGrade by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("") }
    val live = remember { LiveExposure() }
    val capture = remember { ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build() }
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    val advice = remember(analysis) { analysis?.let { Advisor.advise(it) } }
    val suggested = remember(advice, camera) {
        val c = camera; val a = advice
        if (c != null && a != null) computeManual(c, live, a) else null
    }

    LaunchedEffect(Unit) {
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            val provider = future.get()
            val pb = Preview.Builder()
            Camera2Interop.Extender(pb).setSessionCaptureCallback(live.callback)
            val preview = pb.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val ia = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                .also { it.setAnalyzer(Executors.newSingleThreadExecutor(), SceneAnalyzer { r -> analysis = r }) }
            provider.unbindAll()
            camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, ia)
        }, ContextCompat.getMainExecutor(ctx))
    }

    Column(Modifier.fillMaxSize().background(Color.Black).verticalScroll(rememberScrollState())) {
        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f)) {
            AndroidView({ previewView }, Modifier.fillMaxSize())
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width; val h = size.height
                val line = Color.White.copy(alpha = 0.35f)
                for (i in 1..2) {
                    drawLine(line, Offset(w * i / 3, 0f), Offset(w * i / 3, h), 2f)
                    drawLine(line, Offset(0f, h * i / 3), Offset(w, h * i / 3), 2f)
                }
                analysis?.box?.let {
                    drawRect(Color.Yellow, Offset(it.left * w, it.top * h),
                        Size(it.width() * w, it.height() * h), style = Stroke(4f))
                    advice?.target?.let { t ->
                        drawLine(Color.Green, Offset(it.centerX() * w, it.centerY() * h), Offset(t.x * w, t.y * h), 4f)
                    }
                }
                advice?.target?.let { drawCircle(Color.Green, 16f, Offset(it.x * w, it.y * h)) }
            }
        }

        Column(Modifier.padding(12.dp)) {
            if (advice == null) {
                Text("Point at anything – analysing…")
            } else {
                Text("${advice.scene.label}  •  Grade: ${advice.grade.name}", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                advice.framing.take(4).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                suggested?.let {
                    Spacer(Modifier.height(6.dp))
                    Text("Suggested: ISO ${it.iso} · 1/${(1e9 / it.timeNs).roundToInt()} s · EV ${"%+.1f".format(advice.ev)}",
                        style = MaterialTheme.typography.titleSmall)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    val c = camera ?: return@Button
                    if (manualOn) { clearManual(c); manualOn = false }
                    else suggested?.let { applyManual(c, it); manualOn = true }
                }) { Text(if (manualOn) "Back to Auto" else "Apply settings") }
                Spacer(Modifier.width(12.dp))
                Switch(applyGrade, { applyGrade = it })
                Spacer(Modifier.width(6.dp))
                Text("Color grade")
            }
            Spacer(Modifier.height(8.dp))
            Button(modifier = Modifier.fillMaxWidth(), onClick = {
                status = "Saving…"
                takePhoto(ctx, capture, if (applyGrade) advice?.grade else null) {
                    status = if (it) "Saved to Pictures/PhotoCoach" else "Capture failed"
                }
            }) { Text("Capture") }
            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
        }
    }
}
