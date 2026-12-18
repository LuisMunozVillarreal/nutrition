package com.nutrition.healthsync.daily

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
internal data class Mutation(
    val account: String,
    val action: String,
    val requestId: String = UUID.randomUUID().toString(),
    val entry: Entry? = null,
    val measurement: Measure? = null,
) {
    val localId: String get() = entry?.id.orEmpty().ifEmpty { "local:$requestId" }
}

@Serializable
internal data class Receipt(val id: String, val revision: String)

private const val UNDO_MS = 10_000L
private const val TOO_LATE = "This change can no longer be undone. Reopen the meal."

/** Local only. Restore the exact unsent request, never construct a compensating save. */
@Serializable
internal data class Undo(val token: String, val until: Long, val previous: Mutation? = null) {
    fun remaining(now: Long) = (until - now).takeIf { it in 1..UNDO_MS } ?: 0L
}

@Serializable
internal data class Rejection(val changes: List<Mutation>, val status: Int) {
    fun message(): String {
        val change = changes.last()
        val details = change.entry?.let {
            "${it.date} ${it.meal}: ${it.food.name} (${it.quantity} × ${it.food.serving})"
        } ?: checkNotNull(change.measurement).let { "${it.date}: ${it.weight} kg" }
        val reason = if (status == 409) "Changed on the server" else "Not accepted by the server"
        return "$details. $reason. Discard the local change to use the server version."
    }
}

