package dev.ray.reminders.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class VaultEntry(
    val id: Int,
    val name: String = "",
    val username: String = "",
    val password: String = "",
    val url: String = "",
    val notes: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
    val folderId: Int? = null,
    /** Position when arranged by hand (lower = higher up). */
    val order: Int = 0,
)

@Serializable
data class VaultFolder(val id: Int, val name: String)

/** The contents of a locked note (its placeholder in [NotesStore] holds only folder/pin/date). */
@Serializable
data class SecretNote(val id: Int, val title: String = "", val body: String = "")

/**
 * The vault as Google Drive sync carries it. [data] is passwords.vault (AES-GCM with the vault key).
 * Version 2: [key] is the vault key itself, so the copy is protected by the Google account (only Nota, signed in
 * to that account, can read its Drive folder); each device still asks for fingerprint / screen lock / emailed code.
 * Version 1 (old PIN vaults): [key] is the vault key sealed with PBKDF2-SHA256(PIN, [salt], 150000).
 * [keyId] names the vault key, so a device can tell a re-wrap from a different vault. All Base64.
 */
@Serializable
data class SyncedVault(val keyId: String, val salt: String, val key: String, val data: String, val v: Int = 1)

@Serializable
data class VaultData(
    val entries: List<VaultEntry> = emptyList(),
    val folders: List<VaultFolder> = emptyList(),
    val notes: List<SecretNote> = emptyList(),
)

/**
 * Encrypted password storage.
 *
 * Entries are encrypted (AES-GCM) with a random vault key. That key is stored two ways:
 *  - wrapped with a key derived from the 4-digit PIN (PBKDF2), and that blob is wrapped again with a
 *    hardware-backed Keystore key, so the file is useless off this phone;
 *  - optionally wrapped with a Keystore key that only unlocks after a strong biometric (fingerprint).
 * Wrong PINs are rate-limited. The vault key only lives in memory while unlocked.
 */
object Vault {
    sealed interface PinResult {
        data object Ok : PinResult
        data class Wrong(val attemptsLeft: Int) : PinResult
        data class LockedOut(val untilMillis: Long) : PinResult
    }

    private const val DEVICE_KEY = "nota_vault_device"
    private const val BIO_KEY = "nota_vault_bio"
    private const val FREE_TRIES = 5

