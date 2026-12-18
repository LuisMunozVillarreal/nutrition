package com.nutrition.healthsync.daily

import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Retain only data across configuration changes, never a dialog, activity or callback. */
internal class MealEditorState : ViewModel() {
    var review: MealDraft? = null

    // Rotating cancels the old form's await, not the accepted write. The new form joins it.
    suspend fun save(store: DiaryStore, session: MealDraft, entry: Entry?) {
        val write = session.saving ?: viewModelScope.async {
            store.save(listOf(checkNotNull(entry)))
        }.also { session.saving = it }
        try {
            write.await()
        } finally {
            if (currentCoroutineContext().isActive) session.saving = null
        }
    }

    override fun onCleared() {
        review?.capture?.clear()
    }
}

internal class MealDraft(
    val owner: String,
    val date: String,
    var meal: String,
    val initial: LabelDraft,
    val noMatch: Boolean,
) {
    var capture: CaptureSession? = null
    var saving: Deferred<Unit>? = null

    // Keep partially entered numbers and explicitly cleared fields exactly as typed.
    private val corrections = mutableMapOf<Int, String>()

    fun bind(field: TextInputLayout, label: Int): TextInputLayout {
        val input = checkNotNull(field.editText)
        corrections[label]?.let { input.setText(it) }
        input.doAfterTextChanged { corrections[label] = it.toString() }
        return field
    }
}
