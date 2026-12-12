package app.olauncher.data

/**
 * Bullet Journal rapid-logging entry.
 *
 * Symbols:
 * • task / to-do
 * ○ event
 * – note / thought
 * ★ high-priority signifier (star icon next to the bullet)
 */
enum class BulletType(val symbol: String) {
    TASK("•"),
    EVENT("○"),
    NOTE("–");

    companion object {
        fun fromName(name: String): BulletType =
            entries.find { it.name.equals(name, ignoreCase = true) } ?: TASK
    }
}

enum class JournalLog {
    DAILY,
    MONTHLY,
    FUTURE,
    /** Tasks not assigned to a daily / monthly / future date. */
    UNSCHEDULED;

    companion object {
        fun fromName(name: String): JournalLog =
            entries.find { it.name.equals(name, ignoreCase = true) } ?: DAILY
    }
}

data class JournalEntry(
    val id: String,
    val text: String,
    val type: BulletType,
    val log: JournalLog,
    /** Day key yyyy-MM-dd for daily/monthly; month key yyyy-MM for future; blank for unscheduled. */
    val dateKey: String,
    val priority: Boolean = false,
    val completed: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    /** CalendarContract.Events row id when linked to the device calendar. */
    val calendarEventId: Long? = null,
    /** CalendarContract.Calendars row id this event belongs to. */
    val calendarId: Long? = null,
    /** True when this bullet was imported from the device/Google calendar. */
    val fromCalendar: Boolean = false,
    /** Topic tags (primarily for tasks); used by the Index collections. */
    val tags: List<String> = emptyList(),
    /** Minutes from midnight when timed; null = all-day / no time. */
    val timeMinutes: Int? = null,
    /** Google Tasks task id when synced with Google Tasks. */
    val googleTaskId: String? = null,
    /** Google Tasks task list id (e.g. "@default") when synced with Google Tasks. */
    val googleTaskListId: String? = null,
    /** True when this task was imported from Google Tasks (e.g. added via "Hey Gemini"). */
    val fromGoogleTasks: Boolean = false,
    /** Google Calendar event id when synced from Google Calendar API. */
    val googleCalendarEventId: String? = null,
    /** Google Calendar id (e.g. "primary" or calendar email) this event belongs to. */
    val googleCalendarId: String? = null,
    /** Google Calendar web/deep-link URL (htmlLink with eid) to open this event directly. */
    val googleCalendarHtmlLink: String? = null,
    /** Optional Google Meet / video conference URL attached to a Google Calendar event. */
    val conferenceLink: String? = null,
    /** Optional physical location attached to a Google Calendar event. */
    val eventLocation: String? = null,
) {
    /** True when this entry is backed by Google Tasks or Google Calendar. */
    fun isGoogleBacked(): Boolean =
        (type == BulletType.TASK && !googleTaskId.isNullOrBlank()) ||
            (type == BulletType.EVENT && !googleCalendarEventId.isNullOrBlank())
    fun displaySymbol(): String = when {
        type == BulletType.TASK && completed -> "×"
        else -> type.symbol
    }

    /** A task the user has marked done. Events and notes are never finished tasks. */
    fun isFinishedTask(): Boolean = type == BulletType.TASK && completed

    /**
     * Title with optional time suffix for list rows.
     * @param militaryTime true → 24-hour (e.g. 15:30); false → 12-hour (e.g. 3:30 PM)
     */
    fun displayText(militaryTime: Boolean = true): String {
        val storedMinutes = timeMinutes
        val (title, minutes) = if (storedMinutes != null) {
            // Prefer stored minutes; strip a legacy embedded suffix if present.
            val clean = JournalTimeFormat.splitEmbeddedTime(text).first
            clean to storedMinutes
        } else {
            JournalTimeFormat.splitEmbeddedTime(text)
        }
        val resolved = minutes ?: return title
        return "$title · ${JournalTimeFormat.format(resolved, militaryTime)}"
    }
}

/** Destinations listed by the Index (collections). */
sealed class IndexDestination {
    /** Incomplete tasks scheduled before today. */
    data object Overdue : IndexDestination()
    data object Unscheduled : IndexDestination()
    data class Tag(val name: String) : IndexDestination()
}

object JournalPages {
    const val MONTHLY = 0
    const val DAILY = 1
    const val FUTURE = 2
    const val COUNT = 3

    const val UNSCHEDULED_KEY = "unscheduled"
}
