package app.olauncher.helper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.olauncher.data.BulletType
import app.olauncher.data.JournalEntry
import app.olauncher.data.JournalLog
import app.olauncher.data.JournalPages
import app.olauncher.data.JournalStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoogleTasksSyncHelperTest {

    private lateinit var store: JournalStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("app.olauncher.journal", Context.MODE_PRIVATE).edit().clear().commit()
        store = JournalStore(context)
    }

    @Test
    fun parseDueDateKey_extractsIsoDate() {
        assertEquals("2026-05-14", GoogleTasksSyncHelper.parseDueDateKey("2026-05-14T00:00:00.000Z"))
        assertNull(GoogleTasksSyncHelper.parseDueDateKey(""))
        assertNull(GoogleTasksSyncHelper.parseDueDateKey("not-a-date"))
    }

    @Test
    fun mapDueDateToJournal_routesDailyFutureAndUnscheduled() {
        assertEquals(
            JournalLog.DAILY to "2026-05-14",
            GoogleTasksSyncHelper.mapDueDateToJournal("2026-05-14", "2026-05"),
        )
        assertEquals(
            JournalLog.FUTURE to "2026-07",
            GoogleTasksSyncHelper.mapDueDateToJournal("2026-07-04", "2026-05"),
        )
        assertEquals(
            JournalLog.UNSCHEDULED to JournalPages.UNSCHEDULED_KEY,
            GoogleTasksSyncHelper.mapDueDateToJournal(null, "2026-05"),
        )
    }

    @Test
    fun toRfc3339DueDate_formatsDailyAndFutureAndOmitsUnscheduled() {
        val daily = JournalEntry("1", "Buy milk", BulletType.TASK, JournalLog.DAILY, "2026-05-14")
        val future = JournalEntry("2", "Book flights", BulletType.TASK, JournalLog.FUTURE, "2026-07")
        val unscheduled = JournalEntry("3", "Inbox", BulletType.TASK, JournalLog.UNSCHEDULED, JournalPages.UNSCHEDULED_KEY)

        assertEquals("2026-05-14T00:00:00.000Z", GoogleTasksSyncHelper.toRfc3339DueDate(daily))
        assertEquals("2026-07-01T00:00:00.000Z", GoogleTasksSyncHelper.toRfc3339DueDate(future))
        assertNull(GoogleTasksSyncHelper.toRfc3339DueDate(unscheduled))
    }

    @Test
    fun syncRemoteTasksIntoStore_importsUpdatesAndRemovesDeletedTasks() {
        val today = store.todayKey()
        val firstPull = listOf(
            GoogleTasksSyncHelper.RemoteGoogleTask(
                id = "gt-1",
                title = "Buy oat milk",
                notes = null,
                dueDateKey = today,
                completed = false,
            ),
            GoogleTasksSyncHelper.RemoteGoogleTask(
                id = "gt-2",
                title = "Someday idea",
                notes = null,
                dueDateKey = null,
                completed = false,
            ),
        )
        assertTrue(GoogleTasksSyncHelper.syncRemoteTasksIntoStore(store, firstPull, "list-1"))
        assertEquals(2, store.getAll().size)
        assertEquals(1, store.getForDay(today).size)
        assertEquals(1, store.getUnscheduled().size)

        // Idempotent second pull makes no changes.
        assertFalse(GoogleTasksSyncHelper.syncRemoteTasksIntoStore(store, firstPull, "list-1"))

        // Remote updates gt-1 to completed and deletes gt-2.
        val secondPull = listOf(
            GoogleTasksSyncHelper.RemoteGoogleTask(
                id = "gt-1",
                title = "Buy oat milk (done)",
                notes = null,
                dueDateKey = today,
                completed = true,
            ),
        )
        assertTrue(GoogleTasksSyncHelper.syncRemoteTasksIntoStore(store, secondPull, "list-1"))
        val remaining = store.getAll()
        assertEquals(1, remaining.size)
        assertEquals("Buy oat milk (done)", remaining.first().text)
        assertTrue(remaining.first().completed)
    }

    @Test
    fun syncRemoteTasksIntoStore_respectsLocallyDeletedSuppression() {
        val today = store.todayKey()
        val remote = listOf(
            GoogleTasksSyncHelper.RemoteGoogleTask(
                id = "gt-suppress",
                title = "Cancel subscription",
                notes = null,
                dueDateKey = today,
                completed = false,
            ),
        )
        GoogleTasksSyncHelper.syncRemoteTasksIntoStore(store, remote, "list-1")
        val added = store.getAll().single()
        store.deleteUserEntry(added.id)

        assertFalse(GoogleTasksSyncHelper.syncRemoteTasksIntoStore(store, remote, "list-1"))
        assertTrue(store.getAll().isEmpty())
    }

    @Test
    fun encodePathSegment_keepsAtDefaultLiteral() {
        assertEquals("@default", GoogleTasksSyncHelper.encodePathSegment("@default"))
        assertEquals("list%20id", GoogleTasksSyncHelper.encodePathSegment("list id"))
    }

    @Test
    fun getForDailyView_surfacesTodayEventsOverdueAndOpenUnscheduledTasks() {
        val today = store.todayKey()
        store.add(
            text = "Team sync",
            type = BulletType.EVENT,
            log = JournalLog.DAILY,
            dateKey = today,
            fromCalendar = true,
            googleCalendarEventId = "ev-1",
            googleCalendarId = "primary",
        )
        store.add(
            text = "Overdue task",
            type = BulletType.TASK,
            log = JournalLog.DAILY,
            dateKey = "2020-01-01",
            googleTaskId = "gt-overdue",
            googleTaskListId = "@default",
        )
        store.add(
            text = "Open inbox task",
            type = BulletType.TASK,
            log = JournalLog.UNSCHEDULED,
            dateKey = JournalPages.UNSCHEDULED_KEY,
            googleTaskId = "gt-open",
            googleTaskListId = "@default",
        )
        store.add(
            text = "Finished inbox task",
            type = BulletType.TASK,
            log = JournalLog.UNSCHEDULED,
            dateKey = JournalPages.UNSCHEDULED_KEY,
            googleTaskId = "gt-done",
            googleTaskListId = "@default",
            completed = true,
        )

        val daily = store.getForDailyView(today)
        assertEquals(
            listOf("Team sync", "Overdue task", "Open inbox task"),
            daily.map { it.text },
        )
    }

    @Test
    fun formatApiError_explainsDeveloperError() {
        val msg = GoogleTasksAuthHelper.formatApiError(
            com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR,
            null,
        )
        assertTrue(msg.contains("DEVELOPER_ERROR"))
        assertTrue(msg.contains("SHA-1"))
    }
}
