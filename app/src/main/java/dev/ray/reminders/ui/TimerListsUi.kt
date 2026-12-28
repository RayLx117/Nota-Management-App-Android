package dev.ray.reminders.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ray.reminders.alarm.ActiveTimer
import dev.ray.reminders.alarm.Timer
import dev.ray.reminders.alarm.TimerPreset
import dev.ray.reminders.alarm.Timers
import dev.ray.reminders.data.Sounds
import kotlinx.coroutines.delay

/** How much of the lists peeks up from under the main timer. */
internal val LIST_PEEK = 44.dp

/** The strip at the bottom of the main timer that says what's below; tap to scroll down to it. */
@Composable
internal fun ListsPeek(onClick: () -> Unit) {
    val ctx = LocalContext.current
    val active by Timers.state(ctx).collectAsState()
    val saved by Timer.presets(ctx).collectAsState()
    val idle = saved.count { p -> active.none { it.id == p.id } }
    Row(
        Modifier.fillMaxWidth().height(LIST_PEEK).clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (active.isNotEmpty()) {
            Dot(size = 7.dp, color = if (active.any { it.ringing }) Nota.Error else Nota.Mint)
            Text(
                "${active.size} running", color = Nota.Mint, fontFamily = Nota.Outfit, fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp, modifier = Modifier.padding(start = 6.dp),
            )
            Text("  ·  ", color = Nota.Outline, fontSize = 14.sp)
        }
        Text(
            if (idle == 0) "Saved timers" else "$idle saved", color = Nota.Sub, fontFamily = Nota.Outfit,
            fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
        )
        Icon(Icons.Filled.KeyboardArrowDown, null, tint = Nota.Sub, modifier = Modifier.size(18.dp))
    }
}

/** Active (running alongside the main timer) above, Saved (ready to start) below. */
@Composable
internal fun TimerLists() {
    val ctx = LocalContext.current
    val active by Timers.state(ctx).collectAsState()
    val saved by Timer.presets(ctx).collectAsState()
    var editing by remember { mutableStateOf<TimerPreset?>(null) }
    var adding by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().animateContentSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (active.isNotEmpty()) {
            SectionHeader("Active")
            active.forEach { t -> key(t.id) { ActiveTimerCard(t) } }
            Spacer(Modifier.height(8.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SectionHeader("Saved") }
            Row(
                Modifier.clip(RoundedCornerShape(12.dp)).background(Nota.Raised).clickable { adding = true }
                    .padding(start = 10.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Add, null, tint = Nota.Mint, modifier = Modifier.size(18.dp))
                Text("New", color = Nota.Mint, fontFamily = Nota.Outfit, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            }
        }
        val waiting = saved.filter { p -> active.none { it.id == p.id } }
        if (waiting.isEmpty()) Text(
            if (saved.isEmpty()) "Save the timers you use often. Start one and it runs here, alongside the main timer."
            else "Every saved timer is running.",
            color = Nota.Sub, fontFamily = Nota.Outfit, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
        )
        waiting.forEach { p -> key(p.id) { SavedTimerRow(p, onEdit = { editing = p }) } }
    }

    if (adding) SavedTimerDialog(null, onDismiss = { adding = false })
    editing?.let { p -> SavedTimerDialog(p, onDismiss = { editing = null }) }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text.uppercase(), style = Nota.Label, color = Nota.Sub,
        modifier = Modifier.padding(start = 4.dp, top = 4.dp),
    )
}

@Composable
private fun SavedTimerRow(p: TimerPreset, onEdit: () -> Unit) {
    val ctx = LocalContext.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Nota.Shelf).clickable(onClick = onEdit)
            .padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                p.name.ifBlank { Timer.shortDuration(p.seconds) }, color = Nota.Text, fontFamily = Nota.Outfit,
                fontWeight = FontWeight.SemiBold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                (if (p.name.isNotBlank()) Timer.shortDuration(p.seconds) + "  ·  " else "") + Sounds.name(ctx, p.sound, timer = true),
                color = Nota.Sub, fontFamily = Nota.Outfit, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier.size(46.dp).clip(CircleShape).background(Nota.Mint).clickable { Timers.start(ctx, p) },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.PlayArrow, contentDescription = "Start", tint = Nota.Ink, modifier = Modifier.size(26.dp)) }
    }
}

