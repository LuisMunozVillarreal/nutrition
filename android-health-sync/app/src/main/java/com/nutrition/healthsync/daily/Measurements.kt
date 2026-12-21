package com.nutrition.healthsync.daily

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDragHandleView
import com.google.android.material.button.MaterialButton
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
    private var showBodyFat = false
    private var saving = false
    private var submission: Measure? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::weight.isInitialized) return
        outState.putString("weight", weight.text.toString())
        outState.putString("fat", bodyFat.text.toString())
        outState.putBoolean("showBodyFat", showBodyFat)
        outState.putBoolean("focusBodyFat", bodyFat.isFocused)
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
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val error = TextView(context).apply {
            setTextColor(context.getColor(R.color.dash_warn))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            isVisible = false
            doAfterTextChanged { isVisible = !it.isNullOrEmpty() }
        }
        val pendingTime = savedInstanceState?.getString("observation")?.let(OffsetDateTime::parse)
        val date = pendingTime?.toLocalDate() ?: LocalDate.now()
        fun bind(save: View, cancel: View) {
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
        // The API and local queue both provide newest first, including same-day readings.
        val readings = initial.snapshot.measurements
        val dialog = if (requireArguments().getBoolean("focusWeight")) {
            weightSheet(content, error, readings.firstOrNull(), date, savedInstanceState, ::bind)
        } else {
            historyDialog(content, error, readings, date, savedInstanceState, ::bind)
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

    private fun weightSheet(
        content: LinearLayout, error: TextView, latest: Measure?, date: LocalDate,
        state: Bundle?, bind: (View, View) -> Unit,
    ): Dialog {
        val context = content.context
        val sheet = BottomSheetDialog(context, R.style.WeightSheetTheme)
        val padding = context.dp(20)
        content.setPadding(padding, 0, padding, padding)
        content.addView(BottomSheetDragHandleView(context).apply { setPadding(0, 0, 0, 0) }, MATCH_PARENT, context.dp(24))
        val header = content.row()
        header.heading(getString(R.string.daily_home_log_weight), expand = true).textSize = 23f
        val close = header.action("×") { if (!saving) dismiss() }.apply {
            contentDescription = getString(R.string.weight_sheet_close)
            textSize = 24f
            insetTop = 0
            insetBottom = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(context.dp(48), context.dp(48))
            backgroundTintList = ColorStateList.valueOf(context.getColor(R.color.dash_bg))
            setTextColor(context.getColor(R.color.dash_text))
        }
        val alreadyLogged = latest?.date == date.toString()
        if (latest != null) {
            val day = LocalDate.parse(latest.date)
            val whenRead = if (day == date.minusDays(1)) getString(R.string.weight_sheet_yesterday)
                else day.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK))
            val label = if (alreadyLogged) R.string.weight_sheet_already else R.string.weight_sheet_last
            content.caption(getString(label, latest.weight.toString(), whenRead), top = 6)
        }
        fun LinearLayout.field(unit: String, placeholder: String, label: Int, key: String, size: Float): TextInputEditText {
            val layout = TextInputLayout(context, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
                isHintEnabled = false
                suffixText = unit
                val radius = context.dp(16).toFloat()
                setBoxCornerRadii(radius, radius, radius, radius)
            }
            addView(layout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) })
            return TextInputEditText(layout.context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setSingleLine()
                imeOptions = EditorInfo.IME_ACTION_DONE
                hint = placeholder
                contentDescription = getString(label)
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                textSize = size
                setTypeface(typeface, Typeface.BOLD)
                minHeight = context.dp(66)
                setText(state?.getString(key))
                layout.addView(this, MATCH_PARENT, WRAP_CONTENT)
            }
        }
        weight = content.field("kg", "0.0", R.string.weight_sheet_kg_label, "weight", 32f)
        showBodyFat = state?.getBoolean("showBodyFat") == true || !state?.getString("fat").isNullOrEmpty()
        val optional = content.column().apply { isVisible = showBodyFat }
        bodyFat = optional.field("%", getString(R.string.weight_sheet_fat_hint), R.string.weight_sheet_fat_label, "fat", 18f)
        fun focus(field: TextInputEditText) {
            field.requestFocus()
            WindowCompat.getInsetsController(requireNotNull(sheet.window), field).show(WindowInsetsCompat.Type.ime())
        }
        val addFat = content.row().apply { isVisible = !showBodyFat }
        addFat.action(getString(R.string.weight_sheet_add_fat)) {
            if (!saving) {
                showBodyFat = true
                addFat.isVisible = false
                optional.isVisible = true
                focus(bodyFat)
            }
        }.apply {
            setPaddingRelative(0, 0, 0, 0)
            textSize = 16f
        }
        content.addView(error)
        val action = if (alreadyLogged) R.string.weight_sheet_save_another else R.string.weight_sheet_save
        val save = MaterialButton(context).apply {
            setText(action)
            isAllCaps = false
            insetTop = 0
            insetBottom = 0
            minHeight = context.dp(52)
            cornerRadius = context.dp(16)
            textSize = 16f
        }
        content.addView(save, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        val scroll = NestedScrollView(context).apply { addView(content) }
        // The sheet style leaves bottom padding to this scroll viewport, including in landscape.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(0, 0, 0, bottom)
            insets
        }
        sheet.setContentView(scroll)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        sheet.setOnShowListener {
            bind(save, close)
            if (!saving) focus(if (showBodyFat && state?.getBoolean("focusBodyFat") == true) bodyFat else weight)
        }
        for (field in listOf(weight, bodyFat)) {
            field.setOnEditorActionListener { _, id, _ -> id == EditorInfo.IME_ACTION_DONE && save.performClick() }
        }
        return sheet
    }

    private fun historyDialog(
        content: LinearLayout, error: TextView, readings: List<Measure>, date: LocalDate,
        savedInstanceState: Bundle?, bind: (View, View) -> Unit,
    ): Dialog {
        val context = content.context
        val padding = context.dp(20)
        content.setPadding(padding, padding / 2, padding, 0)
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
        content.addView(error)
        val history = readings.take(14).asReversed()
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
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.daily_home_measure)
            .setView(ScrollView(context).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Save", null)
            .create()
        dialog.setOnShowListener {
            bind(dialog.getButton(DialogInterface.BUTTON_POSITIVE), dialog.getButton(DialogInterface.BUTTON_NEGATIVE))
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
