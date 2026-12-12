package app.olauncher.helper

import android.util.Log
import app.olauncher.data.BulletType
import app.olauncher.data.JournalEntry
import app.olauncher.data.JournalLog
import app.olauncher.data.JournalPages
import app.olauncher.data.JournalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Two-way sync between Bullet Launcher task bullets and the Google Tasks REST API.
 *
 * When the user says "Hey Gemini, add a task ...", Gemini adds the task to Google Tasks.
 * Pulling from Google Tasks surfaces those tasks directly on the right day/month/unscheduled
 * log in Bullet Launcher, and edits/completions in the launcher push back to Google Tasks.
 */
object GoogleTasksSyncHelper {

    private const val TAG = "GoogleTasksSync"
    private const val BASE_URL = "https://tasks.googleapis.com/tasks/v1"
    private const val TIMEOUT_MS = 10_000
    private const val MAX_PAGES = 5

    @Volatile
    var lastErrorMessage: String? = null
        private set

    data class GoogleTaskList(
        val id: String,
        val title: String,
    )

    data class RemoteGoogleTask(
        val id: String,
        val title: String,
        val notes: String?,
        /** yyyy-MM-dd if scheduled, null if no due date. */
        val dueDateKey: String?,
        val completed: Boolean,
        val deleted: Boolean = false,
        val hidden: Boolean = false,
    )

