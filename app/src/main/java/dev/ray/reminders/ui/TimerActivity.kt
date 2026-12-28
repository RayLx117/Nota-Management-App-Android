package dev.ray.reminders.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.mutableLongStateOf
import dev.ray.reminders.alarm.Timer
import dev.ray.reminders.alarm.Timers

/**
 * Full-screen "time's up", shown over the lock screen: for the main timer, or for a saved timer
 * running alongside it (intent extra [Timers.EXTRA_ID]).
 */
class TimerActivity : ComponentActivity() {
    /** Which timer this screen is for; 0 = the main timer. */
    private val timerId = mutableLongStateOf(0L)

    private val closer = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getLongExtra(Timers.EXTRA_ID, 0L) == timerId.longValue) showNextOrFinish()
        }
    }

    private fun ringing(id: Long) = if (id == 0L) Timer.state(this).value.ringing else Timers.get(this, id)?.ringing == true

    /** When this one is stopped and another timer is still going off, show that one instead of closing. */
    private fun showNextOrFinish() {
        val next = Timers.state(this).value.firstOrNull { it.ringing && it.id != timerId.longValue }?.id
            ?: 0L.takeIf { timerId.longValue != 0L && Timer.state(this).value.ringing }
        if (next != null) timerId.longValue = next else finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        timerId.longValue = intent.getLongExtra(Timers.EXTRA_ID, 0L)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        timerId.longValue = intent.getLongExtra(Timers.EXTRA_ID, 0L)
        if (!ringing(timerId.longValue)) { finish(); return }
        registerReceiver(closer, IntentFilter(ACTION_CLOSE), RECEIVER_NOT_EXPORTED)
        // The sound comes from the ringing service, which keeps going until Stop or +1 min.
        setContent {
            RemindersTheme {
                val id = timerId.longValue
                val main by Timer.state(this).collectAsState()
                val extra by Timers.state(this).collectAsState()
                val x = extra.firstOrNull { it.id == id }
                val isRinging = if (id == 0L) main.ringing else x?.ringing == true
                val label = if (id == 0L) main.label else x?.label.orEmpty()
                val duration = if (id == 0L) main.durationMs else x?.durationMs ?: 0L
                LaunchedEffect(id, isRinging) { if (!isRinging) showNextOrFinish() }
                val ctx = this@TimerActivity
                Column(
                    Modifier.fillMaxSize().background(Nota.Bg).padding(28.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Dot(size = 14.dp)
                    Spacer(Modifier.height(16.dp))
                    Text("Time's up", fontFamily = Nota.Outfit, fontWeight = FontWeight.ExtraBold, fontSize = 40.sp, color = Nota.Mint)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        label.ifBlank { Timer.format(duration) + " timer" }, textAlign = TextAlign.Center,
                        color = Nota.Text, fontFamily = Nota.Outfit, fontWeight = FontWeight.SemiBold, fontSize = 24.sp,
                    )
                    Spacer(Modifier.height(48.dp))
                    PrimaryButton(
                        "Stop", onClick = { if (id == 0L) Timer.cancel(ctx) else Timers.cancel(ctx, id) },
                        modifier = Modifier.fillMaxWidth(), height = 64.dp,
                    )
                    Spacer(Modifier.height(12.dp))
                    SoftButton(
                        "Reset · " + Timer.shortDuration((duration / 1000).toInt()),
                        onClick = { if (id == 0L) Timer.reset(ctx) else Timers.reset(ctx, id) },
                        modifier = Modifier.fillMaxWidth(), height = 56.dp, color = Nota.Mint,
                    )
                    Spacer(Modifier.height(12.dp))
                    androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        listOf(5, 10, 15).forEach { m ->
                            SoftButton(
                                "+$m min", onClick = { if (id == 0L) Timer.again(ctx, m) else Timers.again(ctx, id, m) },
                                modifier = Modifier.weight(1f), height = 56.dp,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(closer) }
        super.onDestroy()
    }

    companion object { const val ACTION_CLOSE = "dev.ray.reminders.timer.CLOSE_SCREEN" }
}
