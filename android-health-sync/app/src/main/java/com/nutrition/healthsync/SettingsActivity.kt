package com.nutrition.healthsync

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import com.nutrition.healthsync.health.HealthConnectDataSource
import com.nutrition.healthsync.health.HealthReadPermissions
import com.nutrition.healthsync.network.ApiException
import com.nutrition.healthsync.sync.PeriodicSyncScheduler
import com.nutrition.healthsync.sync.SyncCoordinator
import com.nutrition.healthsync.storage.AccountConnection
import kotlinx.coroutines.launch

internal fun pairingFailureMessage(error: Throwable, baseUrlInput: String): String {
    if (error !is ApiException || error.statusCode != 404) {
        return error.message ?: "Could not connect this device"
    }
    val baseUrl = baseUrlInput.trim().trimEnd('/')
    return "Health sync is not available at $baseUrl/api/health-sync/pair/. " +
        "Check the server address and confirm that Health Sync is deployed there."
}

class SettingsActivity : ComponentActivity() {
    private val health by lazy { HealthConnectDataSource(applicationContext) }
    private val coordinator by lazy { SyncCoordinator(applicationContext) }

    private lateinit var rootView: View
    private lateinit var endpointInput: EditText
    private lateinit var deviceNameInput: EditText
    private lateinit var progress: LinearProgressIndicator
    private lateinit var healthSettingsButton: MaterialButton
    private lateinit var stepsPermissionButton: MaterialButton
    private lateinit var backgroundPermissionButton: MaterialButton
    private lateinit var pairButton: MaterialButton
    private lateinit var unpairButton: MaterialButton
    private var busy = false
    private var accountConnection = AccountConnection.DISCONNECTED

