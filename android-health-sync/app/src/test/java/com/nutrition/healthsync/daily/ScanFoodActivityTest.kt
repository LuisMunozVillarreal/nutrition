package com.nutrition.healthsync.daily

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.google.mlkit.vision.barcode.common.Barcode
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
class ScanFoodActivityTest {
    @Test
    fun `scanner is private and camera hardware is optional`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager
        val info = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_CONFIGURATIONS)
        assertTrue(Manifest.permission.CAMERA in info.requestedPermissions.orEmpty())
        assertTrue(info.reqFeatures.orEmpty().any {
            it.name == PackageManager.FEATURE_CAMERA && it.flags and android.content.pm.FeatureInfo.FLAG_REQUIRED == 0
        })
        val scanner = ComponentName(context, ScanFoodActivity::class.java)
        assertFalse(pm.getActivityInfo(scanner, 0).exported)
    }

    @Test
    fun `without camera access a corrected manual entry returns only the raw barcode`() {
        val screen = Robolectric.buildActivity(ScanFoodActivity::class.java).setup()
        val activity = screen.get()
        assertFalse(activity.findViewById<View>(R.id.scan_shutter).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.scan_permission).isShown)
        activity.findViewById<View>(R.id.scan_manual).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        activity.detected(Barcode.FORMAT_EAN_8, "96385074")
        assertFalse(activity.isFinishing)
        val digits = dialog.findViewById<EditText>(R.id.scan_digits)!!
        val lookup = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        digits.setText("96385075")
        lookup.performClick()
        assertTrue(dialog.isShowing)
        assertFalse(activity.isFinishing)
        digits.setText("0042100005264")
        lookup.performClick()
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        val result = shadowOf(activity).resultIntent
        assertEquals(setOf("barcode"), result.extras!!.keySet())
        assertEquals("0042100005264", result.getStringExtra("barcode"))
        screen.pause().stop().destroy()
    }

    @Test
    fun `photoOnly hides manual entry and returns at most six unique gallery content URIs with read grants`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, ScanFoodActivity::class.java).putExtra("photoOnly", true)
        val screen = Robolectric.buildActivity(ScanFoodActivity::class.java, intent).setup()
        val activity = screen.get()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.scan_manual).visibility)
        activity.detected(Barcode.FORMAT_EAN_8, "96385074")
        assertFalse(activity.isFinishing)
        activity.findViewById<View>(R.id.scan_gallery).performClick()
        val request = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals("image/*", request.type)
        val chosen = Intent().apply {
            clipData = ClipData.newRawUri("invalid", Uri.parse("file:///ignored")).apply {
                addItem(ClipData.Item(Uri.parse("content://photos/1")))
                for (i in 1..7) addItem(ClipData.Item(Uri.parse("content://photos/$i")))
            }
        }
        shadowOf(activity).receiveResult(request, Activity.RESULT_OK, chosen)
        shadowOf(Looper.getMainLooper()).idle()
        val result = shadowOf(activity).resultIntent
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        assertEquals(setOf("photos"), result.extras!!.keySet())
        val expected = (1..6).map { "content://photos/$it" }
        assertEquals(expected, result.getStringArrayListExtra("photos"))
        val clip = result.clipData!!
        assertEquals(expected, (0 until clip.itemCount).map { clip.getItemAt(it).uri.toString() })
        assertTrue(result.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        screen.pause().stop().destroy()
    }

    @Test
    fun `camera request is opt in and denial leaves other options available`() {
        val screen = Robolectric.buildActivity(ScanFoodActivity::class.java).setup()
        val activity = screen.get()
        val shadow = shadowOf(activity)
        assertNull(shadow.lastRequestedPermission)
        activity.findViewById<View>(R.id.scan_permission).performClick()
        val requested = checkNotNull(shadow.lastRequestedPermission)
        assertEquals(listOf(Manifest.permission.CAMERA), requested.requestedPermissions.toList())
        activity.onRequestPermissionsResult(requested.requestCode, requested.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED))
        assertTrue(activity.findViewById<View>(R.id.scan_gallery).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.scan_manual).isEnabled)
        assertFalse(activity.findViewById<View>(R.id.scan_shutter).isEnabled)
        screen.pause().stop().destroy()
    }

    @Test
    fun `only a valid foreground scan completes and expanded UPC-E cannot be overwritten`() {
        val screen = Robolectric.buildActivity(ScanFoodActivity::class.java).setup()
        val activity = screen.get()
        activity.detected(Barcode.FORMAT_EAN_8, "96385075")
        assertFalse(activity.isFinishing)
        screen.pause()
        activity.detected(Barcode.FORMAT_EAN_8, "96385074")
        assertFalse(activity.isFinishing)
        screen.resume()
        activity.detected(Barcode.FORMAT_UPC_E, "04252614")
        activity.detected(Barcode.FORMAT_EAN_8, "96385074")
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        val result = shadowOf(activity).resultIntent
        assertEquals(setOf("barcode"), result.extras!!.keySet())
        assertEquals("042100005264", result.getStringExtra("barcode"))
        screen.pause().stop().destroy()
    }

    @Test
    fun `cancelled gallery selection restores the scanner and close returns no result`() {
        val screen = Robolectric.buildActivity(ScanFoodActivity::class.java).setup()
        val activity = screen.get()
        activity.findViewById<View>(R.id.scan_gallery).performClick()
        val request = shadowOf(activity).nextStartedActivityForResult.intent
        activity.detected(Barcode.FORMAT_EAN_8, "96385074")
        assertFalse(activity.isFinishing)
        shadowOf(activity).receiveResult(request, Activity.RESULT_CANCELED, Intent())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.findViewById<View>(R.id.scan_manual).isEnabled)
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
        assertNull(shadowOf(activity).resultIntent)
        screen.pause().stop().destroy()
    }

    @Test
    fun `camera output stays in the label cache and is readable through the flavor provider`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val authority = "${context.packageName}.capture"
        val info = context.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)
        FileProvider().attachInfo(context, checkNotNull(info))
        val photo = ScanFoodPhoto(context)
        assertEquals(File(context.cacheDir, "label_photos"), photo.file.parentFile)
        assertTrue(photo.file.name.startsWith("scan-") && photo.file.name.endsWith(".jpg"))
        photo.file.writeText("test")
        assertEquals("content", photo.uri.scheme)
        assertEquals(authority, photo.uri.authority)
        assertEquals("test", context.contentResolver.openInputStream(photo.uri)!!.bufferedReader().use { it.readText() })
        photo.file.delete()
    }
}
