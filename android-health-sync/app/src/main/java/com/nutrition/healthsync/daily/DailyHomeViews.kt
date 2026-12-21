package com.nutrition.healthsync.daily

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import androidx.core.view.setPadding
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.nutrition.healthsync.R
import java.text.NumberFormat
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
internal fun Number.display(decimals: Int = 0): String = NumberFormat.getNumberInstance(Locale.UK).apply {
    maximumFractionDigits = decimals
}.format(this)

internal fun LinearLayout.row(top: Int = 0): LinearLayout = LinearLayout(context).also {
    it.gravity = Gravity.CENTER_VERTICAL
    addView(it, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(top) })
}

internal fun LinearLayout.column(top: Int = 0, expand: Boolean = false): LinearLayout = row(top).apply {
    orientation = LinearLayout.VERTICAL
    if (expand) layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
}

internal fun LinearLayout.panel(background: Int = R.drawable.dash_panel) = column(12).apply {
    setBackgroundResource(background)
    setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
}

internal fun LinearLayout.caption(
    value: String, size: Int = 14, color: Int = R.color.dash_muted, bold: Boolean = false,
    expand: Boolean = false, top: Int = 0,
): TextView = TextView(context).also {
    it.text = value
    it.textSize = size.toFloat()
    it.setTextColor(context.getColor(color))
    if (bold) it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    it.setPadding(0, context.dp(top), 0, 0)
    addView(it, if (expand) LayoutParams(0, WRAP_CONTENT, 1f) else LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
}

internal fun LinearLayout.heading(value: String, expand: Boolean = false) =
    caption(value, 20, R.color.dash_text, bold = true, expand = expand).apply { isAccessibilityHeading = true }

internal fun LinearLayout.action(
    title: String, expand: Boolean = false, primary: Boolean = false, click: () -> Unit,
): MaterialButton = MaterialButton(context).also {
    it.text = title
    it.isAllCaps = false
    it.minHeight = context.dp(48)
    it.minWidth = context.dp(48)
    it.setPaddingRelative(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
    if (!primary) {
        it.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        it.setTextColor(context.getColor(R.color.dash_blue))
        it.elevation = 0f
        it.stateListAnimator = null
    }
    it.setOnClickListener { click() }
    addView(it, if (expand) LayoutParams(0, WRAP_CONTENT, 1f) else LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
}

internal fun LinearLayout.icon(image: Int, label: String, click: () -> Unit) = ImageButton(context).also {
    it.setImageResource(image)
    it.contentDescription = label
    it.setBackgroundResource(android.R.drawable.list_selector_background)
    it.setOnClickListener { click() }
    addView(it, LayoutParams(context.dp(48), context.dp(48)))
}

internal fun LinearLayout.detail(
    title: String, detail: String, label: String, chevron: Boolean = false, click: () -> Unit,
) {
    column(expand = true).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        minimumHeight = context.dp(60)
        setPadding(0, context.dp(8), 0, context.dp(8))
        caption(title, 16, R.color.dash_text, bold = true).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            if (chevron) {
                layoutParams.width = MATCH_PARENT
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_right, 0)
            }
        }
        caption(detail, top = 2).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = label
        isFocusable = true
        setBackgroundResource(android.R.drawable.list_selector_background)
        setOnClickListener { click() }
    }
}

