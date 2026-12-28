package dev.ray.reminders.sync

import android.content.Context
import android.util.Base64
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Unlocking Passwords with a code emailed to the signed-in Google account (the fingerprint's backup).
 *
 * There's no Nota server: the email is sent from the account to itself through the Gmail API (scope gmail.send,
 * asked for the first time a code is needed). The code lives only in memory, as a hash, for 10 minutes.
 * Wrong codes never lock anything: after 5 misses that code stops working and a new one can be sent.
 */
object VaultCode {
    private const val GMAIL_SEND = "https://www.googleapis.com/auth/gmail.send"
    private const val LIFETIME = 10 * 60_000L
    private const val TRIES = 5

    private var hash: String? = null
    private var expires = 0L
    private var triesLeft = 0

    sealed interface Check {
        data object Ok : Check
        data class Wrong(val triesLeft: Int) : Check
        /** Expired, used up, or never sent: send a new one. */
        data object NeedNew : Check
    }

    fun authorize(ctx: Context): Task<AuthorizationResult> = Identity.getAuthorizationClient(ctx)
        .authorize(AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(GMAIL_SEND), Scope("https://www.googleapis.com/auth/userinfo.email"))).build())

    /** Makes a new code and emails it to [email]. Blocking; throws [IOException] if Gmail refuses. */
    fun send(token: String, email: String) {
        val code = "%06d".format(SecureRandom().nextInt(1_000_000))
        val time = java.time.LocalTime.now().withNano(0).withSecond(0)
        val message = "To: $email\r\nSubject: Nota code: $code\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n" +
            "Your code to open Passwords in Nota is $code\r\n\r\nIt works for 10 minutes (sent at $time). " +
            "If you didn't ask for it, someone has your phone unlocked with Nota open: you can ignore this email.\r\n"
        val raw = Base64.encodeToString(message.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val body = """{"raw":"$raw"}""".toByteArray()
        val c = URL("https://gmail.googleapis.com/gmail/v1/users/me/messages/send").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 20_000; c.readTimeout = 30_000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "application/json")
            c.doOutput = true
            c.outputStream.use { it.write(body) }
            val status = c.responseCode
            if (status == 401) throw DriveApi.Unauthorized()
            if (status !in 200..299) throw IOException(
                DriveApi.explainError(status, runCatching { c.errorStream?.use { String(it.readBytes()) } }.getOrNull().orEmpty(), api = "Gmail"),
            )
        } finally {
            c.disconnect()
        }
        synchronized(this) { hash = sha(code); expires = System.currentTimeMillis() + LIFETIME; triesLeft = TRIES }
    }

    fun check(code: String): Check = synchronized(this) {
        val h = hash
        if (h == null || System.currentTimeMillis() > expires || triesLeft <= 0) { hash = null; return Check.NeedNew }
        if (MessageDigest.isEqual(h.toByteArray(), sha(code.trim()).toByteArray())) { hash = null; return Check.Ok }
        triesLeft--
        if (triesLeft <= 0) { hash = null; Check.NeedNew } else Check.Wrong(triesLeft)
    }

    fun pending() = synchronized(this) { hash != null && System.currentTimeMillis() < expires }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