@Composable
private fun ActiveTimerCard(t: ActiveTimer) {
    val ctx = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(t.running) {
        while (t.running) { now = System.currentTimeMillis(); delay(200) }
        now = System.currentTimeMillis()
    }
    val left = t.left(now)
    val progress = if (t.durationMs > 0) (left.toFloat() / t.durationMs).coerceIn(0f, 1f) else 0f

    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Nota.Shelf)
            .then(if (t.ringing) Modifier.border(2.dp, Nota.Mint, RoundedCornerShape(20.dp)) else Modifier)
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    t.label.ifBlank { Timer.shortDuration((t.durationMs / 1000).toInt()) + " timer" }, color = Nota.Text,
                    fontFamily = Nota.Outfit, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when { t.ringing -> "Time's up"; t.paused -> "Paused"; else -> "of ${Timer.format(t.durationMs)}" },
                    color = if (t.ringing) Nota.Mint else Nota.Sub, fontFamily = Nota.Outfit, fontSize = 13.sp,
                )
            }
            Text(
                if (t.ringing) "0:00" else Timer.format(left), fontFamily = Nota.Mono, fontWeight = FontWeight.SemiBold,
                fontSize = 30.sp, color = when { t.ringing -> Nota.Mint; t.paused -> Nota.Sub; else -> Nota.Text },
            )
        }
        Spacer(Modifier.height(10.dp))
        // Thin bar that drains as it counts down.
        Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(Nota.Raised)) {
            Box(
                Modifier.fillMaxWidth(progress).height(5.dp).clip(RoundedCornerShape(3.dp))
                    .background(Brush.horizontalGradient(listOf(Nota.Cyan, Nota.Mint))),
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                t.ringing -> PrimaryButton("Stop", onClick = { Timers.cancel(ctx, t.id) }, modifier = Modifier.weight(1f), height = 40.dp)
                t.paused -> PrimaryButton("Resume", onClick = { Timers.resume(ctx, t.id) }, modifier = Modifier.weight(1f), height = 40.dp)
                else -> SoftButton("Pause", onClick = { Timers.pause(ctx, t.id) }, modifier = Modifier.weight(1f), height = 40.dp)
            }
            SoftButton(
                if (t.ringing) "Reset" else "+1 min",
                onClick = { if (t.ringing) Timers.reset(ctx, t.id) else Timers.addMinute(ctx, t.id) },
                modifier = Modifier.weight(1f), height = 40.dp, color = Nota.Mint,
            )
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(Nota.Raised).clickable { Timers.cancel(ctx, t.id) },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.Close, contentDescription = "Stop and put back", tint = Nota.Sub, modifier = Modifier.size(20.dp)) }
        }
    }
}

/** Make a new saved timer ([preset] null) or change or delete one. */
@Composable
private fun SavedTimerDialog(preset: TimerPreset?, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val start = preset?.seconds?.toLong() ?: (Timer.lastDuration(ctx) / 1000)
    var name by remember { mutableStateOf(preset?.name.orEmpty()) }
    var h by remember { mutableIntStateOf((start / 3600).toInt()) }
    var m by remember { mutableIntStateOf((start % 3600 / 60).toInt()) }
    var s by remember { mutableIntStateOf((start % 60).toInt()) }
    var sound by remember { mutableStateOf(preset?.sound) }
    val seconds = h * 3600 + m * 60 + s

    fun save() {
        if (seconds <= 0) return
        val list = Timer.presets(ctx).value
        val picked = Sounds.resolve(ctx, sound, timer = true)
        Timer.setPresets(
            ctx,
            if (preset == null) list + TimerPreset(name.trim(), seconds, picked)
            else list.map { if (it.id == preset.id) it.copy(name = name.trim(), seconds = seconds, sound = picked) else it },
        )
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Nota.Bg,
        title = { Text(if (preset == null) "New timer" else "Edit timer", fontFamily = Nota.Outfit, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, singleLine = true,
                    placeholder = { Text("Name this timer", color = Nota.Sub) },
                    shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Nota.Mint, unfocusedBorderColor = Nota.Raised,
                        focusedContainerColor = Nota.Shelf, unfocusedContainerColor = Nota.Shelf, cursorColor = Nota.Mint,
                    ),
                )
                TimeWheels(h, m, s, { h = it }, { m = it }, { s = it })
                AudioRow(sound, onPick = { sound = it }, timer = true)
                if (preset != null) Text(
                    "Delete this timer", color = Nota.Error, fontFamily = Nota.Outfit, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable {
                        val rest = Timer.presets(ctx).value.filterNot { it.id == preset.id }
                        Timer.setPresets(ctx, rest)
                        Timers.forgetMissing(ctx, rest)
                        onDismiss()
                    }.padding(vertical = 6.dp, horizontal = 4.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { save() }, enabled = seconds > 0) {
                Text("Save", color = if (seconds > 0) Nota.Mint else Nota.Sub, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Nota.Sub) } },
    )
}
