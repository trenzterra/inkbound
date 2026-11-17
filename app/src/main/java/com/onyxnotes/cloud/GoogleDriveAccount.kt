package com.onyxnotes.cloud

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Google Drive via the Drive API. Backups go to an "OnyxNotes Backups" folder the app creates
 * (you can move or rename it in Drive). Permission drive.file: OnyxNotes can only see files it
 * created itself, never the rest of your Drive.
 */
class GoogleDriveAccount(context: Context) : CloudAccount(context) {
    override val id = "gdrive"
    override val displayName = "Google Drive"
    override val deviceCodeUrl get() = "$oauthBase/device/code"
    override val tokenUrl get() = "$oauthBase/token"
    override val scope = "https://www.googleapis.com/auth/drive.file"
    override val clientId get() = CloudSetup.googleClientId(context)
    override val clientSecret get() = CloudSetup.googleClientSecret(context)
    override val folderDescription get() = "“${prefs.getString("folder_name", null) ?: FOLDER_NAME}” in your Google Drive"

    override fun onConnected() { runCatching { folderId() } }

    /** The backup folder's id, creating the folder if it's missing or was deleted. */
    fun folderId(): String {
        prefs.getString("folder_id", null)?.let { id ->
            val r = Http.request("GET", "$driveBase/files/$id?fields=id,trashed", auth())
            if (r.ok && !r.json().optBoolean("trashed")) return id
        }
        return useNewFolder(prefs.getString("folder_name", null) ?: FOLDER_NAME)
    }

    /**
     * Creates a folder called [name] at the top of your Drive and uses it from now on. (Google only
     * lets OnyxNotes see folders it created; move this one anywhere in Drive and OnyxNotes follows it.)
     */
    fun useNewFolder(name: String): String {
        val r = Http.request("POST", "$driveBase/files?fields=id", auth() + ("Content-Type" to "application/json; charset=UTF-8"),
            JSONObject().put("name", name).put("mimeType", "application/vnd.google-apps.folder").toString().toByteArray())
        if (!r.ok) throw Http.HttpError(r.code, r.body, "Creating the Google Drive folder")
        return r.json().getString("id").also { prefs.edit().putString("folder_id", it).putString("folder_name", name).apply() }
    }

    override fun upload(file: java.io.File, name: String, progress: (Long, Long) -> Unit) {
        val total = file.length()
        val meta = JSONObject().put("name", name).put("parents", JSONArray().put(folderId())).toString().toByteArray()
        val start = Http.request("POST", "$uploadBase/files?uploadType=resumable&fields=id", auth() + mapOf(
            "Content-Type" to "application/json; charset=UTF-8",
            "X-Upload-Content-Type" to "application/zip",
            "X-Upload-Content-Length" to total.toString(),
        ), meta)
        if (!start.ok) throw Http.HttpError(start.code, start.body, "Starting Google Drive upload")
        val session = start.header("Location") ?: throw IllegalStateException("Google Drive didn't return an upload address")
        var offset = 0L
        while (offset < total) {
            val len = minOf(CHUNK.toLong(), total - offset).toInt()
            val chunk = readChunk(file, offset, len)
            val r = retrying {
                Http.request("PUT", session, mapOf("Content-Range" to "bytes $offset-${offset + len - 1}/$total"), chunk)
            }
            val last = offset + len == total
            if (!(r.code == 308 && !last) && !(r.ok && last)) throw Http.HttpError(r.code, r.body, "Uploading to Google Drive")
            offset += len
            progress(offset, total)
        }
    }

    override fun prune(keep: Int) {
        val q = URLEncoder.encode("'${folderId()}' in parents and trashed=false", "UTF-8")
        val r = Http.request("GET", "$driveBase/files?q=$q&orderBy=createdTime%20desc&pageSize=200&fields=files(id,name)", auth())
        if (!r.ok) throw Http.HttpError(r.code, r.body, "Listing Google Drive backups")
        val files = r.json().getJSONArray("files")
        val backups = (0 until files.length()).map { files.getJSONObject(it) }
            .filter { it.getString("name").let { n -> n.startsWith("OnyxNotes-backup") && n.contains(".onyxnotes") } }
            .sortedByDescending { it.getString("name") }
        for (old in backups.drop(keep)) {
            val d = Http.request("DELETE", "$driveBase/files/${old.getString("id")}", auth())
            if (!d.ok && d.code != 404) throw Http.HttpError(d.code, d.body, "Removing an old Google Drive backup")
        }
    }

    companion object {
        const val FOLDER_NAME = "OnyxNotes Backups"
        /** Overridable for tests. */
        var oauthBase = "https://oauth2.googleapis.com"
        var driveBase = "https://www.googleapis.com/drive/v3"
        var uploadBase = "https://www.googleapis.com/upload/drive/v3"
    }
}
