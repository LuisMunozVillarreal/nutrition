package com.nutrition.healthsync.daily

import android.net.Uri
import android.text.InputType
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.GetMultipleContents
import androidx.activity.result.contract.ActivityResultContracts.TakePicture
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.nutrition.healthsync.R
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal fun scannedCode(format: Int, raw: String?): String? =
    if (format == Barcode.FORMAT_UPC_E) raw?.let(::expandUpce) else raw

internal class CaptureSession {
    val key = UUID.randomUUID().toString()
    val photos = mutableListOf<LabelPhoto>()
    val unread = ArrayDeque<Uri>()
    var cameraFile: File? = null
    var detail: Int? = null

    fun clear() {
        cameraFile?.delete()
        cameraFile = null
        photos.clear()
        unread.clear()
    }
}

internal class FoodCapture(
    private val activity: AppCompatActivity,
    private val read: suspend (Uri) -> LabelPhoto = { readPhoto(activity, it) },
) {
    private var review: CaptureReview? = null
    private var session: CaptureSession? = null
    private var reading: Job? = null
    private var camera: ActivityResultLauncher<Uri>? = null
    private var chooser: ActivityResultLauncher<String>? = null

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                detach(keep = activity.isChangingConfigurations)
            }
        })
    }

    fun scan(onCode: (String) -> Unit) {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(
            Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E,
        ).enableAutoZoom().build()
        try {
            GmsBarcodeScanning.getClient(activity, options).startScan().addOnCompleteListener { result ->
                if (result.isCanceled || activity.isDestroyed || activity.isFinishing) return@addOnCompleteListener
                val code = if (result.isSuccessful) scannedCode(result.result.format, result.result.rawValue) else null
                if (code.isNullOrBlank()) manualCode(onCode) else onCode(code)
            }
        } catch (_: RuntimeException) {
            manualCode(onCode)
        }
    }

    private fun manualCode(onCode: (String) -> Unit) {
        val field = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setHint(R.string.capture_barcode)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.capture_scan_error)
            .setView(field)
            .setNegativeButton(R.string.capture_cancel, null)
            .setPositiveButton(R.string.capture_lookup) { _, _ ->
                field.text?.toString()?.takeIf { it.isNotBlank() }?.let(onCode)
            }.show()
    }

    fun labels(
        barcode: String,
        pending: CaptureSession = CaptureSession(),
        onClose: () -> Unit = {},
        onDraft: (LabelDraft) -> Unit,
    ) {
        if (review != null) return
        session = pending
        review = CaptureReview(activity, barcode, pending, ::takePhoto, ::choosePhotos, {
            if (session === pending) {
                cancel()
                onClose()
            }
        }, onDraft)
        // A new review must not consume a result for an abandoned form or another account.
        val registry = activity.activityResultRegistry
        camera = registry.register("label-camera-${pending.key}", TakePicture()) { taken ->
            val file = pending.cameraFile ?: return@register
            if (taken) addPhotos(listOf(photoUri(file))) else {
                file.delete()
                pending.cameraFile = null
            }
        }
        chooser = registry.register("label-picker-${pending.key}", GetMultipleContents()) { selected ->
            addPhotos(selected.filter { it.scheme == "content" }.distinct())
        }
        if (pending.unread.isNotEmpty() && reading == null) readPending(pending)
    }

    fun cancel() = detach(keep = false)

    private fun detach(keep: Boolean) {
        reading?.cancel()
        reading = null
        camera?.unregister()
        chooser?.unregister()
        camera = null
        chooser = null
        if (!keep) session?.clear()
        session = null
        review?.dismiss()
        review = null
    }

    private fun photoUri(file: File) = FileProvider.getUriForFile(activity, "${activity.packageName}.capture", file)

    private fun takePhoto() {
        val pending = session ?: return
        try {
            val dir = File(activity.cacheDir, "label_photos").apply { mkdirs() }
            // A killed process may not receive its camera result.
            val yesterday = System.currentTimeMillis() - 86_400_000L
            dir.listFiles()?.filter { it.lastModified() < yesterday }?.forEach { it.delete() }
            val file = File.createTempFile("label-", ".jpg", dir)
            pending.cameraFile = file
            checkNotNull(camera).launch(photoUri(file))
        } catch (_: Exception) {
            pending.cameraFile?.delete()
            pending.cameraFile = null
            dailyMessage(activity, activity.getString(R.string.capture_camera_error))
            choosePhotos()
        }
    }

    private fun choosePhotos() {
        try {
            checkNotNull(chooser).launch("image/*")
        } catch (_: RuntimeException) {
            dailyMessage(activity, activity.getString(R.string.capture_picker_error))
        }
    }

    private fun addPhotos(uris: List<Uri>) {
        val pending = session ?: return
        if (uris.isEmpty()) return
        pending.unread.addAll(uris.take(review?.remaining ?: return))
        readPending(pending)
    }

    private fun readPending(pending: CaptureSession) {
        val target = review ?: return
        target.busy(true)
        reading = activity.lifecycleScope.launch {
            // Consume only completed reads, so a replacement activity can resume the remainder.
            while (pending.unread.isNotEmpty()) {
                try {
                    val photo = read(pending.unread.first())
                    ensureActive()
                    pending.photos.add(photo)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ensureActive()
                    dailyMessage(activity, activity.getString(R.string.capture_error))
                }
                pending.unread.removeFirst()
            }
            pending.cameraFile?.delete()
            pending.cameraFile = null
            target.busy(false)
        }
    }
}
