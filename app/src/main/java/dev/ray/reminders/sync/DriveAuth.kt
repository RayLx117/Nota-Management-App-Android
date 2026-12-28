package dev.ray.reminders.sync

import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit

/**
 * Google access for sync, through Google Play services' AuthorizationClient.
 *
 * No client id lives in the app: Google recognises Nota by its package name + signing certificate,
 * which must be registered as an "Android" OAuth client in Ray's Google Cloud project (see docs/drive-sync.md).
 * After the first consent, [tokenSilently] gets fresh one-hour tokens with no screen.
 */
object DriveAuth {
    /** Nota's own hidden folder in Drive; can't see or touch any other Drive file. */
    private const val DRIVE_APPDATA = "https://www.googleapis.com/auth/drive.appdata"
    private const val EMAIL = "https://www.googleapis.com/auth/userinfo.email"

    private fun request() = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(DRIVE_APPDATA), Scope(EMAIL)))
        .build()

    /** Starts authorization. The result may need a consent screen ([AuthorizationResult.hasResolution]). */
    fun authorize(ctx: Context): Task<AuthorizationResult> = Identity.getAuthorizationClient(ctx).authorize(request())

    /** Reads the consent screen's answer. Throws [ApiException] if it was cancelled or refused. */
    fun fromIntent(ctx: Context, data: Intent?): AuthorizationResult =
        Identity.getAuthorizationClient(ctx).getAuthorizationResultFromIntent(data)

    /** A token without showing anything, or null when Ray has to sign in again. Blocking. */
    fun tokenSilently(ctx: Context): String? {
        val r = Tasks.await(authorize(ctx), 30, TimeUnit.SECONDS)
        return if (r.hasResolution()) null else r.accessToken
    }

    /** Drops a refused token so the next [authorize] fetches a new one. Blocking. */
    fun forget(ctx: Context, token: String) {
        runCatching { Tasks.await(Identity.getAuthorizationClient(ctx).clearToken(ClearTokenRequest.builder().setToken(token).build()), 10, TimeUnit.SECONDS) }
    }

    /** Plain words for a failed sign-in. */
    fun explain(e: Throwable): String {
        val code = (e as? ApiException ?: e.cause as? ApiException)?.statusCode
        return when (code) {
            CommonStatusCodes.CANCELED -> "Sign-in was cancelled."
            CommonStatusCodes.NETWORK_ERROR -> "No connection. Try again when you're online."
            CommonStatusCodes.DEVELOPER_ERROR ->
                "Google doesn't recognise this copy of Nota yet. The Google Cloud setup (Android client with Nota's SHA-1) needs finishing. (code 10)"
            null -> "Couldn't connect to Google: ${e.message ?: e.javaClass.simpleName}"
            else -> "Couldn't connect to Google (code $code). ${e.message.orEmpty()}".trim()
        }
    }
}
