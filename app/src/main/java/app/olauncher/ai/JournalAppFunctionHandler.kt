package app.olauncher.ai

import android.content.Context
import app.olauncher.data.BulletType
import app.olauncher.data.JournalStore
import app.olauncher.data.Prefs
import app.olauncher.helper.GoogleTasksAuthHelper
import app.olauncher.helper.GoogleTasksSyncHelper

/**
 * Shared journal tools used by Gemini Nano (Ask journal) and by Android
 * App Functions (the system assistant). Both front doors execute here.
 */
class JournalAppFunctionHandler(
    private val store: JournalStore,
    private val context: Context,
) {
    fun addTask(text: String, date: String = "today", priority: Boolean = false): String {
        return run(JournalTool.AddTask(text.trim(), date.ifBlank { "today" }, priority))
    }

    fun completeTask(query: String): String {
        return run(JournalTool.CompleteTask(query.trim()))
    }

    fun addEvent(text: String, date: String = "today", time: String? = null): String {
        return run(
            JournalTool.AddEvent(
                text = text.trim(),
                dateToken = date.ifBlank { "today" },
                timeMinutes = JournalToolParser.parseTimeMinutes(time),
            )
        )
    }

    fun addNote(text: String, date: String = "today"): String {
        return run(JournalTool.AddNote(text.trim(), date.ifBlank { "today" }))
    }

    fun listOpenTasks(): String {
        return run(JournalTool.ListTasks)
    }

    suspend fun addTaskAndSync(text: String, date: String = "today", priority: Boolean = false): String {
        val tool = JournalTool.AddTask(text.trim(), date.ifBlank { "today" }, priority)
        val result = execute(tool)
        if (result is JournalToolResult.Added && result.entry.type == BulletType.TASK) {
            val prefs = Prefs(context)
            if (prefs.googleTasksConnected) {
                val token = GoogleTasksAuthHelper.getAccessTokenSilently(context)
                if (!token.isNullOrBlank()) {
                    val listId = prefs.googleTasksListId
                    val remoteId = GoogleTasksSyncHelper.createTask(token, listId, result.entry)
                    if (!remoteId.isNullOrBlank()) {
                        store.setGoogleTaskLink(
                            id = result.entry.id,
                            googleTaskId = remoteId,
                            googleTaskListId = listId,
                            fromGoogleTasks = false,
                        )
                    }
                }
            }
        }
        return JournalToolCopy.describe(context, result)
    }

    suspend fun completeTaskAndSync(query: String): String {
        pullGoogleTasksIfConnected()
        val result = execute(JournalTool.CompleteTask(query.trim()))
        if (result is JournalToolResult.Completed && !result.entry.googleTaskId.isNullOrBlank()) {
            val prefs = Prefs(context)
            if (prefs.googleTasksConnected) {
                val token = GoogleTasksAuthHelper.getAccessTokenSilently(context)
                if (!token.isNullOrBlank()) {
                    val listId = result.entry.googleTaskListId ?: prefs.googleTasksListId
                    GoogleTasksSyncHelper.updateTask(token, listId, result.entry)
                }
            }
        }
        return JournalToolCopy.describe(context, result)
    }

    suspend fun listOpenTasksAndSync(): String {
        pullGoogleTasksIfConnected()
        return listOpenTasks()
    }

    private suspend fun pullGoogleTasksIfConnected() {
        val prefs = Prefs(context)
        if (!prefs.googleTasksConnected) return
        val token = GoogleTasksAuthHelper.getAccessTokenSilently(context) ?: return
        GoogleTasksSyncHelper.syncIntoJournal(store, token, prefs.googleTasksListId)
    }

    private fun execute(tool: JournalTool): JournalToolResult {
        val askContext = JournalToolExecutor.contextFrom(store)
        return JournalToolExecutor.execute(store, tool, askContext)
    }

    private fun run(tool: JournalTool): String {
        return JournalToolCopy.describe(context, execute(tool))
    }
}
