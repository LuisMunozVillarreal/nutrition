package com.nutrition.healthsync

import com.nutrition.healthsync.storage.SyncReceipt
import com.nutrition.healthsync.storage.SyncReceiptRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncReceiptFormattingTest {
    private val receipt = SyncReceipt(
        acknowledgedAt = "2026-09-05T12:00:00Z",
        records = listOf(SyncReceiptRecord("2026-09-04", 9_876, "created")),
        processed = 1,
        skipped = 0,
    )

    @Test
    fun `empty step upload is explicit`() {
        assertEquals("No daily step totals were sent", formatStepSummary(receipt.copy(records = emptyList(), processed = 0)))
    }

    @Test
    fun `counts accepted and skipped dates separately`() {
        assertEquals("1 day accepted", formatStepSummary(receipt))
        val skipped = SyncReceiptRecord("2026-09-05", 1_234, "skipped")
        val mixed = receipt.copy(records = receipt.records + skipped, skipped = 1)
        assertEquals("1 day accepted · 1 day skipped", formatStepSummary(mixed))
        val another = skipped.copy(date = "2026-09-06")
        assertEquals("1 day accepted · 2 days skipped", formatStepSummary(mixed.copy(records = mixed.records + another, skipped = 2)))
    }
}