private fun LinearLayout.meter(amount: Double, goal: Double, color: Int, track: Int) {
    addView(LinearProgressIndicator(context).apply {
        setIndicatorColor(context.getColor(color))
        trackColor = context.getColor(track)
        trackThickness = context.dp(7)
        trackCornerRadius = context.dp(4)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        progress = ((amount / goal).coerceIn(0.0, 1.0) * 100).roundToInt()
    }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
}

internal fun LinearLayout.diarySummary(day: Day) {
    val totals = day.entries.homeTotals()
    panel(R.drawable.dash_tile).apply {
        val goal = day.goal?.takeIf { it > 0 }
        val energy = if (goal == null) context.getString(R.string.daily_home_calories, totals.kcal.display())
            else context.getString(R.string.daily_home_summary, totals.kcal.display(), goal.display())
        caption(energy, 17, R.color.dash_blue, bold = true)
        caption(context.getString(R.string.daily_home_macros, totals.protein.display(1),
            totals.carbs.display(1), totals.fat.display(1)), top = 4)
    }
}

internal fun LinearLayout.nutrition(day: Day) {
    val total = day.entries.homeTotals()
    val goal = day.goal?.takeIf { it > 0 }
    val calories = goal?.let { abs(it - total.kcal) } ?: total.kcal
    val label = when {
        goal == null -> R.string.daily_home_eaten
        total.kcal > goal -> R.string.daily_home_over
        else -> R.string.daily_home_remaining
    }
    val hero = MaterialCardView(context).apply {
        setCardBackgroundColor(Color.TRANSPARENT)
        radius = context.dp(24).toFloat()
        cardElevation = 0f
        strokeWidth = 0
    }
    addView(hero, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
    hero.addView(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.daily_home_orbit)
        setPadding(context.dp(20))
        row().apply {
            gravity = Gravity.BOTTOM
            if (resources.configuration.fontScale > 1.3f) orientation = LinearLayout.VERTICAL
            caption(calories.display(), 38, android.R.color.white, bold = true).letterSpacing = -0.035f
            caption(context.getString(label), 16, android.R.color.white, bold = true).apply {
                if (resources.configuration.fontScale <= 1.3f) setPaddingRelative(context.dp(8), 0, 0, context.dp(5))
            }
        }
        if (goal != null) {
            meter(total.kcal, goal, R.color.daily_home_accent, R.color.daily_home_track)
            caption(context.getString(R.string.daily_home_summary, total.kcal.display(), goal.display()),
                color = android.R.color.white, top = 10)
        } else {
            caption(context.getString(R.string.daily_home_no_goal), color = android.R.color.white)
        }
    }, MATCH_PARENT, WRAP_CONTENT)
    panel().row().apply {
        gravity = Gravity.TOP
        macro(R.string.daily_home_protein, total.protein, day.proteinGoal, R.color.dash_blue)
        macro(R.string.daily_home_carbs, total.carbs, day.carbsGoal, R.color.dash_green)
        macro(R.string.daily_home_fat, total.fat, day.fatGoal, R.color.dash_warn)
    }
}

private fun LinearLayout.macro(label: Int, amount: Double, target: Double?, color: Int) {
    val goal = target?.takeIf { it > 0 }
    val grams = if (goal == null) context.getString(R.string.daily_home_grams, amount.display(1))
        else context.getString(R.string.daily_home_target, amount.display(1), goal.display(1))
    column(expand = true).apply {
        setPaddingRelative(0, 0, context.dp(6), 0)
        caption(context.getString(label), 14, R.color.dash_text, bold = true)
        caption(grams, 13, top = 3)
        if (goal != null) meter(amount, goal, color, R.color.dash_border)
    }
}

private fun Context.readingDay(value: Measure, today: LocalDate): String = when (value.date) {
    today.toString() -> {
        val time = runCatching { OffsetDateTime.parse(value.observedAt).atZoneSameInstant(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm", Locale.UK)) }.getOrNull()
        listOfNotNull(getString(R.string.daily_home_today), time).joinToString(" ")
    }
    today.minusDays(1).toString() -> getString(R.string.daily_home_yesterday)
    else -> runCatching { LocalDate.parse(value.date).format(DateTimeFormatter.ofPattern("d MMM", Locale.UK)) }
        .getOrDefault(value.date)
}

internal fun LinearLayout.activitySummary(day: Day?, latest: Measure?, today: LocalDate, history: () -> Unit) {
    val unknown = context.getString(R.string.daily_home_unknown)
    panel().row().apply {
        gravity = Gravity.TOP
        column(expand = true).apply {
            caption(context.getString(R.string.daily_home_steps))
            caption(day?.steps?.display() ?: unknown, 17, R.color.dash_green, bold = true, top = 3)
        }
        column(expand = true).apply {
            caption(context.getString(R.string.daily_home_exercise))
            val exercise = day?.exercise?.let { context.getString(R.string.daily_home_calories, it.display()) }
            caption(exercise ?: unknown, 17, R.color.dash_green, bold = true, top = 3)
        }
        column(expand = true).apply {
            minimumHeight = context.dp(48)
            isFocusable = true
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { history() }
            caption(context.getString(R.string.daily_home_weight), color = R.color.dash_blue)
                .setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_right, 0)
            val weight = latest?.let { context.getString(R.string.daily_home_kg, it.weight.display(2)) }
            caption(weight ?: unknown, 17, R.color.dash_blue, bold = true, top = 3)
            val whenMeasured = latest?.let { context.readingDay(it, today) }
            if (whenMeasured != null) caption(whenMeasured, 12)
            contentDescription = listOfNotNull(context.getString(R.string.daily_home_weight_history),
                weight, whenMeasured).joinToString(", ")
        }
    }
}
