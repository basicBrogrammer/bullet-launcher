package app.olauncher.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Lightweight SharedPreferences-backed store for bullet journal entries.
 */
class JournalStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val monthFormat = SimpleDateFormat("yyyy-MM", Locale.US)
    private val displayDayFormat = SimpleDateFormat("EEE, d MMM", Locale.getDefault())
    private val displayMonthFormat = SimpleDateFormat("MMMM yyyy", Locale.getDefault())
    private val displayMonthShortFormat = SimpleDateFormat("MMM yyyy", Locale.getDefault())

    fun todayKey(): String = dayFormat.format(Date())

    fun currentMonthKey(): String = monthFormat.format(Date())

    fun formatDayHeader(dateKey: String = todayKey()): String {
        return try {
            displayDayFormat.format(dayFormat.parse(dateKey)!!)
        } catch (_: Exception) {
            dateKey
        }
    }

    fun formatMonthHeader(monthKey: String = currentMonthKey()): String {
        return try {
            displayMonthFormat.format(monthFormat.parse(monthKey)!!)
        } catch (_: Exception) {
            monthKey
        }
    }

    fun formatMonthShort(monthKey: String): String {
        return try {
            displayMonthShortFormat.format(monthFormat.parse(monthKey)!!)
        } catch (_: Exception) {
            monthKey
        }
    }

    fun dayOfMonth(dateKey: String): Int {
        return try {
            val cal = Calendar.getInstance()
            cal.time = dayFormat.parse(dateKey)!!
            cal.get(Calendar.DAY_OF_MONTH)
        } catch (_: Exception) {
            0
        }
    }

    fun futureMonthKeys(count: Int = 6): List<String> {
        val cal = Calendar.getInstance()
        return (0 until count).map {
            val key = monthFormat.format(cal.time)
            cal.add(Calendar.MONTH, 1)
            key
        }
    }

    fun daysInMonth(monthKey: String = currentMonthKey()): List<String> {
        return try {
            val cal = Calendar.getInstance()
            cal.time = monthFormat.parse(monthKey)!!
            cal.set(Calendar.DAY_OF_MONTH, 1)
            val days = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            (1..days).map { day ->
                String.format(Locale.US, "%s-%02d", monthKey, day)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getAll(): List<JournalEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    parseEntry(array.getJSONObject(i))?.let { add(it) }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getForDay(dateKey: String): List<JournalEntry> =
        getAll()
            .filter { it.log == JournalLog.DAILY && it.dateKey == dateKey }
            .sortedWith(dayEntryComparator)

    /**
     * Returns entries shown on the home Daily log: today's scheduled events and tasks,
     * followed by open overdue tasks and open unscheduled Google Tasks (which otherwise
     * have no due date).
     */
    fun getForDailyView(dateKey: String = todayKey()): List<JournalEntry> {
        val todayEntries = getForDay(dateKey)
        val seen = todayEntries.mapTo(mutableSetOf()) { it.id }
        val overdue = getOverdue().filter { seen.add(it.id) }
        val unscheduled = getUnscheduled().filter { !it.completed && seen.add(it.id) }
        return todayEntries + overdue + unscheduled
    }

    fun getForMonth(monthKey: String): List<JournalEntry> =
        getAll()
            .filter {
                (it.log == JournalLog.MONTHLY || it.log == JournalLog.DAILY) &&
                    it.dateKey.startsWith(monthKey)
            }
            .sortedWith(
                compareBy<JournalEntry> { it.dateKey }
                    .thenBy { it.timeMinutes ?: Int.MAX_VALUE }
                    .thenByDescending { it.priority }
                    .thenBy { it.createdAt }
            )

    fun getForFutureMonth(monthKey: String): List<JournalEntry> =
        getAll()
            .filter { it.log == JournalLog.FUTURE && it.dateKey == monthKey }
            .sortedWith(dayEntryComparator)

    fun getFutureEntries(): List<JournalEntry> =
        getAll()
            .filter { it.log == JournalLog.FUTURE }
            .sortedWith(
                compareBy<JournalEntry> { it.dateKey }
                    .thenByDescending { it.priority }
                    .thenBy { it.createdAt }
            )

    fun getUnscheduled(): List<JournalEntry> =
        getAll()
            .filter { it.log == JournalLog.UNSCHEDULED }
            .sortedWith(compareByDescending<JournalEntry> { it.priority }.thenBy { it.createdAt })

    /**
     * Incomplete tasks whose schedule is before today.
     * Day-keyed logs (Daily / Monthly) use yyyy-MM-dd; Future uses yyyy-MM.
     * Unscheduled entries are excluded — they have no due date.
     */
    fun getOverdue(): List<JournalEntry> {
        val today = todayKey()
        val month = currentMonthKey()
        return getAll()
            .filter { entry ->
                entry.type == BulletType.TASK &&
                    !entry.completed &&
                    isOverdue(entry, today, month)
            }
            .sortedWith(
                compareBy<JournalEntry> { it.dateKey }
                    .thenByDescending { it.priority }
                    .thenBy { it.createdAt }
            )
    }

    private fun isOverdue(entry: JournalEntry, today: String, currentMonth: String): Boolean {
        val key = entry.dateKey
        if (key.isBlank() || entry.log == JournalLog.UNSCHEDULED) return false
        return when (entry.log) {
            JournalLog.DAILY, JournalLog.MONTHLY -> key < today
            JournalLog.FUTURE -> key.length >= 7 && key.substring(0, 7) < currentMonth
            JournalLog.UNSCHEDULED -> false
        }
    }

    fun getForTag(tag: String): List<JournalEntry> {
        val needle = normalizeTag(tag) ?: return emptyList()
        return getAll()
            .filter { entry ->
                entry.type == BulletType.TASK &&
                    entry.tags.any { normalizeTag(it) == needle }
            }
            .sortedWith(compareByDescending<JournalEntry> { it.priority }.thenBy { it.createdAt })
    }

    /** Tags that currently have at least one task — empty tags are omitted from the Index. */
    fun getTagsWithTasks(): List<String> {
        val counts = linkedMapOf<String, Pair<String, Int>>()
        getAll().filter { it.type == BulletType.TASK }.forEach { entry ->
            entry.tags.forEach { raw ->
                val key = normalizeTag(raw) ?: return@forEach
                val existing = counts[key]
                if (existing == null) {
                    counts[key] = raw.trim() to 1
                } else {
                    counts[key] = existing.first to (existing.second + 1)
                }
            }
        }
        return counts.values
            .filter { it.second > 0 }
            .map { it.first }
            .sortedBy { it.lowercase(Locale.getDefault()) }
    }

    fun getAllTags(): List<String> = getTagsWithTasks()

    fun add(
        text: String,
        type: BulletType,
        log: JournalLog,
        dateKey: String,
        priority: Boolean = false,
        calendarEventId: Long? = null,
        calendarId: Long? = null,
        fromCalendar: Boolean = false,
        tags: List<String> = emptyList(),
        timeMinutes: Int? = null,
        googleTaskId: String? = null,
        googleTaskListId: String? = null,
        fromGoogleTasks: Boolean = false,
        completed: Boolean = false,
        googleCalendarEventId: String? = null,
        googleCalendarId: String? = null,
        googleCalendarHtmlLink: String? = null,
        conferenceLink: String? = null,
        eventLocation: String? = null,
    ): JournalEntry {
        val entry = JournalEntry(
            id = UUID.randomUUID().toString(),
            text = text.trim(),
            type = type,
            log = log,
            dateKey = dateKey,
            priority = priority,
            completed = if (type == BulletType.TASK) completed else false,
            calendarEventId = calendarEventId,
            calendarId = calendarId,
            fromCalendar = fromCalendar,
            tags = if (type == BulletType.TASK) sanitizeTags(tags) else emptyList(),
            timeMinutes = timeMinutes?.takeIf { it in 0..1439 },
            googleTaskId = googleTaskId,
            googleTaskListId = googleTaskListId,
            fromGoogleTasks = fromGoogleTasks,
            googleCalendarEventId = googleCalendarEventId,
            googleCalendarId = googleCalendarId,
            googleCalendarHtmlLink = googleCalendarHtmlLink,
            conferenceLink = conferenceLink,
            eventLocation = eventLocation,
        )
        val updated = getAll().toMutableList().apply { add(entry) }
        saveAll(updated)
        return entry
    }

    fun toggleCompleted(id: String): JournalEntry? {
        val all = getAll().toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = all[index]
        if (current.type != BulletType.TASK) return current
        val updated = current.copy(completed = !current.completed)
        all[index] = updated
        saveAll(all)
        return updated
    }

    fun update(
        id: String,
        text: String,
        type: BulletType,
        priority: Boolean,
        tags: List<String> = emptyList(),
        log: JournalLog? = null,
        dateKey: String? = null,
        timeMinutes: Int? = null,
        clearTime: Boolean = false,
    ): JournalEntry? {
        val all = getAll().toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = all[index]
        val updated = current.copy(
            text = text.trim(),
            type = type,
            priority = priority,
            // Completing only applies to tasks; clear when changing away.
            completed = if (type == BulletType.TASK) current.completed else false,
            tags = if (type == BulletType.TASK) sanitizeTags(tags) else emptyList(),
            log = log ?: current.log,
            dateKey = dateKey ?: current.dateKey,
            timeMinutes = when {
                clearTime -> null
                timeMinutes != null -> timeMinutes.takeIf { it in 0..1439 }
                else -> current.timeMinutes
            },
        )
        all[index] = updated
        saveAll(all)
        return updated
    }

    fun delete(id: String) {
        saveAll(getAll().filterNot { it.id == id })
    }

    internal fun deleteUserEntry(id: String) {
        val existing = getById(id)
        existing?.calendarEventId?.let { suppressCalendarEvent(it) }
        existing?.googleTaskId?.let { suppressGoogleTask(it) }
        delete(id)
    }

    internal fun suppressCalendarEvent(eventId: Long) {
        if (eventId <= 0L) return
        val ids = suppressedCalendarEventIds()
        if (!ids.add(eventId.toString())) return
        prefs.edit { putStringSet(KEY_SUPPRESSED_CALENDAR_EVENTS, ids) }
    }

    internal fun isCalendarEventSuppressed(eventId: Long): Boolean =
        prefs.getStringSet(KEY_SUPPRESSED_CALENDAR_EVENTS, emptySet())
            ?.contains(eventId.toString()) == true

    private fun suppressedCalendarEventIds(): MutableSet<String> =
        prefs.getStringSet(KEY_SUPPRESSED_CALENDAR_EVENTS, emptySet()).orEmpty().toMutableSet()

    internal fun suppressGoogleTask(taskId: String) {
        if (taskId.isBlank()) return
        val ids = suppressedGoogleTaskIds()
        if (!ids.add(taskId)) return
        prefs.edit { putStringSet(KEY_SUPPRESSED_GOOGLE_TASKS, ids) }
    }

    internal fun isGoogleTaskSuppressed(taskId: String): Boolean =
        prefs.getStringSet(KEY_SUPPRESSED_GOOGLE_TASKS, emptySet())
            ?.contains(taskId) == true

    private fun suppressedGoogleTaskIds(): MutableSet<String> =
        prefs.getStringSet(KEY_SUPPRESSED_GOOGLE_TASKS, emptySet()).orEmpty().toMutableSet()

    fun setGoogleTaskLink(
        id: String,
        googleTaskId: String?,
        googleTaskListId: String?,
        fromGoogleTasks: Boolean = false,
    ): JournalEntry? {
        val all = getAll().toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return null
        if (!googleTaskId.isNullOrBlank()) {
            val ids = suppressedGoogleTaskIds()
            if (ids.remove(googleTaskId)) {
                prefs.edit { putStringSet(KEY_SUPPRESSED_GOOGLE_TASKS, ids) }
            }
        }
        val updated = all[index].copy(
            googleTaskId = googleTaskId,
            googleTaskListId = googleTaskListId,
            fromGoogleTasks = fromGoogleTasks,
        )
        all[index] = updated
        saveAll(all)
        return updated
    }

    fun updateSyncedGoogleTask(
        id: String,
        text: String,
        log: JournalLog,
        dateKey: String,
        completed: Boolean,
        googleTaskListId: String?,
    ): JournalEntry? {
        val all = getAll().toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = all[index]
        val updated = current.copy(
            text = text,
            log = log,
            dateKey = dateKey,
            completed = completed,
            googleTaskListId = googleTaskListId ?: current.googleTaskListId,
        )
        all[index] = updated
        saveAll(all)
        return updated
    }

    fun countCompletedTasks(): Int =
        getAll().count { it.isFinishedTask() }

    /**
     * Removes every completed task across Daily, Monthly, Future, and Unscheduled.
     * Open tasks, events, and notes stay.
     * @return how many tasks were removed
     */
    fun deleteCompletedTasks(): Int {
        val all = getAll()
        val remaining = all.filterNot { it.isFinishedTask() }
        val removed = all.size - remaining.size
        if (removed > 0) saveAll(remaining)
        return removed
    }

    fun setCalendarLink(
        id: String,
        calendarEventId: Long?,
        calendarId: Long?,
        fromCalendar: Boolean = false,
    ): JournalEntry? {
        val all = getAll().toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return null
        if (calendarEventId != null) {
            val ids = suppressedCalendarEventIds()
            if (ids.remove(calendarEventId.toString())) {
                prefs.edit { putStringSet(KEY_SUPPRESSED_CALENDAR_EVENTS, ids) }
            }
        }
        val updated = all[index].copy(
            calendarEventId = calendarEventId,
            calendarId = calendarId,
            fromCalendar = fromCalendar,
        )
        all[index] = updated
        saveAll(all)
        return updated
    }

    fun updateSyncedEvent(
        id: String,
        text: String,
        log: JournalLog,
        dateKey: String,
        calendarId: Long?,
        timeMinutes: Int? = null,
        clearTime: Boolean = false,
    ): JournalEntry? {
        val all = getAll().toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = all[index]
        val updated = current.copy(
            text = text,
            log = log,
            dateKey = dateKey,
            calendarId = calendarId ?: current.calendarId,
            timeMinutes = when {
                clearTime -> null
                timeMinutes != null -> timeMinutes.takeIf { it in 0..1439 }
                else -> current.timeMinutes
            },
        )
        all[index] = updated
        saveAll(all)
        return updated
    }

    fun updateSyncedGoogleEvent(
        id: String,
        text: String,
        log: JournalLog,
        dateKey: String,
        googleCalendarId: String,
        htmlLink: String?,
        conferenceLink: String?,
        eventLocation: String?,
        timeMinutes: Int?,
    ): JournalEntry? {
        val all = getAll().toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = all[index]
        val updated = current.copy(
            text = text,
            log = log,
            dateKey = dateKey,
            googleCalendarId = googleCalendarId,
            googleCalendarHtmlLink = htmlLink,
            conferenceLink = conferenceLink,
            eventLocation = eventLocation,
            timeMinutes = timeMinutes?.takeIf { it in 0..1439 },
            fromCalendar = true,
        )
        all[index] = updated
        saveAll(all)
        return updated
    }

    /**
     * Removes all local notes, device CalendarContract events, and local-only tasks,
     * leaving only entries backed by Google Tasks or Google Calendar.
     */
    fun purgeNonGoogleEntries(): Boolean {
        val all = getAll()
        val kept = all.filter { it.isGoogleBacked() }
        if (kept.size == all.size) return false
        saveAll(kept)
        return true
    }

    /** Clears all synced Google Tasks and Google Calendar entries (e.g. on disconnect). */
    fun clearGoogleEntries() {
        val remaining = getAll().filterNot { it.isGoogleBacked() }
        saveAll(remaining)
    }

    fun getById(id: String): JournalEntry? = getAll().find { it.id == id }

    /**
     * Legacy sample-data hook kept as a no-op now that the launcher surfaces only
     * real Google Tasks and Google Calendar events instead of local sample entries.
     */
    fun ensureSampleData() {
        if (!prefs.getBoolean(KEY_SEEDED, false)) {
            prefs.edit { putBoolean(KEY_SEEDED, true) }
        }
    }

    private fun offsetDayKey(days: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, days)
        return dayFormat.format(cal.time)
    }

    private fun saveAll(entries: List<JournalEntry>) {
        val array = JSONArray()
        entries.forEach { array.put(toJson(it)) }
        prefs.edit { putString(KEY_ENTRIES, array.toString()) }
    }

    private fun toJson(entry: JournalEntry): JSONObject =
        JSONObject().apply {
            put("id", entry.id)
            put("text", entry.text)
            put("type", entry.type.name)
            put("log", entry.log.name)
            put("dateKey", entry.dateKey)
            put("priority", entry.priority)
            put("completed", entry.completed)
            put("createdAt", entry.createdAt)
            if (entry.calendarEventId != null) {
                put("calendarEventId", entry.calendarEventId)
            }
            if (entry.calendarId != null) {
                put("calendarId", entry.calendarId)
            }
            put("fromCalendar", entry.fromCalendar)
            if (entry.tags.isNotEmpty()) {
                put("tags", JSONArray(entry.tags))
            }
            if (entry.timeMinutes != null) {
                put("timeMinutes", entry.timeMinutes)
            }
            if (!entry.googleTaskId.isNullOrBlank()) {
                put("googleTaskId", entry.googleTaskId)
            }
            if (!entry.googleTaskListId.isNullOrBlank()) {
                put("googleTaskListId", entry.googleTaskListId)
            }
            if (entry.fromGoogleTasks) {
                put("fromGoogleTasks", true)
            }
            if (!entry.googleCalendarEventId.isNullOrBlank()) {
                put("googleCalendarEventId", entry.googleCalendarEventId)
            }
            if (!entry.googleCalendarId.isNullOrBlank()) {
                put("googleCalendarId", entry.googleCalendarId)
            }
            if (!entry.googleCalendarHtmlLink.isNullOrBlank()) {
                put("googleCalendarHtmlLink", entry.googleCalendarHtmlLink)
            }
            if (!entry.conferenceLink.isNullOrBlank()) {
                put("conferenceLink", entry.conferenceLink)
            }
            if (!entry.eventLocation.isNullOrBlank()) {
                put("eventLocation", entry.eventLocation)
            }
        }

    private fun parseEntry(obj: JSONObject): JournalEntry? {
        return try {
            JournalEntry(
                id = obj.getString("id"),
                text = obj.getString("text"),
                type = BulletType.fromName(obj.getString("type")),
                log = JournalLog.fromName(obj.getString("log")),
                dateKey = obj.getString("dateKey"),
                priority = obj.optBoolean("priority", false),
                completed = obj.optBoolean("completed", false),
                createdAt = obj.optLong("createdAt", 0L),
                calendarEventId = obj.optLong("calendarEventId", -1L)
                    .takeIf { it > 0L },
                calendarId = obj.optLong("calendarId", -1L)
                    .takeIf { it > 0L },
                fromCalendar = obj.optBoolean("fromCalendar", false),
                tags = parseTags(obj.optJSONArray("tags")),
                timeMinutes = obj.optInt("timeMinutes", -1).takeIf { it in 0..1439 },
                googleTaskId = obj.optString("googleTaskId", "").takeIf { it.isNotBlank() },
                googleTaskListId = obj.optString("googleTaskListId", "").takeIf { it.isNotBlank() },
                fromGoogleTasks = obj.optBoolean("fromGoogleTasks", false),
                googleCalendarEventId = obj.optString("googleCalendarEventId", "").takeIf { it.isNotBlank() },
                googleCalendarId = obj.optString("googleCalendarId", "").takeIf { it.isNotBlank() },
                googleCalendarHtmlLink = obj.optString("googleCalendarHtmlLink", "").takeIf { it.isNotBlank() },
                conferenceLink = obj.optString("conferenceLink", "").takeIf { it.isNotBlank() },
                eventLocation = obj.optString("eventLocation", "").takeIf { it.isNotBlank() },
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseTags(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return sanitizeTags((0 until array.length()).map { array.optString(it) })
    }

    companion object {
        private const val PREFS_NAME = "app.olauncher.journal"
        private const val KEY_ENTRIES = "ENTRIES_JSON"
        private const val KEY_SEEDED = "SEEDED_SAMPLE"
        private const val KEY_SUPPRESSED_CALENDAR_EVENTS = "SUPPRESSED_CALENDAR_EVENTS"
        private const val KEY_SUPPRESSED_GOOGLE_TASKS = "SUPPRESSED_GOOGLE_TASKS"

        private val dayEntryComparator =
            compareBy<JournalEntry> { it.timeMinutes ?: Int.MAX_VALUE }
                .thenByDescending { it.priority }
                .thenBy { it.createdAt }

        fun normalizeTag(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            return trimmed.lowercase(Locale.US)
        }

        fun sanitizeTags(tags: List<String>): List<String> {
            val seen = linkedSetOf<String>()
            val result = mutableListOf<String>()
            tags.forEach { raw ->
                val key = normalizeTag(raw) ?: return@forEach
                if (seen.add(key)) result.add(raw.trim())
            }
            return result
        }
    }
}
