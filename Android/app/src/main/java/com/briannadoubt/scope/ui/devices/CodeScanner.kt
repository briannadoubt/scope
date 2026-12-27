package com.briannadoubt.scope.ui.devices

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.briannadoubt.scope.local.MeetingCode
import com.google.zxing.PlanarYUVLuminanceSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.Executors

private enum class CameraAccess { Asking, Allowed, Refused }

/** The camera, looking for one of Scope's QR codes. */
@Composable
fun CodeScanner(modifier: Modifier = Modifier, onFound: (MeetingCode) -> Unit) {
    val context = LocalContext.current
    var hasCamera by remember { mutableStateOf(context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) }
    var access by rememberSaveable { mutableStateOf(if (context.mayUseCamera) CameraAccess.Allowed else CameraAccess.Asking) }
    val ask = rememberLauncherForActivityResult(RequestPermission()) { access = if (it) CameraAccess.Allowed else CameraAccess.Refused }
    var hasAsked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (hasCamera && access == CameraAccess.Asking && !hasAsked) {
            hasAsked = true
            ask.launch(Manifest.permission.CAMERA)
        }
    }
    // It may have been allowed in the settings meanwhile.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (context.mayUseCamera) access = CameraAccess.Allowed }
    var isOther by remember { mutableStateOf(false) }

    Box(
        modifier.aspectRatio(1f).clip(RoundedCornerShape(32.dp)).background(MaterialTheme.colorScheme.surfaceContainer),
        contentAlignment = Alignment.Center,
    ) {
        when {
            !hasCamera -> NoPicture("No camera", "Show a code here instead, and scan it with your other device.")
            access == CameraAccess.Allowed -> {
                Camera(onProblem = { hasCamera = false }) { text ->
                    val code = MeetingCode.from(text)
                    if (code != null) onFound(code) else isOther = true
                }
                if (isOther) Surface(Modifier.align(Alignment.BottomCenter).padding(16.dp), CircleShape) {
                    Text(
                        "That code isn’t from Scope.",
                        Modifier.padding(horizontal = 16.dp, vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            access == CameraAccess.Refused -> NoPicture("Scope can’t use the camera", "Allow it in Settings, or show a code here instead.") {
                TextButton({ context.openAppSettings() }) { Text("Open settings") }
            }
        }
    }
}

private val Context.mayUseCamera get() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun Context.openAppSettings() =
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

@Composable
private fun NoPicture(title: String, text: String, action: @Composable () -> Unit = {}) {
    Column(Modifier.padding(24.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.PhotoCamera, null, Modifier.size(38.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        action()
    }
}

/** Shows the camera's picture and says what is in it. Nothing is stored or sent. */
@Composable
private fun Camera(onProblem: () -> Unit, onText: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val found by rememberUpdatedState(onText)
    val failed by rememberUpdatedState(onProblem)
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }
    LaunchedEffect(owner) {
        val worker = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        var last: String? = null
        val preview = Preview.Builder().build().apply { setSurfaceProvider { request = it } }
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build(),
            ).build()
        analysis.setAnalyzer(worker) { image ->
            val text = image.use(::readCode)
            if (text != null && text != last) {
                last = text
                main.execute { found(text) }
            }
        }
        try {
            val provider = ProcessCameraProvider.awaitInstance(context)
            val camera = listOf(CameraSelector.DEFAULT_BACK_CAMERA, CameraSelector.DEFAULT_FRONT_CAMERA).firstOrNull(provider::hasCamera)
            if (camera == null) return@LaunchedEffect failed()
            try {
                provider.bindToLifecycle(owner, camera, preview, analysis)
                awaitCancellation()
            } finally {
                provider.unbind(preview, analysis)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            failed()
        } finally {
            analysis.clearAnalyzer()
            worker.shutdown()
        }
    }
    request?.let {
        CameraXViewfinder(it, Modifier.fillMaxSize().semantics { contentDescription = "Camera. Point it at the code on your other device." })
    }
}

private fun readCode(image: ImageProxy): String? {
    // The first plane is how bright each point is, and codes need no more.
    val plane = image.planes[0]
    val bytes = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
    val height = minOf(image.height, (bytes.size + plane.rowStride - image.width) / plane.rowStride)
    return QrCode.read(PlanarYUVLuminanceSource(bytes, plane.rowStride, height, 0, 0, image.width, height, false))
}
