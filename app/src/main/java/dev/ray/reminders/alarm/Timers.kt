package dev.ray.reminders.alarm

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import dev.ray.reminders.R
import dev.ray.reminders.data.ReminderStore
import dev.ray.reminders.ui.TimerActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * A saved timer that's been started. [id] is the saved timer's id, so each saved timer runs at most once
 * and drops back to the Saved list when it's stopped. endAt > 0 = running; remaining > 0 = paused.
 */
@Serializable
data class ActiveTimer(
    val id: Long,
    val label: String = "",
    val durationMs: Long = 0,
    val endAt: Long = 0,
    val remaining: Long = 0,
    val ringing: Boolean = false,
    val sound: String? = null,
) {
    val running get() = endAt > 0 && !ringing
    val paused get() = endAt == 0L && remaining > 0 && !ringing
    fun left(now: Long) = when {
        running -> (endAt - now).coerceAtLeast(0)
        paused -> remaining
        else -> 0
    }
}

/**
 * The extra timers that run alongside the main one, each started from a saved timer.
 * Every one gets its own countdown notification, its own alarm and its own "time's up".
 */
object Timers {
    const val ACTION_DONE = "dev.ray.reminders.timers.DONE"
    const val ACTION_PAUSE = "dev.ray.reminders.timers.PAUSE"
    const val ACTION_RESUME = "dev.ray.reminders.timers.RESUME"
    const val ACTION_ADD = "dev.ray.reminders.timers.ADD"
    const val ACTION_STOP = "dev.ray.reminders.timers.STOP"
    const val ACTION_RESET = "dev.ray.reminders.timers.RESET"
    const val ACTION_ADD5 = "dev.ray.reminders.timers.ADD5"
    const val EXTRA_ID = "timerId"

    private var flow: MutableStateFlow<List<ActiveTimer>>? = null

    // Kept apart from the "timer" prefs so a backup carries saved timers, not ones that were mid-countdown.
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("timers_running", Context.MODE_PRIVATE)

    fun state(ctx: Context): StateFlow<List<ActiveTimer>> = flow ?: MutableStateFlow(
        prefs(ctx).getString("active", null)?.let {
            runCatching { ReminderStore.json.decodeFromString<List<ActiveTimer>>(it) }.getOrNull()
        } ?: emptyList(),
    ).also { flow = it }

    fun get(ctx: Context, id: Long) = state(ctx).value.firstOrNull { it.id == id }

    private fun save(ctx: Context, list: List<ActiveTimer>) {
        prefs(ctx).edit().putString("active", ReminderStore.json.encodeToString(list)).apply()
        (state(ctx) as MutableStateFlow).value = list
    }

    /** Replaces timer [t] (by id), or adds it at the end. */
    private fun put(ctx: Context, t: ActiveTimer) {
        val list = state(ctx).value
        save(ctx, if (list.any { it.id == t.id }) list.map { if (it.id == t.id) t else it } else list + t)
    }

    fun start(ctx: Context, preset: TimerPreset) {
        if (preset.seconds <= 0) return
        get(ctx, preset.id)?.let { cancel(ctx, it.id) }
        val ms = preset.seconds * 1000L
        run(ctx, ActiveTimer(preset.id, preset.name.trim(), ms, sound = dev.ray.reminders.data.Sounds.resolve(ctx, preset.sound, timer = true)), ms)
    }

    private fun run(ctx: Context, base: ActiveTimer, left: Long) {
        val t = base.copy(endAt = System.currentTimeMillis() + left, remaining = 0, ringing = false)
        put(ctx, t)
        schedule(ctx, t)
        showRunning(ctx, t)
    }

    fun pause(ctx: Context, id: Long) {
        val t = get(ctx, id) ?: return
        if (!t.running) return
        unschedule(ctx, id)
        val p = t.copy(endAt = 0, remaining = t.left(System.currentTimeMillis()).coerceAtLeast(1000))
        put(ctx, p)
        showRunning(ctx, p)
    }

