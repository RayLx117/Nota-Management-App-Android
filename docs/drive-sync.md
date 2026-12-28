# Google Drive sync

Nota (Android) keeps a copy of its data in the user's Google Drive and syncs it between devices.
This page is for setting it up and for building another Nota (for example a desktop app) that reads the same data.

## One-time Google setup

Google only lets an app use Drive if the app is registered in a Google Cloud project. It's free.

1. Go to <https://console.cloud.google.com/>, sign in with the Google account Nota should sync to, and create a project (any name, e.g. "Nota").
2. **APIs & Services → Library**: enable **Google Drive API** and **Gmail API** (Gmail sends the code that opens Passwords when the fingerprint doesn't work).
3. **Google Auth Platform** (APIs & Services → OAuth consent screen): press **Get started**.
   App name "Nota", your email as support and contact email, audience **External**.
4. **Data Access → Add or remove scopes**: add `.../auth/drive.appdata`, `.../auth/userinfo.email` and `.../auth/gmail.send`. Save.
5. **Audience**: press **Publish app** (status "In production").
   In "Testing" status Google withdraws access after 7 days, so sync would keep asking to sign in again.
   For a personal app no Google review is needed. Because `gmail.send` is a "sensitive" scope, Google shows an "unverified app" notice the first time a code is emailed: choose Advanced → Go to Nota.
6. **Clients → Create client**: type **Android**, package name `dev.ray.reminders`,
   SHA-1 certificate fingerprint of the key that signs Nota (the CI build log prints it under "Set up signing key").

No client ID or secret goes into the app: Google recognises Nota by package name + signing certificate.
That is why every build must be signed with the same key (repository secret `NOTA_KEYSTORE_B64`).
The secret has been in place since Build 141; every release from then on is signed with the key whose SHA-1 is
`1F:69:6B:D7:A3:B2:5F:CA:F0:B2:E1:44:9A:8B:C8:A7:60:A3:86:C0`.

## Where the data lives

Everything is in Drive's **app data folder** (`spaces=appDataFolder`, scope `drive.appdata`). It's hidden from the Drive
website and from other apps; only clients of the same Google Cloud project can read it. A desktop Nota should use a
"Desktop app" OAuth client in the **same** project, so it sees the same folder; a browser version uses a
"Web application" client in the same project (Google Identity Services in JavaScript, same `drive.appdata` scope).
Files in this folder count against the account's normal Drive storage.
(Drive website → Settings → Manage apps shows how much space it uses, and can delete it.)

Files:

- `nota-manifest.json` – the index (below).
- `blob-<sha256>` – the bytes of one item, named by the SHA-256 (lower-case hex) of its contents. Identical contents are stored once.

### Manifest (format 1)

```json
{
  "format": 1,
  "app": "Nota",
  "updatedAt": 1766880000000,
  "device": "Samsung SM-S916B",
  "entries": {
    "files/reminders.json": { "hash": "…", "size": 1234, "modified": 1766880000000, "device": "Samsung SM-S916B" }
  }
}
```

Times are Unix milliseconds. Entry paths:

| Path | What it is |
| --- | --- |
| `files/<path>` | A file from the Android app's files folder: `reminders.json` (reminders and alarms), `lists.json`, `notes.json`, `note_folders.json`, `images/*.jpg`, `sounds/*`, … Any new file the app adds syncs automatically. |
| `prefs/theme.json`, `prefs/sounds.json`, `prefs/timer.json` | Settings, as `{ "key": { "type": "s|i|l|b|f|set", "value": "…", "set": [ … ] } }`. From `timer` only `presets` (saved timers) and `vibrateOnly`. |
| `vault.json` | The password vault, still encrypted (below). |

Note: list and note items refer to pictures by their absolute Android path (`/data/user/0/dev.ray.reminders/files/images/x.jpg`).
Another app should map the part after `files/` to its own copy.

### Vault

`vault.json` is `{ "keyId", "salt", "key", "data", "v" }`, `salt`/`key`/`data` Base64.

- `v` 2 (current): `key` is the vault key itself. The copy is protected by the Google account: only Nota signed in to it can read the app folder.
  Each device still asks for its own proof before showing passwords (Android: fingerprint / phone screen lock, or a 6-digit code emailed to the account through Gmail).
- `v` 1 (old 4-digit-PIN vaults): `vaultKey = AES-256-GCM-open(PBKDF2-HMAC-SHA256(PIN, salt, 150000 iterations, 256 bits), key)`
- `vault = AES-256-GCM-open(vaultKey, data)` → JSON `{ "entries": [...], "folders": [...], "notes": [...] }` (see `VaultData` in `data/Vault.kt`)
- Sealed blobs are `iv (12 bytes) || ciphertext+tag (128-bit tag)`.
- `keyId` names the vault key: a different `keyId` means a different vault, not just a new PIN.

## How a sync works

Each device remembers the hash of every item as of its last sync (the "base"). Per item:

- changed only here → upload the blob, then rewrite the manifest;
- changed only in Drive → download it (Android stages it and applies it the next time Nota is opened, then restarts);
- changed on both → the newer change wins (`modified`).

Before rewriting the manifest, a device checks the manifest's Drive `version` hasn't moved since it read it; if it has, it gives up and tries again later.
After a successful write, blobs the old manifest used that nothing uses any more are deleted.

On Android, sync runs about 10 seconds after leaving the app and every 3 hours (WorkManager), and from Settings → Google Drive sync.
