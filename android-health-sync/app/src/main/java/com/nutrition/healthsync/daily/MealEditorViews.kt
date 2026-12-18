package com.nutrition.healthsync.daily

import android.app.DatePickerDialog
import android.content.Context
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.nutrition.healthsync.R
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Job

internal fun Double.mealText() = toBigDecimal().stripTrailingZeros().toPlainString()

private val dateFormat = DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.ENGLISH)
internal fun String.mealDate() = LocalDate.parse(this).format(dateFormat)
internal fun String.mealTitle() = replaceFirstChar { it.titlecase(Locale.ENGLISH) }
private fun Context.mealDp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

internal class MealForm(context: Context, val account: String, title: Int, action: Int?) {
    var busy = false
    var pendingRead: Job? = null
    val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.mealDp(22), context.mealDp(8), context.mealDp(22), context.mealDp(8))
    }
    val dialog = MaterialAlertDialogBuilder(context).setTitle(title)
        .setView(ScrollView(context).apply { addView(body) })
        .setNegativeButton(R.string.meal_editor_cancel, null)
        .apply { if (action != null) setPositiveButton(action, null) }.create()
    val submit get() = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

    fun show(onSubmit: (() -> Unit)? = null) {
        dialog.show()
        if (onSubmit != null) submit.setOnClickListener { onSubmit() }
    }
}

internal fun LinearLayout.mealLabel(value: String, heading: Boolean = false) = TextView(context).apply {
    text = value
    setTextAppearance(if (heading) com.google.android.material.R.style.TextAppearance_Material3_TitleMedium
        else com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
    setTextColor(context.getColor(if (heading) R.color.dash_text else R.color.dash_muted))
    setPadding(0, context.mealDp(8), 0, context.mealDp(4))
    this@mealLabel.addView(this, MATCH_PARENT, WRAP_CONTENT)
}

internal fun LinearLayout.mealAction(value: String, click: () -> Unit) = MaterialButton(
    context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle,
).apply {
    text = value
    setOnClickListener { click() }
    this@mealAction.addView(this, MATCH_PARENT, WRAP_CONTENT)
}

internal fun LinearLayout.mealChoices(values: List<String>, initial: String, select: (String) -> Unit) {
    val group = ChipGroup(context).apply {
        isSingleSelection = true
        isSelectionRequired = true
        chipSpacingHorizontal = context.mealDp(5)
        chipSpacingVertical = 0
    }
    for (value in values) {
        val chip = Chip(context).apply {
            id = View.generateViewId()
            text = value.mealTitle()
            isCheckable = true
            setEnsureMinTouchTargetSize(true)
            setOnClickListener { select(value) }
        }
        group.addView(chip)
        if (value == initial) group.check(chip.id)
    }
    addView(group, MATCH_PARENT, WRAP_CONTENT)
}

internal fun LinearLayout.mealDateButton(initial: String, title: (String) -> String, chosen: (String) -> Unit) {
    var date = LocalDate.parse(initial)
    val button = mealAction(title(initial.mealDate())) {}
    button.setOnClickListener {
        DatePickerDialog(context, { _, year, month, day ->
            date = LocalDate.of(year, month + 1, day)
            button.text = title(date.format(dateFormat))
            chosen(date.toString())
        }, date.year, date.monthValue - 1, date.dayOfMonth).show()
    }
}

internal fun LinearLayout.mealField(label: Int, value: String, numeric: Boolean = false): TextInputLayout {
    val field = TextInputLayout(context).apply {
        hint = context.getString(label)
        addView(TextInputEditText(context).apply {
            isSingleLine = true
            if (numeric) {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setSelectAllOnFocus(true)
            }
            setText(value)
        }, MATCH_PARENT, WRAP_CONTENT)
        editText!!.doAfterTextChanged { error = null }
    }
    addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.mealDp(8) })
    return field
}

internal fun TextInputLayout.content() = editText!!.text.toString().trim()

internal fun TextInputLayout.invalid(message: Int): Nothing? {
    error = context.getString(message)
    editText!!.requestFocus()
    return null
}

internal fun TextInputLayout.quantity() = servingCount(content()) ?: invalid(R.string.meal_editor_invalid_quantity)