package app.olauncher.helper

import android.util.Log
import app.olauncher.data.BulletType
import app.olauncher.data.JournalLog
import app.olauncher.data.JournalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Read-only sync from the Google Calendar REST API v3 into the launcher journal.
 *
 * Replaces device CalendarContract syncing so the launcher surfaces only real
 * Google Calendar events (and deep-links back into Google Calendar / Meet / Maps on tap).
 */
object GoogleCalendarSyncHelper {

    private const val TAG = "GoogleCalendarSync"
    private const val BASE_URL = "https://www.googleapis.com/calendar/v3"
    private const val TIMEOUT_MS = 10_000
    private const val FUTURE_MONTHS = 6
    private const val MAX_PAGES = 5

    @Volatile
    var lastErrorMessage: String? = null
        private set

    data class GoogleCalendar(
        val id: String,
        val summary: String,
        val primary: Boolean = false,
        val selected: Boolean = true,
    ) {
        fun label(): String = if (primary) "$summary (Primary)" else summary
    }

    data class RemoteGoogleEvent(
        val id: String,
        val calendarId: String,
        val summary: String,
        /** yyyy-MM-dd in local time. */
        val dateKey: String,
        /** Minutes from midnight in local time; null for all-day events. */
        val timeMinutes: Int?,
        val htmlLink: String?,
        val conferenceLink: String? = null,
        val location: String? = null,
    )

