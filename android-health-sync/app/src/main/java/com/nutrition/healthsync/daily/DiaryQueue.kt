package com.nutrition.healthsync.daily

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
) {
    fun save(entry: Entry) = change(entry, "save")
    fun delete(entry: Entry) = change(entry, "delete")

    private fun change(entry: Entry, action: String): DiaryQueue {
        if (entry.id.isEmpty()) {
            check(action == "save" && entry.revision.isEmpty()) { "Reopen the meal before saving." }
            return copy(pending = pending + Mutation(base.account, action, entry = entry))
        }
        check(conflicts.none { it.changes.last().localId == entry.id }) { "Resolve the conflict first." }
        val previous = pending.lastOrNull { it.localId == entry.id }
        val existing = previous?.entry ?: base.days.firstNotNullOfOrNull { day ->
            day.entries.find { it.id == entry.id }
        }
        check(existing != null && previous?.action != "delete" && existing.revision == entry.revision) {
            "This meal changed. Reopen it before editing."
        }
        // Only a never-sent change may be replaced. A timeout may mean the server
        // has already committed the exact payload under this request ID.
        if (previous != null && previous.requestId != started) {
            if (action == "delete" && existing.id.isEmpty()) return copy(pending = pending - previous)
            val replacement = previous.copy(action = action, entry = entry.copy(id = existing.id))
            return copy(pending = pending.map { if (it == previous) replacement else it })
        }
        return copy(pending = pending + Mutation(base.account, action, entry = entry))
    }

    fun measure(value: Measure) = copy(pending = pending + Mutation(base.account, "measure", measurement = value))

    fun begin() = copy(started = pending.first().requestId)

    fun acknowledge(change: Mutation, receipt: Receipt): DiaryQueue {
        check(pending.first() == change && started == change.requestId)
        check(receipt.id.isNotBlank() && receipt.revision.isNotBlank())
        val expected = change.entry?.id.orEmpty()
        check(expected.isEmpty() || receipt.id == expected)
        fun Entry.assigned() = copy(id = receipt.id, revision = receipt.revision)
        val accepted = change.copy(entry = change.entry?.assigned())
        val remaining = pending.drop(1).map {
            if (it.localId == change.localId) it.copy(entry = it.entry?.assigned()) else it
        }
        return copy(base = base.applyChange(accepted), pending = remaining, started = null)
    }

    fun reject(change: Mutation, status: Int): DiaryQueue {
        check(pending.first() == change && started == change.requestId)
        val (related, remaining) = pending.partition { it.localId == change.localId }
        return copy(pending = remaining, conflicts = conflicts + Rejection(related, status), started = null)
    }

    fun discard(index: Int): DiaryQueue {
        check(index in conflicts.indices) { "Check the latest conflicts before discarding." }
        return copy(conflicts = conflicts.filterIndexed { i, _ -> i != index })
    }

    fun merge(snapshot: Snapshot): DiaryQueue {
        check(snapshot.account == base.account && snapshot.account.isNotBlank())
        val days = (snapshot.days + base.days).distinctBy { it.date }
        return copy(base = snapshot.copy(days = days))
    }

    fun state() = DiaryState(
        snapshot = (conflicts.flatMap { it.changes } + pending).fold(base) { snapshot, change -> snapshot.applyChange(change) },
        favourites = favourites,
        pending = pending.size,
        problems = conflicts.map { it.message() },
        signedIn = true,
    )
}

private fun Snapshot.applyChange(change: Mutation): Snapshot {
    change.measurement?.let { value ->
        return copy(measurements = (listOf(value) + measurements).sortedByDescending { it.date })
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