    fun resume(ctx: Context, id: Long) {
        val t = get(ctx, id) ?: return
        if (t.paused) run(ctx, t, t.remaining)
    }

    /** Adds a minute; when it's ringing, starts a fresh minute. */
    fun addMinute(ctx: Context, id: Long) {
        val t = get(ctx, id) ?: return
        val now = System.currentTimeMillis()
        when {
            t.ringing -> { stopRinging(ctx, id); run(ctx, t.copy(durationMs = 60_000), 60_000) }
            t.running -> run(ctx, t.copy(durationMs = t.durationMs + 60_000), t.left(now) + 60_000)
            t.paused -> { val p = t.copy(durationMs = t.durationMs + 60_000, remaining = t.remaining + 60_000); put(ctx, p); showRunning(ctx, p) }
        }
    }

    /** Runs the same timer again from the top. */
    fun reset(ctx: Context, id: Long) {
        val t = get(ctx, id) ?: return
        if (t.durationMs <= 0) return
        stopRinging(ctx, id)
        run(ctx, t, t.durationMs)
    }

    /** From "time's up": a fresh [minutes]-minute run with the same name and sound. */
    fun again(ctx: Context, id: Long, minutes: Int) {
        val t = get(ctx, id) ?: return
        stopRinging(ctx, id)
        run(ctx, t.copy(durationMs = minutes * 60_000L), minutes * 60_000L)
    }

    /** Stops it and sends it back to the Saved list. */
    fun cancel(ctx: Context, id: Long) {
        unschedule(ctx, id)
        stopRinging(ctx, id)
        save(ctx, state(ctx).value.filterNot { it.id == id })
        nm(ctx).cancel(notifId(id))
    }

    fun onDone(ctx: Context, id: Long) {
        val t = get(ctx, id) ?: return
        if (!t.running) return
        val r = t.copy(ringing = true)
        put(ctx, r)
        showDone(ctx, r)
        if (dev.ray.reminders.AppVisible.now) runCatching { ctx.startActivity(fullScreen(ctx, id)) }
    }

    private fun stopRinging(ctx: Context, id: Long) {
        Ringer.stop(ctx, notifId(id))
        ctx.sendBroadcast(Intent(TimerActivity.ACTION_CLOSE).setPackage(ctx.packageName).putExtra(EXTRA_ID, id))
        ringNext(ctx, except = id)
    }

    /**
     * Only one sound plays at a time. When a ringing timer is stopped and another one (or the main timer)
     * is still waiting to be stopped, ring that one now.
     */
    fun ringNext(ctx: Context, except: Long = 0) {
        if (Ringer.currentId() != 0) return
        val sound = !Timer.vibrateOnly(ctx)
        val next = state(ctx).value.firstOrNull { it.ringing && it.id != except }
        val main = Timer.state(ctx).value
        when {
            next != null -> Ringer.start(ctx, notifId(next.id), next.sound, sound = sound, vibrate = true)
            except != 0L && main.ringing -> Ringer.start(ctx, Timer.NOTIF_ID, main.sound, sound = sound, vibrate = true)
        }
    }

    /** After a reboot: put the alarms back, and ring any that ran out while the phone was off. */
    fun restore(ctx: Context) {
        val now = System.currentTimeMillis()
        state(ctx).value.forEach { t ->
            when {
                t.running && t.endAt <= now -> onDone(ctx, t.id)
                t.running -> { schedule(ctx, t); showRunning(ctx, t) }
                t.paused -> showRunning(ctx, t)
                t.ringing -> showDone(ctx, t)
            }
        }
    }

    /** Keeps running copies in step when a saved timer is deleted. */
    fun forgetMissing(ctx: Context, presets: List<TimerPreset>) {
        val ids = presets.map { it.id }.toSet()
        state(ctx).value.filter { it.id !in ids }.forEach { cancel(ctx, it.id) }
    }

