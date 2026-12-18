package com.nutrition.healthsync.daily

import android.content.DialogInterface
import android.os.Looper
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.allViews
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
    @Test fun invalidReadingStaysOpenAndOnlyValidReadingIsSaved() {
        val saved = mutableListOf<Measure>()
        val store = object : DiaryStore {
            override val state = MutableStateFlow(DiaryState(signedIn = true, snapshot = Snapshot(
                account = "1", measurements = listOf(Measure("2026-12-17", 73.5), Measure("2026-12-17", 74.1)),
            )))
            override suspend fun measure(value: Measure) { saved.add(value) }
            override suspend fun refresh(date: String) = error("Unexpected refresh")
            override suspend fun save(entries: List<Entry>) = error("Unexpected save")
            override suspend fun delete(entry: Entry) = error("Unexpected delete")
            override suspend fun favourite(food: Food) = error("Unexpected favourite")
            override suspend fun lookup(barcode: String) = error("Unexpected lookup")
            override suspend fun discardConflict(index: Int) = error("Unexpected discard")
            override suspend fun disconnect() = error("Unexpected disconnect")
        }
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
            val original = store.state.value
            store.state.value = original.copy(snapshot = Snapshot(account = "2"))
            save.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(saved.isEmpty())
            store.state.value = original
            save.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(Measure(LocalDate.now().toString(), 72.4, 18.1)), saved)
            assertFalse(dialog.isShowing)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
