package com.nutrition.healthsync.daily

import android.app.DatePickerDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.nutrition.healthsync.R
import java.time.LocalDate

internal class LogFoodPicker(
    private val activity: AppCompatActivity,
    state: DiaryState,
    private var date: String,
    private var target: String,
    close: () -> Unit,
    private val accept: (LogFoodPicker, MealEditor.() -> Unit) -> Unit,
) : LinearLayout(activity) {
    val account = state.ownerKey
    private val home = activity.findViewById<View>(R.id.daily_home_root)
    private val back = activity.onBackPressedDispatcher.addCallback(activity) { close() }
    private val picker = MealPicker(state)
    private var calendar: DatePickerDialog? = null
    private val search = TextInputEditText(activity)
    private val results = LinearLayout(activity).apply { orientation = VERTICAL }
    private val destination = TextView(activity)
    private val copyTitle = TextView(activity)
    private lateinit var copySource: TextView
    private val gutter = context.dp(16)
    private fun text(id: Int, vararg values: Any) = context.getString(id, *values)

    init {
        orientation = VERTICAL
        setBackgroundResource(R.color.dash_bg)
        isFocusableInTouchMode = true
        isSaveFromParentEnabled = false
        ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            val edges = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
            insets
        }
        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(gutter, 0, gutter, gutter)
        }
        addView(ScrollView(context).apply { addView(body) }, LayoutParams(MATCH_PARENT, 0, 1f))
        header(body, close)
        searchBar(body)
        catalogue(body)
        updateDestination()
        addView(View(context).apply { setBackgroundResource(R.color.dash_border) }, MATCH_PARENT, context.dp(1))
        row().apply {
            setBackgroundResource(R.color.dash_card)
            setPadding(gutter, context.dp(10), gutter, context.dp(10))
            softAction(R.string.meal_editor_new, R.drawable.log_food_add, expand = true) {
                val name = query.takeUnless { it.all(Char::isDigit) }.orEmpty()
                select { review(date, target, LabelDraft(name = name)) }
            }
        }
        // Keep the selected day and its scroll position. Home consumes insets, so dispatch here first.
        home?.visibility = INVISIBLE
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(this, 0, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        requestFocus()
        requestApplyInsets()
    }

    fun dismiss() {
        back.remove()
        calendar?.dismiss()
        WindowCompat.getInsetsController(activity.window, this).hide(WindowInsetsCompat.Type.ime())
        (parent as? ViewGroup)?.removeView(this)
        home?.visibility = VISIBLE
    }

    private fun select(action: MealEditor.() -> Unit) = accept(this, action)
    private val query get() = search.text.toString().trim()

    private fun LinearLayout.softAction(label: Int, image: Int, expand: Boolean = false, click: () -> Unit) {
        action(text(label), expand, click = click).apply {
            backgroundTintList = ColorStateList.valueOf(context.getColor(R.color.dash_soft))
            cornerRadius = context.dp(14)
            insetTop = 0
            insetBottom = 0
            setTypeface(typeface, Typeface.BOLD)
            setIconResource(image)
            iconTint = ColorStateList.valueOf(currentTextColor)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = context.dp(5)
        }
    }

    private fun header(body: LinearLayout, close: () -> Unit) {
        val options = LinearLayout(context).apply { orientation = VERTICAL; isVisible = false }
        body.row().apply {
            minimumHeight = context.dp(92)
            icon(R.drawable.ic_arrow_back, text(R.string.upload_back), close).imageTintList =
                ColorStateList.valueOf(context.getColor(R.color.dash_blue))
            column(expand = true).apply {
                heading(text(R.string.meal_editor_add)).apply {
                    textSize = 25f
                    setTypeface(typeface, Typeface.BOLD)
                }
                addView(destination, WRAP_CONTENT, WRAP_CONTENT)
                destination.apply {
                    setTextColor(context.getColor(R.color.dash_blue))
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, android.R.drawable.arrow_down_float, 0)
                    compoundDrawableTintList = textColors
                    compoundDrawablePadding = context.dp(4)
                }
                setOnClickListener { options.isVisible = !options.isVisible }
            }
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_brand) }, context.dp(34), context.dp(34))
        }
        body.addView(options)
        options.mealChoices(mealOptions, target) { target = it; updateDestination() }
        val changeDate = options.mealAction(text(R.string.meal_editor_date, date.mealDate())) {}
        changeDate.setOnClickListener {
            val day = LocalDate.parse(date)
            calendar = DatePickerDialog(context, { _, year, month, d ->
                date = LocalDate.of(year, month + 1, d).toString()
                changeDate.text = text(R.string.meal_editor_date, date.mealDate())
                updateDestination()
            }, day.year, day.monthValue - 1, day.dayOfMonth).also { it.show() }
        }
        options.mealAction(text(R.string.log_food_done)) { options.isVisible = false }
    }

    private fun updateDestination() {
        val day = LocalDate.parse(date)
        val today = LocalDate.now()
        val label = when (day) {
            today -> text(R.string.daily_home_today)
            today.minusDays(1) -> text(R.string.daily_home_yesterday)
            else -> date.mealDate()
        }
        destination.text = text(R.string.log_food_context, target.mealTitle(), label)
        destination.contentDescription = text(R.string.log_food_context, target.mealTitle(), date.mealDate())
        copyTitle.text = text(R.string.daily_home_copy_meal, target)
        copySource.text = if (day == today) text(R.string.daily_home_yesterday) else day.minusDays(1).toString().mealDate()
    }

    private fun searchBar(body: LinearLayout) {
        body.row().apply {
            setBackgroundResource(R.drawable.log_food_field)
            setPadding(context.dp(14), context.dp(4), context.dp(6), context.dp(4))
            addView(search, LayoutParams(0, WRAP_CONTENT, 1f))
            search.apply {
                setHint(R.string.meal_editor_search)
                background = null
                setPadding(0, 0, 0, 0)
                setTextColor(context.getColor(R.color.dash_text))
                setHintTextColor(context.getColor(R.color.dash_muted))
                textSize = 16f
                minHeight = context.dp(48)
                setSingleLine()
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.log_food_search, 0, 0, 0)
                compoundDrawablePadding = context.dp(8)
            }
            val clear = icon(android.R.drawable.ic_menu_close_clear_cancel, text(R.string.log_food_clear)) {
                search.text?.clear()
            }
            clear.isVisible = false
            clear.imageTintList = ColorStateList.valueOf(context.getColor(R.color.dash_muted))
            search.doAfterTextChanged { clear.isVisible = !it.isNullOrEmpty() }
            softAction(R.string.meal_editor_scan, R.drawable.log_food_camera) { select { scan(date, target) } }
        }
    }

    private fun copyCard(body: LinearLayout) = body.row(14).apply {
        setBackgroundResource(R.drawable.log_food_hero)
        setPadding(gutter, context.dp(10), gutter, context.dp(10))
        isFocusable = true
        setOnClickListener { select { copy(date, target) } }
        column(expand = true).apply {
            copySource = caption("", 13, R.color.daily_home_accent, bold = true)
            addView(copyTitle)
            copyTitle.apply {
                setTextColor(context.getColor(android.R.color.white))
                textSize = 21f
                setTypeface(typeface, Typeface.BOLD)
            }
            caption(text(R.string.log_food_portions), 14, android.R.color.white, bold = true).apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_right, 0)
                compoundDrawableTintList = textColors
            }
        }
        addView(ImageView(context).apply { setImageResource(R.drawable.log_food_harvest) }, context.dp(80), context.dp(80))
    }

    private fun catalogue(body: LinearLayout) {
        val card = copyCard(body)
        val compact = body.row().action(text(R.string.meal_editor_copy)) { select { copy(date, target) } }
        compact.setIconResource(R.drawable.daily_home_copy)
        val tabs = LinearLayout(context)
        body.addView(HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            setPadding(0, context.dp(8), 0, context.dp(8))
            addView(tabs)
        })
        val lookup = body.mealAction(text(R.string.meal_editor_check)) { select { lookup(date, target, query) } }
        results.setBackgroundResource(R.drawable.dash_panel)
        results.dividerDrawable = context.getDrawable(R.drawable.dash_divider)
        results.showDividers = SHOW_DIVIDER_MIDDLE
        body.addView(results)
        val labels = mapOf(FoodList.ALL to R.string.meal_editor_all, FoodList.RECENT to R.string.meal_editor_recent,
            FoodList.FAVOURITES to R.string.meal_editor_favourites, FoodList.RECIPES to R.string.meal_editor_recipes)
        var selected: FoodList? = null
        fun render() {
            // Search the whole catalogue by default, but keep an explicitly selected tab.
            val filter = selected ?: if (query.isEmpty()) FoodList.RECENT else FoodList.ALL
            card.isVisible = filter == FoodList.RECENT && query.isEmpty()
            compact.isVisible = !card.isVisible
            lookup.isVisible = query.isNotEmpty() && query.all(Char::isDigit)
            labels.keys.forEachIndexed { i, kind -> tabs.getChildAt(i).isSelected = filter == kind }
            results.removeAllViews()
            val matches = picker.find(filter, query)
            if (matches.isEmpty()) results.caption(text(R.string.meal_editor_none)).setPadding(gutter, gutter, gutter, gutter)
            page(matches, 0)
        }
        labels.forEach { (kind, label) ->
            tabs.action(text(label)) { selected = kind; render() }.apply {
                layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f)
                setPadding(context.dp(5), 0, context.dp(5), 0)
                cornerRadius = context.dp(14)
                insetTop = 0
                insetBottom = 0
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(context.getColorStateList(R.color.daily_home_selection))
                backgroundTintList = context.getColorStateList(R.color.daily_home_tab_background)
            }
        }
        search.doAfterTextChanged { render() }
        render()
    }

    private fun page(matches: List<Food>, offset: Int): Unit = with(results) {
        val end = minOf(offset + 12, matches.size)
        for (food in matches.subList(offset, end)) {
            row().apply {
                minimumHeight = context.dp(72)
                setPadding(gutter, context.dp(10), context.dp(10), context.dp(10))
                isFocusable = true
                val portion = text(R.string.meal_editor_portion, food.serving, food.kcal.mealText())
                contentDescription = text(R.string.daily_home_pick, food.name, portion)
                setOnClickListener { select { pick(date, food, target) } }
                column(expand = true).apply {
                    caption(food.name, 16, R.color.dash_text, bold = true)
                    caption(food.serving, 13, top = 2)
                }
                caption(text(R.string.daily_home_calories, food.kcal.mealText()), 14, R.color.dash_text).apply {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_right, 0)
                    compoundDrawableTintList = ColorStateList.valueOf(context.getColor(R.color.dash_muted))
                    compoundDrawablePadding = context.dp(6)
                }
            }
        }
        if (end < matches.size) {
            row().action(text(R.string.meal_editor_more), expand = true) {
                removeViewAt(childCount - 1)
                page(matches, end)
            }
        }
    }
}
