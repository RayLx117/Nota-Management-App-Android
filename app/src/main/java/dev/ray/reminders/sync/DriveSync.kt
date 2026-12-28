package dev.ray.reminders.sync

import android.content.Context
import dev.ray.reminders.data.Backup
import dev.ray.reminders.data.ReminderStore
import dev.ray.reminders.data.SyncedVault
import dev.ray.reminders.data.Vault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Keeps Nota's data in Google Drive (Nota's hidden app folder) and in step with other devices.
 *
 * What syncs: every file Nota keeps (reminders, alarms, lists, notes, pictures, sounds, saved timers…),
 * the theme / sound / saved-timer settings, and the password vault, which stays encrypted with the PIN.
 *
 * In Drive (format in docs/drive-sync.md):
 *  - "nota-manifest.json": path -> content hash for every synced item, plus who changed it and when;
 *  - "blob-<sha256>": each item's bytes, stored once per distinct content.
 *
 * Each sync compares this device, Drive, and the state both had at the last sync ("base"), per item:
 * only this device changed it -> upload; only Drive changed -> download; both -> the newer change wins.
 * Downloads are staged first and applied when Nota opens (then it restarts so every screen reloads),
 * never while an alarm rings or a timer service runs.
 */
object DriveSync {
    private const val MANIFEST = "nota-manifest.json"
    private const val BLOB = "blob-"
    const val VAULT_PATH = "vault.json"
    private const val FILES = "files/"
    private const val PREFS = "prefs/"
    /** Settings that travel, and which keys of each (null = all). Running timers and per-phone state stay put. */
    private val SYNCED_PREFS: Map<String, Set<String>?> = mapOf(
        "theme" to null,
        "sounds" to null,
        "timer" to setOf("presets", "vibrateOnly"),
    )
    private val SKIP_FILES = setOf("passwords.vault", "last_crash.txt")

    @Serializable
    data class Entry(val hash: String, val size: Long, val modified: Long, val device: String = "")

    @Serializable
    data class Manifest(
        val format: Int = 1,
        val app: String = "Nota",
        val updatedAt: Long = 0,
        val device: String = "",
        val entries: Map<String, Entry> = emptyMap(),
    )

    @Serializable
    data class State(
        val on: Boolean = false,
        val email: String? = null,
        /** Hash of each item as of the last sync (what both sides agreed on). */
        val base: Map<String, String> = emptyMap(),
        /** When this device first noticed an unsynced change to a settings/vault item (files use their own time). */
        val changedAt: Map<String, Long> = emptyMap(),
        /** Downloaded changes waiting to be applied: path -> hash (null = deleted on the other device). */
        val incoming: Map<String, String?> = emptyMap(),
        val incomingFrom: String? = null,
        val lastSync: Long = 0,
        val lastError: String? = null,
        val needsSignIn: Boolean = false,
    )

    /** First connection when Drive already has Nota data: whose copy to keep. */
    enum class FirstLink { USE_DRIVE, KEEP_PHONE }

    private val lock = Any()
    private var flow: MutableStateFlow<State>? = null
    private val json get() = ReminderStore.json

    private fun stateFile(ctx: Context) = File(ctx.noBackupFilesDir, "drive_sync.json")
    private fun inbox(ctx: Context) = File(ctx.noBackupFilesDir, "drive_sync_in").apply { mkdirs() }

    fun state(ctx: Context): StateFlow<State> = (flow ?: MutableStateFlow(
        runCatching { json.decodeFromString<State>(stateFile(ctx.applicationContext).readText()) }.getOrDefault(State()),
    ).also { flow = it }).asStateFlow()

    private fun update(ctx: Context, change: (State) -> State): State = synchronized(this) {
        state(ctx)
        val s = change(flow!!.value)
        val f = stateFile(ctx.applicationContext)
        File(f.parentFile, f.name + ".tmp").apply { writeText(json.encodeToString(s)); renameTo(f) }
        flow!!.value = s
        s
    }

    fun deviceName(): String = listOf(android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, android.os.Build.MODEL)
        .distinct().joinToString(" ")

