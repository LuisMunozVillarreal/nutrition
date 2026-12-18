package com.nutrition.healthsync.daily

import android.app.DatePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nutrition.healthsync.MainActivity
import com.nutrition.healthsync.R
import com.nutrition.healthsync.SettingsActivity
import com.nutrition.healthsync.formatInstalledVersion
import com.nutrition.healthsync.BuildConfig
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

open class DailyActivity : AppCompatActivity() {
    protected open val store: DiaryStore by lazy { diary(this) }
    protected open suspend fun checkHealth(): String? = healthWarning(this)
    private lateinit var editor: MealEditor
    private lateinit var tabs: BottomNavigationView
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout
    private lateinit var alerts: LinearLayout
    private var foods = DailyHomeFoods("")
    private val returnHome by lazy {
        onBackPressedDispatcher.addCallback(this, enabled = false) { select(R.id.daily_home_today) }
    }
    private val dayFormat = DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.UK)
    private var tab = R.id.daily_home_today
    private var date = LocalDate.now()
    // Foods and Settings inherit the date mode of the last day page.
    private var followsToday = true
    private val dateChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (rollToday()) refresh()
        }
    }
    private var warning: String? = null
    private var failure: String? = null
    private var refreshJob: Job? = null
    private var healthJob: Job? = null
    private var refreshing = false
    private var openAction: String? = null
    private val state get() = store.state.value

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.daily_home_screen)
        tabs = findViewById(R.id.daily_home_tabs)
        scroll = findViewById(R.id.daily_home_scroll)
        body = findViewById(R.id.daily_home_body)
        alerts = findViewById(R.id.daily_home_alerts)
        installInsets()
        editor = MealEditor(this, store) { savedDate ->
            val day = LocalDate.parse(savedDate)
            select(if (day == LocalDate.now()) R.id.daily_home_today else R.id.daily_home_diary, day)
        }
        findViewById<MaterialToolbar>(R.id.daily_home_toolbar).setOnMenuItemClickListener {
            refresh(manual = true)
            true
        }
        tabs.setOnItemSelectedListener {
            if (it.itemId == R.id.daily_home_log) {
                withAccount { editor.open(logDate()) }
                false
            } else {
                select(it.itemId)
                true
            }
        }
        if (savedInstanceState != null) {
            val savedTab = savedInstanceState.getInt("tab", tab)
            if (savedTab != R.id.daily_home_log && tabs.menu.findItem(savedTab) != null) tab = savedTab
            date = LocalDate.ofEpochDay(savedInstanceState.getLong("day", date.toEpochDay()))
            followsToday = savedInstanceState.getBoolean("follows_today", tab == R.id.daily_home_today)
            foods = DailyHomeFoods(state.ownerKey, savedInstanceState)
            openAction = savedInstanceState.getString("open")
        } else consume(intent)
        select(tab)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { launchShortcut() }
        }
        lifecycleScope.launch {
            // Settings can sign out and back in while this activity is stopped.
            store.state.collect { current ->
                if (current.ownerKey != foods.ownerKey || lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    render()
                }
                if (current.signedIn) launchShortcut()
            }
        }
    }

    private fun installInsets() {
        val root = findViewById<View>(R.id.daily_home_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val edges = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
            WindowInsetsCompat.CONSUMED
        }
        val gutter = resources.getDimensionPixelSize(R.dimen.card_gutter)
        scroll.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val space = maxOf(gutter, (r - l - dp(640)) / 2)
            if (scroll.paddingLeft != space) scroll.updatePadding(left = space, right = space)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab", tab)
        outState.putLong("day", date.toEpochDay())
        outState.putBoolean("follows_today", followsToday)
        outState.putString("open", openAction)
        if (foods.ownerKey == state.ownerKey) foods.save(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consume(intent)
        select(tab)
        if (lifecycle.currentState == Lifecycle.State.RESUMED) launchShortcut()
    }

    private fun consume(source: Intent) {
        val action = source.getStringExtra("open") ?: return
        source.removeExtra("open")
        tab = if (action == "settings") R.id.daily_home_settings else R.id.daily_home_today
        openAction = action.takeIf { it in listOf("log", "scan", "measure") }
    }

    private fun launchShortcut() {
        val action = openAction ?: return
        if (lifecycle.currentState != Lifecycle.State.RESUMED || refreshing && !state.signedIn) return
        openAction = null
        withAccount {
            when (action) {
                "log" -> editor.open(logDate())
                "scan" -> editor.scan(logDate())
                "measure" -> showMeasurements(this, store)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, dateChanges, IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        render()
    }

    override fun onStop() {
        unregisterReceiver(dateChanges)
        super.onStop()
    }

    private fun rollToday(): Boolean {
        if (!followsToday) return false
        val today = LocalDate.now()
        if (date == today) return false
        date = today
        render()
        return true
    }

    private fun logDate(): String {
        if (rollToday()) refresh()
        return date.toString()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        healthJob?.cancel()
        healthJob = lifecycleScope.launch {
            warning = try {
                checkHealth()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                getString(R.string.daily_home_check_error)
            }
            renderAlerts()
        }
    }

    private fun refresh(manual: Boolean = false) {
        rollToday()
        refreshJob?.cancel()
        refreshing = true
        failure = null
        renderAlerts()
        val requested = date.toString()
        refreshJob = lifecycleScope.launch {
            try {
                store.refresh(requested)
                if (manual && state.signedIn && state.problems.isEmpty() && state.pending == 0) {
                    dailyMessage(this@DailyActivity, getString(R.string.daily_home_synced))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = (error as? IllegalStateException)?.message ?: getString(R.string.daily_home_sync_error)
            }
            refreshing = false
            renderAlerts()
            launchShortcut()
        }
    }

    private fun select(destination: Int, day: LocalDate = date) {
        val old = date
        when (destination) {
            R.id.daily_home_today -> followsToday = true
            R.id.daily_home_diary -> followsToday = false
        }
        date = if (followsToday) LocalDate.now() else day
        tab = destination
        tabs.menu.findItem(tab).isChecked = true
        returnHome.isEnabled = tab != R.id.daily_home_today
        WindowCompat.getInsetsController(window, scroll).hide(WindowInsetsCompat.Type.ime())
        render()
        scroll.scrollTo(0, 0)
        if (date != old && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) refresh()
    }

    private fun render() {
        val current = state
        if (current.ownerKey != foods.ownerKey) foods = DailyHomeFoods(current.ownerKey)
        renderAlerts()
        if (tab == R.id.daily_home_foods && current.signedIn && foods.attachedTo(body)) {
            foods.update(current, date.format(dayFormat))
            return
        }
        body.removeAllViews()
        when {
            tab == R.id.daily_home_settings -> settings()
            !current.signedIn -> Unit
            tab == R.id.daily_home_foods -> foods.attach(body, current, date.format(dayFormat),
                scan = { editor.scan(logDate()) },
                pick = { if (current.ownerKey == state.ownerKey) editor.pick(logDate(), it) },
                favourite = { food -> change { if (current.ownerKey == state.ownerKey) store.favourite(food) } },
            )
            else -> dayPage()
        }
    }

    private fun renderAlerts() {
        findViewById<View>(R.id.daily_home_progress).visibility = if (refreshing) View.VISIBLE else View.INVISIBLE
        alerts.removeAllViews()
        when {
            !state.signedIn -> if (!refreshing) {
                notice(failure ?: getString(R.string.daily_home_signed_out), R.string.daily_home_sign_in, ::account)
            }
            else -> {
                val showStatus = tab != R.id.daily_home_settings
                val pendingNotice = if (showStatus && state.problems.isEmpty() && state.pending > 0) pending() else null
                if (failure != null || pendingNotice != null) {
                    val message = listOfNotNull(failure, pendingNotice).joinToString("\n")
                    val button = if (failure == null) R.string.daily_home_sync_now else R.string.daily_home_retry
                    notice(message, button) { refresh(manual = true) }
                }
                if (showStatus && state.problems.isNotEmpty()) {
                    notice(getString(R.string.daily_home_problem), R.string.daily_home_review) {
                        select(R.id.daily_home_settings)
                    }
                }
            }
        }
        if (tab == R.id.daily_home_today) {
            warning?.let { notice(it, R.string.daily_home_health, ::health) }
        }
    }

    private fun notice(message: String, button: Int, click: () -> Unit) {
        alerts.panel(R.drawable.dash_notice).apply {
            caption(message, 15, R.color.dash_warn, bold = true)
            action(getString(button), click = click)
        }
    }

    private fun dayPage() {
        body.row().apply {
            icon(R.drawable.ic_right, getString(R.string.daily_home_previous)) {
                select(R.id.daily_home_diary, date.minusDays(1))
            }.rotation = 180f
            val label = date.format(dayFormat)
            action(label, expand = true) {
                DatePickerDialog(this@DailyActivity, { _, year, month, day ->
                    select(R.id.daily_home_diary, LocalDate.of(year, month + 1, day))
                }, date.year, date.monthValue - 1, date.dayOfMonth).show()
            }.contentDescription = getString(R.string.daily_home_pick_date, label)
            icon(R.drawable.ic_right, getString(R.string.daily_home_next)) {
                select(R.id.daily_home_diary, date.plusDays(1))
            }
        }
        if (tab == R.id.daily_home_today) {
            body.row().action(getString(R.string.daily_home_log_weight), expand = true, primary = true) {
                showMeasurements(this, store, focusWeight = true)
            }
        }
        val day = state.snapshot.days.firstOrNull { it.date == date.toString() }
        if (day != null) {
            if (tab == R.id.daily_home_today) body.nutrition(day) else body.diarySummary(day)
            if (tab == R.id.daily_home_today && (day.steps != null || day.exercise != null)) {
                body.panel(R.drawable.dash_tile_mint).row().apply {
                    day.steps?.let { caption(getString(R.string.daily_home_steps, it.display()), 15,
                        R.color.dash_green, bold = true, expand = true) }
                    day.exercise?.let { caption(getString(R.string.daily_home_exercise, it.display()), 15,
                        R.color.dash_green, bold = true, expand = true) }
                }
            }
        } else {
            body.panel().caption(getString(R.string.daily_home_missing))
        }
        body.row(12).apply {
            heading(getString(R.string.daily_home_meals), expand = true)
            icon(R.drawable.daily_home_scan, getString(R.string.daily_home_scan)) { editor.scan(logDate()) }
        }
        for (meal in mealOptions) {
            val entries = day?.entries.orEmpty().filter { it.meal == meal }
            mealPanel(meal, entries)
        }
        if (tab == R.id.daily_home_diary) {
            body.row(12).action(getString(R.string.daily_home_measure), expand = true) {
                showMeasurements(this, store)
            }
        }
    }

    private fun mealPanel(meal: String, entries: List<Entry>) {
        val title = meal.replaceFirstChar { it.uppercaseChar() }
        body.panel().apply {
            row().apply {
                column(expand = true).apply {
                    heading(title)
                    if (entries.isNotEmpty()) {
                        caption(getString(R.string.daily_home_calories, entries.homeTotals().kcal.display()))
                    }
                }
                icon(R.drawable.daily_home_copy, getString(R.string.daily_home_copy_meal, meal)) {
                    editor.copy(logDate(), meal)
                }
                action(getString(R.string.daily_home_add)) { editor.open(logDate(), meal) }
                    .contentDescription = getString(R.string.daily_home_add_to, title)
            }
            for (entry in entries) {
                val portion = getString(R.string.daily_home_servings, entry.quantity.display(3),
                    entry.food.serving, (entry.quantity * entry.food.kcal).display())
                val edit = getString(R.string.daily_home_edit, entry.food.name, portion)
                row().detail(entry.food.name, portion, edit, chevron = true) { editor.edit(entry) }
            }
        }
    }

    private fun pending() = getString(R.string.daily_home_pending, state.pending.display())

    private fun settings() {
        body.heading(getString(R.string.daily_home_settings))
        val current = state
        if (current.signedIn) {
            body.panel().apply {
                caption(getString(R.string.daily_home_connected), 16, R.color.dash_green, bold = true)
                if (current.pending > 0) caption(pending())
                row(4).action(getString(R.string.daily_home_sync_now), expand = true, primary = true) {
                    refresh(manual = true)
                }
            }
            if (current.problems.isNotEmpty()) body.row(20).heading(getString(R.string.daily_home_changes))
            current.problems.forEachIndexed { index, text ->
                body.panel(R.drawable.dash_notice).apply {
                    caption(text, 15, R.color.dash_warn)
                    action(getString(R.string.daily_home_discard)) { confirm(current, index) }
                }
            }
        }
        body.panel().apply {
            row().action(getString(R.string.daily_home_account), expand = true, click = ::account)
            row().action(getString(R.string.home_health), expand = true, click = ::health)
            if (current.signedIn) {
                row().action(getString(R.string.daily_home_measure), expand = true) {
                    showMeasurements(this@DailyActivity, store)
                }
            }
        }
        body.caption(formatInstalledVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE), top = 16)
    }

    private fun confirm(current: DiaryState, index: Int) {
        if (state.ownerKey != current.ownerKey) return
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.daily_home_confirm_discard)
            .setMessage(current.problems[index])
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.daily_home_discard_button) { _, _ ->
                change {
                    val latest = state
                    check(latest.signedIn && latest.ownerKey == current.ownerKey && latest.problems == current.problems) {
                        getString(R.string.daily_home_changed)
                    }
                    store.discardConflict(index)
                }
            }.show()
        val watch = lifecycleScope.launch {
            try {
                store.state.first { it.ownerKey != current.ownerKey }
            } finally {
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener { watch.cancel() }
    }

    private fun change(block: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IllegalStateException) {
                dailyMessage(this@DailyActivity, error.message ?: getString(R.string.daily_home_sync_error))
            }
        }
    }

    private fun withAccount(block: () -> Unit) {
        if (state.signedIn) block() else account()
    }

    private fun health() = startActivity(Intent(this, MainActivity::class.java))
    private fun account() = startActivity(Intent(this, SettingsActivity::class.java))
}
