package com.noop.ui.today

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.noop.concierge.CaptureQueueStatus
import com.noop.concierge.ConciergeCaptureQueue
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ConciergeCameraScreen(
    selectedDate: LocalDate,
    queue: ConciergeCaptureQueue,
    onPhotoCaptured: (StagedPlatePhoto) -> Unit,
    onPickLibrary: () -> Unit,
    onOpenBarcode: () -> Unit,
    onOpenLabelOcr: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var cameraGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var captureError by remember { mutableStateOf<String?>(null) }

    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraGranted = granted
    }

    DisposableEffect(cameraGranted, previewView, lifecycleOwner) {
        val view = previewView
        if (!cameraGranted || view == null) return@DisposableEffect onDispose {}
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                if (disposed) return@addListener
                val provider = try { future.get() } catch (_: Exception) { null } ?: return@addListener
                if (disposed) return@addListener
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                val capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                try {
                    provider.unbindAll()
                    provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                    if (!disposed) {
                        boundProvider = provider
                        imageCapture = capture
                    } else {
                        provider.unbindAll()
                    }
                } catch (_: Exception) {
                    captureError = "Unable to bind camera preview"
                }
            },
            mainExecutor,
        )
        onDispose {
            disposed = true
            imageCapture = null
            try { boundProvider?.unbindAll() } catch (_: Exception) {}
            boundProvider = null
        }
    }

    GoosePageShell(
        title = "Capture Meal",
        subtitle = "Plate photo · Barcode · Label",
        onBack = onDismiss,
    ) {
        item(key = "camera_body", contentType = "camera") {
            Column(
                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                if (cameraGranted) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().height(GooseSpacing.CameraViewportHeight),
                        factory = { ctx -> PreviewView(ctx).also { previewView = it } },
                        onRelease = { v -> if (previewView === v) previewView = null },
                    )
                    GoosePrimaryButton(
                        text = if (capturing) "Capturing…" else "Snap Plate Photo",
                        icon = Icons.Rounded.CameraAlt,
                        enabled = !capturing && imageCapture != null,
                        onClick = {
                            val cap = imageCapture ?: return@GoosePrimaryButton
                            capturing = true
                            captureError = null
                            val captureExecutor = Executors.newSingleThreadExecutor()
                            val tempFile = File(context.cacheDir, "plate_${UUID.randomUUID()}.jpg")
                            val opts = ImageCapture.OutputFileOptions.Builder(tempFile).build()
                            cap.takePicture(
                                opts,
                                captureExecutor,
                                object : ImageCapture.OnImageSavedCallback {
                                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                                        captureExecutor.shutdown()
                                        scope.launch {
                                            val staged = withContext(Dispatchers.IO) {
                                                try {
                                                    val entry = queue.enqueueFile(tempFile, selectedDate.toString(), status = CaptureQueueStatus.QUEUED_OFFLINE)
                                                        ?: return@withContext null
                                                    val savedFile = queue.photoFile(entry.jobId)
                                                    val bytes = if (savedFile.isFile) savedFile.readBytes() else return@withContext null
                                                    StagedPlatePhoto(entry.jobId, bytes, decodeSmallThumb(bytes))
                                                } finally {
                                                    tempFile.delete()
                                                }
                                            }
                                            capturing = false
                                            if (staged != null) onPhotoCaptured(staged) else captureError = "Unable to encode captured photo"
                                        }
                                    }

                                    override fun onError(exception: ImageCaptureException) {
                                        captureExecutor.shutdown()
                                        tempFile.delete()
                                        scope.launch { capturing = false; captureError = "Camera capture failed" }
                                    }
                                },
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    GooseStatusStrip(
                        title = "Camera access required",
                        detail = "Allow camera access for plate photos, barcodes, and nutrition labels",
                        dotColor = tokens.signalWarning,
                        actionLabel = "Allow",
                        onAction = { askCamera.launch(Manifest.permission.CAMERA) },
                    )
                }

                captureError?.let { err ->
                    Text(text = err, style = GooseType.Caption.copy(color = tokens.signalWarning))
                }

                GooseHairlineDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    GooseGhostButton(text = "Library", icon = Icons.Rounded.PhotoLibrary, onClick = onPickLibrary, modifier = Modifier.weight(1f))
                    GooseGhostButton(text = "Barcode", icon = Icons.Rounded.QrCodeScanner, onClick = onOpenBarcode, modifier = Modifier.weight(1f))
                    GooseGhostButton(text = "Label", icon = Icons.Rounded.DocumentScanner, onClick = onOpenLabelOcr, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
