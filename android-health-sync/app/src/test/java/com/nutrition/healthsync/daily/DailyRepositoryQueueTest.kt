package com.nutrition.healthsync.daily

import com.nutrition.healthsync.network.HealthSyncJson
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class DailyRepositoryQueueTest {
    private val date = "2026-11-18"
    private val entry = Entry(date = date, meal = "lunch", food = Food("44", "Oats"))
    private val original = DiaryQueue(Snapshot("42", days = listOf(Day(date))))
    private val json = HealthSyncJson.codec

    @Test fun `reopening offline projects queued meals and measurements over a fresh snapshot`() {
        val measure = Measure(date, 71.0)
        val dirty = original.save(entry).save(entry.copy(meal = "dinner")).measure(measure)
        val restored = json.decodeFromString<DiaryQueue>(json.encodeToString(dirty))
        val state = restored.merge(Snapshot("42", days = listOf(Day(date, goal = 1700.0)))).state()
        assertEquals(3, state.pending)
        assertEquals(listOf(measure), state.snapshot.measurements)
        val day = state.snapshot.days.single()
        assertEquals(1700.0, day.goal)
        assertEquals(listOf("lunch", "dinner"), day.entries.map { it.meal })
        assertEquals(2, day.entries.map { it.id }.distinct().size)
        assertTrue(day.entries.all { it.id.isNotBlank() })
        assertEquals(dirty, restored)
    }

    @Test fun `a lost response cannot change the request body and edits made during upload use the receipt revision`() {
        val sending = original.save(entry).begin()
        val local = sending.state().snapshot.days.single().entries.single()
        val edited = sending.save(local.copy(quantity = 2.0))
        assertEquals(sending.pending.single(), edited.pending.first())
        val restarted = json.decodeFromString<DiaryQueue>(json.encodeToString(edited))
        assertEquals(sending.pending.single(), restarted.begin().pending.first())
        val acknowledged = restarted.acknowledge(sending.pending.single(), Receipt("9", "v1"))
        val real = entry.copy(id = "9", revision = "v1", quantity = 2.0)
        assertEquals(real, acknowledged.pending.single().entry)
        assertEquals(real, acknowledged.state().snapshot.days.single().entries.single())
        val deleted = acknowledged.begin().delete(real)
        assertTrue(deleted.state().snapshot.days.single().entries.isEmpty())
        val final = deleted.acknowledge(acknowledged.pending.single(), Receipt("9", "v2"))
        assertEquals("v2", final.pending.single().entry!!.revision)
        assertEquals("delete", final.pending.single().action)
    }

    @Test fun `deleting an unsent draft cancels the create without sending a local id`() {
        val created = original.save(entry)
        val draft = created.state().snapshot.days.single().entries.single()
        val edited = created.save(draft.copy(quantity = 3.0))
        assertEquals("", edited.pending.single().entry!!.id)
        assertEquals(3.0, edited.pending.single().entry!!.quantity, 0.0)
        assertEquals(original, edited.delete(edited.state().snapshot.days.single().entries.single()))
    }

    @Test fun `a collision preserves both local changes without blocking unrelated meals`() {
        val saved = entry.copy(id = "9", revision = "v1")
        val existing = original.copy(base = Snapshot("42", days = listOf(Day(date, entries = listOf(saved)))))
        val uploading = existing.save(saved.copy(quantity = 2.0)).begin()
        val latest = saved.copy(quantity = 4.0)
        val editing = uploading.save(latest).save(entry)
        val remote = saved.copy(revision = "v3", quantity = 3.0)
        val collision = editing.reject(uploading.pending.first(), 409)
            .merge(Snapshot("42", days = listOf(Day(date, entries = listOf(remote)))))
        val restored = json.decodeFromString<DiaryQueue>(json.encodeToString(collision))
        assertEquals(1, restored.pending.size)
        assertEquals(entry, restored.pending.single().entry)
        assertTrue(restored.state().problems.single().contains("Oats"))
        assertEquals(latest, restored.state().snapshot.days.single().entries.first())
        assertEquals(remote, restored.discard(0).state().snapshot.days.single().entries.first())
        assertTrue(runCatching { restored.merge(Snapshot("43")) }.isFailure)
    }

    @Test fun `separate measurements on one day remain visible before and after acknowledgement`() {
        val first = Measure(date, 70.0)
        val later = Measure(date, 71.0, 21.0)
        val queue = original.measure(first).measure(later).begin()
        assertEquals(listOf(later, first), queue.state().snapshot.measurements)
        val accepted = queue.acknowledge(queue.pending.first(), Receipt("8", "v1"))
        assertEquals(listOf(later, first), accepted.state().snapshot.measurements)
    }

    @Test fun `a malformed receipt cannot rebase edits onto a different meal`() {
        val saved = entry.copy(id = "4", revision = "v1")
        val server = Snapshot("42", days = listOf(Day(date, entries = listOf(saved))))
        val queue = original.merge(server).save(saved.copy(quantity = 2.0)).begin()
        assertThrows(IllegalStateException::class.java) {
            queue.acknowledge(queue.pending.single(), Receipt("9", "v2"))
        }
    }
}