    // ---------------------------------------------------------------- alarms & notifications

    /** Each timer's notification id; well clear of the main timer's 2_000_000. */
    fun notifId(id: Long) = 2_100_000 + (id.hashCode() and 0xFFFFF)

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    private fun pi(ctx: Context, action: String, id: Long) = PendingIntent.getBroadcast(
        ctx, notifId(id),
        Intent(ctx, TimersReceiver::class.java).setAction(action).setData(Uri.parse("nota://timers/$id/$action"))
            .putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun schedule(ctx: Context, t: ActiveTimer) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t.endAt, pi(ctx, ACTION_DONE, t.id))
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t.endAt, pi(ctx, ACTION_DONE, t.id))
    }

    private fun unschedule(ctx: Context, id: Long) = ctx.getSystemService(AlarmManager::class.java).cancel(pi(ctx, ACTION_DONE, id))

    private fun action(ctx: Context, title: String, action: String, id: Long) =
        Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_notification), title, pi(ctx, action, id)).build()

    fun fullScreen(ctx: Context, id: Long): Intent = Intent(ctx, TimerActivity::class.java)
        .setData(Uri.parse("nota://timers/$id")).putExtra(EXTRA_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun showRunning(ctx: Context, t: ActiveTimer) {
        Timer.channels(ctx)
        val b = Notification.Builder(ctx, if (t.running) Timer.CH_LIVE else Timer.CH_RUNNING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(t.label.ifBlank { Timer.shortDuration((t.durationMs / 1000).toInt()) + " timer" })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STOPWATCH)
            .setContentIntent(Timer.openApp(ctx))
            .setGroup("timer")
        if (t.running) {
            b.setUsesChronometer(true).setChronometerCountDown(true).setWhen(t.endAt).setShowWhen(true)
                .addAction(action(ctx, "Pause", ACTION_PAUSE, t.id))
                .addAction(action(ctx, "+1 min", ACTION_ADD, t.id))
        } else {
            b.setContentText("Paused · ${Timer.format(t.remaining)} left").setShowWhen(false)
                .addAction(action(ctx, "Resume", ACTION_RESUME, t.id))
        }
        b.addAction(action(ctx, "Cancel", ACTION_STOP, t.id))
        nm(ctx).notify(notifId(t.id), b.build())
    }

    private fun showDone(ctx: Context, t: ActiveTimer) {
        Timer.channels(ctx)
        val n = notifId(t.id)
        val full = PendingIntent.getActivity(
            ctx, n, fullScreen(ctx, t.id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val note = Notification.Builder(ctx, Timer.CH_DONE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Time's up")
            .setContentText(t.label.ifBlank { Timer.format(t.durationMs) + " timer" })
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .setDeleteIntent(pi(ctx, ACTION_STOP, t.id))
            .addAction(action(ctx, "Stop", ACTION_STOP, t.id))
            .addAction(action(ctx, "Reset", ACTION_RESET, t.id))
            .addAction(action(ctx, "+5 min", ACTION_ADD5, t.id))
            .build()
        nm(ctx).cancel(n)
        Ringer.posted[n] = note
        nm(ctx).notify(n, note)
        Ringer.start(ctx, n, t.sound, sound = !Timer.vibrateOnly(ctx), vibrate = true)
    }
}

class TimersReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra(Timers.EXTRA_ID, 0L).takeIf { it != 0L } ?: return
        when (intent.action) {
            Timers.ACTION_DONE -> Timers.onDone(ctx, id)
            Timers.ACTION_PAUSE -> Timers.pause(ctx, id)
            Timers.ACTION_RESUME -> Timers.resume(ctx, id)
            Timers.ACTION_ADD -> Timers.addMinute(ctx, id)
            Timers.ACTION_RESET -> Timers.reset(ctx, id)
            Timers.ACTION_ADD5 -> Timers.again(ctx, id, 5)
            Timers.ACTION_STOP -> Timers.cancel(ctx, id)
        }
    }
}
