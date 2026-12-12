package app.olauncher.helper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import app.olauncher.MainActivity
import app.olauncher.R
import app.olauncher.data.BulletType
import app.olauncher.data.JournalEntry
import app.olauncher.data.JournalLog
import app.olauncher.data.JournalStore
import app.olauncher.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoogleWorkspaceLauncherTest {

    @Test
    fun buildCalendarEventIntent_targetsGoogleCalendarWhenInstalled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = shadowOf(context.packageManager)
        val pkg = GoogleWorkspaceLauncher.GOOGLE_CALENDAR_PACKAGE
        val component = ComponentName(pkg, "$pkg.EventViewActivity")
        pm.installPackage(PackageInfo().apply { packageName = pkg })
        pm.addActivityIfNotPresent(component)
        pm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("https")
            }
        )

        val link = "https://www.google.com/calendar/event?eid=xyz"
        val intent = GoogleWorkspaceLauncher.buildCalendarEventIntent(context, link)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse(link), intent.data)
        assertEquals(pkg, intent.`package`)
    }

    @Test
    fun buildCalendarEventIntent_fallsBackToUntargetedViewWhenCalendarAppMissing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val link = "https://www.google.com/calendar/event?eid=xyz"
        val intent = GoogleWorkspaceLauncher.buildCalendarEventIntent(context, link)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse(link), intent.data)
        assertNull(intent.`package`)
    }

    @Test
    fun buildCalendarEventIntent_opensCalendarWebWhenLinkMissingAndAppMissing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = GoogleWorkspaceLauncher.buildCalendarEventIntent(context, null)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse(GoogleWorkspaceLauncher.GOOGLE_CALENDAR_WEB_URL), intent.data)
    }

    @Test
    fun buildNewTaskFallbackIntent_usesQuickAddIntentWhenSupported() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = shadowOf(context.packageManager)
        val pkg = GoogleWorkspaceLauncher.GOOGLE_TASKS_PACKAGE
        val component = ComponentName(pkg, "$pkg.AddTaskActivity")
        pm.installPackage(PackageInfo().apply { packageName = pkg })
        pm.addActivityIfNotPresent(component)
        pm.addIntentFilterForActivity(
            component,
            IntentFilter("com.google.android.apps.tasks.ADD_TASK").apply {
                addCategory(Intent.CATEGORY_DEFAULT)
            }
        )

        val intent = GoogleWorkspaceLauncher.buildNewTaskFallbackIntent(context)
        assertEquals("com.google.android.apps.tasks.ADD_TASK", intent.action)
        assertEquals(pkg, intent.`package`)
    }

    @Test
    fun buildNewTaskFallbackIntent_fallsBackToTasksWebWhenAppMissing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = GoogleWorkspaceLauncher.buildNewTaskFallbackIntent(context)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse(GoogleWorkspaceLauncher.GOOGLE_TASKS_WEB_URL), intent.data)
    }

    @Test
    fun homePlusButton_launchesGoogleTasksIntent() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(appContext)
        prefs.firstOpen = false
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()

        activity.findViewById<View>(R.id.addBulletButton).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val launched = shadowOf(activity).nextStartedActivity
        assertNotNull("Tapping + should launch Google Tasks", launched)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(Uri.parse(GoogleWorkspaceLauncher.GOOGLE_TASKS_WEB_URL), launched.data)
    }

    @Test
    fun openGoogleCalendarEvent_launchesEventHtmlLink() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(appContext)
        prefs.firstOpen = false
        val store = JournalStore(appContext)
        val entry = JournalEntry(
            id = "e1",
            text = "Lunch",
            type = BulletType.EVENT,
            log = JournalLog.DAILY,
            dateKey = store.todayKey(),
            fromCalendar = true,
            googleCalendarEventId = "gcal-1",
            googleCalendarId = "primary",
            googleCalendarHtmlLink = "https://www.google.com/calendar/event?eid=lunch",
        )
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()

        GoogleWorkspaceLauncher.openGoogleCalendarEvent(activity, entry)
        val launched = shadowOf(activity).nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(Uri.parse("https://www.google.com/calendar/event?eid=lunch"), launched.data)
    }

    @Test
    fun mainActivity_keepsSettingsAliveDuringGoogleAuth() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(appContext)
        prefs.firstOpen = false
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val navController = androidx.navigation.Navigation.findNavController(activity, R.id.nav_host_fragment)
        navController.navigate(R.id.action_mainFragment_to_settingsFragment)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(R.id.settingsFragment, navController.currentDestination?.id)

        val vm = androidx.lifecycle.ViewModelProvider(activity)[app.olauncher.MainViewModel::class.java]
        vm.isGoogleAuthInProgress = true

        // Simulate Google Play Services account picker covering MainActivity (onUserLeaveHint + onStop).
        controller.pause().stop()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            "SettingsFragment must stay alive during Google OAuth so ActivityResult callback fires",
            R.id.settingsFragment,
            navController.currentDestination?.id,
        )
    }
}