    private var key: SecretKey? = null
    private val _data = MutableStateFlow<VaultData?>(null)
    /** Everything decrypted while unlocked; null while locked. */
    val data: StateFlow<VaultData?> = _data.asStateFlow()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("vault", Context.MODE_PRIVATE)
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "passwords.vault")

    fun isSetUp(ctx: Context) = prefs(ctx).contains("pin_wrapped") || prefs(ctx).contains("dev_wrapped")
    fun isUnlocked() = key != null
    fun biometricOn(ctx: Context) = prefs(ctx).contains("bio_wrapped")

    fun lock() {
        key = null
        _data.value = null
    }

    // ------------------------------------------------------------------ PIN

    /** First-time setup: makes a fresh vault key protected by [pin], and unlocks. */
    /**
     * First-time setup: makes a fresh vault key, kept wrapped by this phone's hardware key, and unlocks.
     * Opening it again takes the fingerprint / phone screen lock or a code emailed to the Google account (checked in the UI).
     */
    fun setUp(ctx: Context) {
        val k: SecretKey = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
        prefs(ctx).edit().clear().putString("key_id", newKeyId()).apply()
        storeDevice(ctx, k)
        key = k
        save(ctx, VaultData())
    }

    /** Vault from before emailed codes: still opened with the 4-digit PIN until its next unlock moves it over. */
    fun usesPin(ctx: Context) = prefs(ctx).contains("pin_wrapped") && !prefs(ctx).contains("dev_wrapped")

    /** Keeps the vault key wrapped only by this phone's hardware key, and drops the old PIN wrapping. */
    private fun storeDevice(ctx: Context, k: SecretKey) {
        prefs(ctx).edit().putString("dev_wrapped", b64(seal(deviceKey(), k.encoded)))
            .remove("pin_salt").remove("pin_wrapped").remove("fails").remove("locked_until").apply()
    }

    /** Opens the vault once the person has proved it's them (fingerprint, phone screen lock or emailed code). */
    fun unlockVerified(ctx: Context): Boolean {
        val wrapped = prefs(ctx).getString("dev_wrapped", null) ?: return false
        val raw = runCatching { open(deviceKey(), unb64(wrapped)) }.getOrNull() ?: return false
        openWith(ctx, SecretKeySpec(raw, "AES"))
        return true
    }

    /** Fills a freshly set-up vault with imported data (see [Backup]). */
    fun restore(ctx: Context, data: VaultData) = save(ctx, data)

    fun changePin(ctx: Context, pin: String) {
        storePin(ctx, key ?: return, pin)
    }

    private fun storePin(ctx: Context, k: SecretKey, pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val inner = seal(pinKey(pin, salt), k.encoded)
        val outer = seal(deviceKey(), inner)
        prefs(ctx).edit().putString("pin_salt", b64(salt)).putString("pin_wrapped", b64(outer))
            .putInt("fails", 0).putLong("locked_until", 0).apply()
    }

    fun lockedUntil(ctx: Context): Long = prefs(ctx).getLong("locked_until", 0)

    /** Slow on purpose (key stretching): call off the main thread. */
    fun unlockWithPin(ctx: Context, pin: String): PinResult {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        if (lockedUntil(ctx) > now) return PinResult.LockedOut(lockedUntil(ctx))
        val salt = unb64(p.getString("pin_salt", null) ?: return PinResult.Wrong(0))
        val outer = unb64(p.getString("pin_wrapped", null) ?: return PinResult.Wrong(0))
        val raw = runCatching { open(pinKey(pin, salt), open(deviceKey(), outer)) }.getOrNull()
        if (raw == null) {
            val fails = p.getInt("fails", 0) + 1
            p.edit().putInt("fails", fails).apply()
            if (fails >= FREE_TRIES) {
                // 30 s, then doubling each further miss, up to an hour.
                val wait = (30_000L shl (fails - FREE_TRIES).coerceAtMost(7)).coerceAtMost(3_600_000L)
                p.edit().putLong("locked_until", now + wait).apply()
                return PinResult.LockedOut(now + wait)
            }
            return PinResult.Wrong(FREE_TRIES - fails)
        }
        p.edit().putInt("fails", 0).putLong("locked_until", 0).apply()
        openWith(ctx, SecretKeySpec(raw, "AES"))
        return PinResult.Ok
    }

    // ------------------------------------------------------------------ biometrics

    /** A cipher ready to wrap the vault key; hand it to the fingerprint prompt, then call [finishBiometricSetup]. */
    fun biometricSetupCipher(): Cipher {
        val ks = keyStore()
        ks.deleteEntry(BIO_KEY)
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(BIO_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                // Fingerprint, or the phone's own screen lock (PIN/pattern/password) when the fingerprint fails.
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .setInvalidatedByBiometricEnrollment(true)
                .build(),
        )
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, gen.generateKey()) }
    }

    fun finishBiometricSetup(ctx: Context, cipher: Cipher) {
        val k = key ?: return
        val blob = cipher.iv + cipher.doFinal(k.encoded)
        prefs(ctx).edit().putString("bio_wrapped", b64(blob)).putInt("bio_v", 2).apply()
    }

    /** Fingerprint unlock set up before the screen-lock fallback existed (its key only accepts a fingerprint). */
    fun biometricOnlyFinger(ctx: Context) = biometricOn(ctx) && prefs(ctx).getInt("bio_v", 1) < 2

    fun turnOffBiometric(ctx: Context) {
        prefs(ctx).edit().remove("bio_wrapped").remove("bio_v").apply()
        runCatching { keyStore().deleteEntry(BIO_KEY) }
    }

    /**
     * A cipher ready to unwrap the vault key after a fingerprint, or null if fingerprint unlock is off
     * or was invalidated (e.g. a new fingerprint was added; the PIN still works and can re-enable it).
     */
    fun biometricUnlockCipher(ctx: Context): Cipher? {
        val blob = unb64(prefs(ctx).getString("bio_wrapped", null) ?: return null)
        return try {
            val k = keyStore().getKey(BIO_KEY, null) as? SecretKey ?: run { turnOffBiometric(ctx); return null }
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob, 0, 12)) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            turnOffBiometric(ctx)
            null
        }
    }

    fun finishBiometricUnlock(ctx: Context, cipher: Cipher): Boolean {
        val blob = unb64(prefs(ctx).getString("bio_wrapped", null) ?: return false)
        val raw = runCatching { cipher.doFinal(blob, 12, blob.size - 12) }.getOrNull() ?: return false
        prefs(ctx).edit().putInt("fails", 0).putLong("locked_until", 0).apply()
        openWith(ctx, SecretKeySpec(raw, "AES"))
        return true
    }

    // ------------------------------------------------------------------ entries

    fun upsert(ctx: Context, entry: VaultEntry) {
        val d = _data.value ?: return
        val list = d.entries
        save(ctx, d.copy(entries = if (list.any { it.id == entry.id }) list.map { if (it.id == entry.id) entry else it }
            else list + entry.copy(order = (list.minOfOrNull { it.order } ?: 0) - 1)))
    }

    /** Saves a hand-arranged order: [ids] top to bottom. */
    fun arrange(ctx: Context, ids: List<Int>) {
        val d = _data.value ?: return
        val pos = ids.withIndex().associate { it.value to it.index }
        save(ctx, d.copy(entries = d.entries.map { e -> pos[e.id]?.let { e.copy(order = it) } ?: e }))
    }

    /** Moves passwords into a folder (null = out of any folder). */
    fun move(ctx: Context, ids: Set<Int>, folderId: Int?) {
        val d = _data.value ?: return
        val top = (d.entries.filter { it.folderId == folderId }.minOfOrNull { it.order } ?: 0) - 1
        save(ctx, d.copy(entries = d.entries.map { if (it.id in ids && it.folderId != folderId) it.copy(folderId = folderId, order = top) else it }))
    }

    fun delete(ctx: Context, ids: Set<Int>) {
        val d = _data.value ?: return
        save(ctx, d.copy(entries = d.entries.filterNot { it.id in ids }))
    }

    fun newId() = ((_data.value?.entries ?: emptyList()).maxOfOrNull { it.id } ?: 0) + 1

    // Password folders.
    fun addFolder(ctx: Context, name: String): Int? {
        val d = _data.value ?: return null
        val id = (d.folders.maxOfOrNull { it.id } ?: 0) + 1
        save(ctx, d.copy(folders = d.folders + VaultFolder(id, name)))
        return id
    }

    fun renameFolder(ctx: Context, id: Int, name: String) {
        val d = _data.value ?: return
        save(ctx, d.copy(folders = d.folders.map { if (it.id == id) it.copy(name = name) else it }))
    }

    /** Removes the folder; its passwords stay, just without a folder. */
    fun deleteFolder(ctx: Context, id: Int) {
        val d = _data.value ?: return
        save(ctx, d.copy(folders = d.folders.filterNot { it.id == id }, entries = d.entries.map { if (it.folderId == id) it.copy(folderId = null) else it }))
    }

    // Locked note contents.
    fun secretNote(id: Int): SecretNote? = _data.value?.notes?.firstOrNull { it.id == id }

    fun putSecretNote(ctx: Context, note: SecretNote) {
        val d = _data.value ?: return
        save(ctx, d.copy(notes = d.notes.filterNot { it.id == note.id } + note))
    }

    fun removeSecretNotes(ctx: Context, ids: Set<Int>) {
        val d = _data.value ?: return
        if (d.notes.none { it.id in ids }) return
        save(ctx, d.copy(notes = d.notes.filterNot { it.id in ids }))
    }

    // ------------------------------------------------------------------ Google Drive sync

    private fun newKeyId() = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun keyId(ctx: Context): String =
        prefs(ctx).getString("key_id", null) ?: newKeyId().also { prefs(ctx).edit().putString("key_id", it).apply() }

    /**
     * The vault in a form another device can open with the PIN (no unlock needed: only this phone's
     * hardware wrapping is taken off). Null when there's no vault.
     */
    fun synced(ctx: Context): SyncedVault? {
        val p = prefs(ctx)
        p.getString("dev_wrapped", null)?.let { dev ->
            val f = file(ctx)
            val raw = open(deviceKey(), unb64(dev))
            return SyncedVault(keyId(ctx), "", b64(raw), if (f.exists()) b64(f.readBytes()) else "", v = 2)
        }
        val salt = p.getString("pin_salt", null) ?: return null
        val outer = unb64(p.getString("pin_wrapped", null) ?: return null)
        val inner = open(deviceKey(), outer)
        val f = file(ctx)
        val data = if (f.exists()) f.readBytes() else ByteArray(0)
        return SyncedVault(keyId(ctx), salt, b64(inner), b64(data))
    }

    /**
     * Takes the vault (and its PIN) from another device. If it's a different vault, not just a new PIN,
     * fingerprint unlock is turned off, since it guarded the old key.
     */
    fun adoptSynced(ctx: Context, v: SyncedVault) {
        lock()
        val p = prefs(ctx)
        val sameKey = p.getString("key_id", null) == v.keyId
        val f = file(ctx)
        val data = unb64(v.data)
        if (data.isEmpty()) f.delete() else File(f.parentFile, f.name + ".tmp").apply { writeBytes(data); renameTo(f) }
        val ed = p.edit().putString("key_id", v.keyId)
        if (v.v >= 2) ed.putString("dev_wrapped", b64(seal(deviceKey(), unb64(v.key))))
            .remove("pin_salt").remove("pin_wrapped").remove("fails").remove("locked_until")
        else ed.remove("dev_wrapped").putString("pin_salt", v.salt)
            .putString("pin_wrapped", b64(seal(deviceKey(), unb64(v.key)))).putInt("fails", 0).putLong("locked_until", 0)
        if (!sameKey) {
            ed.remove("bio_wrapped").remove("bio_v")
            runCatching { keyStore().deleteEntry(BIO_KEY) }
        }
        ed.commit()
    }

    /** Forgot the PIN: wipe everything and start over. */
    fun reset(ctx: Context) {
        lock()
        file(ctx).delete()
        prefs(ctx).edit().clear().apply()
        runCatching { keyStore().deleteEntry(BIO_KEY) }
    }

    private fun openWith(ctx: Context, k: SecretKey) {
        val f = file(ctx)
        val data = if (f.exists()) {
            val text = String(open(k, f.readBytes()), Charsets.UTF_8)
            // Older vaults were just a list of passwords.
            if (text.trimStart().startsWith("[")) VaultData(entries = ReminderStore.json.decodeFromString<List<VaultEntry>>(text))
            else ReminderStore.json.decodeFromString<VaultData>(text)
        } else VaultData()
        key = k
        _data.value = data
        // Older vaults (PIN-wrapped) move to the new scheme on their first unlock.
        if (!prefs(ctx).contains("dev_wrapped")) storeDevice(ctx, k)
    }

    private fun save(ctx: Context, data: VaultData) {
        val k = key ?: return
        val f = file(ctx)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(seal(k, ReminderStore.json.encodeToString(data).toByteArray(Charsets.UTF_8)))
        tmp.renameTo(f)
        _data.value = data
    }

    // ------------------------------------------------------------------ crypto helpers

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** Hardware-backed key that never leaves this phone (no fingerprint needed). */
    private fun deviceKey(): SecretKey {
        (keyStore().getKey(DEVICE_KEY, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(DEVICE_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun pinKey(pin: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 150_000, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }

    /** iv (12 bytes) + AES-GCM ciphertext. */
    private fun seal(k: SecretKey, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        if (k is SecretKeySpec) {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            c.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, iv))
        } else {
            c.init(Cipher.ENCRYPT_MODE, k) // Keystore keys pick their own IV
        }
        return c.iv + c.doFinal(data)
    }

    private fun open(k: SecretKey, blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob, 0, 12))
        return c.doFinal(blob, 12, blob.size - 12)
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    /** Random password: letters, digits and symbols. */
    fun generatePassword(length: Int = 16): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#\$%^&*-_=+?"
        val r = SecureRandom()
        return (1..length).map { chars[r.nextInt(chars.length)] }.joinToString("")
    }
}
