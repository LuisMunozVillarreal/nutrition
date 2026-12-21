package com.nutrition.healthsync

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.nutrition.healthsync.network.ApiException
import com.nutrition.healthsync.storage.AccountConnection
import com.nutrition.healthsync.sync.SyncException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import com.nutrition.healthsync.health.HealthConnectDataSource
import com.nutrition.healthsync.health.HealthReadPermissions
import com.nutrition.healthsync.sync.PeriodicSyncScheduler
import com.nutrition.healthsync.sync.SyncCoordinator
import com.nutrition.healthsync.storage.SyncReceipt
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

fun formatInstalledVersion(versionName: String, versionCode: Int): String =
    "Version $versionName ($versionCode)"

fun formatLastSync(rawInstant: String, zoneId: ZoneId, locale: Locale): String? =
    runCatching {
        DateTimeFormatter.ofPattern("d MMM, HH:mm", locale)
            .withZone(zoneId)
            .format(Instant.parse(rawInstant))
    }.getOrNull()

internal fun formatStepSummary(receipt: SyncReceipt): String {
    if (receipt.records.isEmpty()) return "No daily step totals were sent"
    return buildString {
        val acceptedUnit = if (receipt.processed == 1) "day" else "days"
        append("${receipt.processed} $acceptedUnit accepted")
        if (receipt.skipped > 0) {
            val skippedUnit = if (receipt.skipped == 1) "day" else "days"
            append(" · ${receipt.skipped} $skippedUnit skipped")
        }
    }
}

class MainActivity : ComponentActivity() {
    private val health by lazy { HealthConnectDataSource(applicationContext) }
    private val coordinator by lazy { SyncCoordinator(applicationContext) }