    private val permissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { granted ->
        val message = if (HealthReadPermissions.canSyncAnything(granted)) {
            getString(R.string.message_steps_granted)
        } else {
            getString(R.string.message_steps_denied)
        }
        refreshState(message)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        rootView = findViewById(android.R.id.content)
        endpointInput = findViewById(R.id.input_endpoint)
        deviceNameInput = findViewById<EditText>(R.id.input_device_name).apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        progress = findViewById(R.id.settings_progress)
        healthSettingsButton = findViewById(R.id.btn_health_settings)
        stepsPermissionButton = findViewById(R.id.btn_steps_permission)
        backgroundPermissionButton = findViewById(R.id.btn_background_permission)
        pairButton = findViewById(R.id.btn_pair)
        unpairButton = findViewById(R.id.btn_unpair)

        val toolbar = findViewById<MaterialToolbar>(R.id.settings_app_bar)
        applyTopInset(toolbar)
        applyBottomInset(findViewById(R.id.settings_scroll))
        toolbar.setNavigationOnClickListener { finish() }

        if (savedInstanceState == null) {
            coordinator.savedServerAddress()?.let { endpointInput.setText(it) }
            deviceNameInput.setText(
                listOf(Build.MANUFACTURER, Build.MODEL).joinToString(" ").trim(),
            )
        }

        healthSettingsButton.setOnClickListener { openHealthConnect() }
        stepsPermissionButton.setOnClickListener {
            requestPermissions(HealthConnectDataSource.REQUIRED_READ_PERMISSIONS)
        }
        backgroundPermissionButton.setOnClickListener {
            lifecycleScope.launch {
                if (health.supportsBackgroundRead()) {
                    requestPermissions(
                        HealthConnectDataSource.REQUIRED_READ_PERMISSIONS +
                            HealthConnectDataSource.READ_IN_BACKGROUND,
                    )
                } else {
                    showMessage(getString(R.string.message_background_unavailable))
                }
            }
        }
        pairButton.setOnClickListener { signIn() }
        unpairButton.setOnClickListener { confirmUnpair() }
        findViewById<MaterialButton>(R.id.btn_privacy).setOnClickListener { showPrivacy() }
        findViewById<MaterialButton>(R.id.btn_about).setOnClickListener { showAbout() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                coordinator.accountConnectionUpdates().collect(::renderAccountConnection)
            }
        }
        if (intent.action == ACTION_SHOW_PERMISSIONS_RATIONALE) showPrivacy()
        handleSignInIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshState()
    }

    private fun refreshState(message: String? = null) {
        lifecycleScope.launch {
            val available = health.availability() == HealthConnectClient.SDK_AVAILABLE
            val permissions = if (available) health.grantedPermissions() else emptySet()
            val supportsBackground = available && health.supportsBackgroundRead()
            renderPermissions(available, supportsBackground, permissions)
            pairButton.isEnabled = !busy
            updateAccountActions()
            healthSettingsButton.isEnabled = !busy
            PeriodicSyncScheduler.reconcile(this@SettingsActivity)
            message?.let(::showMessage)
        }
    }

    internal fun renderPermissions(available: Boolean, supportsBackground: Boolean, permissions: Set<String>) {
        val steps = HealthReadPermissions.canReadSteps(permissions)
        val activities = HealthReadPermissions.canReadActivities(permissions)
        val background = HealthConnectDataSource.READ_IN_BACKGROUND in permissions
        fun status(id: Int, supported: Boolean, granted: Boolean) {
            findViewById<TextView>(id).apply {
                setText(when {
                    !supported -> R.string.account_unavailable
                    granted -> R.string.settings_allowed
                    else -> R.string.settings_denied
                })
                setTextColor(getColor(if (supported && granted) R.color.dash_green else R.color.dash_muted))
            }
        }
        status(R.id.settings_steps_status, available, steps)
        status(R.id.settings_activities_status, available, activities)
        status(R.id.settings_auto_status, supportsBackground, background)
        stepsPermissionButton.visibility = if (available && !(steps && activities)) View.VISIBLE else View.GONE
        backgroundPermissionButton.visibility = if (supportsBackground && !background) View.VISIBLE else View.GONE
        updatePermissionActions()
    }

    private fun updatePermissionActions() {
        stepsPermissionButton.isEnabled = !busy && stepsPermissionButton.isVisible
        backgroundPermissionButton.isEnabled = !busy && backgroundPermissionButton.isVisible
    }

    private fun renderAccountConnection(connection: AccountConnection) {
        accountConnection = connection
        val paired = connection == AccountConnection.CONNECTED
        findViewById<TextInputLayout>(R.id.layout_endpoint).helperText =
            if (paired) null else getString(R.string.endpoint_helper)
        findViewById<TextView>(R.id.text_account_status).apply {
            setText(when (connection) {
                AccountConnection.CONNECTED -> R.string.account_connected
                AccountConnection.DISCONNECTED -> R.string.account_disconnected
                AccountConnection.UNAVAILABLE -> R.string.account_unavailable
                AccountConnection.SIGN_IN_REQUIRED -> R.string.account_disconnected
            })
            contentDescription = getString(when (connection) {
                AccountConnection.CONNECTED -> R.string.server_connected
                AccountConnection.DISCONNECTED -> R.string.server_not_connected
                AccountConnection.UNAVAILABLE -> R.string.account_unavailable_description
                AccountConnection.SIGN_IN_REQUIRED -> R.string.account_sign_in_required_description
            })
            setTextColor(getColor(if (paired) R.color.dash_green else R.color.dash_muted))
        }
        updateAccountActions()
    }

    private fun updateAccountActions() {
        pairButton.setText(if (accountConnection != AccountConnection.DISCONNECTED) R.string.button_sign_in_again else R.string.button_pair)
        unpairButton.isEnabled = !busy && accountConnection in setOf(
            AccountConnection.CONNECTED, AccountConnection.SIGN_IN_REQUIRED,
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSignInIntent(intent)
    }

    private fun handleSignInIntent(incoming: Intent) {
        if (incoming.action != Intent.ACTION_VIEW) return
        val callback = incoming.dataString ?: return
        // Do not retain authorization codes in Activity state or later intents.
        incoming.data = null
        lifecycleScope.launch {
            setBusy(true)
            try {
                val connected = coordinator.finishSignIn(callback)
                PeriodicSyncScheduler.reconcile(this@SettingsActivity)
                refreshState(if (connected) getString(R.string.message_paired) else "Sign-in cancelled")
            } catch (_: Exception) {
                showMessage("Sign-in could not finish. Return to Settings and try again.")
            } finally { setBusy(false) }
        }
    }

    private fun signIn() {
        val endpoint = endpointInput.text.toString()
        val name = deviceNameInput.text.toString()
        lifecycleScope.launch {
            setBusy(true)
            try {
                val url = coordinator.beginSignIn(endpoint, name)
                // ACTION_VIEW uses the system browser, never a credential-collecting WebView.
                startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                showMessage("Finish sign-in in your browser. You can return here to cancel or retry.")
            } catch (_: Exception) {
                showMessage("Could not open sign-in. Check the HTTPS server address and device name.")
            } finally { setBusy(false) }
        }
    }

    private fun confirmUnpair() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.unpair_title)
            .setMessage(R.string.unpair_message)
            .setNegativeButton(R.string.button_cancel, null)
            .setPositiveButton(R.string.button_confirm_unpair) { _, _ ->
                lifecycleScope.launch {
                    setBusy(true)
                    try {
                        coordinator.disconnect()
                        com.nutrition.healthsync.daily.diary(applicationContext).disconnect()
                        PeriodicSyncScheduler.cancel(this@SettingsActivity)
                        refreshState(getString(R.string.message_unpaired))
                    } catch (_: Exception) {
                        showMessage("Could not disconnect on the server. Retry when online, or revoke this phone in Nutrition Devices.")
                    } finally { setBusy(false) }
                }
            }
            .show()
    }

    private fun showPrivacy() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.privacy_title)
            .setMessage(R.string.privacy_message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showAbout() {
        val version = formatInstalledVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_name)
            .setMessage(getString(R.string.about_message, version))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun requestPermissions(permissions: Set<String>) {
        if (health.isAvailable()) permissionLauncher.launch(permissions)
        else showMessage(getString(R.string.status_health_unavailable))
    }

    private fun openHealthConnect() {
        val intent = if (health.isAvailable()) {
            HealthConnectClient.getHealthConnectManageDataIntent(this)
        } else {
            Intent(Intent.ACTION_VIEW, "market://details?id=$HEALTH_CONNECT_PACKAGE".toUri())
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            showMessage(getString(R.string.message_health_screen_missing))
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        progress.visibility = if (value) View.VISIBLE else View.GONE
        pairButton.isEnabled = !value
        updatePermissionActions()
        healthSettingsButton.isEnabled = !value
        updateAccountActions()
    }

    private fun showMessage(message: String) {
        Snackbar.make(rootView, message, Snackbar.LENGTH_LONG).show()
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
            val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                initialBottom + maxOf(bars.bottom, ime.bottom),
            )
            insets
        }
        ViewCompat.requestApplyInsets(scrollView)
    }

    private companion object {
        const val ACTION_SHOW_PERMISSIONS_RATIONALE = "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE"
        const val HEALTH_CONNECT_PACKAGE = "com.google.android.apps.healthdata"
    }
}
