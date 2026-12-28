package dev.ray.reminders.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * The few Google Drive REST (v3) calls sync needs, all inside Nota's hidden app folder ("appDataFolder").
 * That folder only exists for Nota's Google Cloud project: other apps (and the Drive website) can't read it,
 * but a future Nota desktop app in the same Cloud project can.
 *
 * Blocking calls: run them off the main thread.
 */
class DriveApi(private val token: String) {
    /** The access token was refused (expired or revoked). */
    class Unauthorized : IOException("Google sign-in expired")

    data class RemoteFile(val id: String, val name: String, val version: Long)

    private val json = Json { ignoreUnknownKeys = true }

    /** Every file in Nota's app folder. */
    fun list(): List<RemoteFile> {
        val out = mutableListOf<RemoteFile>()
        var page: String? = null
        do {
            val url = "$API/files?spaces=appDataFolder&pageSize=1000&fields=" + enc("nextPageToken,files(id,name,version)") +
                (page?.let { "&pageToken=" + enc(it) } ?: "")
            val body = json.parseToJsonElement(String(call("GET", url))).jsonObject
            body["files"]?.jsonArray?.forEach { f ->
                val o = f.jsonObject
                out += RemoteFile(o.str("id")!!, o.str("name").orEmpty(), o.str("version")?.toLongOrNull() ?: 0)
            }
            page = body.str("nextPageToken")
        } while (page != null)
        return out
    }

    fun version(id: String): Long =
        json.parseToJsonElement(String(call("GET", "$API/files/$id?fields=version"))).jsonObject.str("version")?.toLongOrNull() ?: 0

    fun download(id: String): ByteArray = call("GET", "$API/files/$id?alt=media")

    /** Creates a file in the app folder and returns its id. */
    fun create(name: String, bytes: ByteArray, mime: String = "application/octet-stream"): String {
        val boundary = "nota" + System.nanoTime()
        val meta = """{"name":${kotlinx.serialization.json.JsonPrimitive(name)},"parents":["appDataFolder"]}"""
        val body = ByteArrayOutputStream().apply {
            write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n".toByteArray())
            write("--$boundary\r\nContent-Type: $mime\r\n\r\n".toByteArray())
            write(bytes)
            write("\r\n--$boundary--\r\n".toByteArray())
        }.toByteArray()
        val res = call("POST", "$UPLOAD/files?uploadType=multipart&fields=id", body, "multipart/related; boundary=$boundary")
        return json.parseToJsonElement(String(res)).jsonObject.str("id") ?: throw IOException("Drive gave no file id")
    }

    /** Replaces a file's contents. */
    fun update(id: String, bytes: ByteArray, mime: String = "application/octet-stream") {
        call("PATCH", "$UPLOAD/files/$id?uploadType=media", bytes, mime)
    }

    fun delete(id: String) {
        runCatching { call("DELETE", "$API/files/$id") }
    }

    /** The Google account's email address, to show where Nota syncs to. */
    fun email(): String? = runCatching {
        json.parseToJsonElement(String(call("GET", "https://www.googleapis.com/oauth2/v3/userinfo"))).jsonObject.str("email")
    }.getOrNull()

    private fun call(method: String, url: String, body: ByteArray? = null, type: String? = null): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            // HttpURLConnection has no PATCH; Google accepts the override header.
            if (method == "PATCH") { c.requestMethod = "POST"; c.setRequestProperty("X-HTTP-Method-Override", "PATCH") }
            else c.requestMethod = method
            c.connectTimeout = 20_000
            c.readTimeout = 60_000
            c.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", type ?: "application/octet-stream")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            if (code == 401) throw Unauthorized()
            if (code !in 200..299) {
                val err = runCatching { c.errorStream?.use { String(it.readBytes()) } }.getOrNull().orEmpty()
                throw IOException("Drive $method failed ($code): ${err.take(300)}")
            }
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    companion object {
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
    }
}