    // ------------------------------------------------------------------ this device's items

    private class Local(val hash: String, val size: Long, val modified: Long, val read: () -> ByteArray)

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun snapshot(ctx: Context): Map<String, Local> {
        val out = sortedMapOf<String, Local>()
        val root = ctx.filesDir
        root.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(root).path.replace(File.separatorChar, '/')
            if (rel in SKIP_FILES || rel.endsWith(".tmp")) return@forEach
            val bytes = f.readBytes()
            out[FILES + rel] = Local(sha256(bytes), bytes.size.toLong(), f.lastModified()) { f.readBytes() }
        }
        val s = state(ctx).value
        fun virtual(path: String, bytes: ByteArray) {
            val h = sha256(bytes)
            val at = if (s.base[path] == h) 0L else s.changedAt[path] ?: System.currentTimeMillis()
            out[path] = Local(h, bytes.size.toLong(), at) { bytes }
        }
        SYNCED_PREFS.forEach { (name, keys) ->
            val values = Backup.readPrefs(ctx, name, keys).toSortedMap()
            if (values.isNotEmpty()) virtual("$PREFS$name.json", json.encodeToString<Map<String, Backup.Pref>>(values).toByteArray())
        }
        Vault.synced(ctx)?.let { virtual(VAULT_PATH, json.encodeToString(it).toByteArray()) }
        return out
    }

    /** Remembers when unsynced settings/vault changes were first seen, so "newer wins" has a time for them. */
    private fun noteChanges(ctx: Context, local: Map<String, Local>) = update(ctx) { s ->
        val virtualPaths = local.keys.filter { !it.startsWith(FILES) }
        s.copy(changedAt = virtualPaths.filter { s.base[it] != local[it]!!.hash }.associateWith { local[it]!!.modified })
    }

    // ------------------------------------------------------------------ Drive side

    private class Remote(val files: List<DriveApi.RemoteFile>, val manifestId: String?, val manifestVersion: Long, val manifest: Manifest?) {
        val blobs = files.filter { it.name.startsWith(BLOB) }.associate { it.name.removePrefix(BLOB) to it.id }
    }

    private fun readRemote(api: DriveApi): Remote {
        val files = api.list()
        val m = files.firstOrNull { it.name == MANIFEST }
        val manifest = m?.let { json.decodeFromString<Manifest>(String(api.download(it.id))) }
        return Remote(files, m?.id, m?.version ?: 0, manifest)
    }

    /** What Drive holds, for the first-connection question. Null when Drive has no Nota data yet. */
    fun peek(api: DriveApi): Manifest? = readRemote(api).manifest?.takeIf { it.entries.isNotEmpty() }

    // ------------------------------------------------------------------ sync

    /** Turns sync on for [email]; [choice] only matters when Drive already has Nota data. Then syncs once. */
    fun link(ctx: Context, api: DriveApi, email: String?, choice: FirstLink) = synchronized(lock) {
        val remote = readRemote(api)
        val local = snapshot(ctx)
        val entries = remote.manifest?.entries.orEmpty()
        val choice = if (entries.isEmpty()) FirstLink.KEEP_PHONE else choice
        // Seed the "agreed" state so the chosen side wins everything.
        val base = when (choice) {
            FirstLink.USE_DRIVE -> local.mapValues { it.value.hash } // phone "unchanged" -> Drive's version comes down
            FirstLink.KEEP_PHONE -> entries.mapValues { it.value.hash } // Drive "unchanged" -> phone's version goes up
        }
        update(ctx) { State(on = true, email = email, base = base) }
        syncLocked(ctx, api)
    }

    /** One full sync. Blocking; throws [IOException] / [DriveApi.Unauthorized] on failure. */
    fun sync(ctx: Context, api: DriveApi) = synchronized(lock) {
        if (!state(ctx).value.on) return@synchronized
        syncLocked(ctx, api)
    }

    private fun syncLocked(ctx: Context, api: DriveApi) {
        try {
            val local = snapshot(ctx)
            noteChanges(ctx, local)
            val remote = readRemote(api)
            val entries = remote.manifest?.entries.orEmpty()
            val s = state(ctx).value
            val me = deviceName()

            val todo = plan(local.mapValues { it.value.hash to it.value.modified }, entries, remote.manifest?.updatedAt ?: 0, s.base, System.currentTimeMillis())
            val push: Map<String, Entry?> = todo.push.associateWith { path -> local[path]?.let { Entry(it.hash, it.size, it.modified.coerceAtLeast(1), me) } }
            val pull = todo.pull
            val agreed = todo.agreed.toMutableMap()

            if (push.isNotEmpty()) {
                val uploaded = mutableSetOf<String>()
                push.values.filterNotNull().forEach { e ->
                    if (e.hash in remote.blobs || e.hash in uploaded) return@forEach
                    val item = local.values.first { it.hash == e.hash }
                    val bytes = item.read()
                    if (sha256(bytes) != e.hash) throw IOException("Changed while syncing") // try again next round
                    api.create(BLOB + e.hash, bytes)
                    uploaded += e.hash
                }
                // Another device may have written the manifest since we read it: start over next time.
                if (remote.manifestId != null && api.version(remote.manifestId) != remote.manifestVersion) throw IOException("Drive changed while syncing")
                val newEntries = entries.toMutableMap()
                push.forEach { (p, e) -> if (e == null) newEntries.remove(p) else newEntries[p] = e }
                val m = Manifest(updatedAt = System.currentTimeMillis(), device = me, entries = newEntries)
                val bytes = json.encodeToString(m).toByteArray()
                if (remote.manifestId == null) api.create(MANIFEST, bytes, "application/json") else api.update(remote.manifestId, bytes, "application/json")
                push.forEach { (p, e) -> if (e == null) agreed.remove(p) else agreed[p] = e.hash }
                // Tidy: blobs the old manifest used that nothing uses now.
                val used = newEntries.values.map { it.hash }.toSet()
                entries.values.map { it.hash }.filter { it !in used }.toSet().forEach { h -> remote.blobs[h]?.let(api::delete) }
            }

            // Stage downloads; they're applied when Nota is next opened (see applyIncoming).
            val dir = inbox(ctx)
            pull.values.filterNotNull().forEach { h ->
                val f = File(dir, h)
                if (f.exists()) return@forEach
                val id = remote.blobs[h] ?: throw IOException("Drive is missing data for an item")
                val bytes = api.download(id)
                if (sha256(bytes) != h) throw IOException("Download was damaged")
                File(dir, "$h.tmp").apply { writeBytes(bytes); renameTo(f) }
            }
            update(ctx) {
                it.copy(
                    base = agreed, incoming = pull, incomingFrom = remote.manifest?.device?.takeIf { pull.isNotEmpty() },
                    lastSync = System.currentTimeMillis(), lastError = null, needsSignIn = false,
                    changedAt = it.changedAt.filterKeys { p -> p !in push && agreed[p] != local[p]?.hash },
                )
            }
        } catch (e: IOException) {
            update(ctx) { it.copy(lastError = if (e is DriveApi.Unauthorized) "Google sign-in expired" else e.message ?: "Sync failed") }
            throw e
        }
    }

    /** What one sync does: [push] = upload this device's version (or its deletion), [pull] = take Drive's. */
    internal data class Plan(val push: Set<String>, val pull: Map<String, String?>, val agreed: Map<String, String>)

    /**
     * Three-way comparison per item. [local]: path -> (hash, time changed here); [remote]: Drive's manifest entries;
     * [base]: hashes both sides had at the last sync. Both changed -> the newer change wins.
     */
    internal fun plan(
        local: Map<String, Pair<String, Long>>, remote: Map<String, Entry>, remoteUpdatedAt: Long,
        base: Map<String, String>, now: Long,
    ): Plan {
        val push = mutableSetOf<String>()
        val pull = mutableMapOf<String, String?>()
        val agreed = base.toMutableMap()
        for (path in (local.keys + remote.keys + base.keys).toSortedSet()) {
            val l = local[path]?.first
            val r = remote[path]?.hash
            val b = base[path]
            when {
                l == r -> if (l == null) agreed.remove(path) else agreed[path] = l
                r == b -> push += path
                l == b -> pull[path] = r
                else -> { // both changed: newer wins (a deletion counts as "now" here, or the manifest's time there)
                    val lt = local[path]?.second ?: now
                    val rt = remote[path]?.modified ?: remoteUpdatedAt
                    if (lt >= rt) push += path else pull[path] = r
                }
            }
        }
        return Plan(push, pull, agreed)
    }

    // ------------------------------------------------------------------ applying downloads

    fun hasIncoming(ctx: Context) = state(ctx).value.incoming.isNotEmpty()

    /** True when nothing is ringing or counting down in this process, so restarting Nota is harmless. */
    @Suppress("DEPRECATION")
    fun quietNow(ctx: Context): Boolean {
        val am = ctx.getSystemService(android.app.ActivityManager::class.java)
        return am.getRunningServices(50).none { it.service.packageName == ctx.packageName && it.started }
    }

    /**
     * Writes the staged downloads into Nota. Returns true if anything changed, after which Nota must restart
     * ([Backup.restartApp]) so every screen reloads. Items changed on this phone since are skipped (next sync sorts them out).
     */
    fun applyIncoming(ctx: Context): Boolean = synchronized(lock) {
        val s = state(ctx).value
        if (s.incoming.isEmpty()) return@synchronized false
        val local = snapshot(ctx)
        val dir = inbox(ctx)
        val ready = s.incoming.filter { (path, h) ->
            local[path]?.hash == s.base[path] && (h == null || File(dir, h).exists())
        }
        if (ready.isEmpty()) { update(ctx) { it.copy(incoming = emptyMap()) }; return@synchronized false }

        val touchesAlarms = ready.keys.any { it == FILES + "reminders.json" || it == FILES + "lists.json" }
        // Stop what the old data scheduled; it's re-armed from the new data on restart.
        if (touchesAlarms) runCatching { dev.ray.reminders.alarm.ReminderEngine.unscheduleAll(ctx) }

        ready.forEach { (path, h) ->
            val bytes = h?.let { File(dir, it).readBytes() }
            when {
                path.startsWith(FILES) -> {
                    val rel = path.removePrefix(FILES)
                    if (rel.contains("..")) return@forEach
                    val f = File(ctx.filesDir, rel)
                    if (bytes == null) f.delete()
                    else { f.parentFile?.mkdirs(); File(f.parentFile, f.name + ".tmp").apply { writeBytes(bytes); renameTo(f) } }
                }
                path.startsWith(PREFS) -> {
                    val name = path.removePrefix(PREFS).removeSuffix(".json")
                    if (name !in SYNCED_PREFS) return@forEach
                    val values = bytes?.let { json.decodeFromString<Map<String, Backup.Pref>>(String(it)) }.orEmpty()
                    Backup.writePrefs(ctx, name, values, SYNCED_PREFS[name])
                }
                path == VAULT_PATH -> {
                    if (bytes == null) Vault.reset(ctx) else Vault.adoptSynced(ctx, json.decodeFromString<SyncedVault>(String(bytes)))
                }
            }
        }
        if (touchesAlarms) Backup.markRestorePending(ctx)
        update(ctx) {
            it.copy(
                base = it.base.toMutableMap().apply { ready.forEach { (p, h) -> if (h == null) remove(p) else put(p, h) } },
                incoming = emptyMap(), incomingFrom = null,
            )
        }
        dir.listFiles()?.forEach { it.delete() }
        true
    }

    // ------------------------------------------------------------------ on / off

    fun markNeedsSignIn(ctx: Context) = update(ctx) { it.copy(needsSignIn = true) }

    /** Stops syncing on this phone. What's in Drive stays there. */
    fun turnOff(ctx: Context) {
        synchronized(lock) {
            update(ctx) { State() }
            inbox(ctx).listFiles()?.forEach { it.delete() }
        }
        SyncWorker.cancel(ctx)
    }
}
