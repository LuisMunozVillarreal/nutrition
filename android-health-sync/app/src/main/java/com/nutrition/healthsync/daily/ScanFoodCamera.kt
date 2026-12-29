package com.nutrition.healthsync.daily

import android.content.Context
import android.net.Uri
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.mlkit.vision.MlKitAnalyzer
import androidx.camera.view.PreviewView
import androidx.core.content.FileProvider
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.nutrition.healthsync.R
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

internal class ScanFoodPhoto(context: Context) {
    private val directory = File(context.cacheDir, "label_photos").apply {
        mkdirs()
        // A killed process may never receive a camera result.
        val yesterday = System.currentTimeMillis() - 86_400_000L
        listFiles()?.filter { it.lastModified() < yesterday }?.forEach { it.delete() }
    }
    val file = File(directory, "scan-${UUID.randomUUID()}.jpg")
    val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.capture", file)
}

internal class ScanFoodCamera(
    private val host: ScanFoodActivity,
    private val photoOnly: Boolean,
    private val onReady: (Boolean) -> Unit,
    private val onError: (Int) -> Unit,
) {
    private var scanner: BarcodeScanner? = null
    private var analysis: ImageAnalysis? = null
    private var capture: ImageCapture? = null
    private var closed = false

    fun start() {
        val provider = ProcessCameraProvider.getInstance(host)
        provider.addListener({
            if (closed || host.isFinishing) return@addListener
            try {
                bind(provider.get())
            } catch (_: Exception) {
                onError(R.string.capture_camera_error)
            }
        }, host.mainExecutor)
    }

    private fun bind(provider: ProcessCameraProvider) {
        val view = host.findViewById<PreviewView>(R.id.scan_preview)
        val preview = Preview.Builder().build().apply { setSurfaceProvider(view.surfaceProvider) }
        val shutter = ImageCapture.Builder().build()
        val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else CameraSelector.DEFAULT_FRONT_CAMERA
        val cases = mutableListOf<UseCase>(preview, shutter)
        if (!photoOnly) {
            try {
                analysis = barcodeAnalysis().also { cases.add(it) }
            } catch (_: RuntimeException) {
                onError(R.string.capture_scan_error)
            }
        }
        val camera = provider.bindToLifecycle(host, selector, *cases.toTypedArray())
        capture = shutter
        camera.cameraInfo.cameraState.observe(host) { state ->
            if (closed) return@observe
            onReady(state.type == CameraState.Type.OPEN && state.error == null)
            if (state.error != null) onError(R.string.capture_camera_error)
        }
    }

    private fun barcodeAnalysis(): ImageAnalysis {
        val options = BarcodeScannerOptions.Builder().setBarcodeFormats(
            Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E,
        ).build()
        val detector = BarcodeScanning.getClient(options)
        scanner = detector
        // MlKitAnalyzer owns each ImageProxy until ML Kit finishes, including failures.
        val analyzer = MlKitAnalyzer(listOf(detector), ImageAnalysis.COORDINATE_SYSTEM_ORIGINAL, host.mainExecutor) { result ->
            if (closed) return@MlKitAnalyzer
            if (result.getThrowable(detector) != null) {
                analysis?.clearAnalyzer()
                onError(R.string.capture_scan_error)
            } else {
                result.getValue(detector)?.forEach { host.detected(it.format, it.rawValue) }
            }
        }
        return ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build().apply { setAnalyzer(Dispatchers.Default.asExecutor(), analyzer) }
    }

    fun takePhoto(done: (Uri?) -> Unit) {
        val photo = ScanFoodPhoto(host)
        val output = ImageCapture.OutputFileOptions.Builder(photo.file).build()
        val shutter = checkNotNull(capture)
        shutter.targetRotation = host.findViewById<PreviewView>(R.id.scan_preview).display.rotation
        shutter.takePicture(output, host.mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                if (closed || host.isFinishing) photo.file.delete() else done(photo.uri)
            }

            override fun onError(exception: ImageCaptureException) {
                photo.file.delete()
                if (!closed && !host.isFinishing) done(null)
            }
        })
    }

    fun close() {
        closed = true
        analysis?.clearAnalyzer()
        scanner?.close()
        // CameraX unbinds the use cases when the host lifecycle is destroyed.
    }
}