/** Keep the last server version separate. Refreshing never replaces unsent edits. */
@Serializable
internal data class DiaryQueue(
    val base: Snapshot,
    val pending: List<Mutation> = emptyList(),
    val favourites: Set<String> = emptySet(),
    val conflicts: List<Rejection> = emptyList(),
    private val started: String? = null,
    // A snapshot contains recent measurements, but not their client submission IDs.
    private val submissions: Map<String, Measure> = emptyMap(),
    val dirtyDates: Set<String> = emptySet(),
    private val holds: Map<String, Undo> = emptyMap(),
) {
    fun save(entry: Entry) = change(entry, "save")
    fun delete(entry: Entry) = change(entry, "delete")

    fun changeWithUndo(before: Entry, after: Entry?, token: String, now: Long): DiaryQueue {
        check(before.id.isNotBlank() && (after == null || after.id == before.id && after.revision == before.revision)) {
            "Reopen the meal before editing."
        }
        return change(after ?: before, if (after == null) "delete" else "save", before, Undo(token, now + UNDO_MS))
    }

    private fun change(entry: Entry, action: String, before: Entry? = null, hold: Undo? = null): DiaryQueue {
        if (entry.id.isEmpty()) {
            check(action == "save" && entry.revision.isEmpty()) { "Reopen the meal before saving." }
            if (entry.sourceId.startsWith("local:")) {
                val creator = pending.firstOrNull { it.localId == entry.sourceId }
                check(entry.sourceRevision.isEmpty() && creator?.entry?.id == "" && creator.action == "save" &&
                    pending.none { it.action == "delete" && it.localId == entry.sourceId }) {
                    "Reopen the meal before copying."
                }
            }
            return copy(pending = pending + Mutation(base.account, action, entry = entry))
        }
        check(conflicts.none { it.changes.last().localId == entry.id }) { "Resolve the conflict first." }
        val previousIndex = pending.indexOfLast { it.localId == entry.id }
        val previous = pending.getOrNull(previousIndex)
        val existing = previous?.entry ?: base.days.firstNotNullOfOrNull { day ->
            day.entries.find { it.id == entry.id }
        }
        check(existing != null && previous?.action != "delete" && existing.revision == entry.revision &&
            (before == null || existing.copy(id = entry.id) == before)) {
            "This meal changed. Reopen it before editing."
        }
        // Only a never-sent change may be replaced. A timeout may mean the server
        // has already committed the exact payload under this request ID.
        // A later copy needs this save's receipt before the source can be deleted.
        val replaced = previous?.takeUnless { prior ->
            prior.requestId == started || action == "delete" && pending.indexOfLast {
                it.entry?.sourceId == entry.id || holds[it.requestId]?.previous?.entry?.sourceId == entry.id
            } > previousIndex
        }
        val request = replaced?.copy(action = action, entry = entry.copy(id = existing.id))
            ?: Mutation(base.account, action, entry = entry)
        val nextHolds = if (hold == null) holds - request.requestId else
            holds + (request.requestId to hold.copy(previous = replaced))
        val next = when {
            replaced == null -> pending + request
            hold == null && action == "delete" && existing.id.isEmpty() -> pending - replaced
            else -> pending.map { if (it == replaced) request else it }
        }
        return copy(pending = next, holds = nextHolds)
    }

    fun undo(token: String, now: Long): DiaryQueue {
        val (id, hold) = holds.entries.singleOrNull { it.value.token == token } ?: error(TOO_LATE)
        check(hold.remaining(now) > 0 && started != id) { TOO_LATE }
        fun restore(changes: List<Mutation>) = changes.mapNotNull { if (it.requestId == id) hold.previous else it }
        // An already-started predecessor can be rejected during the grace period.
        // Keep the rejection but remove just its unsent dependent change.
        val next = restore(pending)
        val problems = conflicts.map { it.copy(changes = restore(it.changes)) }
        check(next != pending || problems != conflicts) { TOO_LATE }
        return copy(pending = next, conflicts = problems, holds = holds - id)
    }

    fun releaseExpired(now: Long): DiaryQueue {
        if (holds.isEmpty()) return this
        val live = holds.filterValues { it.remaining(now) > 0 }
        // A delete replacing an unsent create is just a local cancellation.
        fun cancelled(change: Mutation) = change.requestId !in live && change.action == "delete" && change.entry?.id == ""
        return copy(holds = live, pending = pending.filterNot(::cancelled),
            conflicts = conflicts.filterNot { cancelled(it.changes.first()) })
    }

    fun delayBeforeSend(now: Long) = holds[pending.firstOrNull()?.requestId]?.remaining(now) ?: 0L

    fun measure(value: Measure): DiaryQueue {
        val id = value.submissionId.ifBlank { UUID.randomUUID().toString() }
        val previous = submissions[id] ?: pending.find { it.requestId == id }?.measurement
        if (previous != null) {
            check(previous == value) { "Measurement changed. Reopen it before saving." }
            return this
        }
        return copy(
            pending = pending + Mutation(base.account, "measure", id, measurement = value),
            submissions = if (value.submissionId.isBlank()) submissions else submissions + (id to value),
        )
    }

    fun begin(): DiaryQueue {
        val head = pending.first()
        check(head.requestId !in holds && !(head.action == "delete" && head.entry?.id == ""))
        return copy(started = head.requestId)
    }

    fun acknowledge(change: Mutation, receipt: Receipt): DiaryQueue {
        check(pending.first() == change && started == change.requestId)
        check(receipt.id.isNotBlank() && receipt.revision.isNotBlank())
        val expected = change.entry?.id.orEmpty()
        check(expected.isEmpty() || receipt.id == expected)
        // A source identifies the basis of a copy only until its own ID exists.
        fun Entry.assigned() = copy(id = receipt.id, revision = receipt.revision, sourceId = "", sourceRevision = "")
        val accepted = change.copy(entry = change.entry?.assigned())
        fun Mutation.rebase(): Mutation {
            if (localId == change.localId) return copy(entry = entry?.assigned())
            // A copy has its own request ID. Only advance its exact source version,
            // never a stale revision or a similarly numbered measurement.
            if (change.action == "save" && entry?.sourceId == change.localId &&
                entry.sourceRevision == change.entry?.revision) {
                return copy(entry = entry.copy(sourceId = receipt.id, sourceRevision = receipt.revision))
            }
            return this
        }
        val remaining = pending.drop(1).map { it.rebase() }
        val rebased = holds.mapValues { (_, hold) -> hold.copy(previous = hold.previous?.rebase()) }
        return copy(base = base.applyChange(accepted), pending = remaining, started = null, holds = rebased,
            dirtyDates = dirtyDates + base.affected(accepted))
    }

    fun reject(change: Mutation, status: Int): DiaryQueue {
        check(pending.first() == change && started == change.requestId)
        // Copies follow their source in replay order. A rejected create can never
        // supply a server ID, so keep each dependent draft as a separate conflict.
        val rejected = mutableSetOf(change.localId)
        val (related, remaining) = pending.partition { request ->
            val source = request.entry?.sourceId.orEmpty()
            if (source.startsWith("local:") && source in rejected) rejected.add(request.localId)
            request.localId in rejected
        }
        val problems = related.groupBy { it.localId }.values.map { Rejection(it, status) }
        return copy(pending = remaining, conflicts = conflicts + problems, started = null,
            dirtyDates = dirtyDates + related.flatMap { base.affected(it) })
    }

    fun discard(index: Int): DiaryQueue {
        check(index in conflicts.indices) { "Check the latest conflicts before discarding." }
        return copy(conflicts = conflicts.filterIndexed { i, _ -> i != index })
    }

    fun merge(snapshot: Snapshot): DiaryQueue {
        check(snapshot.account == base.account && snapshot.account.isNotBlank())
        val covered = snapshot.days.mapTo(mutableSetOf()) { it.date }
        val incoming = snapshot.days.flatMap { it.entries }.mapTo(mutableSetOf()) { it.id }
        val dirty = (dirtyDates - covered).toMutableSet()
        val outside = base.days.filterNot { it.date in covered }.map { day ->
            // The web diary may have moved an entry into this window. Its old
            // date was not returned, so fetch that day's recalculated goals too.
            val kept = day.entries.filterNot { it.id in incoming }
            if (kept.size == day.entries.size) day else {
                dirty.add(day.date)
                day.copy(entries = kept)
            }
        }
        return copy(base = snapshot.copy(days = snapshot.days + outside), dirtyDates = dirty)
    }

    private fun projected(zone: ZoneId): Snapshot {
        val changes = conflicts.flatMap { it.changes } + pending
        val provisional = dirtyDates + changes.flatMap { base.affected(it) }
        val result = changes.fold(base) { snapshot, change -> snapshot.applyChange(change) }
        // Sort the combined history once, without changing the retry payload.
        val history = result.measurements.map { it.forDisplay(zone) }
            .sortedByDescending { it.second }.map { it.first }
        return result.copy(measurements = history, days = result.days.map {
            if (it.date !in provisional) it else it.copy(goal = null, proteinGoal = null, carbsGoal = null, fatGoal = null)
        })
    }

    fun state(zone: ZoneId = ZoneId.systemDefault()) = DiaryState(
        snapshot = projected(zone),
        favourites = favourites,
        pending = pending.size,
        problems = conflicts.map { it.message() },
        signedIn = true,
    )
}

