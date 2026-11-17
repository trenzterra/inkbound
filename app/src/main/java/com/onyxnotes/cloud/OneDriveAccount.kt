package com.onyxnotes.cloud

import android.content.Context
import org.json.JSONObject
import java.net.URLEncoder

/**
 * OneDrive (personal Microsoft accounts) via Microsoft Graph. Backups go to a folder you choose
 * (default: "OnyxNotes Backups" at the top of your OneDrive). The folder is remembered by its id,
 * so renaming or moving it in OneDrive doesn't break anything.
 */
class OneDriveAccount(context: Context) : CloudAccount(context) {
    override val id = "onedrive"
    override val displayName = "OneDrive"
    override val deviceCodeUrl get() = "$loginBase/consumers/oauth2/v2.0/devicecode"
    override val tokenUrl get() = "$loginBase/consumers/oauth2/v2.0/token"
    /** Files.ReadWrite lets you pick any folder (the app-folder-only permission caused 404s on some accounts). */
    override val scope = "Files.ReadWrite offline_access"
    override val clientId get() = CloudSetup.oneDriveClientId(context)

    override val folderDescription get() = "“${prefs.getString("folder_path", null) ?: DEFAULT_FOLDER}” in your OneDrive"

    class Folder(val id: String, val name: String)

    override fun onConnected() { runCatching { folderId() } }

    /** The chosen backup folder's id; falls back to (and creates) "OnyxNotes Backups" at the top. */
    fun folderId(): String {
        prefs.getString("folder_id", null)?.let { id ->
            val r = Http.request("GET", "$graphBase/me/drive/items/$id?\$select=id,name,deleted", auth())
            if (r.ok && !r.json().has("deleted")) return id
            if (r.code != 404) throw Http.HttpError(r.code, r.body, "Opening the backup folder in OneDrive")
        }
        // Default folder, found by path or created.
        val path = URLEncoder.encode(DEFAULT_FOLDER, "UTF-8").replace("+", "%20")
        val found = Http.request("GET", "$graphBase/me/drive/root:/$path?\$select=id,name", auth())
        val id = if (found.ok) found.json().getString("id") else {
            if (found.code != 404) throw Http.HttpError(found.code, found.body, "Opening the backup folder in OneDrive")
            createFolder(rootId(), DEFAULT_FOLDER).id
        }
        setFolder(id, DEFAULT_FOLDER)
        return id
    }

    fun setFolder(id: String, path: String) {
        val changed = prefs.getString("folder_id", null) != id
        prefs.edit().putString("folder_id", id).putString("folder_path", path).apply {
            // A new folder starts fresh: upload the backup and all PDFs there.
            if (changed) remove("pdf_state").remove("uploaded_stamp").remove("pdf_stamp")
        }.apply()
    }

    /** 403 here means the connection only has the old, app-folder-only access. */
    private fun denied(r: Http.Response): Nothing {
        markNeedsReconnect()
        throw IllegalStateException("OneDrive refused access to your folders. This connection was made with an older version of OnyxNotes " +
            "that could only use its own app folder. Tap “Connect again…” on the backup screen and approve access to your files.")
    }

    fun rootId(): String {
        val r = Http.request("GET", "$graphBase/me/drive/root?\$select=id", auth())
        if (r.code == 403) denied(r)
        if (!r.ok) throw Http.HttpError(r.code, r.body, "Opening your OneDrive")
        return r.json().getString("id")
    }

    /** Sub-folders of [parentId], sorted by name. */
    fun listFolders(parentId: String): List<Folder> {
        val out = ArrayList<Folder>()
        var url: String? = "$graphBase/me/drive/items/$parentId/children?\$top=200&\$select=id,name,folder"
        while (url != null && out.size < 2000) {
            val r = Http.request("GET", url, auth())
            if (r.code == 403) denied(r)
            if (!r.ok) throw Http.HttpError(r.code, r.body, "Listing OneDrive folders")
            val j = r.json()
            val items = j.getJSONArray("value")
            for (i in 0 until items.length()) items.getJSONObject(i).let { if (it.has("folder")) out += Folder(it.getString("id"), it.getString("name")) }
            url = j.optString("@odata.nextLink").ifEmpty { null }
        }
        return out.sortedBy { it.name.lowercase() }
    }

    fun createFolder(parentId: String, name: String): Folder {
        val r = Http.request("POST", "$graphBase/me/drive/items/$parentId/children", auth() + ("Content-Type" to "application/json"),
            JSONObject().put("name", name).put("folder", JSONObject()).put("@microsoft.graph.conflictBehavior", "rename").toString().toByteArray())
        if (r.code == 403) denied(r)
        if (!r.ok) throw Http.HttpError(r.code, r.body, "Creating a OneDrive folder")
        return r.json().let { Folder(it.getString("id"), it.getString("name")) }
    }

    private fun enc(segment: String) = URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    override fun uploadFile(file: java.io.File, folderPath: List<String>, name: String, mime: String, progress: (Long, Long) -> Unit): String {
        // Path-based upload: OneDrive creates missing sub-folders and replaces an existing file
        // at the same path (keeping its id and version history).
        val path = (folderPath + name).joinToString("/") { enc(it) }
        val item = "$graphBase/me/drive/items/${folderId()}:/$path:"
        val total = file.length()
        if (total <= 4L * 1024 * 1024) {
            val r = retrying { Http.request("PUT", "$item/content", auth() + ("Content-Type" to mime), file.readBytes()) }
            if (!r.ok) throw Http.HttpError(r.code, r.body, "Uploading to OneDrive")
            progress(total, total)
            return r.json().optString("id")
        }
        // Large files: an upload session, sent in chunks (no auth header on the session URL).
        // If OneDrive loses the session part-way ("Item not found"), start again once.
        var attempt = 0
        while (true) {
            try {
                return uploadInSession(file, item, total, progress)
            } catch (e: Http.HttpError) {
                if (e.code != 404 || attempt++ >= 1) throw e
            }
        }
    }

    override fun deleteRemote(fileId: String) {
        if (fileId.isEmpty()) return
        val d = Http.request("DELETE", "$graphBase/me/drive/items/$fileId", auth())
        if (!d.ok && d.code != 404) throw Http.HttpError(d.code, d.body, "Removing an old file from OneDrive")
    }

    private fun uploadInSession(file: java.io.File, item: String, total: Long, progress: (Long, Long) -> Unit): String {
        val s = Http.request("POST", "$item/createUploadSession", auth() + ("Content-Type" to "application/json"),
            JSONObject().put("item", JSONObject().put("@microsoft.graph.conflictBehavior", "replace")).toString().toByteArray())
        if (!s.ok) throw Http.HttpError(s.code, s.body, "Starting the OneDrive upload")
        val uploadUrl = s.json().getString("uploadUrl")
        val chunks = ((total + CHUNK - 1) / CHUNK).toInt()
        var offset = 0L
        var n = 0
        var last: Http.Response? = null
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
            last = r
        }
        return last?.json()?.optString("id").orEmpty()
    }

    override fun prune(keep: Int) {
        val r = Http.request("GET", "$graphBase/me/drive/items/${folderId()}/children?\$top=200&\$select=id,name", auth())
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
        const val DEFAULT_FOLDER = "OnyxNotes Backups"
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
