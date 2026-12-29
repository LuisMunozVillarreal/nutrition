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
    var review: EntryDraft? = null
    var lookup: BarcodeLookup? = null
    var scan: BarcodeScan? = null

    fun cancelScan() {
        scan?.result?.cancel()
        scan = null
    }

    suspend fun lookup(store: DiaryStore, request: BarcodeLookup, barcode: String): Food? {
        val result = request.result ?: viewModelScope.async { store.lookup(barcode) }.also { request.result = it }
        return result.await()
    }

    // Rotating cancels the old form's await, not the accepted write. The new form joins it.
    suspend fun save(store: DiaryStore, session: EntryDraft, entry: Entry?) {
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
        cancelScan()
        (review as? MealDraft)?.capture?.clear()
    }
}

internal class BarcodeScan(val owner: String, val date: String, val meal: String, injected: Deferred<String?>?) {
    val key = java.util.UUID.randomUUID().toString()
    val native = if (injected == null) kotlinx.coroutines.CompletableDeferred<String?>() else null
    val result = injected ?: checkNotNull(native)
    var launched = false
    var photos = emptyList<android.net.Uri>()
}

internal class BarcodeLookup(val owner: String, val date: String, val meal: String, val raw: String?) {
    var result: Deferred<Food?>? = null
    var correction: String? = null
}

internal sealed class EntryDraft(
    val owner: String,
    val date: String,
    var meal: String,
) {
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

internal class MatchedDraft(owner: String, val entry: Entry) : EntryDraft(owner, entry.date, entry.meal)

internal class MealDraft(owner: String, date: String, meal: String, val initial: LabelDraft, val noMatch: Boolean) :
    EntryDraft(owner, date, meal) {
    var capture: CaptureSession? = null
}