private fun Measure.forDisplay(zone: ZoneId): Pair<Measure, Instant?> {
    if (observedAt.isNotBlank()) {
        try {
            val local = OffsetDateTime.parse(observedAt).atZoneSameInstant(zone)
            return copy(date = local.toLocalDate().toString()) to local.toInstant()
        } catch (_: DateTimeException) {
            // Keep the stored day for malformed timestamps, just as for legacy rows.
        }
    }
    val midnight = try {
        LocalDate.parse(date).atStartOfDay(zone).toInstant()
    } catch (_: DateTimeException) {
        null
    }
    return this to midnight
}

private fun Snapshot.affected(change: Mutation): Set<String> = buildSet {
    add(change.entry?.date ?: checkNotNull(change.measurement).date)
    if (change.entry != null) {
        for (day in days) if (day.entries.any { it.id == change.localId }) add(day.date)
    }
}

private fun Snapshot.applyChange(change: Mutation): Snapshot {
    change.measurement?.let { value ->
        return copy(measurements = listOf(value) + measurements)
    }
    val entry = checkNotNull(change.entry).copy(id = change.localId)
    val result = days.associateBy { it.date }.toMutableMap()
    for (day in days) {
        if (day.entries.any { it.id == entry.id }) {
            result[day.date] = day.copy(entries = day.entries.filterNot { it.id == entry.id })
        }
    }
    if (change.action == "save") {
        val day = result[entry.date] ?: Day(entry.date)
        result[entry.date] = day.copy(entries = day.entries + entry)
    }
    return copy(days = result.values.toList())
}