    suspend fun fetchTaskLists(accessToken: String): List<GoogleTaskList> = withContext(Dispatchers.IO) {
        val response = requestJson("GET", "$BASE_URL/users/@me/lists", accessToken) ?: return@withContext emptyList()
        val items = response.optJSONArray("items") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val title = obj.optString("title", "").trim().ifBlank { "My Tasks" }
                if (id.isNotEmpty()) add(GoogleTaskList(id = id, title = title))
            }
        }
    }

    suspend fun fetchTasks(
        accessToken: String,
        taskListId: String = "@default",
    ): List<RemoteGoogleTask>? = withContext(Dispatchers.IO) {
        val encodedList = encodePathSegment(taskListId)
        val collected = mutableListOf<RemoteGoogleTask>()
        var pageToken: String? = null
        var page = 0
        while (page < MAX_PAGES) {
            val pageParam = pageToken?.let { "&pageToken=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
            val url = "$BASE_URL/lists/$encodedList/tasks?showCompleted=true&showHidden=true&maxResults=100$pageParam"
            val response = requestJson("GET", url, accessToken)
                ?: return@withContext if (page == 0) null else collected
            val items = response.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val title = obj.optString("title", "").trim()
                    val deleted = obj.optBoolean("deleted", false)
                    if (id.isEmpty() || title.isEmpty() || deleted) continue
                    collected.add(
                        RemoteGoogleTask(
                            id = id,
                            title = title,
                            notes = obj.optString("notes", "").takeIf { it.isNotBlank() },
                            dueDateKey = parseDueDateKey(obj.optString("due", "")),
                            completed = obj.optString("status", "needsAction") == "completed",
                            deleted = deleted,
                            hidden = obj.optBoolean("hidden", false),
                        )
                    )
                }
            }
            pageToken = response.optString("nextPageToken", "").takeIf { it.isNotBlank() }
            if (pageToken == null) break
            page++
        }
        collected
    }

    suspend fun createTask(
        accessToken: String,
        taskListId: String,
        entry: JournalEntry,
    ): String? = withContext(Dispatchers.IO) {
        if (entry.type != BulletType.TASK) return@withContext null
        val encodedList = encodePathSegment(taskListId)
        val body = buildTaskPayload(entry)
        val response = requestJson("POST", "$BASE_URL/lists/$encodedList/tasks", accessToken, body)
        response?.optString("id", "")?.takeIf { it.isNotBlank() }
    }

    suspend fun updateTask(
        accessToken: String,
        taskListId: String,
        entry: JournalEntry,
    ): Boolean = withContext(Dispatchers.IO) {
        val taskId = entry.googleTaskId ?: return@withContext false
        if (entry.type != BulletType.TASK) return@withContext false
        val encodedList = encodePathSegment(taskListId)
        val encodedTask = encodePathSegment(taskId)
        val body = buildTaskPayload(entry)
        requestJson("PATCH", "$BASE_URL/lists/$encodedList/tasks/$encodedTask", accessToken, body) != null
    }

    suspend fun deleteTask(
        accessToken: String,
        taskListId: String,
        taskId: String?,
    ): Boolean = withContext(Dispatchers.IO) {
        if (taskId.isNullOrBlank()) return@withContext false
        val encodedList = encodePathSegment(taskListId)
        val encodedTask = encodePathSegment(taskId)
        requestDelete("$BASE_URL/lists/$encodedList/tasks/$encodedTask", accessToken)
    }

    /**
     * Pulls remote Google Tasks into [store] and returns true if the local store changed.
     */
    suspend fun syncIntoJournal(
        store: JournalStore,
        accessToken: String,
        taskListId: String = "@default",
    ): Boolean {
        val remotes = fetchTasks(accessToken, taskListId) ?: return false
        return syncRemoteTasksIntoStore(store, remotes, taskListId)
    }

    /**
     * Pure store reconciliation helper (unit-testable without network calls).
     */
    internal fun syncRemoteTasksIntoStore(
        store: JournalStore,
        remotes: List<RemoteGoogleTask>,
        taskListId: String,
    ): Boolean {
        val linked = store.getAll()
            .filter { it.type == BulletType.TASK && !it.googleTaskId.isNullOrBlank() }
        val linkedByTaskId = linked.associateBy { it.googleTaskId!! }
        val currentMonth = store.currentMonthKey()
        val seenEntryIds = mutableSetOf<String>()
        var changed = false

        for (remote in remotes) {
            if (remote.deleted || remote.title.isBlank()) continue
            if (store.isGoogleTaskSuppressed(remote.id)) continue
            val (targetLog, targetDateKey) = mapDueDateToJournal(remote.dueDateKey, currentMonth)
            val existing = linkedByTaskId[remote.id]
            if (existing != null) {
                seenEntryIds.add(existing.id)
                val needsUpdate = existing.text != remote.title ||
                    existing.log != targetLog ||
                    existing.dateKey != targetDateKey ||
                    existing.completed != remote.completed ||
                    existing.googleTaskListId != taskListId
                if (needsUpdate) {
                    store.updateSyncedGoogleTask(
                        id = existing.id,
                        text = remote.title,
                        log = targetLog,
                        dateKey = targetDateKey,
                        completed = remote.completed,
                        googleTaskListId = taskListId,
                    )
                    changed = true
                }
            } else {
                store.add(
                    text = remote.title,
                    type = BulletType.TASK,
                    log = targetLog,
                    dateKey = targetDateKey,
                    priority = false,
                    googleTaskId = remote.id,
                    googleTaskListId = taskListId,
                    fromGoogleTasks = true,
                    completed = remote.completed,
                )
                changed = true
            }
        }

        // Remove previously synced tasks from this list that no longer exist in Google Tasks.
        for (entry in linked) {
            if (entry.id in seenEntryIds) continue
            val entryListId = entry.googleTaskListId ?: "@default"
            if (entryListId != taskListId) continue
            store.delete(entry.id)
            changed = true
        }

        return changed
    }

    internal fun parseDueDateKey(rfc3339: String?): String? {
        if (rfc3339.isNullOrBlank() || rfc3339.length < 10) return null
        val prefix = rfc3339.substring(0, 10)
        return if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(prefix)) prefix else null
    }

    internal fun toRfc3339DueDate(entry: JournalEntry): String? {
        if (entry.log == JournalLog.UNSCHEDULED || entry.dateKey.isBlank()) return null
        return when {
            Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(entry.dateKey) ->
                "${entry.dateKey}T00:00:00.000Z"
            Regex("^\\d{4}-\\d{2}$").matches(entry.dateKey) ->
                "${entry.dateKey}-01T00:00:00.000Z"
            else -> null
        }
    }

    internal fun mapDueDateToJournal(
        dueDateKey: String?,
        currentMonthKey: String,
    ): Pair<JournalLog, String> {
        if (dueDateKey.isNullOrBlank()) {
            return JournalLog.UNSCHEDULED to JournalPages.UNSCHEDULED_KEY
        }
        val monthKey = dueDateKey.take(7)
        return if (monthKey > currentMonthKey) {
            JournalLog.FUTURE to monthKey
        } else {
            JournalLog.DAILY to dueDateKey
        }
    }

    private fun buildTaskPayload(entry: JournalEntry): JSONObject =
        JSONObject().apply {
            put("title", entry.text.trim())
            put("status", if (entry.completed) "completed" else "needsAction")
            val due = toRfc3339DueDate(entry)
            if (due != null) {
                put("due", due)
            } else {
                put("due", JSONObject.NULL)
            }
            if (!entry.completed) {
                put("completed", JSONObject.NULL)
            }
        }

    private fun requestJson(
        method: String,
        urlString: String,
        accessToken: String,
        body: JSONObject? = null,
    ): JSONObject? {
        var connection: HttpURLConnection? = null
        return try {
            val effectiveMethod = if (method == "PATCH") "POST" else method
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = effectiveMethod
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $accessToken")
                setRequestProperty("Accept", "application/json")
                if (method == "PATCH") {
                    setRequestProperty("X-HTTP-Method-Override", "PATCH")
                }
                if (body != null) {
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    doOutput = true
                }
            }
            if (body != null) {
                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(body.toString())
                }
            }
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                GoogleTasksAuthHelper.clearCachedToken()
                lastErrorMessage = "Tasks auth expired (HTTP 401)"
                Log.w(TAG, "Google Tasks token expired (401)")
                return null
            }
            if (code !in 200..299) {
                val errDetail = parseErrorDetail(connection)
                if (code == HttpURLConnection.HTTP_FORBIDDEN &&
                    errDetail.contains("insufficient", ignoreCase = true)
                ) {
                    GoogleTasksAuthHelper.clearCachedToken()
                }
                lastErrorMessage = "Tasks HTTP $code${if (errDetail.isNotBlank()) ": $errDetail" else ""}"
                Log.w(TAG, "Google Tasks $method $urlString failed: $lastErrorMessage")
                return null
            }
            lastErrorMessage = null
            val text = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            if (text.isBlank()) JSONObject() else JSONObject(text)
        } catch (e: Exception) {
            lastErrorMessage = e.localizedMessage ?: "Tasks network error"
            Log.e(TAG, "Google Tasks $method request error", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    internal fun encodePathSegment(segment: String): String =
        if (segment == "@default") "@default"
        else URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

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

    private fun requestDelete(urlString: String, accessToken: String): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "DELETE"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $accessToken")
            }
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                GoogleTasksAuthHelper.clearCachedToken()
                return false
            }
            code in 200..299 || code == HttpURLConnection.HTTP_NOT_FOUND
        } catch (e: Exception) {
            Log.e(TAG, "Google Tasks DELETE error", e)
            false
        } finally {
            connection?.disconnect()
        }
    }
}
