package dev.ray.reminders.ui

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ray.reminders.R
import dev.ray.reminders.data.Vault
import dev.ray.reminders.sync.DriveApi
import dev.ray.reminders.sync.DriveAuth
import dev.ray.reminders.sync.VaultCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Whether the phone can check a fingerprint or its own screen lock. */
internal fun canConfirmOnDevice(ctx: Context) = ctx.getSystemService(BiometricManager::class.java).canAuthenticate(
    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
) == BiometricManager.BIOMETRIC_SUCCESS

/** The system sheet: fingerprint, with the phone's screen lock (PIN/pattern/password) as its fallback. */
internal fun confirmOnDevice(ctx: Context, title: String, onOk: () -> Unit, onCancel: () -> Unit = {}) {
    BiometricPrompt.Builder(ctx).setTitle(title).setSubtitle("Fingerprint, or your phone's screen lock")
        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        .build()
        .authenticate(CancellationSignal(), ctx.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onOk()
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onCancel()
        })
}

/** First time: nothing to remember, just set it up. */
@Composable
internal fun VaultIntro(onSetUp: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(56.dp))
        Icon(painterResource(R.drawable.ic_lock), contentDescription = null, tint = Nota.Mint, modifier = Modifier.size(38.dp))
        Text("Passwords", fontFamily = Nota.Outfit, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp, color = Nota.Text, modifier = Modifier.padding(top = 12.dp))
        Text(
            "Encrypted on this phone. Open them with your fingerprint (or your phone's screen lock), " +
                "or with a code emailed to your Google account. With Google Drive sync on, they're backed up too.",
            color = Nota.Sub, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 12.dp, bottom = 28.dp),
        )
        SoftButton("Set up Passwords", onClick = onSetUp, color = Nota.Mint, modifier = Modifier.fillMaxWidth())
    }
}

/** Locked: fingerprint / screen lock (asked straight away), or an emailed code. No PIN, no lockouts. */
@Composable
internal fun VaultUnlock(active: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var entering by remember { mutableStateOf(VaultCode.pending()) }
    var sentTo by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf("") }

    fun onDevice() {
        if (!canConfirmOnDevice(ctx)) { message = "This phone has no fingerprint or screen lock set up. Use an emailed code."; return }
        confirmOnDevice(ctx, "Unlock passwords", onOk = { if (!Vault.unlockVerified(ctx)) message = "Couldn't open the passwords on this phone." })
    }
    LaunchedEffect(active) { if (active && !entering && canConfirmOnDevice(ctx)) onDevice() }

    fun sendWith(token: String) {
        busy = "Sending a code…"
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val email = DriveApi(token).email() ?: throw java.io.IOException("Couldn't read your Google account's email")
                    VaultCode.send(token, email); email
                }
            }
            busy = null
            r.onSuccess { sentTo = it; entering = true; code = ""; message = null }
                .onFailure { message = if (it is DriveApi.Unauthorized) "Google sign-in expired. Try again." else "Couldn't send the code: ${it.message}" }
        }
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        runCatching { DriveAuth.fromIntent(ctx, res.data) }
            .onSuccess { r -> r.accessToken?.let(::sendWith) ?: run { busy = null; message = "Google didn't give access." } }
            .onFailure { busy = null; message = DriveAuth.explain(it) }
    }
    fun requestCode() {
        if (busy != null) return
        busy = "Asking Google…"; message = null
        VaultCode.authorize(ctx)
            .addOnSuccessListener { r ->
                val pi = r.pendingIntent
                if (r.hasResolution() && pi != null) consent.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                else r.accessToken?.let(::sendWith) ?: run { busy = null; message = "Google didn't give access." }
            }
            .addOnFailureListener { busy = null; message = DriveAuth.explain(it) }
    }
    fun submit() {
        when (val c = VaultCode.check(code)) {
            VaultCode.Check.Ok -> { if (!Vault.unlockVerified(ctx)) message = "Couldn't open the passwords on this phone." }
            is VaultCode.Check.Wrong -> { message = "That's not the code. ${c.triesLeft} more tries with this one."; code = "" }
            VaultCode.Check.NeedNew -> { message = "That code has run out. Send a new one."; entering = false; code = "" }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(48.dp))
        Icon(painterResource(R.drawable.ic_lock), contentDescription = null, tint = Nota.Mint, modifier = Modifier.size(34.dp))
        Text(
            if (entering) "Enter the code" else "Passwords are locked", fontFamily = Nota.Outfit, fontWeight = FontWeight.ExtraBold,
            fontSize = 22.sp, color = Nota.Text, modifier = Modifier.padding(top = 10.dp, bottom = 8.dp),
        )
        if (entering) {
            Text(
                "We emailed a 6-digit code to ${sentTo ?: "your Google account"}. It works for 10 minutes.",
                color = Nota.Sub, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            )
            OutlinedTextField(
                code, { v -> code = v.filter { it.isDigit() }.take(6); if (code.length == 6) submit() }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Nota.Mint, unfocusedBorderColor = Nota.Outline, cursorColor = Nota.Mint,
                    focusedTextColor = Nota.Text, unfocusedTextColor = Nota.Text,
                ),
            )
            Row {
                TextButton(onClick = ::requestCode) { Text("Send a new code", color = Nota.Mint) }
                TextButton(onClick = { entering = false; message = null }) { Text("Back", color = Nota.Sub) }
            }
        } else {
            Text(
                "Use your fingerprint (or your phone's screen lock), or get a code by email.",
                color = Nota.Sub, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            )
            SoftButton("Email me a code", onClick = ::requestCode, modifier = Modifier.fillMaxWidth().padding(top = 22.dp))
        }
        busy?.let {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
                CircularProgressIndicator(color = Nota.Mint, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(it, color = Nota.Sub, modifier = Modifier.padding(start = 10.dp))
            }
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Nota.Error, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp))
        }
        Spacer(Modifier.weight(1f))
        if (!entering) Box(
            Modifier.size(78.dp).clip(CircleShape).background(Nota.Shelf).border(2.dp, Nota.Mint.copy(alpha = 0.5f), CircleShape)
                .clickable(onClick = ::onDevice),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_fingerprint), contentDescription = "Unlock with fingerprint", tint = Nota.Mint, modifier = Modifier.size(38.dp))
        }
        Spacer(Modifier.height(18.dp))
    }
}