    private var account: AccountConnection? = null
    private var receipt: SyncReceipt? = null
    private var attempt: SyncCoordinator.CompletedSync? = null
    private var healthAvailable = false
    private var permissions: Set<String>? = null
    private var backgroundSupported = false
    private var busy = false
    private var failure: String? = null
    private var completionBeforeFailure: String? = null
    private val syncButton by lazy { findViewById<MaterialButton>(R.id.btn_sync) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        failure = savedInstanceState?.getString("syncFailure")
        completionBeforeFailure = savedInstanceState?.getString("completionBeforeFailure")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        val toolbar = findViewById<MaterialToolbar>(R.id.top_app_bar)
        applyTopInset(toolbar)
        applyBottomInset(findViewById(R.id.main_scroll))
        toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId != R.id.action_settings) return@setOnMenuItemClickListener false
            openSettings()
            true
        }
        findViewById<View>(R.id.home_health).setOnClickListener { openSettings() }
        findViewById<View>(R.id.home_auto).setOnClickListener { openSettings() }
        findViewById<View>(R.id.home_details).setOnClickListener {
            startActivity(Intent(this, UploadActivity::class.java))
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(coordinator.accountConnectionUpdates(), coordinator.receiptUpdates(),
                    coordinator.completionUpdates()) { connection, upload, completed ->
                    Triple(connection, upload, completed)
                }.collect { (connection, upload, completed) ->
                    if (connection != AccountConnection.CONNECTED || completed?.observedAt != completionBeforeFailure) {
                        failure = null
                    }
                    account = connection
                    receipt = upload
                    attempt = completed
                    render()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { refreshHealth() }
        }
        if (intent.action == ACTION_SHOW_PERMISSIONS_RATIONALE) showPrivacy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("syncFailure", failure)
        outState.putString("completionBeforeFailure", completionBeforeFailure)
        super.onSaveInstanceState(outState)
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))

    private suspend fun refreshHealth() {
        permissions = null
        render()
        try {
            healthAvailable = health.isAvailable()
            backgroundSupported = health.supportsBackgroundRead()
            permissions = health.grantedPermissions()
            render()
            PeriodicSyncScheduler.reconcile(applicationContext)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            healthAvailable = false
            permissions = emptySet()
            render()
        }
    }

    private fun render() {
        val granted = permissions.orEmpty()
        val connected = account == AccountConnection.CONNECTED
        val canRead = HealthReadPermissions.canSyncAnything(granted)
        val ready = connected && healthAvailable && canRead
        val checking = account == null || permissions == null
        val current = receipt
        val incomplete = current != null && current.activities.size < current.plannedActivities
        val skipped = current != null && (current.skipped > 0 || current.skippedActivities > 0)
        val noUpload = attempt?.takeIf { it.noUpload && (current == null ||
            runCatching { Instant.parse(it.observedAt) > Instant.parse(current.acknowledgedAt) }.getOrDefault(false)) }
        val connection = findViewById<TextView>(R.id.text_connection_state)
        connection.text = when (account) {
            AccountConnection.CONNECTED -> "Account connected"
            AccountConnection.UNAVAILABLE -> "Account unavailable"
            AccountConnection.SIGN_IN_REQUIRED -> "Sign-in expired"
            AccountConnection.DISCONNECTED -> "Account disconnected"
            null -> getString(R.string.status_checking)
        }
        connection.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (connected) R.drawable.ic_check else 0, 0, 0, 0,
        )
        androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
            connection, android.content.res.ColorStateList.valueOf(0xFF97FFCF.toInt()),
        )
        val title = when {
            busy -> "Syncing…"
            checking -> getString(R.string.status_checking)
            account == AccountConnection.SIGN_IN_REQUIRED -> "Sign in again"
            account == AccountConnection.UNAVAILABLE -> "Check sign-in"
            !connected -> "Get connected"
            !healthAvailable -> "Check access"
            !canRead -> "Allow access"
            failure != null -> "Sync failed"
            noUpload != null -> "Nothing sent"
            incomplete -> "Partly synced"
            current == null -> getString(R.string.status_ready)
            skipped -> "Records skipped"
            current.activities.isEmpty() && current.records.isEmpty() -> "No records"
            else -> "Sync complete"
        }
        text(R.id.text_status, title)
        text(R.id.text_last_sync, when {
            busy -> "Syncing health data"
            checking -> ""
            account == AccountConnection.UNAVAILABLE -> "Open Settings to retry"
            !connected -> "Sign in to Nutrition"
            !healthAvailable -> "Health Connect is unavailable"
            !canRead -> "Choose what to share"
            noUpload != null && failure == null ->
                getString(R.string.last_sync_no_upload, time(noUpload.observedAt))
            failure != null -> "Try syncing again"
            else -> current?.let { time(it.acknowledgedAt) } ?: getString(R.string.last_sync_never)
        })
        syncButton.isEnabled = !checking && !busy
        syncButton.text = when {
            busy -> "Syncing…"
            checking -> getString(R.string.status_checking)
            account == AccountConnection.DISCONNECTED -> "Set up sync"
            account == AccountConnection.SIGN_IN_REQUIRED -> getString(R.string.button_sign_in_again)
            !ready -> "Open settings"
            (incomplete && noUpload == null) || failure != null -> "Try again"
            else -> getString(R.string.button_sync_now)
        }
        if (ready) syncButton.setIconResource(R.drawable.ic_sync) else syncButton.icon = null
        syncButton.setOnClickListener { if (ready) manualSync() else openSettings() }
        findViewById<LinearProgressIndicator>(R.id.progress_sync).isVisible = busy
        val warning = when {
            busy -> null
            failure != null -> failure
            noUpload != null -> null
            incomplete -> "Not all Garmin activities were confirmed. Sync again to retry."
            skipped -> "Some records were skipped. View upload details to see why."
            else -> null
        }
        text(R.id.home_notice, warning.orEmpty()).isVisible = warning != null
        renderUpload(current)
        val automatic = ready && backgroundSupported && HealthReadPermissions.canRunInBackground(granted)
        text(R.id.text_health_state, when {
            permissions == null -> getString(R.string.status_checking)
            !healthAvailable -> "Unavailable"
            !canRead -> "Permission needed"
            !HealthReadPermissions.canReadSteps(granted) -> "Garmin activities only"
            !HealthReadPermissions.canReadActivities(granted) -> "Steps only"
            else -> "Steps and Garmin activities"
        })
        text(R.id.text_background_state, if (automatic) "About every 12 hours" else "Manual sync only")
        badge(R.id.health_access, canRead, "Allowed", "")
        badge(R.id.auto_status, automatic, "On", "Off")
    }

    private fun text(id: Int, value: String) = findViewById<TextView>(id).apply { text = value }

    private fun badge(id: Int, active: Boolean, yes: String, no: String) {
        text(id, if (active) yes else no).setTextColor(getColor(if (active) R.color.dash_green else R.color.dash_muted))
    }

    private fun time(raw: String) = formatLastSync(raw, ZoneId.systemDefault(), Locale.ENGLISH).orEmpty()

    private fun renderUpload(upload: SyncReceipt?) {
        text(R.id.text_sync_receipt, upload?.let { time(it.acknowledgedAt) } ?: getString(R.string.last_sync_never))
        findViewById<View>(R.id.home_receipt).isVisible = upload != null
        if (upload == null) return
        findViewById<View>(R.id.home_steps).isVisible = upload.stepsAcknowledged
        text(R.id.step_count, formatStepSummary(upload))
        findViewById<View>(R.id.home_garmin).isVisible = upload.plannedActivities > 0
        text(R.id.activity_count, buildString {
            append("${upload.activities.size} of ${upload.plannedActivities} acknowledged")
            if (upload.skippedActivities > 0) append(" · ${upload.skippedActivities} skipped")
        })
    }

    private fun manualSync() {
        if (busy) return
        busy = true
        failure = null
        render()
        lifecycleScope.launch {
            try {
                coordinator.syncNow()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                completionBeforeFailure = coordinator.lastSync()?.observedAt
                failure = when (error) {
                    is ApiException, is SyncException -> error.message
                    else -> null
                } ?: getString(R.string.message_sync_failed)
            } finally {
                busy = false
                render()
            }
            refreshHealth()
        }
    }

    private fun showPrivacy() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.privacy_title)
            .setMessage(R.string.privacy_message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun applyTopInset(toolbar: MaterialToolbar) {
        val initialTop = toolbar.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(toolbar) { view, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.setPadding(view.paddingLeft, initialTop + top, view.paddingRight, view.paddingBottom)
            insets
        }
        ViewCompat.requestApplyInsets(toolbar)
    }

    private fun applyBottomInset(scrollView: ScrollView) {
        val initialBottom = scrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { view, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, initialBottom + bottom)
            insets
        }
        ViewCompat.requestApplyInsets(scrollView)
    }

    private companion object {
        const val ACTION_SHOW_PERMISSIONS_RATIONALE = "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE"
    }
}
