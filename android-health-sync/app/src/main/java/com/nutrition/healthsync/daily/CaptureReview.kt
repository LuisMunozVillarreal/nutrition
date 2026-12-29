package com.nutrition.healthsync.daily

import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.setPadding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nutrition.healthsync.R

internal class CaptureReview(
    private val activity: AppCompatActivity,
    private val barcode: String,
    private val session: CaptureSession,
    take: () -> Unit,
    choose: () -> Unit,
    onDismiss: () -> Unit,
    private val foods: List<Food>,
    private val onMatch: (Food) -> Unit,
    onDraft: (LabelDraft) -> Unit,
) {
    private val photos = session.photos
    private var draft = LabelDraft(barcode = barcode)
    val remaining get() = 6 - photos.size
    private val content = View.inflate(activity, R.layout.capture_labels, null)
    private val summary = content.findViewById<TextView>(R.id.capture_summary)
    private val matches = content.findViewById<LinearLayout>(R.id.capture_matches)
    private val strip = content.findViewById<LinearLayout>(R.id.capture_photos)
    private val camera = content.findViewById<MaterialButton>(R.id.capture_take)
    private val picker = content.findViewById<MaterialButton>(R.id.capture_choose)
    private val dialog = MaterialAlertDialogBuilder(activity)
        .setTitle(R.string.capture_title)
        .setView(content)
        .setNegativeButton(R.string.capture_cancel, null)
        .setPositiveButton(R.string.capture_approve) { _, _ -> onDraft(draft) }
        .setOnDismissListener { onDismiss() }
        .show()
    private var detail: AlertDialog? = null

    init {
        camera.setOnClickListener { take() }
        picker.setOnClickListener { choose() }
        busy(false)
        session.detail?.let { index -> showPhoto(index) }
    }

    fun dismiss() {
        detail?.setOnDismissListener(null)
        detail?.dismiss()
        dialog.dismiss()
    }

    fun busy(reading: Boolean) {
        camera.isEnabled = !reading && remaining > 0
        picker.isEnabled = camera.isEnabled
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = !reading && photos.isNotEmpty()
        strip.removeAllViews()
        matches.removeAllViews()
        if (reading) {
            summary.setText(R.string.capture_reading)
            return
        }
        photos.forEachIndexed { index, photo -> strip.addView(thumbnail(index, photo)) }
        val texts = photos.map { it.text }
        val label = readLabel(texts, barcode)
        draft = label.copy(name = packageNameHint(texts).ifBlank { label.name })
        if (texts.isNotEmpty()) {
            val candidates = packageMatches(texts, foods)
            if (candidates.isNotEmpty()) matches.mealLabel(activity.getString(R.string.capture_matches), true)
            for (food in candidates) {
                matches.mealAction(activity.getString(R.string.capture_candidate, food.name, food.serving)) {
                    if (dialog.isShowing) onMatch(food)
                }
            }
        }
        summary.text = when {
            photos.isEmpty() -> activity.getString(R.string.capture_hint)
            draft == LabelDraft(barcode = barcode) -> activity.getString(R.string.capture_empty)
            else -> describe(draft)
        }
        if (remaining == 0) summary.append("\n" + activity.getString(R.string.capture_limit))
    }

    private fun describe(label: LabelDraft): String {
        val unknown = activity.getString(R.string.capture_unknown)
        fun amount(number: Double?, unit: String) = number?.let { "${it.toString().removeSuffix(".0")} $unit" } ?: unknown
        return activity.getString(
            R.string.capture_summary, label.name.ifBlank { unknown }, label.serving.ifBlank { unknown },
            amount(label.kcal, "kcal"), amount(label.protein, "g"), amount(label.carbs, "g"), amount(label.fat, "g"),
        )
    }

    private fun dp(value: Int) = (activity.resources.displayMetrics.density * value).toInt()

    private fun thumbnail(index: Int, photo: LabelPhoto): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val title = activity.getString(R.string.capture_photo, index + 1)
        addView(ImageView(activity).apply {
            contentDescription = title
            setImageBitmap(photo.preview)
            setPadding(dp(4))
            setOnClickListener { showPhoto(index) }
        }, dp(120), dp(120))
        addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.capture_remove)
            setOnClickListener {
                photos.removeAt(index)
                busy(false)
            }
        }, MATCH_PARENT, WRAP_CONTENT)
    }

    private fun showPhoto(index: Int) {
        val photo = photos.getOrNull(index) ?: return
        session.detail = index
        val title = activity.getString(R.string.capture_photo, index + 1)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(ImageView(activity).apply {
                contentDescription = title
                adjustViewBounds = true
                setImageBitmap(photo.preview)
            }, MATCH_PARENT, WRAP_CONTENT)
            addView(TextView(activity).apply {
                setPadding(dp(16))
                text = photo.text.ifBlank { activity.getString(R.string.capture_unknown) }
                setTextIsSelectable(true)
            })
        }
        detail = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.capture_done, null)
            .setOnDismissListener {
                session.detail = null
                detail = null
            }
            .show()
    }
}