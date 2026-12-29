package com.nutrition.healthsync.daily

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.GetMultipleContents
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.barcode.common.Barcode
import com.nutrition.healthsync.R
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal fun scannedCode(format: Int, raw: String?): String? =
    if (format == Barcode.FORMAT_UPC_E) raw?.let(::expandUpce) else raw

private fun Intent?.photos() = this?.getStringArrayListExtra("photos").orEmpty()
    .map(Uri::parse).filter { it.scheme == "content" }.distinct().take(6)

internal class CaptureSession {
    val key = UUID.randomUUID().toString()
    val photos = mutableListOf<LabelPhoto>()
    val unread = ArrayDeque<Uri>()
    val temporary = mutableSetOf<File>()
    var detail: Int? = null

    fun clear() {
        temporary.forEach { it.delete() }
        temporary.clear()
        photos.clear()
        unread.clear()
    }
}

internal class FoodCapture(
    private val activity: AppCompatActivity,
    val scanner: (() -> Deferred<String?>)? = null,
    private val read: suspend (Uri) -> LabelPhoto = { readPhoto(activity, it) },
) {
    private var review: CaptureReview? = null
    private var session: CaptureSession? = null
    private var reading: Job? = null
    private var camera: ActivityResultLauncher<Intent>? = null
    private var chooser: ActivityResultLauncher<String>? = null

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                detach(keep = activity.isChangingConfigurations)
            }
        })
    }

    // Re-register the same key after rotation, without launching a second camera.
    suspend fun awaitScan(request: BarcodeScan): String? {
        val sink = request.native ?: return request.result.await()
        val launcher = activity.activityResultRegistry.register("food-${request.key}", StartActivityForResult()) { reply ->
            if (reply.resultCode != Activity.RESULT_OK) sink.cancel()
            else {
                request.photos = reply.data.photos()
                sink.complete(reply.data?.getStringExtra("barcode"))
            }
        }
        return try {
            if (!request.launched) {
                request.launched = true
                try {
                    launcher.launch(Intent(activity, ScanFoodActivity::class.java))
                } catch (_: RuntimeException) {
                    sink.complete(null)
                }
            }
            sink.await()
        } finally {
            launcher.unregister()
        }
    }

    fun labels(
        barcode: String,
        pending: CaptureSession = CaptureSession(),
        onClose: () -> Unit = {},
        foods: List<Food> = emptyList(),
        onMatch: (Food) -> Unit = {},
        onDraft: (LabelDraft) -> Unit,
    ) {
        if (review != null) return
        session = pending
        review = CaptureReview(activity, barcode, pending, ::takePhoto, ::choosePhotos, {
            if (session === pending) {
                cancel()
                onClose()
            }
        }, foods, onMatch, onDraft)
        // A new review must not consume a result for an abandoned form or another account.
        val registry = activity.activityResultRegistry
        camera = registry.register("label-camera-${pending.key}", StartActivityForResult()) { reply ->
            if (reply.resultCode == Activity.RESULT_OK) addPhotos(reply.data.photos())
        }
        chooser = registry.register("label-picker-${pending.key}", GetMultipleContents()) { selected ->
            addPhotos(selected.filter { it.scheme == "content" && it.authority != "${activity.packageName}.capture" }.distinct())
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

    private fun takePhoto() {
        try {
            checkNotNull(camera).launch(Intent(activity, ScanFoodActivity::class.java).putExtra("photoOnly", true))
        } catch (_: RuntimeException) {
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
        for (uri in pending.unread) {
            if (uri.authority == "${activity.packageName}.capture" && uri.pathSegments.size == 2 &&
                uri.pathSegments.first() == "label_photos") {
                val name = uri.pathSegments.last()
                if (name.endsWith(".jpg") && '/' !in name) pending.temporary.add(File(activity.cacheDir, "label_photos/$name"))
            }
        }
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
            pending.temporary.forEach { it.delete() }
            pending.temporary.clear()
            target.busy(false)
        }
    }
}