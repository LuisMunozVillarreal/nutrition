package com.nutrition.healthsync

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.setPadding
import androidx.core.view.isNotEmpty
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.nutrition.healthsync.storage.ActivityReceiptRecord
import com.nutrition.healthsync.storage.SyncReceipt
import com.nutrition.healthsync.storage.SyncReceiptRecord
import com.nutrition.healthsync.sync.SyncCoordinator
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

open class UploadActivity : ComponentActivity() {
    private lateinit var content: LinearLayout
    private var skippedOnly = false
    private val numbers = NumberFormat.getNumberInstance(Locale.ENGLISH)

    protected open fun receiptUpdates() = SyncCoordinator(applicationContext).receiptUpdates()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_upload)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.upload_root)) { root, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        findViewById<View>(R.id.upload_back).setOnClickListener { finish() }
        content = findViewById(R.id.upload_content)
        skippedOnly = savedInstanceState?.getBoolean("skippedOnly") == true
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                receiptUpdates().distinctUntilChanged().collect { render(it) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("skippedOnly", skippedOnly)
        super.onSaveInstanceState(outState)
    }

    private fun render(receipt: SyncReceipt?) {
        content.removeAllViews()
        if (receipt == null) {
            skippedOnly = false
            content.label(getString(R.string.upload_empty))
            return
        }
        val steps = if (receipt.stepsAcknowledged) receipt.records else emptyList()
        val skipped = steps.filter { it.status == "skipped" }
        val total = receipt.skipped + receipt.skippedActivities
        if (total == 0) skippedOnly = false
        val summary = content.column().apply {
            setBackgroundResource(R.drawable.dash_panel)
            setPadding(dp(16))
        }
        if (receipt.stepsAcknowledged) {
            val days = if (receipt.processed == 1) "day" else "days"
            val result = if (steps.isEmpty()) "No daily step totals were sent" else
                "${receipt.processed} $days of steps accepted" + if (receipt.skipped > 0) ", ${receipt.skipped} skipped" else ""
            summary.label(result, 18, bold = true)
        }
        if (receipt.plannedActivities > 0) {
            val unit = if (receipt.plannedActivities == 1) "activity" else "activities"
            summary.label(
                "${receipt.activities.size} of ${receipt.plannedActivities} Garmin $unit acknowledged",
                if (receipt.stepsAcknowledged) 14 else 18, bold = !receipt.stepsAcknowledged,
            )
        }
        val time = runCatching { Instant.parse(receipt.acknowledgedAt).atZone(ZoneId.systemDefault()) }.getOrNull()
        if (time != null) {
            val day = if (time.toLocalDate() == LocalDate.now()) "today" else time.format(uploadDate)
            summary.label("Confirmed $day at ${time.format(uploadTime)}", 13, R.color.dash_muted)
        }
        val notices = skipped.groupBy { it.reason }.map { (reason, records) ->
            val dates = records.joinToString { uploadDay(it.date, shortDate) }
            when (reason) {
                "missing_plan_day" -> "Add a plan day for $dates in Nutrition, then sync again."
                "ambiguous_plan_day" -> "Keep only one plan day per date in Nutrition for $dates, then sync again."
                "day_changed_retry" -> "Steps changed during sync for $dates. Sync again."
                else -> "Steps were not synced for $dates."
            }
        }.toMutableList()
        // Older receipts may have aggregate totals but no status for individual days.
        val unidentified = receipt.skipped - skipped.size
        if (unidentified > 0) {
            val unit = if (unidentified == 1) "day was" else "days were"
            notices += "$unidentified skipped $unit not identified in this receipt."
        }
        if (receipt.skippedActivities > 0) {
            val unit = if (receipt.skippedActivities == 1) "activity" else "activities"
            notices += "${receipt.skippedActivities} Garmin $unit skipped. Nutrition did not report which activities were skipped."
        }
        if (notices.isNotEmpty()) {
            content.column(16).apply {
                setBackgroundResource(R.drawable.dash_notice)
                setPadding(dp(15))
                notices.forEach { label(it, color = R.color.dash_warn) }
            }
        }
        val filters = content.column(20).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.dash_tile)
            setPadding(dp(4))
        }
        val timeline = content.column()
        val all = filters.filterButton(getString(R.string.upload_all))
        val skippedButton = filters.filterButton(getString(R.string.upload_skipped, total))
        skippedButton.isEnabled = total > 0
        fun select(onlySkipped: Boolean) {
            skippedOnly = onlySkipped
            all.showSelection(!onlySkipped)
            skippedButton.showSelection(onlySkipped)
            timeline.removeAllViews()
            if (onlySkipped) timeline.days(skipped, emptyList()) else timeline.days(steps, receipt.activities)
        }
        all.setOnClickListener { select(false) }
        skippedButton.setOnClickListener { select(true) }
        select(skippedOnly)
    }

    private fun LinearLayout.days(steps: List<SyncReceiptRecord>, workouts: List<ActivityReceiptRecord>) {
        val totals = steps.groupBy { it.date }
        val sessions = workouts.map { OffsetDateTime.parse(it.startTime) to it }
            .sortedByDescending { it.first.toInstant() }
            .groupBy { it.first.toLocalDate().toString() }
        // Dates belong to the source, even if the device has since changed time zones.
        (totals.keys + sessions.keys).sortedDescending().forEach { date ->
            label(uploadDay(date, uploadDate).uppercase(Locale.ENGLISH), 12, R.color.dash_muted, true).apply {
                letterSpacing = 0.09f
                isAccessibilityHeading = true
                setPadding(dp(2), dp(24), 0, dp(10))
            }
            val card = column().apply {
                setBackgroundResource(R.drawable.dash_panel)
                setPadding(dp(16), 0, dp(16), 0)
            }
            sessions[date].orEmpty().forEach { (start, session) -> card.workout(start, session) }
            totals[date].orEmpty().forEach { card.stepsRow(it) }
        }
    }

    private fun LinearLayout.workout(start: OffsetDateTime, session: ActivityReceiptRecord) {
        val type = when (session.type) {
            "run" -> "Running"
            "walk" -> "Walking"
            "cycle" -> "Cycling"
            "gym" -> "Gym"
            else -> session.type
        }
        val seconds = Duration.between(start, OffsetDateTime.parse(session.endTime)).seconds
        val duration = if (seconds < 60) "$seconds sec" else "${seconds / 60} min"
        val offset = if (start.offset.totalSeconds == 0) "GMT" else start.offset.id
        val distance = session.distanceKm?.let { "${numbers.format(it)} km · " }.orEmpty()
        row(true).details().apply {
            label(type, bold = true)
            label("${start.format(uploadTime)} $offset · $duration", color = R.color.dash_muted)
            label("$distance${session.activeKcals} active kcal", color = R.color.dash_muted)
        }
    }

    private fun LinearLayout.stepsRow(record: SyncReceiptRecord) {
        val status = when (record.status) {
            "created" -> "Added"
            "updated" -> "Updated"
            "unchanged" -> "Unchanged"
            "skipped" -> "Skipped"
            else -> "Unknown"
        }
        val row = row(false)
        val details = row.details()
        details.label("${numbers.format(record.steps)} steps", bold = true)
        if (record.status == "skipped") {
            val reason = when (record.reason) {
                "missing_plan_day" -> "No plan day for this date"
                "ambiguous_plan_day" -> "Duplicate plan days for this date"
                "day_changed_retry" -> "Changed during sync, try again"
                else -> "Not synced"
            }
            details.label(reason, color = R.color.dash_muted)
        }
        val color = when (record.status) {
            "skipped" -> R.color.dash_warn
            "created", "updated", "unchanged" -> R.color.dash_green
            else -> R.color.dash_muted
        }
        row.label(status, 13, color, true).setPadding(dp(8), 0, 0, 0)
    }

    private fun LinearLayout.row(workout: Boolean): LinearLayout {
        if (isNotEmpty()) {
            addView(View(context).apply { setBackgroundColor(getColor(R.color.dash_border)) }, MATCH_PARENT, dp(1))
        }
        return column().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(14))
            addView(ImageView(context).apply {
                setBackgroundResource(if (workout) R.drawable.dash_tile_mint else R.drawable.dash_tile)
                setImageResource(if (workout) R.drawable.ic_run else R.drawable.ic_steps)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }, dp(39), dp(39))
        }
    }

    private fun LinearLayout.details() = column().apply {
        layoutParams = LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
    }

    private fun LinearLayout.column(top: Int = 0) = LinearLayout(context).also {
        it.orientation = LinearLayout.VERTICAL
        addView(it, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) })
    }

    private fun LinearLayout.label(value: String, size: Int = 14, color: Int = R.color.dash_text, bold: Boolean = false) =
        TextView(context).also {
            it.text = value
            it.textSize = size.toFloat()
            it.setTextColor(getColor(color))
            if (bold) it.setTypeface(it.typeface, Typeface.BOLD)
            if (orientation == LinearLayout.VERTICAL && isNotEmpty()) it.setPadding(0, dp(3), 0, 0)
            addView(it, WRAP_CONTENT, WRAP_CONTENT)
        }

    private fun LinearLayout.filterButton(value: String) = MaterialButton(context).also {
        it.text = value
        it.isAllCaps = false
        it.minimumHeight = dp(48)
        it.setPadding(dp(4), 0, dp(4), 0)
        it.insetTop = 0
        it.insetBottom = 0
        it.cornerRadius = dp(12)
        it.elevation = 0f
        it.stateListAnimator = null
        addView(it, LayoutParams(0, MATCH_PARENT, 1f))
    }

    private fun MaterialButton.showSelection(selected: Boolean) {
        isSelected = selected
        backgroundTintList = ColorStateList.valueOf(getColor(if (selected) R.color.dash_card else R.color.dash_soft))
        strokeWidth = if (selected) dp(2) else 0
        strokeColor = ColorStateList.valueOf(getColor(R.color.dash_blue))
        setTextColor(getColor(if (selected) R.color.dash_blue else R.color.dash_text))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}

private val uploadDate = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH)
private val shortDate = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
private val uploadTime = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

private fun uploadDay(date: String, format: DateTimeFormatter) =
    runCatching { LocalDate.parse(date).format(format) }.getOrDefault(date)
