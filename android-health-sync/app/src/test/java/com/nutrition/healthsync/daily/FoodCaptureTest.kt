package com.nutrition.healthsync.daily

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.nutrition.healthsync.R
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FoodCaptureTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.AppTheme)
            super.onCreate(savedInstanceState)
        }
    }

    @Test
    fun `multiple photos appear together and only explicit approval hands off one draft`() {
        val controller = Robolectric.buildActivity(Host::class.java).create()
        val host = controller.get()
        val capture = FoodCapture(host) { uri ->
            val text = if (uri.lastPathSegment == "front") "Oat Drink" else "Per 100 ml\nFat 0g"
            LabelPhoto(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888), text)
        }
        controller.start().resume().visible()
        var accepted: LabelDraft? = null
        capture.labels("0123") { accepted = it }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val approve = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        assertFalse(approve.isEnabled)
        dialog.findViewById<TextView>(R.id.capture_choose)!!.performClick()
        val request = shadowOf(host).nextStartedActivityForResult
        assertEquals("image/*", request.intent.type)
        assertTrue(request.intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        val result = Intent().apply {
            clipData = ClipData.newRawUri("front", Uri.parse("content://photos/front")).apply {
                addItem(ClipData.Item(Uri.parse("content://photos/back")))
            }
        }
        shadowOf(host).receiveResult(request.intent, Activity.RESULT_OK, result)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, dialog.findViewById<LinearLayout>(R.id.capture_photos)!!.childCount)
        assertTrue(dialog.findViewById<TextView>(R.id.capture_summary)!!.text.contains("0 g"))
        assertNull(accepted)
        assertTrue(approve.isEnabled)
        approve.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(LabelDraft(name = "Oat Drink", barcode = "0123", serving = "100 ml", fat = 0.0), accepted)
        controller.pause().stop().destroy()
    }

    @Test
    fun `camera writes full size to the flavor provider and cancellation clears the file`() {
        val controller = Robolectric.buildActivity(Host::class.java).create()
        val host = controller.get()
        val capture = FoodCapture(host)
        controller.start().resume().visible()
        capture.labels("") { error("Cancelled capture should not emit a draft") }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        // Robolectric gives each test a new cache directory but reuses FileProvider's static paths.
        val authority = "${host.packageName}.capture"
        val info = host.packageManager.resolveContentProvider(authority, android.content.pm.PackageManager.GET_META_DATA)
        FileProvider().attachInfo(host, checkNotNull(info))
        dialog.findViewById<TextView>(R.id.capture_take)!!.performClick()
        val request = shadowOf(host).nextStartedActivityForResult
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, request.intent.action)
        val output = request.intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)!!
        assertEquals("${host.packageName}.capture", output.authority)
        val cache = File(host.cacheDir, "label_photos")
        assertTrue(cache.listFiles()!!.single().isFile)
        shadowOf(host).receiveResult(request.intent, Activity.RESULT_CANCELED, Intent())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(cache.listFiles()!!.isEmpty())
        dialog.cancel()
        controller.pause().stop().destroy()
    }
}
