package app.olauncher.helper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.olauncher.data.BulletType
import app.olauncher.data.JournalLog
import app.olauncher.data.JournalStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoogleCalendarSyncHelperTest {

    private lateinit var store: JournalStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("app.olauncher.journal", Context.MODE_PRIVATE).edit().clear().commit()
        store = JournalStore(context)
    }

    @Test
    fun parseEventObject_parsesTimedEventWithLinksAndLocation() {
        val obj = JSONObject(
            """
            {
              "id": "ev-100",
              "status": "confirmed",
              "summary": "Design Sync",
              "htmlLink": "https://www.google.com/calendar/event?eid=abc123",
              "hangoutLink": "https://meet.google.com/aaa-bbbb-ccc",
              "location": "1600 Amphitheatre Pkwy",
              "start": { "dateTime": "2026-06-15T14:30:00Z" }
            }
            """.trimIndent()
        )
        val parsed = GoogleCalendarSyncHelper.parseEventObject(
            obj = obj,
            calendarId = "primary",
            timeZone = TimeZone.getTimeZone("UTC"),
        )
        assertNotNull(parsed)
        parsed!!
        assertEquals("ev-100", parsed.id)
        assertEquals("primary", parsed.calendarId)
        assertEquals("Design Sync", parsed.summary)
        assertEquals("2026-06-15", parsed.dateKey)
        assertEquals(14 * 60 + 30, parsed.timeMinutes)
        assertEquals("https://www.google.com/calendar/event?eid=abc123", parsed.htmlLink)
        assertEquals("https://meet.google.com/aaa-bbbb-ccc", parsed.conferenceLink)
        assertEquals("1600 Amphitheatre Pkwy", parsed.location)
    }

    @Test
    fun parseEventObject_parsesAllDayEventAndConferenceEntryPoint() {
        val obj = JSONObject(
            """
            {
              "id": "ev-allday",
              "status": "confirmed",
              "summary": "Team Offsite",
              "htmlLink": "https://www.google.com/calendar/event?eid=offsite",
              "conferenceData": {
                "entryPoints": [
                  { "entryPointType": "phone", "uri": "tel:+15551234567" },
                  { "entryPointType": "video", "uri": "https://zoom.us/j/12345" }
                ]
              },
              "start": { "date": "2026-06-20" }
            }
            """.trimIndent()
        )
        val parsed = GoogleCalendarSyncHelper.parseEventObject(
            obj = obj,
            calendarId = "work@example.com",
            timeZone = TimeZone.getTimeZone("UTC"),
        )
        assertNotNull(parsed)
        parsed!!
        assertEquals("2026-06-20", parsed.dateKey)
        assertNull(parsed.timeMinutes)
        assertEquals("https://zoom.us/j/12345", parsed.conferenceLink)
    }

    @Test
    fun parseEventObject_skipsCancelledEvents() {
        val obj = JSONObject(
            """
            {
              "id": "ev-cancelled",
              "status": "cancelled",
              "summary": "Cancelled Meeting",
              "start": { "date": "2026-06-20" }
            }
            """.trimIndent()
        )
        assertNull(GoogleCalendarSyncHelper.parseEventObject(obj, "primary"))
    }

    @Test
    fun syncRemoteEventsIntoStore_createsUpdatesAndRemovesEvents() {
        val today = store.todayKey()
        val futureMonth = "2099-03"
        val firstPull = listOf(
            GoogleCalendarSyncHelper.RemoteGoogleEvent(
                id = "ev-1",
                calendarId = "primary",
                summary = "Standup",
                dateKey = today,
                timeMinutes = 9 * 60 + 30,
                htmlLink = "https://www.google.com/calendar/event?eid=standup",
                conferenceLink = "https://meet.google.com/abc",
                location = "Room 1",
            ),
            GoogleCalendarSyncHelper.RemoteGoogleEvent(
                id = "ev-2",
                calendarId = "primary",
                summary = "Conference",
                dateKey = "$futureMonth-12",
                timeMinutes = null,
                htmlLink = "https://www.google.com/calendar/event?eid=conf",
            ),
        )

        assertTrue(GoogleCalendarSyncHelper.syncRemoteEventsIntoStore(store, firstPull))
        assertEquals(2, store.getAll().size)
        val daily = store.getForDay(today).single()
        assertEquals(BulletType.EVENT, daily.type)
        assertEquals("Standup", daily.text)
        assertEquals("https://www.google.com/calendar/event?eid=standup", daily.googleCalendarHtmlLink)
        assertEquals("https://meet.google.com/abc", daily.conferenceLink)
        assertEquals("Room 1", daily.eventLocation)
        assertEquals(1, store.getForFutureMonth(futureMonth).size)

        // Second identical pull is a no-op.
        assertFalse(GoogleCalendarSyncHelper.syncRemoteEventsIntoStore(store, firstPull))

        // Update ev-1 and remove ev-2.
        val secondPull = listOf(
            firstPull.first().copy(summary = "Standup (Rescheduled)", timeMinutes = 10 * 60),
        )
        assertTrue(GoogleCalendarSyncHelper.syncRemoteEventsIntoStore(store, secondPull))
        val remaining = store.getAll()
        assertEquals(1, remaining.size)
        assertEquals("Standup (Rescheduled)", remaining.single().text)
        assertEquals(10 * 60, remaining.single().timeMinutes)
    }

    @Test
    fun purgeNonGoogleEntries_removesDeviceCalendarNotesAndLocalTasksOnly() {
        val today = store.todayKey()
        store.add("Local note", BulletType.NOTE, JournalLog.DAILY, today)
        store.add("Local task", BulletType.TASK, JournalLog.DAILY, today)
        store.add("Device calendar event", BulletType.EVENT, JournalLog.DAILY, today, fromCalendar = true, calendarEventId = 42L)
        store.add("Google task", BulletType.TASK, JournalLog.DAILY, today, googleTaskId = "gt-1", googleTaskListId = "list-1")
        store.add(
            "Google event",
            BulletType.EVENT,
            JournalLog.DAILY,
            today,
            fromCalendar = true,
            googleCalendarEventId = "gcal-1",
            googleCalendarId = "primary",
            googleCalendarHtmlLink = "https://www.google.com/calendar/event?eid=1",
        )

        assertTrue(store.purgeNonGoogleEntries())
        val remaining = store.getAll()
        assertEquals(2, remaining.size)
        assertTrue(remaining.all { it.isGoogleBacked() })
        assertTrue(remaining.any { it.googleTaskId == "gt-1" })
        assertTrue(remaining.any { it.googleCalendarEventId == "gcal-1" })

        // Calling purge again is idempotent.
        assertFalse(store.purgeNonGoogleEntries())
    }
}
