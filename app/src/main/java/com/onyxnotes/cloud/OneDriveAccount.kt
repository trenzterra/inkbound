package com.onyxnotes.cloud

import android.content.Context
import org.json.JSONObject

/**
 * OneDrive (personal Microsoft accounts) via Microsoft Graph. Backups go to OnyxNotes's own app
 * folder ("Apps/<your app registration's name>"), the only part of your OneDrive it can access
 * (permission Files.ReadWrite.AppFolder).
 */
class OneDriveAccount(context: Context) : CloudAccount(context) {
    override val id = "onedrive"
    override val displayName = "OneDrive"
    override val deviceCodeUrl get() = "$loginBase/consumers/oauth2/v2.0/devicecode"
    override val tokenUrl get() = "$loginBase/consumers/oauth2/v2.0/token"
    override val scope = "Files.ReadWrite.AppFolder offline_access"
    override val clientId get() = CloudSetup.oneDriveClientId(context)
    override val folderDescription = "the Apps folder in your OneDrive"

    private val approot get() = "$graphBase/me/drive/special/approot"

    override fun upload(file: java.io.File, name: String, progress: (Long, Long) -> Unit) {
        val total = file.length()
        if (total <= 4L * 1024 * 1024) {
            val r = Http.request("PUT", "$approot:/$name:/content", auth() + ("Content-Type" to "application/zip"), file.readBytes())
            if (!r.ok) throw Http.HttpError(r.code, r.body, "Uploading to OneDrive")
            progress(total, total)
            return
        }
        // Large files: an upload session, sent in chunks (no auth header on the session URL).
        val s = Http.request("POST", "$approot:/$name:/createUploadSession", auth() + ("Content-Type" to "application/json"),
            JSONObject().put("item", JSONObject().put("@microsoft.graph.conflictBehavior", "replace")).toString().toByteArray())
        if (!s.ok) throw Http.HttpError(s.code, s.body, "Starting OneDrive upload")
        val uploadUrl = s.json().getString("uploadUrl")
        var offset = 0L
        while (offset < total) {
            val len = minOf(CHUNK.toLong(), total - offset).toInt()
            val chunk = readChunk(file, offset, len)
            val r = retrying {
                Http.request("PUT", uploadUrl, mapOf("Content-Range" to "bytes $offset-${offset + len - 1}/$total"), chunk)
            }
            if (r.code !in listOf(200, 201, 202)) throw Http.HttpError(r.code, r.body, "Uploading to OneDrive")
            offset += len
            progress(offset, total)
        }
    }

    override fun prune(keep: Int) {
        val r = Http.request("GET", "$approot/children?\$top=200&\$select=id,name", auth())
        if (!r.ok) throw Http.HttpError(r.code, r.body, "Listing OneDrive backups")
        val items = r.json().getJSONArray("value")
        val backups = (0 until items.length()).map { items.getJSONObject(it) }
            .filter { it.getString("name").let { n -> n.startsWith("OnyxNotes-backup") && n.contains(".onyxnotes") } }
            .sortedByDescending { it.getString("name") } // names carry the date and time
        for (old in backups.drop(keep)) {
            val d = Http.request("DELETE", "$graphBase/me/drive/items/${old.getString("id")}", auth())
            if (!d.ok && d.code != 404) throw Http.HttpError(d.code, d.body, "Removing an old OneDrive backup")
        }
    }

    companion object {
        /** Overridable for tests. */
        var loginBase = "https://login.microsoftonline.com"
        var graphBase = "https://graph.microsoft.com/v1.0"
    }
}

/** Pause before retrying a failed chunk (multiplied by the attempt number). Shortened in tests. */
internal var retryDelayMs = 2000L

/** Runs [call] up to 3 times on network errors or server hiccups (5xx / 429). */
internal fun retrying(call: () -> Http.Response): Http.Response {
    var last: Throwable? = null
    repeat(3) { attempt ->
        try {
            val r = call()
            if (r.code < 500 && r.code != 429) return r
            last = Http.HttpError(r.code, r.body, "Upload")
        } catch (e: java.io.IOException) {
            last = e
        }
        Thread.sleep(retryDelayMs * (attempt + 1))
    }
    throw last ?: java.io.IOException("Upload failed")
}
