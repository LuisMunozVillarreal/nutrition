package com.nutrition.healthsync.daily

import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.nutrition.healthsync.R

/** Keep the input and keyboard in place as the catalogue and favourites change. */
internal class DailyHomeFoods(val ownerKey: String, saved: Bundle? = null) {
    private var filter = FoodList.ALL
    private var query = ""
    private var limit = PAGE
    private lateinit var logDate: TextView
    private lateinit var results: LinearLayout
    private lateinit var picker: MealPicker
    private lateinit var favourites: Set<String>
    private lateinit var onPick: (Food) -> Unit
    private lateinit var onFavourite: (Food) -> Unit

    init {
        if (ownerKey.isNotEmpty() && saved?.getString("food_owner") == ownerKey) {
            filter = FoodList.entries.firstOrNull { it.name == saved.getString("food_filter") } ?: FoodList.ALL
            query = saved.getString("food_query").orEmpty()
        }
    }

    fun save(out: Bundle) {
        if (ownerKey.isEmpty()) return
        out.putString("food_owner", ownerKey)
        out.putString("food_filter", filter.name)
        out.putString("food_query", query)
    }

    fun attachedTo(body: LinearLayout) = ::results.isInitialized && results.parent === body

    fun attach(
        body: LinearLayout, state: DiaryState, date: String,
        scan: () -> Unit, pick: (Food) -> Unit, favourite: (Food) -> Unit,
    ) = with(body) {
        onPick = pick
        onFavourite = favourite
        row().apply {
            column(expand = true).apply {
                heading(context.getString(R.string.daily_home_foods))
                logDate = caption("")
            }
            icon(R.drawable.daily_home_scan, context.getString(R.string.daily_home_scan), scan)
        }
        val search = TextInputLayout(context).apply {
            isSaveFromParentEnabled = false
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            hint = context.getString(R.string.daily_home_search)
            endIconMode = TextInputLayout.END_ICON_CLEAR_TEXT
            addView(TextInputEditText(context).apply {
                setSingleLine()
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setText(query)
                setSelection(query.length)
                doAfterTextChanged {
                    query = it.toString()
                    limit = PAGE
                    display()
                }
            }, MATCH_PARENT, WRAP_CONTENT)
        }
        addView(search, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        val filters = ChipGroup(context).apply {
            isSaveFromParentEnabled = false
            isSingleSelection = true
            isSelectionRequired = true
            setChipSpacingVertical(0)
        }
        for ((kind, label) in listOf(
            FoodList.ALL to R.string.daily_home_all, FoodList.RECENT to R.string.daily_home_recent,
            FoodList.FAVOURITES to R.string.daily_home_favourites, FoodList.RECIPES to R.string.daily_home_recipes,
        )) {
            filters.addView(Chip(context).apply {
                id = View.generateViewId()
                setText(label)
                isCheckable = true
                isChecked = filter == kind
                setEnsureMinTouchTargetSize(true)
                setOnClickListener {
                    filter = kind
                    limit = PAGE
                    display()
                }
            })
        }
        addView(filters, MATCH_PARENT, WRAP_CONTENT)
        results = panel()
        update(state, date)
    }

    fun update(state: DiaryState, date: String) {
        logDate.text = logDate.context.getString(R.string.daily_home_log_date, date)
        picker = MealPicker(state)
        favourites = state.favourites
        display()
    }

    private fun display(): Unit = with(results) {
        removeAllViews()
        val foods = picker.find(filter, query)
        if (foods.isEmpty()) {
            val empty = if (filter == FoodList.ALL && query.isBlank()) R.string.daily_home_none
                else R.string.daily_home_empty
            caption(context.getString(empty))
        }
        for (food in foods.take(limit)) {
            val amount = context.getString(R.string.daily_home_food, food.serving, food.kcal.display())
            val subtitle = if (food.recipe) context.getString(R.string.daily_home_recipe, amount) else amount
            row().apply {
                detail(food.name, subtitle, context.getString(R.string.daily_home_pick, food.name, subtitle)) {
                    onPick(food)
                }
                val saved = food.id in favourites
                val label = if (saved) R.string.daily_home_remove else R.string.daily_home_favourite
                icon(if (saved) R.drawable.daily_home_starred else R.drawable.daily_home_star,
                    context.getString(label, food.name)) { onFavourite(food) }
            }
        }
        if (foods.size > limit) {
            row().action(context.getString(R.string.daily_home_more), expand = true) {
                limit += PAGE
                display()
            }
        }
    }

    companion object {
        private const val PAGE = 25
    }
}
