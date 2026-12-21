package com.nutrition.healthsync.daily

import android.content.DialogInterface
import android.text.InputType
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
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

// Python str.isprintable rejects Unicode categories C and Z except the ASCII space.
private val labelSpace = Regex("\\p{Zs}")
private val nonPrintable = Regex("[\\p{C}\\p{Zl}\\p{Zp}]")

class MealEditor internal constructor(
    private val activity: AppCompatActivity,
    private val store: DiaryStore,
    private val capture: FoodCapture,
    private val onSaved: (String) -> Unit,
) {
    constructor(activity: AppCompatActivity, store: DiaryStore, onSaved: (String) -> Unit) :
        this(activity, store, FoodCapture(activity), onSaved)

    private val retained = ViewModelProvider(activity)[MealEditorState::class.java]
    private val state get() = store.state.value
    private var current: MealForm? = null

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                val form = current
                if (form != null && !form.dialog.isShowing) discardReview()
                current = null
                form?.dialog?.dismiss()
            }
        })
        retained.review?.let { draft ->
            if (draft.owner.isEmpty() || draft.owner != state.ownerKey) discardReview()
            else when (draft) {
                is MealDraft -> showReview(draft)
                is MatchedDraft -> entryForm(draft.entry, editing = false, match = draft)
            }
        }
        retained.lookup?.let { request ->
            if (request.owner.isNotEmpty() && request.owner == state.ownerKey) showLookup(request)
            else discardReview()
        }
        retained.scan?.let { request ->
            if (request.owner == state.ownerKey) awaitScan(request) else retained.cancelScan()
        }
        activity.lifecycleScope.launch {
            store.state.collect { latest ->
                retained.scan?.let { if (it.owner != latest.ownerKey) retained.cancelScan() }
                val form = current ?: return@collect
                if (form.account != latest.ownerKey) {
                    discardReview()
                    form.dialog.dismiss()
                }
            }
        }
    }

    private fun discardReview() {
        retained.cancelScan()
        retained.lookup?.result?.cancel()
        retained.lookup = null
        capture.cancel()
        (retained.review as? MealDraft)?.capture?.clear()
        retained.review = null
    }

    private fun text(id: Int, vararg values: Any) = activity.getString(id, *values)
    private fun form(title: Int, action: Int? = null): MealForm {
        if (current != null) discardReview()
        // Restoring the underlying review does not supersede a scan launched over it.
        else if (retained.review == null) retained.cancelScan()
        current?.dialog?.dismiss()
        return MealForm(activity, state.ownerKey, title, action).also { next ->
            current = next
            next.dialog.setOnDismissListener {
                next.pendingRead?.cancel()
                if (current === next) {
                    discardReview()
                    current = null
                }
            }
        }
    }

    private fun active(account: String): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        if (account.isNotEmpty() && account == state.ownerKey) return true
        dailyMessage(activity, text(R.string.meal_editor_sign_in))
        return false
    }

    private fun failure(error: Exception): String =
        (error as? IllegalStateException)?.message ?: text(R.string.meal_editor_failure)

    // Keep corrections available after a failed write. Only the accepting form may finish it.
    private fun <T> MealForm.commit(write: suspend () -> T, success: (T) -> Unit) {
        if (busy || !dialog.isShowing || !active(account)) return
        busy = true
        submit?.isEnabled = false
        activity.lifecycleScope.launch {
            try {
                val result = write()
                if (dialog.isShowing && active(account)) success(result)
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

    private fun MealForm.save(entries: List<Entry>) {
        commit({ store.save(entries) }) {
            dialog.dismiss()
            onSaved(entries.first().date)
        }
    }

    private fun MealForm.change(before: Entry, after: Entry?) {
        commit({ store.changeWithUndo(before, after) }) { token ->
            dialog.dismiss()
            onSaved(after?.date ?: before.date)
            val message = if (after == null) R.string.meal_editor_deleted else R.string.meal_editor_updated
            offerUndo(account, before.date, message, token)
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

    private fun MealForm.saveDraft(session: EntryDraft, entry: Entry?) {
        commit({ retained.save(store, session, entry) }) {
            retained.review = null
            dialog.dismiss()
            onSaved(session.date)
        }
    }

    private fun entryForm(entry: Entry, editing: Boolean, match: MatchedDraft? = null) {
        val form = if (editing) form(R.string.meal_editor_edit, R.string.meal_editor_save)
            else form(R.string.meal_editor_add, R.string.meal_editor_add)
        retained.review = match
        val body = form.body
        var target = match?.meal ?: entry.meal
        var date = entry.date
        val food = entry.food
        body.mealLabel(food.name, true)
        if (editing) {
            body.mealLabel(food.serving)
            body.mealDateButton(date, { text(R.string.meal_editor_date, it) }) { date = it }
        } else body.mealLabel("${food.serving} · ${date.mealDate()}")
        val count = body.mealField(R.string.meal_editor_quantity, entry.quantity.mealText(), numeric = true)
        match?.bind(count, R.string.meal_editor_quantity)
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
        body.mealChoices(mealOptions, target) { target = it; match?.meal = it }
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
                form.change(entry, null)
            }.setTextColor(activity.getColor(R.color.error))
        }
        form.show {
            val amount = count.quantity() ?: return@show
            val after = entry.copy(date = date, meal = target, quantity = amount)
            when {
                editing -> form.change(entry, after)
                match != null -> form.saveDraft(match, after)
                else -> form.save(listOf(after))
            }
        }
        if (match?.saving != null) form.saveDraft(match, null)
    }

    private fun offerUndo(account: String, date: String, message: Int, token: String) {
        Snackbar.make(activity.findViewById(android.R.id.content), message, 4_000)
            .setAction(R.string.meal_editor_undo) {
                if (!active(account)) return@setAction
                activity.lifecycleScope.launch {
                    try {
                        store.undo(token)
                        if (active(account)) onSaved(date)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (active(account)) dailyMessage(activity, failure(error))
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
                // Pending copies depend on their immediate predecessor's receipt, not its ancestor.
                val linked = entry.id.isNotBlank() && (entry.revision.isNotBlank() || entry.sourceId.isNotBlank())
                Entry(date = to, meal = target, food = entry.food, quantity = field.quantity() ?: return@show,
                    sourceId = if (linked) entry.id else entry.sourceId,
                    sourceRevision = if (linked) entry.revision else entry.sourceRevision)
            }
            form.save(entries)
        }
        load(from)
    }

    fun scan(date: String, meal: String? = null) {
        val account = state.ownerKey
        if (!active(account)) return
        // A scan shortcut can arrive while a previous lookup is still on screen.
        if (retained.lookup != null) {
            discardReview()
            current?.dialog?.dismiss()
            current = null
        } else retained.cancelScan()
        val request = BarcodeScan(account, date, suggestedMeal(meal, LocalTime.now().hour), capture.scanner())
        retained.scan = request
        awaitScan(request)
    }

    private fun awaitScan(request: BarcodeScan) {
        val source = current
        activity.lifecycleScope.launch {
            val code = try {
                request.result.await()
            } catch (cancelled: CancellationException) {
                // A rotating activity stops waiting, but only scanner cancellation ends the request.
                if (isActive && retained.scan === request) retained.scan = null
                throw cancelled
            }
            activity.lifecycle.withResumed {
                if (retained.scan !== request) return@withResumed
                retained.scan = null
                if (!active(request.owner) || current !== source || source?.dialog?.isShowing == false) return@withResumed
                showLookup(BarcodeLookup(request.owner, request.date, request.meal, code?.takeIf { it.isNotBlank() }))
            }
        }
    }

    internal fun lookup(date: String, meal: String, raw: String) {
        if (active(state.ownerKey)) showLookup(BarcodeLookup(state.ownerKey, date, meal, raw))
    }

    private fun showLookup(request: BarcodeLookup) {
        val date = request.date
        val meal = request.meal
        val raw = request.raw
        val form = if (raw == null) form(R.string.capture_scan_error, R.string.capture_lookup)
            else form(R.string.meal_editor_checking)
        retained.lookup = request
        val body = form.body
        fun codeField() = body.mealField(R.string.capture_barcode, request.correction ?: raw.orEmpty()).apply {
            editText!!.doAfterTextChanged { request.correction = it.toString() }
        }
        if (raw == null) {
            val code = codeField()
            code.editText!!.inputType = InputType.TYPE_CLASS_NUMBER
            form.show {
                if (!active(form.account)) return@show
                if (code.content().isBlank()) form.dialog.dismiss() else lookup(date, meal, code.content())
            }
            return
        }
        val barcode = normalizedBarcode(raw)
        fun fallback(message: String?) {
            form.dialog.setTitle(text(R.string.meal_editor_check))
            body.removeAllViews()
            if (message != null) body.mealLabel(message)
            val code = codeField()
            if (message == null) code.invalid(R.string.meal_editor_bad_code)
            body.mealAction(text(if (message == null) R.string.meal_editor_check else R.string.meal_editor_retry)) {
                if (active(form.account)) lookup(date, meal, code.content())
            }
            body.mealAction(text(R.string.meal_editor_manual)) {
                if (active(form.account)) review(date, meal, LabelDraft(barcode = code.content()))
            }
        }
        if (barcode == null) {
            fallback(null)
            form.show()
            return
        }
        body.mealLabel(barcode, true)
        val progress = LinearProgressIndicator(activity).apply { isIndeterminate = true }
        body.addView(progress)
        form.show()
        form.pendingRead = activity.lifecycleScope.launch {
            val food = try {
                retained.lookup(store, request, barcode)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                activity.lifecycle.withResumed {
                    if (form.dialog.isShowing && active(request.owner)) fallback(failure(error))
                }
                return@launch
            }
            activity.lifecycle.withResumed {
                if (!form.dialog.isShowing || !active(request.owner)) return@withResumed
                when {
                    food == null -> review(date, meal, LabelDraft(barcode = barcode), noMatch = true)
                    food.id.isNotBlank() -> {
                        val entry = Entry(date = date, meal = meal, food = food, quantity = MealPicker(state).quantity(food))
                        entryForm(entry, editing = false, match = MatchedDraft(request.owner, entry))
                    }
                    else -> review(date, meal, LabelDraft(food.name, barcode, food.serving, food.kcal,
                        food.protein, food.carbs, food.fat))
                }
            }
        }
    }

    internal fun review(date: String, meal: String, draft: LabelDraft, noMatch: Boolean = false) {
        showReview(MealDraft(state.ownerKey, date, meal, draft, noMatch))
    }

    private fun showReview(session: MealDraft) {
        val draft = session.initial
        val title = if (draft.barcode.isBlank()) R.string.meal_editor_new else R.string.meal_editor_review
        val form = form(title, R.string.meal_editor_create)
        retained.review = session
        val body = form.body
        fun field(label: Int, value: String, numeric: Boolean = false) =
            session.bind(body.mealField(label, value, numeric), label)
        if (session.noMatch) body.mealLabel(text(R.string.meal_editor_no_match))
        val code = field(R.string.capture_barcode, draft.barcode).apply {
            endIconMode = TextInputLayout.END_ICON_CLEAR_TEXT
            helperText = text(R.string.meal_editor_optional)
        }
        val read = body.mealAction(text(R.string.meal_editor_read)) {}
        val name = field(R.string.meal_editor_name, draft.name)
        val serving = field(R.string.meal_editor_serving, draft.serving).apply {
            helperText = text(R.string.meal_editor_serving_example)
        }
        body.mealLabel(text(R.string.meal_editor_per), true)
        fun nutrient(label: Int, value: Double?) = field(label, value?.mealText().orEmpty(), true)
        val kcal = nutrient(R.string.meal_editor_energy, draft.kcal)
        val protein = nutrient(R.string.meal_editor_protein, draft.protein)
        val carbs = nutrient(R.string.meal_editor_carbs, draft.carbs)
        val fat = nutrient(R.string.meal_editor_fat, draft.fat)
        body.mealLabel(session.date.mealDate(), true)
        body.mealChoices(mealOptions, session.meal) { session.meal = it }
        val count = field(R.string.meal_editor_quantity, "1", true)
        fun photos() {
            if (!active(form.account) || form.busy) return
            val pending = session.capture ?: CaptureSession().also { session.capture = it }
            capture.labels(code.content(), pending, { session.capture = null }) { result ->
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
        read.setOnClickListener { photos() }
        fun TextInputLayout.required(): String? {
            val label = content().replace(labelSpace, " ")
            return when {
                label.isEmpty() -> invalid(R.string.meal_editor_required)
                label.codePointCount(0, label.length) > 255 || nonPrintable.containsMatchIn(label) ->
                    invalid(R.string.meal_editor_label_length)
                else -> label
            }
        }
        fun TextInputLayout.number() = mealNumber(content()) ?: invalid(R.string.meal_editor_invalid)
        form.show {
            val barcode = if (code.content().isEmpty()) "" else normalizedBarcode(code.content())
            if (barcode == null) {
                code.invalid(R.string.meal_editor_bad_code)
                return@show
            }
            val food = Food(
                name = name.required() ?: return@show,
                serving = serving.required() ?: return@show,
                kcal = kcal.number() ?: return@show,
                protein = protein.number() ?: return@show,
                carbs = carbs.number() ?: return@show,
                fat = fat.number() ?: return@show,
                barcode = barcode,
            )
            val servings = count.quantity() ?: return@show
            form.saveDraft(session, Entry(date = session.date, meal = session.meal, food = food, quantity = servings))
        }
        if (session.saving != null) form.saveDraft(session, null)
        if (session.capture != null) photos()
    }
}