    suspend fun fetchCalendars(accessToken: String): List<GoogleCalendar> = withContext(Dispatchers.IO) {
        val url = "$BASE_URL/users/me/calendarList?minAccessRole=reader&showHidden=false"
        val response = requestJson(url, accessToken) ?: return@withContext emptyList()
        val items = response.optJSONArray("items") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                if (obj.optBoolean("deleted", false) || obj.optBoolean("hidden", false)) continue
                val id = obj.optString("id", "").trim()
                if (id.isEmpty()) continue
                val summary = obj.optString("summaryOverride", "").trim()
                    .ifBlank { obj.optString("summary", "").trim() }
                    .ifBlank { id }
                add(
                    GoogleCalendar(
                        id = id,
                        summary = summary,
                        primary = obj.optBoolean("primary", false),
                        selected = obj.optBoolean("selected", true),
                    )
                )
            }
        }.sortedWith(compareByDescending<GoogleCalendar> { it.primary }.thenBy { it.summary.lowercase(Locale.getDefault()) })
    }

    suspend fun fetchEventsForCalendar(
        accessToken: String,
        calendarId: String,
        timeMinIso: String,
        timeMaxIso: String,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<RemoteGoogleEvent>? = withContext(Dispatchers.IO) {
        val encodedCal = URLEncoder.encode(calendarId, "UTF-8").replace("+", "%20")
        val encodedMin = URLEncoder.encode(timeMinIso, "UTF-8")
        val encodedMax = URLEncoder.encode(timeMaxIso, "UTF-8")
        val collected = mutableListOf<RemoteGoogleEvent>()
        var pageToken: String? = null
        var page = 0
        while (page < MAX_PAGES) {
            val pageParam = pageToken?.let { "&pageToken=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
            val url = "$BASE_URL/calendars/$encodedCal/events" +
                "?singleEvents=true&orderBy=startTime&maxResults=250" +
                "&timeMin=$encodedMin&timeMax=$encodedMax$pageParam"
            val response = requestJson(url, accessToken)
                ?: return@withContext if (page == 0) null else collected
            val items = response.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    parseEventObject(obj, calendarId, timeZone)?.let { collected.add(it) }
                }
            }
            pageToken = response.optString("nextPageToken", "").takeIf { it.isNotBlank() }
            if (pageToken == null) break
            page++
        }
        collected
    }

    /**
     * Pulls events from selected Google Calendars (or all visible Google Calendars if the
     * user hasn't filtered them) into [store] and returns true if the store changed.
     */
    suspend fun syncIntoJournal(
        store: JournalStore,
        accessToken: String,
        selectedCalendarIds: Set<String> = emptySet(),
        calendarSelectionConfigured: Boolean = false,
    ): Boolean {
        val calendarIds = when {
            calendarSelectionConfigured -> selectedCalendarIds.toList()
            else -> {
                val listed = fetchCalendars(accessToken)
                val visible = listed.filter { it.selected || it.primary }.map { it.id }
                visible.ifEmpty { listOf("primary") }
            }
        }

        if (calendarIds.isEmpty()) {
            return syncRemoteEventsIntoStore(store, emptyList())
        }

        val (timeMinIso, timeMaxIso) = syncWindowIso()
        val allEvents = mutableListOf<RemoteGoogleEvent>()
        var anySucceeded = false
        for (calId in calendarIds) {
            val fetched = fetchEventsForCalendar(accessToken, calId, timeMinIso, timeMaxIso)
            if (fetched != null) {
                anySucceeded = true
                allEvents.addAll(fetched)
            }
        }
        if (!anySucceeded) return false
        return syncRemoteEventsIntoStore(store, allEvents)
    }

    /**
     * Pure reconciliation helper (unit-testable without network calls).
     */
    internal fun syncRemoteEventsIntoStore(
        store: JournalStore,
        remotes: List<RemoteGoogleEvent>,
    ): Boolean {
        val currentMonth = store.currentMonthKey()
        val existingGoogleEvents = store.getAll()
            .filter { it.type == BulletType.EVENT && !it.googleCalendarEventId.isNullOrBlank() }
        val byCompositeKey = existingGoogleEvents.associateBy { eventKey(it.googleCalendarId, it.googleCalendarEventId!!) }
        val seenIds = mutableSetOf<String>()
        var changed = false

        for (remote in remotes) {
            if (remote.summary.isBlank() || remote.dateKey.isBlank()) continue
            val (targetLog, targetDateKey) = mapDateKeyToJournal(remote.dateKey, currentMonth)
            val key = eventKey(remote.calendarId, remote.id)
            val existing = byCompositeKey[key]
            if (existing != null) {
                seenIds.add(existing.id)
                val needsUpdate = existing.text != remote.summary ||
                    existing.log != targetLog ||
                    existing.dateKey != targetDateKey ||
                    existing.timeMinutes != remote.timeMinutes ||
                    existing.googleCalendarHtmlLink != remote.htmlLink ||
                    existing.conferenceLink != remote.conferenceLink ||
                    existing.eventLocation != remote.location
                if (needsUpdate) {
                    store.updateSyncedGoogleEvent(
                        id = existing.id,
                        text = remote.summary,
                        log = targetLog,
                        dateKey = targetDateKey,
                        googleCalendarId = remote.calendarId,
                        htmlLink = remote.htmlLink,
                        conferenceLink = remote.conferenceLink,
                        eventLocation = remote.location,
                        timeMinutes = remote.timeMinutes,
                    )
                    changed = true
                }
            } else {
                store.add(
                    text = remote.summary,
                    type = BulletType.EVENT,
                    log = targetLog,
                    dateKey = targetDateKey,
                    priority = false,
                    fromCalendar = true,
                    timeMinutes = remote.timeMinutes,
                    googleCalendarEventId = remote.id,
                    googleCalendarId = remote.calendarId,
                    googleCalendarHtmlLink = remote.htmlLink,
                    conferenceLink = remote.conferenceLink,
                    eventLocation = remote.location,
                )
                changed = true
            }
        }

        // Remove stale Google Calendar events that were deleted, cancelled, or from deselected calendars.
        for (entry in existingGoogleEvents) {
            if (entry.id in seenIds) continue
            store.delete(entry.id)
            changed = true
        }

        return changed
    }

    internal fun parseEventObject(
        obj: JSONObject,
        calendarId: String,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): RemoteGoogleEvent? {
        if (obj.optString("status", "") == "cancelled") return null
        val id = obj.optString("id", "").trim()
        val summary = obj.optString("summary", "").trim()
        if (id.isEmpty() || summary.isEmpty()) return null

        val startObj = obj.optJSONObject("start") ?: return null
        val parsedStart = parseEventStart(
            dateOnly = startObj.optString("date", "").takeIf { it.isNotBlank() },
            dateTime = startObj.optString("dateTime", "").takeIf { it.isNotBlank() },
            timeZone = timeZone,
        ) ?: return null

        val htmlLink = obj.optString("htmlLink", "").trim().takeIf { it.isNotEmpty() }
        val location = obj.optString("location", "").trim().takeIf { it.isNotEmpty() }
        val conferenceLink = extractConferenceLink(obj)

        return RemoteGoogleEvent(
            id = id,
            calendarId = calendarId,
            summary = summary,
            dateKey = parsedStart.first,
            timeMinutes = parsedStart.second,
            htmlLink = htmlLink,
            conferenceLink = conferenceLink,
            location = location,
        )
    }

    internal fun extractConferenceLink(obj: JSONObject): String? {
        val hangout = obj.optString("hangoutLink", "").trim()
        if (hangout.isNotEmpty()) return hangout
        val entryPoints = obj.optJSONObject("conferenceData")?.optJSONArray("entryPoints") ?: return null
        for (i in 0 until entryPoints.length()) {
            val ep = entryPoints.optJSONObject(i) ?: continue
            val type = ep.optString("entryPointType", "")
            val uri = ep.optString("uri", "").trim()
            if (type == "video" && uri.isNotEmpty()) return uri
        }
        return null
    }

    /**
     * Parses Google Calendar `start.date` (yyyy-MM-dd) or `start.dateTime` (RFC 3339) into
     * `(localDateKey, localTimeMinutesOrNull)`.
     */
    internal fun parseEventStart(
        dateOnly: String?,
        dateTime: String?,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Pair<String, Int?>? {
        if (!dateOnly.isNullOrBlank() && Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(dateOnly.trim())) {
            return dateOnly.trim() to null
        }
        if (dateTime.isNullOrBlank()) return null
        val instant = parseRfc3339Millis(dateTime.trim()) ?: return null
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = instant }
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { this.timeZone = timeZone }
        val dateKey = dayFmt.format(Date(instant))
        val minutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return dateKey to minutes
    }

    internal fun parseRfc3339Millis(value: String): Long? {
        val normalized = value
            .replace(Regex("\\.\\d+(?=[Zz+-])"), "")
            .let { if (it.endsWith("Z") || it.endsWith("z")) it.dropLast(1) + "+0000" else it }
            .replace(Regex("([+-]\\d{2}):(\\d{2})$"), "$1$2")
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ssZ",
            "yyyy-MM-dd'T'HH:mmZ",
        )
        for (pattern in patterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
                val parsed = fmt.parse(normalized)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
                // Try next pattern.
            }
        }
        return null
    }

    internal fun mapDateKeyToJournal(
        dateKey: String,
        currentMonthKey: String,
    ): Pair<JournalLog, String> {
        val monthKey = dateKey.take(7)
        return if (monthKey > currentMonthKey) {
            JournalLog.FUTURE to monthKey
        } else {
            JournalLog.DAILY to dateKey
        }
    }

    private fun eventKey(calendarId: String?, eventId: String): String =
        "${calendarId.orEmpty()}::$eventId"

    private fun syncWindowIso(): Pair<String, String> {
        val start = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val end = Calendar.getInstance().apply {
            add(Calendar.MONTH, FUTURE_MONTHS)
            set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 0)
        }
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return iso.format(start.time) to iso.format(end.time)
    }

    private fun requestJson(urlString: String, accessToken: String): JSONObject? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $accessToken")
                setRequestProperty("Accept", "application/json")
            }
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                GoogleTasksAuthHelper.clearCachedToken()
                lastErrorMessage = "Calendar auth expired (HTTP 401)"
                Log.w(TAG, "Google Calendar token expired (401)")
                return null
            }
            if (code !in 200..299) {
                val errDetail = parseErrorDetail(connection)
                if (code == HttpURLConnection.HTTP_FORBIDDEN &&
                    errDetail.contains("insufficient", ignoreCase = true)
                ) {
                    GoogleTasksAuthHelper.clearCachedToken()
                }
                lastErrorMessage = "Calendar HTTP $code${if (errDetail.isNotBlank()) ": $errDetail" else ""}"
                Log.w(TAG, "Google Calendar GET $urlString failed: $lastErrorMessage")
                return null
            }
            lastErrorMessage = null
            val text = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            if (text.isBlank()) JSONObject() else JSONObject(text)
        } catch (e: Exception) {
            lastErrorMessage = e.localizedMessage ?: "Calendar network error"
            Log.e(TAG, "Google Calendar GET request error", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseErrorDetail(connection: HttpURLConnection): String {
        return try {
            val stream = connection.errorStream ?: return ""
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(body)
            json.optJSONObject("error")?.optString("message", "").orEmpty().trim()
        } catch (_: Exception) {
            ""
        }
    }
}
