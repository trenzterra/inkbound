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

    /**
     * The app folder's item id. Fetching the special folder first makes OneDrive create it if it
     * doesn't exist yet; addressing it by id afterwards avoids quirks where the folder has a
     * different name than expected (e.g. "Graph"), which break name-based paths with a 404.
     */
    fun appFolderId(): String {
        val r = Http.request("GET", "$graphBase/me/drive/special/approot?\$select=id,name", auth())
        if (!r.ok) throw Http.HttpError(r.code, r.body, "Opening the OnyxNotes folder in OneDrive")
        return r.json().getString("id").also { prefs.edit().putString("folder_id", it).putString("folder_name", r.json().optString("name")).apply() }
    }

    override val folderDescription get() =
        prefs.getString("folder_name", null)?.let { "Apps/$it in your OneDrive" } ?: "the Apps folder in your OneDrive"

    override fun onConnected() { runCatching { appFolderId() } }

    override fun upload(file: java.io.File, name: String, progress: (Long, Long) -> Unit) {
        val folder = appFolderId()
        val item = "$graphBase/me/drive/items/$folder:/$name:"
        val total = file.length()
        if (total <= 4L * 1024 * 1024) {
            val r = retrying { Http.request("PUT", "$item/content", auth() + ("Content-Type" to "application/zip"), file.readBytes()) }
            if (!r.ok) throw Http.HttpError(r.code, r.body, "Uploading to OneDrive")
            progress(total, total)
            return
        }
        // Large files: an upload session, sent in chunks (no auth header on the session URL).
        // If OneDrive loses the session part-way ("Item not found"), start again once.
        var attempt = 0
        while (true) {
            try {
                uploadInSession(file, item, total, progress)
                return
            } catch (e: Http.HttpError) {
                if (e.code != 404 || attempt++ >= 1) throw e
            }
        }
    }

    private fun uploadInSession(file: java.io.File, item: String, total: Long, progress: (Long, Long) -> Unit) {
        val s = Http.request("POST", "$item/createUploadSession", auth() + ("Content-Type" to "application/json"),
            JSONObject().put("item", JSONObject().put("@microsoft.graph.conflictBehavior", "replace")).toString().toByteArray())
        if (!s.ok) throw Http.HttpError(s.code, s.body, "Starting the OneDrive upload")
        val uploadUrl = s.json().getString("uploadUrl")
        val chunks = ((total + CHUNK - 1) / CHUNK).toInt()
        var offset = 0L
        var n = 0
        while (offset < total) {
            val len = minOf(CHUNK.toLong(), total - offset).toInt()
            val chunk = readChunk(file, offset, len)
            val r = retrying {
                Http.request("PUT", uploadUrl, mapOf("Content-Range" to "bytes $offset-${offset + len - 1}/$total"), chunk)
            }
            n++
            if (r.code !in listOf(200, 201, 202)) throw Http.HttpError(r.code, r.body, "Uploading part $n of $chunks to OneDrive")
            offset += len
            progress(offset, total)
        }
    }

    override fun prune(keep: Int) {
        val folder = prefs.getString("folder_id", null) ?: appFolderId()
        val r = Http.request("GET", "$graphBase/me/drive/items/$folder/children?\$top=200&\$select=id,name", auth())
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
