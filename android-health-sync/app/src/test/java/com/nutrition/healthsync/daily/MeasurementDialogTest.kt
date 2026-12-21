package com.nutrition.healthsync.daily

import android.app.Dialog
import android.content.DialogInterface
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.allViews
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.nutrition.healthsync.R
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeasurementDialogTest {
    private fun withSheet(store: DiaryStore, check: (MeasurementsDialog) -> Unit) {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        controller.setup()
        try {
            showMeasurements(activity, store, focusWeight = true)
            val manager = activity.supportFragmentManager
            manager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = manager.findFragmentByTag("measurements") as MeasurementsDialog
            assertTrue(fragment.requireDialog() is BottomSheetDialog)
            check(fragment)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun quickWeightShowsLastReadingAndDoneSavesWithoutBodyFat() {
        val saved = mutableListOf<Measure>()
        val store = fakeStore(listOf(Measure(LocalDate.now().minusDays(1).toString(), 73.5))) { saved.add(it) }
        withSheet(store) { fragment ->
            val dialog = fragment.requireDialog()
            val views = dialog.window!!.decorView.allViews
            assertTrue(views.filterIsInstance<TextView>().any { it.text == "Last reading: 73.5 kg · yesterday" })
            val save = views.filterIsInstance<MaterialButton>().single { it.isShown && it.text == "Save weight" }
            assertTrue(save.height >= fragment.requireContext().dp(48))
            val kg = views.filterIsInstance<EditText>().single { it.isShown }
            assertTrue(views.filterIsInstance<TextView>().any { it.isShown && it.text == "kg" })
            assertSame(kg, dialog.currentFocus)
            assertTrue(kg.text.isEmpty())
            assertEquals(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL, kg.inputType)
            assertEquals(EditorInfo.IME_ACTION_DONE, kg.imeOptions and EditorInfo.IME_MASK_ACTION)
            kg.setText("72.4")
            kg.onEditorAction(EditorInfo.IME_ACTION_DONE)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(72.4, saved.single().weight, 0.0)
            assertNull(saved.single().bodyFat)
            assertFalse(dialog.isShowing)
        }
    }

    @Test fun quickWeightRevealsAndValidatesBodyFatForAnotherReadingToday() {
        val saved = mutableListOf<Measure>()
        val today = LocalDate.now().toString()
        val store = fakeStore(listOf(Measure(today, 73.5), Measure(today, 74.1))) { saved.add(it) }
        withSheet(store) { fragment ->
            val dialog = fragment.requireDialog()
            val views = dialog.window!!.decorView.allViews
            val kg = views.filterIsInstance<EditText>().single { it.isShown }
            kg.setText("73.1")
            val add = views.filterIsInstance<MaterialButton>().single { it.text == "+ Add body fat" }
            add.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(add.isShown)
            val fat = views.filterIsInstance<EditText>().single { it.isShown && it.isFocused }
            assertNotSame(kg, fat)
            assertTrue(views.filterIsInstance<TextView>().any { it.text.startsWith("Already logged today: 73.5 kg") })
            val save = views.filterIsInstance<MaterialButton>().single { it.text == "Save another reading" }
            fat.setText("120")
            fat.onEditorAction(EditorInfo.IME_ACTION_DONE)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(saved.isEmpty())
            assertTrue(views.filterIsInstance<TextView>().any { it.isShown && it.text.contains("between 0 and 100%") })
            fat.setText("18.1")
            save.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(Measure(today, 73.1, 18.1), saved.single().copy(observedAt = "", submissionId = ""))
            assertFalse(dialog.isShowing)
        }
    }

    @Test @Config(qualifiers = "night")
    fun recreatedSheetKeepsTheOptionalDraftAndCloseDiscardsIt() {
        val saved = mutableListOf<Measure>()
        val store = fakeStore(emptyList()) { saved.add(it) }
        withSheet(store) { first ->
            val views = first.requireDialog().window!!.decorView.allViews
            views.filterIsInstance<EditText>().single { it.isShown }.setText("72.3")
            views.filterIsInstance<MaterialButton>().single { it.text == "+ Add body fat" }.performClick()
            views.filterIsInstance<EditText>().single { it.isFocused }.setText("18.1")
            val manager = first.parentFragmentManager
            val state = manager.saveFragmentInstanceState(first)
            first.dismissNow()
            val restored = MeasurementsDialog().apply {
                source = store
                arguments = first.arguments
                setInitialSavedState(state)
            }
            restored.showNow(manager, "measurements")
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = restored.requireDialog() as BottomSheetDialog
            val restoredViews = dialog.window!!.decorView.allViews
            val fields = restoredViews.filterIsInstance<EditText>().filter { it.isShown }.toList()
            assertEquals(listOf("72.3", "18.1"), fields.map { it.text.toString() })
            assertSame(fields.last(), dialog.currentFocus)
            assertEquals(restored.requireContext().getColor(R.color.dash_text), fields.first().currentTextColor)
            restoredViews.single { it.contentDescription == "Close" }.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
            assertTrue(saved.isEmpty())
        }
    }

    @Test fun quickWeightScrollsAboveTheKeyboardWithoutStackingInsets() {
        withSheet(fakeStore { fail("Should not save") }) { fragment ->
            val views = fragment.requireDialog().window!!.decorView.allViews
            val scroll = views.filterIsInstance<NestedScrollView>().single()
            val bars = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 48))
                .build()
            val typing = WindowInsetsCompat.Builder(bars)
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 380))
                .build()
            ViewCompat.dispatchApplyWindowInsets(scroll, typing)
            assertEquals(380, scroll.paddingBottom)
            ViewCompat.dispatchApplyWindowInsets(scroll, bars)
            assertEquals(48, scroll.paddingBottom)
        }
    }

    private fun Dialog.saveButton() = if (this is AlertDialog) getButton(DialogInterface.BUTTON_POSITIVE)
        else window!!.decorView.allViews.filterIsInstance<MaterialButton>().single {
            it.text == "Save weight" || it.text == "Save another reading"
        }

    @Test fun retryAfterRecreationReusesThePendingSubmission() = checkRetry(focusWeight = false)
    @Test fun quickWeightRetryReusesThePendingSubmission() = checkRetry(focusWeight = true)

    private fun checkRetry(focusWeight: Boolean) {
        val attempts = mutableListOf<Measure>()
        val store = fakeStore {
            attempts.add(it)
            if (attempts.size == 1) kotlinx.coroutines.awaitCancellation()
        }
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        controller.setup()
        val manager = activity.supportFragmentManager
        try {
            showMeasurements(activity, store, focusWeight)
            manager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val first = manager.findFragmentByTag("measurements") as MeasurementsDialog
            val dialog = first.requireDialog()
            dialog.window!!.decorView.allViews.filterIsInstance<EditText>().first().setText("70.5")
            dialog.saveButton().performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, attempts.size)
            val state = manager.saveFragmentInstanceState(first)
            first.dismissNow()
            val restored = MeasurementsDialog().apply {
                source = store
                arguments = first.arguments
                setInitialSavedState(state)
            }
            restored.showNow(manager, "measurements")
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.dialog?.isShowing == true)
            assertEquals(2, attempts.size)
            assertTrue(attempts.first().submissionId.isNotBlank())
            assertEquals(attempts.first(), attempts.last())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun fakeStore(
        readings: List<Measure> = listOf(Measure("2026-12-17", 73.5), Measure("2026-12-17", 74.1)),
        record: suspend (Measure) -> Unit,
    ) = object : DiaryStore {
        override val state = MutableStateFlow(DiaryState(signedIn = true, snapshot = Snapshot(
            account = "1", measurements = readings,
        )))
        override suspend fun measure(value: Measure) { record(value) }
        override suspend fun refresh(date: String) = error("Unexpected refresh")
        override suspend fun save(entries: List<Entry>) = error("Unexpected save")
        override suspend fun delete(entry: Entry) = error("Unexpected delete")
        override suspend fun favourite(food: Food) = error("Unexpected favourite")
        override suspend fun lookup(barcode: String) = error("Unexpected lookup")
        override suspend fun discardConflict(index: Int) = error("Unexpected discard")
        override suspend fun disconnect() = error("Unexpected disconnect")
    }

    @Test fun ownerChangesRemoveHistoryAndDraftEvenWhileStopped() = checkOwnerChanges(focusWeight = false)
    @Test fun ownerChangesClearTheWeightSheetEvenWhileStopped() = checkOwnerChanges(focusWeight = true)

    private fun checkOwnerChanges(focusWeight: Boolean) {
        val saved = mutableListOf<Measure>()
        val store = fakeStore { saved.add(it) }
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        controller.setup()
        val manager = activity.supportFragmentManager
        val original = store.state.value
        try {
            for (next in listOf(original.copy(origin = "other"), original.copy(snapshot = Snapshot(account = "2")), DiaryState())) {
                showMeasurements(activity, store, focusWeight)
                manager.executePendingTransactions()
                shadowOf(Looper.getMainLooper()).idle()
                val fragment = manager.findFragmentByTag("measurements") as MeasurementsDialog
                val dialog = fragment.requireDialog()
                val save = dialog.saveButton()
                val views = dialog.window!!.decorView.allViews
                val weight = views.filterIsInstance<EditText>().first()
                weight.setText("72.4")
                store.state.value = original.copy(pending = 1)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(dialog.isShowing)
                assertTrue(views.filterIsInstance<TextView>().any { it.text.contains("73.5 kg") })
                if (!next.signedIn) controller.pause().stop()
                store.state.value = next
                if (next.signedIn) save.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(saved.isEmpty())
                assertFalse(dialog.isShowing)
                assertEquals("", weight.text.toString())
                assertFalse(views.filterIsInstance<TextView>().any { it.text.contains("73.5 kg") })
                store.state.value = original
                if (!next.signedIn) controller.restart().start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(manager.findFragmentByTag("measurements"))
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun invalidReadingStaysOpenAndOnlyValidReadingIsSaved() {
        val saved = mutableListOf<Measure>()
        val store = fakeStore { saved.add(it) }
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        controller.setup()
        try {
            showMeasurements(activity, store)
            val manager = activity.supportFragmentManager
            manager.executePendingTransactions()
            // Dialog.show posts OnShow, which installs the validating button listener.
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = manager.findFragmentByTag("measurements") as MeasurementsDialog
            val dialog = fragment.requireDialog() as AlertDialog
            val fields = dialog.window!!.decorView.allViews.filterIsInstance<EditText>().toList()
            assertTrue(dialog.window!!.decorView.allViews.filterIsInstance<TextView>().any {
                it.text.toString().contains("73.5 kg on 17 Dec")
            })
            val save = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            fields[0].setText("72.4")
            fields[1].setText("120")
            save.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(saved.isEmpty())
            assertTrue(dialog.isShowing)
            fields[1].setText("18.1")
            store.state.value = store.state.value.copy(pending = 1)
            save.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val reading = saved.single()
            assertTrue(reading.observedAt.isNotBlank())
            assertEquals(reading.date, java.time.OffsetDateTime.parse(reading.observedAt).toLocalDate().toString())
            assertEquals(reading.submissionId, java.util.UUID.fromString(reading.submissionId).toString())
            assertEquals(Measure(LocalDate.now().toString(), 72.4, 18.1), reading.copy(observedAt = "", submissionId = ""))
            assertFalse(dialog.isShowing)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
