package app.olauncher.helper

import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi
import app.olauncher.data.JournalEntry

/**
 * Deep-link and app-shortcut launcher for Google Tasks, Google Calendar, and
 * event integrations (Google Meet / video meetings, Maps locations).
 */
object GoogleWorkspaceLauncher {

    const val GOOGLE_TASKS_PACKAGE = "com.google.android.apps.tasks"
    const val GOOGLE_CALENDAR_PACKAGE = "com.google.android.calendar"
    const val GOOGLE_TASKS_WEB_URL = "https://tasks.google.com/"
    const val GOOGLE_CALENDAR_WEB_URL = "https://calendar.google.com/"

    /**
     * Opens the new-task creation form in Google Tasks:
     * 1. Uses Google Tasks' static/dynamic "New task" launcher shortcut via [LauncherApps]
     *    when available (works directly when Bullet Launcher is the default home app).
     * 2. Falls back to Google Tasks' quick-add action intent if resolvable.
     * 3. Falls back to launching Google Tasks app, then Google Tasks on the web.
     */
    fun openNewGoogleTask(context: Context): Boolean {
        if (tryStartGoogleTasksNewTaskShortcut(context)) {
            return true
        }
        val quickAddIntent = buildNewTaskFallbackIntent(context)
        return tryStartActivity(context, quickAddIntent)
    }

    fun openGoogleTasksApp(context: Context): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(GOOGLE_TASKS_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse(GOOGLE_TASKS_WEB_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStartActivity(context, launch)
    }

    /**
     * Opens a specific Google Calendar event directly in Google Calendar using its
     * API `htmlLink` (containing `eid`), falling back to Google Calendar app / web.
     */
    fun openGoogleCalendarEvent(context: Context, entry: JournalEntry): Boolean {
        val intent = buildCalendarEventIntent(context, entry.googleCalendarHtmlLink)
        return tryStartActivity(context, intent)
    }

    fun openGoogleCalendarApp(context: Context): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(GOOGLE_CALENDAR_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse(GOOGLE_CALENDAR_WEB_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStartActivity(context, launch)
    }

    fun openConferenceLink(context: Context, conferenceUrl: String): Boolean {
        if (conferenceUrl.isBlank()) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(conferenceUrl))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStartActivity(context, intent)
    }

    fun openLocationInMaps(context: Context, location: String): Boolean {
        if (location.isBlank()) return false
        val uri = Uri.parse("geo:0,0?q=${Uri.encode(location)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStartActivity(context, intent)
    }

    internal fun buildCalendarEventIntent(context: Context, htmlLink: String?): Intent {
        val cleanLink = htmlLink?.trim().orEmpty()
        if (cleanLink.isNotEmpty()) {
            val targeted = Intent(Intent.ACTION_VIEW, Uri.parse(cleanLink)).apply {
                setPackage(GOOGLE_CALENDAR_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (targeted.resolveActivity(context.packageManager) != null) {
                return targeted
            }
            return Intent(Intent.ACTION_VIEW, Uri.parse(cleanLink))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return context.packageManager.getLaunchIntentForPackage(GOOGLE_CALENDAR_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse(GOOGLE_CALENDAR_WEB_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    internal fun buildNewTaskFallbackIntent(context: Context): Intent {
        val quickAddCandidates = listOf(
            Intent("com.google.android.apps.tasks.ADD_TASK").setPackage(GOOGLE_TASKS_PACKAGE),
            Intent("com.google.android.apps.tasks.NewTask").setPackage(GOOGLE_TASKS_PACKAGE),
            Intent("com.google.android.gms.actions.CREATE_NOTE").setPackage(GOOGLE_TASKS_PACKAGE),
        )
        for (candidate in quickAddCandidates) {
            if (candidate.resolveActivity(context.packageManager) != null) {
                return candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return context.packageManager.getLaunchIntentForPackage(GOOGLE_TASKS_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse(GOOGLE_TASKS_WEB_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun tryStartGoogleTasksNewTaskShortcut(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return false
        return try {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
                ?: return false
            if (!launcherApps.hasShortcutHostPermission()) return false
            val query = LauncherApps.ShortcutQuery()
                .setPackage(GOOGLE_TASKS_PACKAGE)
                .setQueryFlags(
                    LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC
                )
            val shortcuts = launcherApps.getShortcuts(query, Process.myUserHandle()).orEmpty()
            val newTaskShortcut = pickNewTaskShortcut(shortcuts) ?: return false
            launcherApps.startShortcut(newTaskShortcut, null, null)
            true
        } catch (_: Exception) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.N_MR1)
    internal fun pickNewTaskShortcut(shortcuts: List<ShortcutInfo>): ShortcutInfo? {
        if (shortcuts.isEmpty()) return null
        val keywords = listOf("new", "add", "create")
        return shortcuts.firstOrNull { shortcut ->
            val haystack = listOfNotNull(
                shortcut.id,
                shortcut.shortLabel?.toString(),
                shortcut.longLabel?.toString(),
            ).joinToString(" ").lowercase()
            keywords.any { haystack.contains(it) }
        } ?: shortcuts.firstOrNull()
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
