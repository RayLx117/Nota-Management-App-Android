package dev.ray.reminders.ui

import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.ray.reminders.data.Backup
import dev.ray.reminders.sync.DriveApi
import dev.ray.reminders.sync.DriveAuth
import dev.ray.reminders.sync.DriveSync
import dev.ray.reminders.sync.SyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings > Google Drive sync: connect, see status, sync now, stop. */
@Composable
internal fun DriveSyncPage() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by DriveSync.state(ctx).collectAsState()
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    /** Drive already had Nota data on first connect: token, email, what's there. */
    var firstLook by remember { mutableStateOf<Triple<String, String?, DriveSync.Manifest>?>(null) }
    var confirmApply by remember { mutableStateOf(false) }
    var confirmOff by remember { mutableStateOf(false) }
    var afterConsent by remember { mutableStateOf<((String) -> Unit)?>(null) }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val next = afterConsent
        afterConsent = null
        runCatching { DriveAuth.fromIntent(ctx, res.data) }
            .onSuccess { r -> r.accessToken?.let { next?.invoke(it) } ?: run { busy = null; message = "Google didn't give access." } }
            .onFailure { busy = null; message = DriveAuth.explain(it) }
    }

    /** Gets a Google token (showing the consent screen if needed), then runs [action] with it. */
    fun withToken(label: String, action: (String) -> Unit) {
        if (busy != null) return
        busy = label; message = null
        DriveAuth.authorize(ctx)
            .addOnSuccessListener { r ->
                val pi = r.pendingIntent
                if (r.hasResolution() && pi != null) {
                    afterConsent = action
                    consent.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                } else r.accessToken?.let(action) ?: run { busy = null; message = "Google didn't give access." }
            }
            .addOnFailureListener { busy = null; message = DriveAuth.explain(it) }
    }

    /** Runs Drive work off the main thread, with friendly errors. */
    fun drive(token: String, label: String, work: (DriveApi) -> String?) {
        busy = label
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { work(DriveApi(token)) }.onFailure { if (it is DriveApi.Unauthorized) DriveAuth.forget(ctx, token) }
            }
            busy = null
            result.onSuccess { msg -> msg?.let { message = it } }
                .onFailure { message = if (it is DriveApi.Unauthorized) "Google sign-in expired. Tap Sync now to sign in again." else it.message ?: "Sync failed." }
        }
    }

    fun connect(token: String) = drive(token, "Signing in…") { api ->
        val email = api.email()
        val existing = DriveSync.peek(api)
        if (existing != null) { firstLook = Triple(token, email, existing); null }
        else {
            DriveSync.link(ctx, api, email, DriveSync.FirstLink.KEEP_PHONE)
            SyncWorker.schedule(ctx)
            "Signed in. Everything is backed up to your Google Drive."
        }
    }

    fun syncNow(token: String) = drive(token, "Syncing…") { api ->
        DriveSync.sync(ctx, api)
        if (DriveSync.hasIncoming(ctx)) null else "Up to date."
    }

    fun applyAndRestart() {
        busy = "Getting changes…"
        scope.launch {
            val changed = withContext(Dispatchers.IO) { runCatching { DriveSync.applyIncoming(ctx) }.getOrDefault(false) }
            busy = null
            if (changed) Backup.restartApp(ctx) else message = "Nothing to update."
        }
    }

    Text(
        "Keeps a copy of everything in Nota in your Google Drive and updates it automatically: reminders, alarms, lists, notes, " +
            "pictures, sounds, saved timers, themes and passwords. Passwords stay encrypted, and only open after your fingerprint, screen lock or an emailed code. " +
            "Sign in with your Google account and that's it: the copy lives in Nota's own hidden folder in your Drive (it uses your Drive storage), which other apps can't open. " +
            "A future Nota for your computer will sync through the same copy.",
        color = Nota.Sub, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
    )

    if (!s.on) {
        SoftButton("Sign in with Google", color = Nota.Mint, height = 52.dp, modifier = Modifier.fillMaxWidth(),
            onClick = { withToken("Signing in…", ::connect) })
    } else {
        val status = buildString {
            append("Signed in as ").append(s.email ?: "your Google account").append(". Syncing with your Google Drive.")
            if (s.lastSync > 0) append("\nLast synced ").append(DateUtils.getRelativeTimeSpanString(s.lastSync, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)).append(".")
        }
        Text(status, color = Nota.Text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp))
        if (s.needsSignIn) Text("Google needs you to sign in again before Nota can sync.", color = Nota.Error,
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 4.dp))
        else s.lastError?.let { Text("Last try didn't finish: $it", color = Nota.Error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp)) }

        if (s.incoming.isNotEmpty()) SoftButton(
            "Get changes from ${s.incomingFrom ?: "your other device"}", color = Nota.Mint, height = 52.dp, modifier = Modifier.fillMaxWidth(),
            onClick = { if (busy == null) confirmApply = true },
        )
        SoftButton(if (s.needsSignIn) "Sign in again" else "Sync now", color = if (s.incoming.isEmpty()) Nota.Mint else Nota.Text,
            height = 52.dp, modifier = Modifier.fillMaxWidth(), onClick = { withToken("Syncing…", ::syncNow) })
        SoftButton("Sign out", height = 52.dp, modifier = Modifier.fillMaxWidth(), onClick = { if (busy == null) confirmOff = true })
        Text(
            "Nota syncs a few seconds after you leave the app and every few hours. Changes from another device are put in when you next open Nota.",
            color = Nota.Outline, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp),
        )
    }

    busy?.let {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            CircularProgressIndicator(color = Nota.Mint, modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(it, color = Nota.Sub, modifier = Modifier.padding(start = 10.dp))
        }
    }
    message?.let { Text(it, color = Nota.Text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) }

    firstLook?.let { (token, email, m) ->
        val when_ = if (m.updatedAt > 0) DateUtils.getRelativeTimeSpanString(m.updatedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS) else "earlier"
        AlertDialog(
            onDismissRequest = { firstLook = null },
            containerColor = Nota.Shelf,
            title = { Text("Drive already has Nota data") },
            text = {
                Text(
                    "Your Drive has a copy from ${m.device.ifEmpty { "another device" }}, saved $when_. Which one should Nota keep?\n\n" +
                        "Use Drive's copy replaces everything on this phone (Nota restarts; passwords take that copy's PIN).\n" +
                        "Keep this phone's replaces the copy in Drive.",
                    color = Nota.Sub,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    firstLook = null
                    drive(token, "Getting your data…") { api ->
                        DriveSync.link(ctx, api, email, DriveSync.FirstLink.USE_DRIVE)
                        SyncWorker.schedule(ctx)
                        if (DriveSync.applyIncoming(ctx)) Backup.restartApp(ctx)
                        "Connected."
                    }
                }) { Text("Use Drive's copy", color = Nota.Mint) }
            },
            dismissButton = {
                TextButton(onClick = {
                    firstLook = null
                    drive(token, "Backing up…") { api ->
                        DriveSync.link(ctx, api, email, DriveSync.FirstLink.KEEP_PHONE)
                        SyncWorker.schedule(ctx)
                        "Connected. Drive now has this phone's copy."
                    }
                }) { Text("Keep this phone's", color = Nota.Sub) }
            },
        )
    }

    if (confirmApply) AlertDialog(
        onDismissRequest = { confirmApply = false },
        containerColor = Nota.Shelf,
        title = { Text("Get changes?") },
        text = { Text("Nota puts in the changes from ${s.incomingFrom ?: "your other device"}, then restarts.", color = Nota.Sub) },
        confirmButton = { TextButton(onClick = { confirmApply = false; applyAndRestart() }) { Text("Update", color = Nota.Mint) } },
        dismissButton = { TextButton(onClick = { confirmApply = false }) { Text("Cancel", color = Nota.Sub) } },
    )

    if (confirmOff) AlertDialog(
        onDismissRequest = { confirmOff = false },
        containerColor = Nota.Shelf,
        title = { Text("Sign out?") },
        text = { Text("This phone stops syncing with your Google account. The copy already in Google Drive stays there, so signing in again picks it back up.", color = Nota.Sub) },
        confirmButton = { TextButton(onClick = { confirmOff = false; DriveSync.turnOff(ctx); message = null }) { Text("Sign out", color = Nota.Error) } },
        dismissButton = { TextButton(onClick = { confirmOff = false }) { Text("Cancel", color = Nota.Sub) } },
    )
}
