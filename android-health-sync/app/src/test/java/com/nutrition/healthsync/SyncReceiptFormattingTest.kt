package com.nutrition.healthsync

import com.nutrition.healthsync.storage.ActivityReceiptRecord
import com.nutrition.healthsync.storage.SyncReceipt
import com.nutrition.healthsync.storage.SyncReceiptRecord
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncReceiptFormattingTest {
    @Test
    fun `one timeline orders local dates then workouts by instant with untimed daily totals`() {
        fun workout(type: String, start: String) = ActivityReceiptRecord(
            type, start, OffsetDateTime.parse(start).plusMinutes(30).toString(), 100, null,
        )
        val receipt = SyncReceipt(
            acknowledgedAt = "2026-10-27T12:00:00Z",
            records = listOf(
                SyncReceiptRecord("2026-10-24", 123, "updated"),
                SyncReceiptRecord("2026-10-25", 456, "created"),
            ),
            processed = 2,
            skipped = 0,
            activities = listOf(
                workout("cycle", "2026-10-25T01:50:00+01:00"),
                workout("run", "2026-10-23T18:00:00Z"),
                workout("walk", "2026-10-25T01:10:00Z"),
                workout("run", "2026-10-26T00:05:00+02:00"),
            ),
            plannedActivities = 4,
        )

        assertEquals(
            listOf(
                "2 days accepted",
                "Garmin activities: 4 of 4 acknowledged",
                "Running · 26 Oct 2026, 00:05 +02:00 · 30 min · 100 active kcal",
                "Walking · 25 Oct 2026, 01:10 Z · 30 min · 100 active kcal",
                "Cycling · 25 Oct 2026, 01:50 +01:00 · 30 min · 100 active kcal",
                "25 Oct 2026 · 456 steps · Added",
                "24 Oct 2026 · 123 steps · Updated",
                "Running · 23 Oct 2026, 18:00 Z · 30 min · 100 active kcal",
                "Acknowledged 27 Oct, 12:00",
            ),
            formatSyncReceipt(receipt, ZoneId.of("UTC"), Locale.ENGLISH).lines(),
        )
    }

    @Test
    fun `connected device state is explicit`() {
        assertEquals("DEVICE CONNECTED", formatConnectionState(true))
        assertEquals("DEVICE NOT CONNECTED", formatConnectionState(false))
    }

    @Test
    fun `receipt lists the exact daily totals acknowledged by Nutrition`() {
        val receipt = SyncReceipt(
            acknowledgedAt = "2026-09-05T12:00:00Z",
            records = listOf(
                SyncReceiptRecord("2026-09-04", 9_876, "created"),
                SyncReceiptRecord("2026-09-05", 1_234, "skipped"),
            ),
            processed = 1,
            skipped = 1,
        )

        val text = formatSyncReceipt(
            receipt,
            ZoneId.of("Europe/London"),
            Locale.ENGLISH,
        )

        assertTrue(text.contains("4 Sep 2026 · 9,876 steps · Added"))
        assertTrue(text.contains("5 Sep 2026 · 1,234 steps · Not synced"))
        assertTrue(text.contains("1 day accepted · 1 day skipped"))
    }

    @Test
    fun `receipt explicitly reports an acknowledged zero-record upload`() {
        val text = formatSyncReceipt(
            SyncReceipt(
                acknowledgedAt = Instant.parse("2026-09-05T12:00:00Z").toString(),
                records = emptyList(),
                processed = 0,
                skipped = 0,
            ),
            ZoneId.of("UTC"),
            Locale.ENGLISH,
        )

        assertTrue(text.contains("No daily step totals were sent"))
    }

    @Test
    fun `receipt uses singular day for one accepted total`() {
        val text = formatSyncReceipt(
            SyncReceipt(
                acknowledgedAt = "2026-09-05T12:00:00Z",
                records = listOf(
                    SyncReceiptRecord("2026-09-05", 1, "unchanged"),
                ),
                processed = 1,
                skipped = 0,
            ),
            ZoneId.of("UTC"),
            Locale.ENGLISH,
        )

        assertTrue(text.startsWith("1 day accepted"))
    }

    @Test
    fun `skipped days state the reason per day and group an actionable summary`() {
        val receipt = SyncReceipt(
            acknowledgedAt = "2026-09-05T12:00:00Z",
            records = listOf(
                SyncReceiptRecord("2026-09-01", 1_000, "skipped", "missing_plan_day"),
                SyncReceiptRecord("2026-09-02", 2_000, "skipped", "ambiguous_plan_day"),
                SyncReceiptRecord("2026-09-03", 3_000, "skipped", "day_changed_retry"),
                SyncReceiptRecord("2026-09-04", 4_000, "skipped", null),
                SyncReceiptRecord("2026-09-05", 5_000, "unchanged"),
            ),
            processed = 1,
            skipped = 4,
        )

        val text = formatSyncReceipt(receipt, ZoneId.of("UTC"), Locale.ENGLISH)

        assertTrue(text.contains("1 Sep 2026 · 1,000 steps · No plan day for this date"))
        assertTrue(text.contains("2 Sep 2026 · 2,000 steps · Duplicate plan days for this date"))
        assertTrue(text.contains("3 Sep 2026 · 3,000 steps · Changed during sync, try again"))
        assertTrue(text.contains("4 Sep 2026 · 4,000 steps · Not synced"))
        assertTrue(text.contains("5 Sep 2026 · 5,000 steps · Already up to date"))
        assertTrue(text.contains("1 day skipped: no plan day for this date — add it in Nutrition"))
        assertTrue(text.contains("1 day skipped: duplicate plan days for this date — keep one in Nutrition"))
        assertTrue(text.contains("1 day skipped: changed during sync — try again"))
        assertTrue(text.contains("1 day skipped: not synced"))
        assertTrue(text.contains("1 day accepted · 4 days skipped"))
    }

    @Test
    fun `skipped summary pluralizes days per reason`() {
        val text = formatSyncReceipt(
            SyncReceipt(
                acknowledgedAt = "2026-09-05T12:00:00Z",
                records = listOf(
                    SyncReceiptRecord("2026-09-01", 1_000, "skipped", "missing_plan_day"),
                    SyncReceiptRecord("2026-09-02", 2_000, "skipped", "missing_plan_day"),
                ),
                processed = 0,
                skipped = 2,
            ),
            ZoneId.of("UTC"),
            Locale.ENGLISH,
        )

        assertTrue(text.contains("2 days skipped: no plan day for this date — add it in Nutrition"))
    }
}
