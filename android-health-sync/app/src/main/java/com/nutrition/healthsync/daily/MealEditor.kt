package com.nutrition.healthsync.daily

import android.content.DialogInterface
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import com.nutrition.healthsync.R
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MealEditor(
    private val activity: AppCompatActivity,
    private val store: DiaryStore,
    private val onSaved: (String) -> Unit,
) {
    private val capture = FoodCapture(activity)
    private val state get() = store.state.value
    private var current: MealForm? = null

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                current?.dialog?.dismiss()
                current = null
            }
        })
    }

    private fun text(id: Int, vararg values: Any) = activity.getString(id, *values)
    private fun form(title: Int, action: Int? = null): MealForm {
        current?.dialog?.dismiss()
        return MealForm(activity, state.snapshot.account, title, action).also { next ->
            current = next
            next.dialog.setOnDismissListener {
                next.pendingRead?.cancel()
                if (current === next) current = null
            }
        }
    }

    private fun active(account: String): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        if (account == state.snapshot.account) return true
        dailyMessage(activity, text(R.string.meal_editor_sign_in))
        return false
    }

    private fun failure(error: Exception): String =
        (error as? IllegalStateException)?.message ?: text(R.string.meal_editor_failure)

    // Keep corrections available after a failed write. Only the accepting form may finish it.
    private fun MealForm.commit(write: suspend () -> Unit, success: () -> Unit) {
        if (busy || !dialog.isShowing || !active(account)) return
        busy = true
        submit?.isEnabled = false
        activity.lifecycleScope.launch {
            try {
                write()
                if (dialog.isShowing && active(account)) success()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (dialog.isShowing && active(account)) dailyMessage(activity, failure(error))
            } finally {
                busy = false
                submit?.isEnabled = true
            }
        }
    }

    private fun MealForm.save(entries: List<Entry>, original: Entry? = null) {
        commit({ store.save(entries) }) {
            dialog.dismiss()
            onSaved(entries.first().date)
            if (original != null) offerUndo(account, original, entries.single())
        }
    }

    fun open(date: String, meal: String? = null) {
        val picker = MealPicker(state)
        val form = form(R.string.meal_editor_add)
        val body = form.body
        val target = suggestedMeal(meal, LocalTime.now().hour)
        body.mealLabel("${target.mealTitle()} · ${date.mealDate()}", true)
        val search = body.mealField(R.string.meal_editor_search, "")
        search.endIconMode = TextInputLayout.END_ICON_CLEAR_TEXT
        val barcode = body.mealAction(text(R.string.meal_editor_scan)) {
            if (active(form.account)) {
                val code = search.content()
                if (code.isNotBlank() && code.all(Char::isDigit)) lookup(date, target, code)
                else scan(date, target)
            }
        }
        body.mealAction(text(R.string.meal_editor_new)) {
            if (active(form.account)) review(date, target, LabelDraft(name = search.content().takeUnless {
                it.all(Char::isDigit)
            }.orEmpty()))
        }
        var filter = FoodList.ALL
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun render() {
            rows.removeAllViews()
            val query = search.content()
            barcode.setText(if (query.isNotEmpty() && query.all(Char::isDigit)) R.string.meal_editor_check
                else R.string.meal_editor_scan)
            val matches = picker.find(filter, query)
            if (matches.isEmpty()) rows.mealLabel(text(R.string.meal_editor_none))
            fun page(offset: Int) {
                for (food in matches.drop(offset).take(12)) {
                    rows.mealAction(food.name) { if (active(form.account)) pick(date, food, target) }
                    rows.mealLabel(text(R.string.meal_editor_portion, food.serving, food.kcal.mealText()))
                }
                if (offset + 12 < matches.size) {
                    rows.mealAction(text(R.string.meal_editor_more)) {
                        rows.removeViewAt(rows.childCount - 1)
                        page(offset + 12)
                    }
                }
            }
            page(0)
        }
        val filters = mapOf(
            text(R.string.meal_editor_all) to FoodList.ALL,
            text(R.string.meal_editor_recent) to FoodList.RECENT,
            text(R.string.meal_editor_favourites) to FoodList.FAVOURITES,
            text(R.string.meal_editor_recipes) to FoodList.RECIPES,
        )
        body.mealChoices(filters.keys.toList(), filters.keys.first()) {
            filter = filters.getValue(it)
            render()
        }
        body.addView(rows)
        search.editText!!.doAfterTextChanged { render() }
        render()
        form.dialog.setButton(DialogInterface.BUTTON_NEUTRAL, text(R.string.meal_editor_copy)) { _, _ ->
            if (active(form.account)) copy(date, target)
        }
        form.show()
    }

    fun pick(date: String, food: Food, meal: String? = null) {
        entryForm(Entry(date = date, meal = suggestedMeal(meal, LocalTime.now().hour), food = food,
            quantity = MealPicker(state).quantity(food)), editing = false)
    }

    fun edit(entry: Entry) = entryForm(entry, editing = true)

    private fun entryForm(entry: Entry, editing: Boolean) {
        val form = if (editing) form(R.string.meal_editor_edit, R.string.meal_editor_save)
            else form(R.string.meal_editor_add, R.string.meal_editor_add)
        val body = form.body
        var target = entry.meal
        val food = entry.food
        body.mealLabel(food.name, true)
        body.mealLabel("${food.serving} · ${entry.date.mealDate()}")
        val count = body.mealField(R.string.meal_editor_quantity, entry.quantity.mealText(), numeric = true)
        val total = body.mealLabel("").apply {
            setBackgroundResource(R.drawable.dash_tile_mint)
            setTextColor(activity.getColor(R.color.dash_green))
            val gap = (12 * resources.displayMetrics.density).toInt()
            setPadding(gap, gap, gap, gap)
        }
        fun updateTotal() {
            val quantity = servingCount(count.content())
            total.isVisible = quantity != null
            if (quantity != null) {
                fun amount(value: Double) = String.format(Locale.ENGLISH, "%.1f", value * quantity).removeSuffix(".0")
                total.text = text(R.string.meal_editor_total, amount(food.kcal), amount(food.protein),
                    amount(food.carbs), amount(food.fat))
            }
        }
        count.editText!!.doAfterTextChanged { updateTotal() }
        updateTotal()
        body.mealLabel(text(R.string.meal_editor_meal), true)
        body.mealChoices(mealOptions, target) { target = it }
        if (food.id.isNotEmpty()) {
            fun label() = text(if (food.id in state.favourites) R.string.meal_editor_unfavourite
                else R.string.meal_editor_favourite)
            val favourite = body.mealAction(label()) {}
            favourite.setOnClickListener {
                form.commit({ store.favourite(food) }) { favourite.text = label() }
            }
        }
        if (editing) {
            body.mealAction(text(R.string.meal_editor_delete)) {
                form.commit({ store.delete(entry) }) {
                    form.dialog.dismiss()
                    onSaved(entry.date)
                    offerUndo(form.account, entry, null)
                }
            }.setTextColor(activity.getColor(R.color.error))
        }
        form.show {
            val amount = count.quantity() ?: return@show
            form.save(listOf(entry.copy(meal = target, quantity = amount)), entry.takeIf { editing })
        }
    }

    private fun offerUndo(account: String, before: Entry, after: Entry?) {
        val message = if (after == null) R.string.meal_editor_deleted else R.string.meal_editor_updated
        Snackbar.make(activity.findViewById(android.R.id.content), message, Snackbar.LENGTH_LONG)
            .setAction(R.string.meal_editor_undo) {
                if (!active(account)) return@setAction
                activity.lifecycleScope.launch {
                    try {
                        val restored = if (after == null) before.copy(id = "", revision = "") else {
                            // A synced edit has a new revision. Never overwrite another edit with Undo.
                            val latest = state.snapshot.days.flatMap { it.entries }.find { it.id == before.id }
                            check(latest != null && latest.copy(revision = after.revision) == after) {
                                text(R.string.meal_editor_changed)
                            }
                            before.copy(revision = latest.revision)
                        }
                        store.save(listOf(restored))
                        if (active(account)) onSaved(before.date)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        dailyMessage(activity, failure(error))
                    }
                }
            }.show()
    }

    fun copy(date: String, meal: String) {
        val form = form(R.string.meal_editor_copy, R.string.meal_editor_copy)
        val body = form.body
        var from = LocalDate.parse(date).minusDays(1).toString()
        var to = date
        var target = meal
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val portions = mutableListOf<Pair<Entry, TextInputLayout>>()
        fun load(source: String) {
            form.pendingRead?.cancel()
            from = source
            portions.clear()
            rows.removeAllViews()
            form.submit.isEnabled = false
            fun render() {
                val entries = state.snapshot.days.find { it.date == source }?.entries.orEmpty()
                    .filter { it.meal == meal }
                if (entries.isEmpty()) rows.mealLabel(text(R.string.meal_editor_empty))
                entries.forEach { entry ->
                    rows.mealLabel(entry.food.name, true)
                    val input = rows.mealField(R.string.meal_editor_quantity, entry.quantity.mealText(), true)
                    input.helperText = entry.food.serving
                    portions.add(entry to input)
                }
                form.submit.isEnabled = entries.isNotEmpty()
            }
            if (!active(form.account)) return
            if (state.snapshot.days.any { it.date == source }) return render()
            rows.addView(LinearProgressIndicator(activity).apply { isIndeterminate = true })
            form.pendingRead = activity.lifecycleScope.launch {
                try {
                    store.refresh(source)
                    if (isActive && from == source && form.dialog.isShowing && active(form.account)) {
                        rows.removeAllViews()
                        render()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (isActive && from == source && form.dialog.isShowing && active(form.account)) {
                        rows.removeAllViews()
                        rows.mealLabel(failure(error))
                        rows.mealAction(text(R.string.meal_editor_retry)) { load(source) }
                    }
                }
            }
        }
        body.mealDateButton(from, { text(R.string.meal_editor_from, it, meal.mealTitle()) }, ::load)
        body.mealDateButton(to, { text(R.string.meal_editor_to, it) }) { to = it }
        body.mealChoices(mealOptions, target) { target = it }
        body.addView(rows)
        form.show {
            if (from == to && target == meal) {
                dailyMessage(activity, text(R.string.meal_editor_same))
                return@show
            }
            if (portions.isEmpty()) return@show
            val entries = portions.map { (entry, field) ->
                Entry(date = to, meal = target, food = entry.food, quantity = field.quantity() ?: return@show)
            }
            form.save(entries)
        }
        load(from)
    }

    fun scan(date: String, meal: String? = null) {
        val account = state.snapshot.account
        val source = current
        capture.scan { barcode ->
            if (active(account) && current === source && (source == null || source.dialog.isShowing)) {
                lookup(date, suggestedMeal(meal, LocalTime.now().hour), barcode)
            }
        }
    }

    internal fun lookup(date: String, meal: String, barcode: String) {
        val form = form(R.string.meal_editor_checking)
        val body = form.body
        body.mealLabel(barcode, true)
        val progress = LinearProgressIndicator(activity).apply { isIndeterminate = true }
        body.addView(progress)
        form.show()
        form.pendingRead = activity.lifecycleScope.launch {
            val food = try {
                store.lookup(barcode)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (form.dialog.isShowing && active(form.account)) {
                    progress.isVisible = false
                    form.dialog.setTitle(text(R.string.meal_editor_check))
                    body.mealLabel(failure(error))
                    body.mealAction(text(R.string.meal_editor_retry)) {
                        if (active(form.account)) lookup(date, meal, barcode)
                    }
                    body.mealAction(text(R.string.meal_editor_manual)) {
                        if (active(form.account)) review(date, meal, LabelDraft(barcode = barcode))
                    }
                }
                return@launch
            }
            if (!form.dialog.isShowing || !active(form.account)) return@launch
            when {
                food == null -> review(date, meal, LabelDraft(barcode = barcode), noMatch = true)
                food.id.isNotBlank() -> pick(date, food, meal)
                else -> review(date, meal, LabelDraft(food.name, barcode, food.serving, food.kcal,
                    food.protein, food.carbs, food.fat))
            }
        }
    }

    internal fun review(date: String, meal: String, draft: LabelDraft, noMatch: Boolean = false) {
        val title = if (draft.barcode.isBlank()) R.string.meal_editor_new else R.string.meal_editor_review
        val form = form(title, R.string.meal_editor_create)
        val body = form.body
        var target = meal
        if (draft.barcode.isNotBlank()) {
            body.mealLabel(draft.barcode)
            if (noMatch) body.mealLabel(text(R.string.meal_editor_no_match))
        }
        val read = body.mealAction(text(R.string.meal_editor_read)) {}
        val name = body.mealField(R.string.meal_editor_name, draft.name)
        val serving = body.mealField(R.string.meal_editor_serving, draft.serving).apply {
            helperText = text(R.string.meal_editor_serving_example)
        }
        body.mealLabel(text(R.string.meal_editor_per), true)
        fun nutrient(label: Int, value: Double?) = body.mealField(label, value?.mealText().orEmpty(), true)
        val kcal = nutrient(R.string.meal_editor_energy, draft.kcal)
        val protein = nutrient(R.string.meal_editor_protein, draft.protein)
        val carbs = nutrient(R.string.meal_editor_carbs, draft.carbs)
        val fat = nutrient(R.string.meal_editor_fat, draft.fat)
        body.mealLabel(date.mealDate(), true)
        body.mealChoices(mealOptions, target) { target = it }
        val count = body.mealField(R.string.meal_editor_quantity, "1", true)
        read.setOnClickListener {
            if (!active(form.account) || form.busy) return@setOnClickListener
            capture.labels(draft.barcode) { result ->
                if (!form.dialog.isShowing || !active(form.account)) return@labels
                if (result.name.isNotBlank()) name.editText!!.setText(result.name)
                serving.editText!!.setText(result.serving)
                // Each label has its own serving basis. Never mix old and new nutrient values.
                kcal.editText!!.setText(result.kcal?.mealText().orEmpty())
                protein.editText!!.setText(result.protein?.mealText().orEmpty())
                carbs.editText!!.setText(result.carbs?.mealText().orEmpty())
                fat.editText!!.setText(result.fat?.mealText().orEmpty())
            }
        }
        fun TextInputLayout.required(): String? {
            val label = content()
            return when {
                label.isEmpty() -> invalid(R.string.meal_editor_required)
                label.codePointCount(0, label.length) > 255 || label.any(Char::isISOControl) ->
                    invalid(R.string.meal_editor_label_length)
                else -> label
            }
        }
        fun TextInputLayout.number() = mealNumber(content()) ?: invalid(R.string.meal_editor_invalid)
        form.show {
            val food = Food(
                name = name.required() ?: return@show,
                serving = serving.required() ?: return@show,
                kcal = kcal.number() ?: return@show,
                protein = protein.number() ?: return@show,
                carbs = carbs.number() ?: return@show,
                fat = fat.number() ?: return@show,
                barcode = draft.barcode,
            )
            val servings = count.quantity() ?: return@show
            form.save(listOf(Entry(date = date, meal = target, food = food, quantity = servings)))
        }
    }
}