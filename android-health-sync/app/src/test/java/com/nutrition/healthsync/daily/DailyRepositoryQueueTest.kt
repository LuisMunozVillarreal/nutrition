package com.nutrition.healthsync.daily

import com.nutrition.healthsync.network.HealthSyncJson
import java.time.ZoneId
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class DailyRepositoryQueueTest {
    private val date = "2026-11-18"
    private val entry = Entry(date = date, meal = "lunch", food = Food("44", "Oats"))
    private val original = DiaryQueue(Snapshot("42", days = listOf(Day(date))))
    private val json = HealthSyncJson.codec

    @Test fun `deleting an edited source waits for the offline copy of that edit`() {
        val saved = entry.copy(id = "9", revision = "v1")
        val edited = saved.copy(quantity = 2.0)
        val copied = entry.copy(meal = "dinner", quantity = 2.0, sourceId = "9", sourceRevision = "v1")
        val queued = original.merge(Snapshot("42", days = listOf(Day(date, entries = listOf(saved)))))
            .save(edited).save(copied)
        val deleting = queued.changeWithUndo(edited, null, "delete", 100)
        assertEquals(queued, deleting.undo("delete", 101))
        assertEquals(queued.pending, deleting.pending.take(2))
        val sent = deleting.begin().acknowledge(queued.pending.first(), Receipt("9", "v2"))
        assertEquals(copied.copy(sourceRevision = "v2"), sent.pending.first().entry)
        val copiedFirst = sent.begin().acknowledge(sent.pending.first(), Receipt("10", "copy"))
        assertEquals("delete", copiedFirst.pending.single().action)
        assertEquals(edited.copy(revision = "v2"), copiedFirst.pending.single().entry)
        assertEquals("9", copiedFirst.undo("delete", 102).state().snapshot.days.single().entries.first().id)
        val ready = copiedFirst.releaseExpired(10_100).begin()
        assertEquals(listOf("10"), ready.state().snapshot.days.single().entries.map { it.id })
    }

    @Test fun `copying a pending copy uses its creation receipt even after deleting the original`() {
        val saved = entry.copy(id = "9", revision = "v1")
        val server = Snapshot("42", days = listOf(Day(date, entries = listOf(saved))))
        val first = entry.copy(meal = "dinner", sourceId = "9", sourceRevision = "v1")
        val queued = original.merge(server).save(first).delete(saved)
        val second = entry.copy(meal = "breakfast", sourceId = queued.pending.first().localId)
        val copies = queued.save(second)
        val draft = second.copy(id = copies.pending.last().localId)
        val sending = copies.changeWithUndo(draft, draft.copy(quantity = 2.0), "edit", 100).begin()
        val accepted = sending.acknowledge(sending.pending.first(), Receipt("10", "created"))
        val restored = json.decodeFromString<DiaryQueue>(json.encodeToString(accepted))
        val rebased = second.copy(sourceId = "10", sourceRevision = "created")
        assertEquals(rebased.copy(quantity = 2.0), restored.pending.last().entry)
        val deleted = restored.begin().acknowledge(queued.pending.last(), Receipt("9", "deleted"))
        val replay = deleted.undo("edit", 101).begin()
        assertEquals(copies.pending.last().copy(entry = rebased), replay.pending.single())
        assertEquals(replay, json.decodeFromString<DiaryQueue>(json.encodeToString(replay)).begin())
    }

    @Test fun `a stale copy form must reopen after its local source has synced`() {
        val creating = original.save(entry.copy(sourceId = "9", sourceRevision = "v1")).begin()
        val source = creating.pending.single()
        val draft = entry.copy(meal = "dinner", sourceId = source.localId)
        val synced = creating.acknowledge(source, Receipt("10", "created")).save(entry)
        val error = assertThrows(IllegalStateException::class.java) { synced.save(draft) }
        assertTrue(error.message.orEmpty().contains("Reopen"))
        assertEquals(entry, synced.pending.single().entry)
    }

    @Test fun `a rejected creation keeps dependent copies out of replay and preserves their undo`() {
        val creating = original.save(entry.copy(sourceId = "9", sourceRevision = "v1")).begin()
        val second = entry.copy(meal = "dinner", sourceId = creating.pending.single().localId)
        val copies = creating.save(second)
        val draft = second.copy(id = copies.pending.last().localId)
        val third = entry.copy(meal = "breakfast", sourceId = draft.id)
        val queued = copies.changeWithUndo(draft, draft.copy(quantity = 2.0), "undo", 100).save(third).save(entry)
        val rejected = queued.reject(creating.pending.single(), 409)
        assertEquals(listOf(queued.pending.last()), rejected.pending)
        val restored = rejected.undo("undo", 101)
        assertEquals(copies.pending + queued.pending[2], restored.conflicts.map { it.changes.single() })
        assertThrows(IllegalStateException::class.java) { restored.save(second) }
        val cancelled = copies.changeWithUndo(draft, null, "delete", 100).reject(creating.pending.single(), 409)
        assertEquals(copies.pending, cancelled.undo("delete", 101).conflicts.map { it.changes.single() })
        assertEquals(creating.pending, cancelled.releaseExpired(10_100).conflicts.single().changes)
    }

    @Test fun `receipt updates only copies of the edited revision including a restored draft`() {
        val saved = entry.copy(id = "9", revision = "v1")
        val server = Snapshot("42", days = listOf(Day(date, entries = listOf(saved))))
        val copy = entry.copy(date = "2026-11-19", sourceId = "9", sourceRevision = "v1")
        val sending = original.merge(server).save(saved.copy(quantity = 2.0)).begin()
        val withCopy = sending.save(copy)
        val draft = withCopy.state().snapshot.days.single { it.date == copy.date }.entries.single()
        val editing = withCopy.changeWithUndo(draft, draft.copy(quantity = 3.0), "edit", 100)
            .save(copy.copy(sourceId = "10")).save(copy.copy(sourceRevision = "stale"))
        val accepted = editing.acknowledge(sending.pending.first(), Receipt("9", "v2"))
        val restored = json.decodeFromString<DiaryQueue>(json.encodeToString(accepted))
        assertEquals(copy.copy(sourceRevision = "v2", quantity = 3.0), restored.pending.first().entry)
        assertEquals(copy.copy(sourceRevision = "v2"), restored.undo("edit", 101).pending.first().entry)
        assertEquals(editing.pending.drop(2), restored.pending.drop(1))
        assertEquals(editing.pending[1].requestId, restored.pending.first().requestId)
    }

    @Test fun `measurement history orders mixed offsets by instant and falls back to legacy dates`() {
        val server = Measure("2026-07-02", 72.0, observedAt = "2026-07-02T00:15:00Z")
        val latest = Measure("2026-07-01", 73.0, observedAt = "2026-07-01T18:15:00-07:00")
        val legacy = Measure("2026-07-03", 74.0)
        val malformed = Measure("2026-06-30", 71.0, observedAt = "unavailable")
        val queue = DiaryQueue(Snapshot("42", measurements = listOf(server, malformed, legacy))).measure(latest)
        val accepted = queue.begin().acknowledge(queue.pending.single(), Receipt("8", "v1"))
        for (state in listOf(queue, accepted)) {
            val history = state.state(ZoneId.of("America/Los_Angeles")).snapshot.measurements
            assertEquals(listOf(legacy, latest, server.copy(date = "2026-07-01"), malformed), history)
            assertEquals(listOf(legacy, latest.copy(date = "2026-07-02"), server, malformed),
                state.state(ZoneId.of("UTC")).snapshot.measurements)
        }
        assertEquals(latest, queue.pending.single().measurement)
    }

    @Test fun `snapshot dates use the phone zone without mutating a queued observation or legacy date`() {
        val instant = Measure("2026-06-30", 72.0, observedAt = "2026-06-30T23:30:00+00:00")
        val legacy = Measure("2026-06-28", 71.0)
        val queued = Measure("2026-07-02", 73.0, observedAt = "2026-07-02T00:30:00+01:00")
        val queue = DiaryQueue(Snapshot("42", measurements = listOf(instant, legacy))).measure(queued)
        fun dates(zone: String) = queue.state(ZoneId.of(zone)).snapshot.measurements.map { it.date }
        assertEquals(listOf("2026-07-02", "2026-07-01", legacy.date), dates("Europe/London"))
        assertEquals(listOf("2026-07-01", "2026-06-30", legacy.date), dates("UTC"))
        assertEquals(queued, queue.pending.single().measurement)
        val malformed = legacy.copy(observedAt = "unavailable")
        val cached = DiaryQueue(Snapshot("42", measurements = listOf(malformed)))
        assertEquals(malformed, cached.state().snapshot.measurements.single())
    }

    @Test fun `reopening offline projects queued meals and measurements over a fresh snapshot`() {
        val measure = Measure(date, 71.0)
        val dirty = original.save(entry).save(entry.copy(meal = "dinner")).measure(measure)
        val restored = json.decodeFromString<DiaryQueue>(json.encodeToString(dirty))
        val state = restored.merge(Snapshot("42", days = listOf(Day(date, goal = 1700.0)))).state()
        assertEquals(3, state.pending)
        assertEquals(listOf(measure), state.snapshot.measurements)
        val day = state.snapshot.days.single()
        assertNull(day.goal)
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

    @Test fun `undo restores a provisional create exactly and expired deletion never reaches the server`() {
        val created = original.save(entry.copy(sourceId = "42", sourceRevision = "original"))
        val draft = created.state().snapshot.days.single().entries.single()
        val edited = created.changeWithUndo(draft, draft.copy(quantity = 3.0), "edit", 0)
        assertEquals(created, edited.undo("edit", 1))
        val deleted = edited.changeWithUndo(draft.copy(quantity = 3.0), null, "delete", 100)
        assertTrue(deleted.state().snapshot.days.single().entries.isEmpty())
        assertThrows(IllegalStateException::class.java) { deleted.undo("edit", 200) }
        assertThrows(IllegalStateException::class.java) { deleted.begin() }
        assertEquals(edited.pending, deleted.undo("delete", 200).pending)
        assertEquals(original, deleted.releaseExpired(10_100))
    }

    @Test fun `assigning an ID to a copy consumes create-only source fields for later edits and undo`() {
        val copy = entry.copy(sourceId = "5", sourceRevision = "old")
        val sending = original.save(copy).begin()
        val local = sending.state().snapshot.days.single().entries.single()
        val edited = sending.save(local.copy(quantity = 2.0))
        val deleting = edited.changeWithUndo(local.copy(quantity = 2.0), null, "undo", 100)
        val accepted = deleting.acknowledge(sending.pending.first(), Receipt("9", "v1"))
        val saved = entry.copy(id = "9", revision = "v1")
        assertEquals(saved, accepted.base.days.single().entries.single())
        assertEquals(saved.copy(quantity = 2.0), accepted.undo("undo", 101).pending.single().entry)
    }

    @Test fun `receipt rebases the undo payload and rejection preserves the original conflict`() {
        val sending = original.save(entry).begin()
        val local = sending.state().snapshot.days.single().entries.single()
        val edited = sending.save(local.copy(quantity = 2.0))
        val deleting = edited.changeWithUndo(local.copy(quantity = 2.0), null, "undo", 100)
        val receipt = Receipt("9", "v1")
        val restored = deleting.acknowledge(sending.pending.first(), receipt).undo("undo", 101)
        assertEquals(edited.acknowledge(sending.pending.first(), receipt), restored)
        val rejected = deleting.reject(sending.pending.first(), 409).undo("undo", 101)
        assertEquals(edited.reject(sending.pending.first(), 409), rejected)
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

    @Test fun `a submission retry shares one request and one optimistic measurement even after refresh`() {
        val value = Measure(date, 72.0, observedAt = "${date}T08:00:00Z", submissionId = java.util.UUID.randomUUID().toString())
        val pending = original.measure(value).begin()
        val restored = json.decodeFromString<DiaryQueue>(json.encodeToString(pending))
        assertEquals(value.submissionId, restored.pending.single().requestId)
        assertEquals(restored, restored.measure(value))
        assertThrows(IllegalStateException::class.java) { restored.measure(value.copy(weight = 73.0)) }
        val accepted = restored.acknowledge(restored.pending.single(), Receipt("1", "r1"))
            .merge(original.base.copy(measurements = listOf(value.copy(submissionId = ""))))
        assertEquals(accepted, accepted.measure(value))
        assertEquals(1, accepted.state().snapshot.measurements.size)
        val rejected = restored.reject(restored.pending.single(), 400)
        assertEquals(rejected, rejected.measure(value))
    }

    @Test fun `separate measurements on one day remain visible before and after acknowledgement`() {
        val first = Measure(date, 70.0)
        val later = Measure(date, 71.0, 21.0)
        val queue = original.measure(first).measure(later).begin()
        assertEquals(listOf(later, first), queue.state().snapshot.measurements)
        val accepted = queue.acknowledge(queue.pending.first(), Receipt("8", "v1"))
        assertEquals(listOf(later, first), accepted.state().snapshot.measurements)
    }

    @Test fun `remote moves remove stale IDs outside the snapshot and hide departure goals`() {
        val saved = entry.copy(id = "4", revision = "v1")
        val departure = Day(date, 1800.0, 90.0, 100.0, 70.0, entries = listOf(saved))
        val other = "2026-08-01"
        val moved = saved.copy(date = other, revision = "v2")
        val fresh = Day(other, goal = 1900.0, entries = listOf(moved))
        val queue = DiaryQueue(Snapshot("42", days = listOf(departure, Day(other, goal = 2000.0))))
        val combined = queue.merge(Snapshot("42", days = listOf(fresh))).state().snapshot.days
        assertEquals(listOf(moved), combined.flatMap { it.entries })
        assertEquals(Day(date), combined.single { it.date == date })
        assertEquals(fresh, combined.single { it.date == other })
        val pending = queue.save(saved.copy(date = other)).begin()
        for (state in listOf(pending, pending.reject(pending.pending.single(), 409),
                pending.acknowledge(pending.pending.single(), Receipt("4", "v2")))) {
            val days = state.state().snapshot.days
            assertTrue(days.all { it.goal == null && it.proteinGoal == null && it.carbsGoal == null && it.fatGoal == null })
            assertFalse(widgetSummary(state.state(), date).first.contains("left"))
        }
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
