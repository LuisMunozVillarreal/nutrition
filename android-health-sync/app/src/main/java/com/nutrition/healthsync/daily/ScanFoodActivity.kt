package com.nutrition.healthsync.daily

import android.Manifest
import android.app.Dialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nutrition.healthsync.R

private const val MAX_PHOTOS = 6

class ScanFoodActivity : AppCompatActivity() {
    private val photoOnly get() = intent.getBooleanExtra("photoOnly", false)
    private var camera: ScanFoodCamera? = null
    private lateinit var shutter: View
    private var ready = false
    private var capturing = false
    private var picking = false
    private val picker = registerForActivityResult(PickMultipleVisualMedia(MAX_PHOTOS)) { selection ->
        picking = false
        updateActions()
        val photos = selection.filter {
            it.scheme == "content" && !it.authority.isNullOrEmpty() && it.authority != "$packageName.capture"
        }.distinct().take(MAX_PHOTOS)
        if (photos.isNotEmpty()) returnPhotos(photos)
        else if (selection.isNotEmpty()) message.setText(R.string.capture_error)
    }

    private lateinit var message: TextView
    private lateinit var permission: TextView
    private var denied = false
    private val askCamera = registerForActivityResult(RequestPermission()) { granted ->
        denied = !granted
        updateCamera()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_scan_food)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.scan_controls)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.scan_toolbar).setNavigationOnClickListener { finish() }
        shutter = findViewById(R.id.scan_shutter)
        shutter.setOnClickListener { takePhoto() }
        message = findViewById(R.id.scan_message)
        permission = findViewById(R.id.scan_permission)
        denied = savedInstanceState?.getBoolean("denied") == true
        picking = savedInstanceState?.getBoolean("picking") == true
        updateActions()
        message.setText(if (photoOnly) R.string.scan_food_photo_permission else R.string.scan_food_permission)
        findViewById<View>(R.id.scan_gallery).setOnClickListener {
            if (picking) return@setOnClickListener
            picking = true
            updateActions()
            try {
                picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
            } catch (_: RuntimeException) {
                picking = false
                updateActions()
                message.setText(R.string.capture_picker_error)
            }
        }
        val manual = findViewById<View>(R.id.scan_manual)
        manual.isVisible = !photoOnly
        if (photoOnly) findViewById<MaterialToolbar>(R.id.scan_toolbar).setTitle(R.string.capture_title)
        else manual.setOnClickListener {
            ManualEntry().showNow(supportFragmentManager, "manual")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("denied", denied)
        outState.putBoolean("picking", picking)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        updateCamera()
    }

    private fun updateCamera() {
        if (isFinishing || isDestroyed) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            val settings = denied && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
            permission.isVisible = true
            permission.setText(if (settings) R.string.scan_food_settings else R.string.scan_food_allow)
            permission.setOnClickListener {
                try {
                    if (settings) {
                        val uri = Uri.parse("package:$packageName")
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
                    } else askCamera.launch(Manifest.permission.CAMERA)
                } catch (_: RuntimeException) {
                    message.setText(R.string.capture_camera_error)
                }
            }
            return
        }
        if (camera != null) return
        permission.isVisible = false
        message.setText(if (photoOnly) R.string.scan_food_photo_hint else R.string.scan_food_hint)
        val session = ScanFoodCamera(this, photoOnly, { available ->
            ready = available
            updateActions()
        }, message::setText)
        camera = session
        try {
            session.start()
        } catch (_: RuntimeException) {
            message.setText(R.string.capture_camera_error)
        }
    }

    override fun onDestroy() {
        camera?.close()
        super.onDestroy()
    }

    internal fun detected(format: Int, raw: String?) {
        if (photoOnly || picking || capturing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (supportFragmentManager.findFragmentByTag("manual") != null) return
        val code = scannedCode(format, raw) ?: return
        if (normalizedBarcode(code) != null) complete(Intent().putExtra("barcode", code))
    }

    private fun updateActions() {
        val idle = !picking && !capturing
        shutter.isEnabled = ready && idle
        shutter.alpha = if (shutter.isEnabled) 1f else 0.4f
        findViewById<View>(R.id.scan_gallery).isEnabled = idle
        findViewById<View>(R.id.scan_manual).isEnabled = idle
    }

    private fun takePhoto() {
        val session = camera ?: return
        if (!shutter.isEnabled) return
        capturing = true
        updateActions()
        try {
            session.takePhoto { uri ->
                if (uri != null) returnPhotos(listOf(uri)) else photoFailed()
            }
        } catch (_: Exception) {
            photoFailed()
        }
    }

    private fun photoFailed() {
        capturing = false
        updateActions()
        message.setText(R.string.scan_food_failed)
    }

    private fun returnPhotos(photos: List<Uri>) {
        // The string extra alone cannot transfer the picker's temporary read grants.
        complete(Intent().apply {
            putStringArrayListExtra("photos", photos.mapTo(ArrayList()) { it.toString() })
            clipData = ClipData.newRawUri(null, photos.first()).apply {
                photos.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun complete(result: Intent) {
        if (isFinishing || isDestroyed) return
        setResult(RESULT_OK, result)
        finish()
    }

    class ManualEntry : DialogFragment() {
        override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
            val digits = EditText(requireContext()).apply {
                id = R.id.scan_digits
                inputType = InputType.TYPE_CLASS_NUMBER
                setHint(R.string.capture_barcode)
            }
            val margin = (24 * resources.displayMetrics.density).toInt()
            return MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.scan_food_manual)
                .setView(FrameLayout(requireContext()).apply {
                    setPadding(margin, 0, margin, 0)
                    addView(digits)
                })
                .setNegativeButton(R.string.capture_cancel, null)
                .setPositiveButton(R.string.capture_lookup, null)
                .create().apply {
                    setOnShowListener {
                        getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            val raw = digits.text.toString()
                            if (normalizedBarcode(raw) == null) {
                                digits.error = getString(R.string.meal_editor_bad_code)
                            } else {
                                (requireActivity() as ScanFoodActivity).complete(Intent().putExtra("barcode", raw))
                            }
                        }
                    }
                }
        }
    }
}
