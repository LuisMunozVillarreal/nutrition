package com.nutrition.healthsync

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputLayout
import com.nutrition.healthsync.network.ApiException
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityModernUiTest {
    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            ApplicationProvider.getApplicationContext(),
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @After
    fun tearDown() {
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test
    fun `overview uses Material controls and keeps configuration out of the primary screen`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val toolbar = activity.findViewById<MaterialToolbar>(R.id.top_app_bar)

        assertTrue(toolbar is MaterialToolbar)
        assertEquals(activity.getString(R.string.app_name), toolbar.title)
        assertTrue(activity.findViewById<View>(R.id.btn_sync) is MaterialButton)
        assertTrue(activity.findViewById<View>(R.id.progress_sync) is LinearProgressIndicator)
        assertTrue(activity.findViewById<TextView>(R.id.text_connection_state).text.isNotBlank())
        assertTrue(activity.findViewById<TextView>(R.id.text_sync_receipt).text.isNotBlank())
        assertNull(activity.findViewById<EditText?>(R.id.input_endpoint))
        assertNull(activity.findViewById<EditText?>(R.id.input_pairing_code))
        assertTrue(activity.findViewById<TextView>(R.id.text_status).text.length < 120)
    }

    @Test
    fun `the visible settings action opens a full screen destination`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val toolbar = activity.findViewById<MaterialToolbar>(R.id.top_app_bar)

        assertEquals(1, toolbar.menu.size())
        assertTrue(toolbar.menu.findItem(R.id.action_settings).isVisible)

        toolbar.menu.performIdentifierAction(R.id.action_settings, 0)
        val intent = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(SettingsActivity::class.java.name, intent.component?.className)
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun `settings is a full screen Material view with account and permissions controls`() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val toolbar = activity.findViewById<MaterialToolbar>(R.id.settings_app_bar)

        assertEquals("Settings", toolbar.title)
        assertTrue(activity.findViewById<View>(R.id.input_endpoint) is EditText)
        assertNull(activity.findViewById<View>(R.id.input_pairing_code))
        assertEquals("Sign in with Nutrition", activity.findViewById<MaterialButton>(R.id.btn_pair).text)
        activity.findViewById<MaterialButton>(R.id.btn_about).performClick()
        val aboutDialog = requireNotNull(ShadowDialog.getLatestDialog())
        val message = aboutDialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue(message.contains(formatInstalledVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)))
    }

    @Test
    fun `account card exposes a readable disconnected status before sign in`() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val statusId = activity.resources.getIdentifier("text_account_status", "id", activity.packageName)
        val status = activity.findViewById<TextView>(statusId)
        org.junit.Assert.assertNotNull("Account status must be visible without relying on color", status)
        awaitAccountStatus(activity, "Disconnected")
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, status.accessibilityLiveRegion)
        assertEquals("Sign in with Nutrition", activity.findViewById<MaterialButton>(R.id.btn_pair).text)
        assertFalse(activity.findViewById<MaterialButton>(R.id.btn_unpair).isEnabled)
    }

    @Test
    fun `unreadable saved credentials never appear connected or erase the envelope`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = context.getSharedPreferences("secure_health_sync_pairing", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("iv", "broken-envelope").putString("ciphertext", "retain-me").commit()
        try {
            val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
            val activity = controller.get()
            awaitAccountStatus(activity, "Unavailable")
            assertEquals("retain-me", prefs.getString("ciphertext", null))
            assertFalse(activity.findViewById<MaterialButton>(R.id.btn_unpair).isEnabled)
            controller.pause().stop().destroy()
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun `settings fields use labels without overlapping edit text hints`() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()

        val endpointInput = activity.findViewById<EditText>(R.id.input_endpoint)
        val endpointLayout = endpointInput.parent.parent as TextInputLayout
        assertEquals("Server address", endpointLayout.hint)
        assertEquals(endpointLayout.hint, endpointInput.hint)
        assertFalse(endpointInput.hint.toString().contains("example.com"))
        assertTrue(endpointLayout.helperText.toString().contains("browser"))
        assertNull(activity.findViewById<EditText>(R.id.input_pairing_code))
    }

    @Test
    fun `pairing 404 identifies the exact server route`() {
        val message = pairingFailureMessage(
            ApiException("The server returned HTTP 404", 404),
            "https://example.com",
        )

        assertTrue(message.contains("https://example.com/api/health-sync/pair/"))
        assertTrue(message.contains("not available"))
    }

    @Test
    fun `toolbar applies the status bar inset`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val toolbar = activity.findViewById<MaterialToolbar>(R.id.top_app_bar)
        val initialTop = toolbar.paddingTop

        ViewCompat.dispatchApplyWindowInsets(
            toolbar,
            WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 36, 0, 0))
                .build(),
        )

        assertEquals(initialTop + 36, toolbar.paddingTop)
    }

    @Test
    fun `content applies the navigation bar inset without accumulating it`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val scrollView = descendants(content).filterIsInstance<ScrollView>().single()
        val initialBottom = scrollView.paddingBottom
        val navigationInsets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 48))
            .build()

        ViewCompat.dispatchApplyWindowInsets(scrollView, navigationInsets)
        ViewCompat.dispatchApplyWindowInsets(scrollView, navigationInsets)

        assertEquals(initialBottom + 48, scrollView.paddingBottom)
    }

    @Test
    fun `all shipped user messages are English`() {
        val sourceRoot = listOf(File("app/src/main"), File("src/main")).first(File::exists)
        val shippedText = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "xml") }
            .joinToString("\n") { it.readText() }
        val spanishPhrases = listOf(
            "vinculación",
            "servidor no",
            "Concede permiso",
            "Introduce el nombre",
            "no está disponible",
            "La ventana debe",
            "no puede estar vacío",
            "No se pudo guardar",
            "El conteo de pasos",
        )

        spanishPhrases.forEach { phrase ->
            assertFalse("Found Spanish user-facing text: $phrase", shippedText.contains(phrase))
        }
    }

    @Test
    fun `primary action opens setup instead of a disabled sync button`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val status = activity.findViewById<TextView>(R.id.text_status)
        val sync = activity.findViewById<MaterialButton>(R.id.btn_sync)

        assertTrue(status.text.length < 120)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!sync.isEnabled && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(sync.isEnabled)
        assertEquals("Set up sync", sync.text)
        sync.performClick()
        assertEquals(SettingsActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.progress_sync).visibility)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "mdpi")
    fun `launcher and toolbar share the full size Sprout mark without sync arrows`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val toolbar = activity.findViewById<MaterialToolbar>(R.id.top_app_bar)
        val launcher = requireNotNull(activity.getDrawable(activity.applicationInfo.icon)).toBitmap(32, 32)
        val round = requireNotNull(activity.getDrawable(R.mipmap.ic_launcher_round)).toBitmap(32, 32)

        assertEquals(R.mipmap.ic_launcher, activity.applicationInfo.icon)
        assertTrue(launcher.sameAs(round))
        assertTrue(launcher.sameAs(requireNotNull(toolbar.logo).toBitmap(32, 32)))
        assertEquals(Color.WHITE, launcher.getPixel(9, 17)) // Left stem
        assertEquals(Color.rgb(137, 255, 207), launcher.getPixel(21, 9)) // Leaf
        for (x in listOf(4, 27)) {
            assertTrue(Color.green(launcher.getPixel(x, 16)) < 100) // Blue background, not arrows
        }
    }

    @Test
    fun `header icons align with cards and settings stays level after insets`() {
        val home = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        for ((bar, scroll) in listOf(
            home.findViewById<MaterialToolbar>(R.id.top_app_bar) to home.findViewById<ScrollView>(R.id.main_scroll),
            settings.findViewById<MaterialToolbar>(R.id.settings_app_bar) to settings.findViewById<ScrollView>(R.id.settings_scroll),
        )) {
            ViewCompat.dispatchApplyWindowInsets(bar, WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 48, 0, 0)).build())
            bar.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST))
            bar.layout(0, 0, bar.measuredWidth, bar.measuredHeight)
            val icon = descendants(bar).filterIsInstance<android.widget.ImageView>().first()
            val visibleStart = icon.left + (icon.width - icon.drawable.intrinsicWidth) / 2
            assertEquals(scroll.getChildAt(0).paddingStart, visibleStart)
            if (bar.logo != null) {
                val menu = descendants(bar).filterIsInstance<androidx.appcompat.widget.ActionMenuView>().first()
                assertEquals(icon.top + icon.bottom, menu.top + menu.bottom)
            }
        }
    }

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                yieldAll(descendants(root.getChildAt(index)))
            }
        }
    }
}