package app.olauncher.helper

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import app.olauncher.data.JournalStore
import app.olauncher.data.Prefs
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Manages client-side OAuth authorization for Google Tasks and Google Calendar using
 * Google Play Services [com.google.android.gms.auth.api.identity.AuthorizationClient].
 *
 * Access tokens are cached strictly in memory (never written to SharedPreferences or disk).
 */
object GoogleTasksAuthHelper {

    private const val TAG = "GoogleWorkspaceAuth"

    val SCOPES = listOf(
        "https://www.googleapis.com/auth/tasks",
        "https://www.googleapis.com/auth/calendar.readonly",
    )

    @Volatile
    private var cachedAccessToken: String? = null

    sealed class AuthOutcome {
        data class Authorized(val accessToken: String) : AuthOutcome()
        data class NeedsConsent(val pendingIntent: PendingIntent) : AuthOutcome()
        data class Failed(val message: String, val statusCode: Int? = null) : AuthOutcome()
    }

    fun getCachedAccessToken(): String? = cachedAccessToken

    fun clearCachedToken() {
        cachedAccessToken = null
    }

    fun signOut(context: Context) {
        cachedAccessToken = null
        val prefs = Prefs(context)
        prefs.googleTasksConnected = false
        prefs.googleTasksListId = "@default"
        prefs.googleTasksListTitle = ""
        prefs.googleCalendarIdsConfigured = false
        prefs.selectedGoogleCalendarIds = emptySet()
        JournalStore(context).clearGoogleEntries()
    }

    private fun buildAuthorizationRequest(): AuthorizationRequest =
        AuthorizationRequest.builder()
            .setRequestedScopes(SCOPES.map { Scope(it) })
            .build()

    /**
     * Requests authorization for Google Tasks and Google Calendar. If consent was already
     * granted, returns [AuthOutcome.Authorized] immediately; otherwise returns
     * [AuthOutcome.NeedsConsent] with a [PendingIntent] to launch the system Google consent UI.
     */
    suspend fun authorize(context: Context): AuthOutcome = suspendCancellableCoroutine { cont ->
        try {
            val client = Identity.getAuthorizationClient(context)
            client.authorize(buildAuthorizationRequest())
                .addOnSuccessListener { result ->
                    if (!cont.isActive) return@addOnSuccessListener
                    val token = result.accessToken
                    val pendingIntent = result.pendingIntent
                    when {
                        result.hasResolution() && pendingIntent != null -> {
                            cont.resume(AuthOutcome.NeedsConsent(pendingIntent))
                        }
                        !token.isNullOrBlank() -> {
                            cachedAccessToken = token
                            Prefs(context).googleTasksConnected = true
                            cont.resume(AuthOutcome.Authorized(token))
                        }
                        else -> {
                            cont.resume(AuthOutcome.Failed("No access token returned by Google Play Services"))
                        }
                    }
                }
                .addOnFailureListener { error ->
                    if (!cont.isActive) return@addOnFailureListener
                    Log.e(TAG, "Google authorization failed", error)
                    val apiEx = error as? ApiException
                    val code = apiEx?.statusCode
                    val detail = formatApiError(code, error.localizedMessage)
                    cont.resume(AuthOutcome.Failed(detail, statusCode = code))
                }
        } catch (e: Exception) {
            Log.e(TAG, "Google authorization threw exception", e)
            if (cont.isActive) {
                cont.resume(AuthOutcome.Failed(e.localizedMessage ?: "Google Play Services unavailable"))
            }
        }
    }

    /**
     * Parses the activity result returned by the Google authorization consent flow and
     * preserves diagnostic details when Google Play Services rejects the request.
     */
    fun handleAuthorizationResultOutcome(
        context: Context,
        resultCode: Int,
        data: Intent?,
    ): AuthOutcome {
        if (data == null) {
            return if (resultCode == Activity.RESULT_CANCELED) {
                AuthOutcome.Failed("Sign-in canceled or dismissed")
            } else {
                AuthOutcome.Failed("Google sign-in returned no data (code $resultCode)")
            }
        }
        return try {
            val result = Identity.getAuthorizationClient(context)
                .getAuthorizationResultFromIntent(data)
            val token = result.accessToken
            if (!token.isNullOrBlank()) {
                cachedAccessToken = token
                Prefs(context).googleTasksConnected = true
                AuthOutcome.Authorized(token)
            } else {
                AuthOutcome.Failed("Google returned an empty access token")
            }
        } catch (e: ApiException) {
            Log.e(TAG, "Authorization result ApiException (${e.statusCode})", e)
            AuthOutcome.Failed(formatApiError(e.statusCode, e.localizedMessage), statusCode = e.statusCode)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse authorization result", e)
            AuthOutcome.Failed(e.localizedMessage ?: "Authorization failed")
        }
    }

    /**
     * Convenience wrapper returning just the token string when authorized.
     */
    fun handleAuthorizationResult(context: Context, data: Intent?): String? =
        when (val outcome = handleAuthorizationResultOutcome(context, Activity.RESULT_OK, data)) {
            is AuthOutcome.Authorized -> outcome.accessToken
            else -> null
        }

    /**
     * Returns an in-memory access token or attempts a silent refresh if the user previously
     * connected Google. Returns null without prompting if consent is required.
     */
    suspend fun getAccessTokenSilently(context: Context): String? {
        cachedAccessToken?.let { return it }
        if (!Prefs(context).googleTasksConnected) return null
        return when (val outcome = authorize(context)) {
            is AuthOutcome.Authorized -> outcome.accessToken
            else -> null
        }
    }

    internal fun formatApiError(statusCode: Int?, fallbackMessage: String?): String {
        return when (statusCode) {
            CommonStatusCodes.DEVELOPER_ERROR ->
                "OAuth config mismatch (DEVELOPER_ERROR 10): register this app's package & SHA-1 in Google Cloud"
            CommonStatusCodes.CANCELED ->
                "Google sign-in was canceled"
            CommonStatusCodes.NETWORK_ERROR ->
                "Network error during Google sign-in"
            CommonStatusCodes.SIGN_IN_REQUIRED ->
                "Google sign-in required"
            null -> fallbackMessage?.takeIf { it.isNotBlank() } ?: "Authorization failed"
            else -> {
                val name = CommonStatusCodes.getStatusCodeString(statusCode)
                fallbackMessage?.takeIf { it.isNotBlank() } ?: "$name ($statusCode)"
            }
        }
    }
}
