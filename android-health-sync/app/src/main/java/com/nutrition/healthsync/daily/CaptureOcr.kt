package com.nutrition.healthsync.daily

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class LabelPhoto(val preview: Bitmap, val text: String)

/** Decode one image at a time. ImageDecoder applies EXIF orientation before recognition. */
internal suspend fun readPhoto(context: Context, uri: Uri): LabelPhoto = withContext(Dispatchers.IO) {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > 2048) {
            decoder.setTargetSize(
                (info.size.width * 2048L / longest).toInt().coerceAtLeast(1),
                (info.size.height * 2048L / longest).toInt().coerceAtLeast(1),
            )
        }
    }
    val text = try {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).use { reader ->
            val result = Tasks.await(reader.process(InputImage.fromBitmap(bitmap, 0)))
            val lines = result.textBlocks.flatMap { it.lines }
            val located = lines.mapNotNull { line ->
                line.boundingBox?.let { LabelLine(line.text, it.left, it.centerY(), it.height()) }
            }
            if (located.size == lines.size) labelRows(located) else result.text
        }
    } catch (_: Exception) {
        // Keep the photograph available for manual verification even when recognition fails.
        ""
    }
    val longest = maxOf(bitmap.width, bitmap.height)
    val preview = if (longest <= 960) bitmap else Bitmap.createScaledBitmap(
        bitmap, (bitmap.width * 960 / longest).coerceAtLeast(1), (bitmap.height * 960 / longest).coerceAtLeast(1), true,
    )
    LabelPhoto(preview, text)
}
