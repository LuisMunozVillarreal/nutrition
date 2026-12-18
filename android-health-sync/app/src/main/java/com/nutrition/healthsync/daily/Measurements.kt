package com.nutrition.healthsync.daily

import android.app.Dialog
import android.content.DialogInterface
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.nutrition.healthsync.R
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

fun showMeasurements(activity: AppCompatActivity, store: DiaryStore, focusWeight: Boolean = false) {
    val manager = activity.supportFragmentManager
    if (!manager.isStateSaved && manager.findFragmentByTag("measurements") == null) {
        MeasurementsDialog().apply {
            source = store
            arguments = Bundle().apply {
                putString("account", store.state.value.ownerKey)
                putBoolean("focusWeight", focusWeight)
            }
        }.show(manager, "measurements")
    }
}

class MeasurementsDialog : DialogFragment() {
    internal var source: DiaryStore? = null
    private lateinit var weight: TextInputEditText
    private lateinit var bodyFat: TextInputEditText
    private var saving = false
    private var submission: Measure? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::weight.isInitialized) return
        outState.putString("weight", weight.text.toString())
        outState.putString("fat", bodyFat.text.toString())
        submission?.let {
            outState.putString("observation", it.observedAt)
            outState.putString("submission", it.submissionId)
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val store = source ?: diary(context)
        val owner = arguments?.getString("account")
        val initial = store.state.value
        if (owner.isNullOrEmpty() || initial.ownerKey != owner) {
            return MaterialAlertDialogBuilder(context)
                .setMessage("Reopen Measurements after signing in.")
                .setPositiveButton(android.R.string.ok, null).create()
        }
        val padding = (context.resources.displayMetrics.density * 20).toInt()
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        fun field(label: String, key: String): TextInputEditText {
            val layout = TextInputLayout(context).apply { hint = label }
            content.addView(layout)
            return TextInputEditText(layout.context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setSingleLine()
                setText(savedInstanceState?.getString(key))
                layout.addView(this)
            }
        }
        val pendingTime = savedInstanceState?.getString("observation")?.let(OffsetDateTime::parse)
        val date = pendingTime?.toLocalDate() ?: LocalDate.now()
        val format = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
        fun label(text: String) {
            content.addView(TextView(context).apply {
                this.text = text
                setTextColor(context.getColor(R.color.dash_muted))
                setPadding(0, padding / 3, 0, padding / 3)
            })
        }
        label("New reading · ${date.format(format)}")
        weight = field("Weight (kg)", "weight")
        bodyFat = field("Body fat (%) · optional", "fat")
        val error = TextView(context).apply {
            setTextColor(context.getColor(R.color.dash_warn))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(error)
        // The API and local queue both provide newest first, including same-day readings.
        val history = initial.snapshot.measurements.take(14).asReversed()
        if (history.isNotEmpty()) {
            fun trend(name: String, unit: String, color: Int, value: (Measure) -> Double?) {
                val points = history.mapNotNull { m -> value(m)?.let { LocalDate.parse(m.date) to it } }
                if (points.isEmpty()) return
                val latest = points.last()
                label("$name · ${latest.second}$unit on ${latest.first.format(format)}")
                if (points.size > 1) {
                    content.addView(Trend(context, points, context.getColor(color), unit), -1, padding * 3)
                }
            }
            trend("Weight", " kg", R.color.dash_blue, Measure::weight)
            trend("Body fat", "%", R.color.dash_green, Measure::bodyFat)
        }
        val focusWeight = requireArguments().getBoolean("focusWeight")
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (focusWeight) R.string.daily_home_log_weight else R.string.daily_home_measure)
            .setView(ScrollView(context).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Save", null)
            .create()
        if (focusWeight && savedInstanceState == null) {
            weight.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        dialog.setOnShowListener {
            val save = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            val cancel = dialog.getButton(DialogInterface.BUTTON_NEGATIVE)
            fun enable(enabled: Boolean) {
                saving = !enabled
                isCancelable = enabled
                save.isEnabled = enabled
                cancel.isEnabled = enabled
                weight.isEnabled = enabled
                bodyFat.isEnabled = enabled
            }
            weight.doAfterTextChanged { error.text = "" }
            bodyFat.doAfterTextChanged { error.text = "" }
            save.setOnClickListener {
                if (saving) return@setOnClickListener
                val current = store.state.value
                if (current.ownerKey != owner) {
                    error.text = "Account changed. Reopen Measurements before saving."
                    return@setOnClickListener
                }
                val now = OffsetDateTime.now()
                val parsed = parseMeasure(now.toLocalDate().toString(), weight.text.toString(), bodyFat.text.toString())
                if (parsed == null) {
                    error.text = "Enter a positive weight and, if known, body fat between 0 and 100%. Use at most one decimal place."
                    return@setOnClickListener
                }
                val reading = submission ?: parsed.copy(
                    observedAt = now.toString(), submissionId = UUID.randomUUID().toString(),
                ).also { submission = it }
                enable(false)
                lifecycleScope.launch {
                    try {
                        store.measure(reading)
                        dailyMessage(context, "Measurement saved")
                        dismissAllowingStateLoss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        submission = null
                        error.text = "Could not save this reading. Check your account and try again."
                        enable(true)
                    }
                }
            }
            // A write may have committed just before recreation. Retry the identical request,
            // never a second observation, even if the device clock has advanced.
            if (pendingTime != null) {
                submission = parseMeasure(date.toString(), weight.text.toString(), bodyFat.text.toString())?.copy(
                    observedAt = pendingTime.toString(), submissionId = checkNotNull(savedInstanceState?.getString("submission")),
                )
                if (submission != null) save.performClick()
            }
        }
        // Keep observing while stopped: a background refresh can revoke diary access.
        lifecycleScope.launch {
            store.state.first { it.ownerKey != owner }
            submission = null
            weight.text?.clear()
            bodyFat.text?.clear()
            content.removeAllViews()
            dismissAllowingStateLoss()
        }
        return dialog
    }
}

private class Trend(context: Context, val points: List<Pair<LocalDate, Double>>, color: Int, unit: String) : View(context) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        strokeWidth = resources.displayMetrics.density * 2.5f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    init {
        contentDescription = points.joinToString { (date, value) -> "$date: $value$unit" }
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val low = points.minOf { it.second }
        val span = points.maxOf { it.second } - low
        val first = points.first().first.toEpochDay()
        val range = points.last().first.toEpochDay() - first
        val pad = line.strokeWidth * 2
        val path = Path()
        points.forEachIndexed { index, (date, value) ->
            val fraction = if (range > 0) (date.toEpochDay() - first).toFloat() / range else index.toFloat() / points.lastIndex
            val x = pad + (width - 2 * pad) * fraction
            val y = if (span == 0.0) height / 2f else height - pad - (height - 2 * pad) * ((value - low) / span).toFloat()
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            canvas.drawCircle(x, y, line.strokeWidth, line)
        }
        canvas.drawPath(path, line)
    }
}
