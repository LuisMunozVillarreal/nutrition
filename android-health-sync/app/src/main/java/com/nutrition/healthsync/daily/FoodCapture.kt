package com.nutrition.healthsync.daily

import android.net.Uri
import android.text.InputType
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Construct with the editor before onStart so both result launchers are registered in time. */
internal class FoodCapture(
    private val activity: AppCompatActivity,
    private val read: suspend (Uri) -> LabelPhoto = { readPhoto(activity, it) },
) {
    private var review: CaptureReview? = null
    private var pending: File? = null
    private var reading: Job? = null
    private val camera = activity.registerForActivityResult(TakePicture()) { taken ->
        val file = pending ?: return@registerForActivityResult
        pending = null
        if (taken && review != null) addPhotos(listOf(photoUri(file)), file) else file.delete()
    }
    private val chooser = activity.registerForActivityResult(GetMultipleContents()) { selected ->
        addPhotos(selected.filter { it.scheme == "content" }.distinct())
    }

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                review?.dismiss()
                clear()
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
                val code = if (result.isSuccessful) result.result.rawValue else null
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

    fun labels(barcode: String, onDraft: (LabelDraft) -> Unit) {
        if (review != null) return
        review = CaptureReview(activity, barcode, ::takePhoto, ::choosePhotos, ::clear, onDraft)
    }

    private fun clear() {
        reading?.cancel()
        reading = null
        pending?.delete()
        pending = null
        review = null
    }

    private fun photoUri(file: File) = FileProvider.getUriForFile(activity, "${activity.packageName}.capture", file)

    private fun takePhoto() {
        try {
            val dir = File(activity.cacheDir, "label_photos").apply { mkdirs() }
            // A killed process may not receive its camera result.
            val yesterday = System.currentTimeMillis() - 86_400_000L
            dir.listFiles()?.filter { it.lastModified() < yesterday }?.forEach { it.delete() }
            val file = File.createTempFile("label-", ".jpg", dir)
            pending = file
            camera.launch(photoUri(file))
        } catch (_: Exception) {
            pending?.delete()
            pending = null
            dailyMessage(activity, activity.getString(R.string.capture_camera_error))
            choosePhotos()
        }
    }

    private fun choosePhotos() {
        try {
            chooser.launch("image/*")
        } catch (_: RuntimeException) {
            dailyMessage(activity, activity.getString(R.string.capture_picker_error))
        }
    }

    private fun addPhotos(uris: List<Uri>, cameraFile: File? = null) {
        val target = review ?: return
        if (uris.isEmpty()) return
        target.busy(true)
        reading = activity.lifecycleScope.launch {
            for (uri in uris.take(target.remaining)) {
                try {
                    target.add(read(uri))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    dailyMessage(activity, activity.getString(R.string.capture_error))
                }
            }
            target.busy(false)
        }.also { job -> job.invokeOnCompletion { cameraFile?.delete() } }
    }
}
