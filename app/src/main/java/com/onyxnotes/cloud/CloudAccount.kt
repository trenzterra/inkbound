package com.onyxnotes.cloud

import android.content.Context
import kotlinx.coroutines.delay

/**
 * Sign-in with a short code (OAuth 2.0 "device authorization"): OnyxNotes shows a code, you open a
 * web page on any device, sign in and enter it. The same flow works for Google and Microsoft and
 * needs no Google Play services. Afterwards OnyxNotes keeps a refresh token (in its private
 * storage) to get fresh access tokens for automatic backups.
 */
abstract class CloudAccount(protected val context: Context) {
    /** Short id used for settings, e.g. "onedrive". */
    abstract val id: String
    abstract val displayName: String
    protected abstract val deviceCodeUrl: String
    protected abstract val tokenUrl: String
    protected abstract val scope: String
    protected abstract val clientId: String?
    protected open val clientSecret: String? = null

    class DeviceCode(val userCode: String, val verificationUrl: String, val deviceCode: String, val intervalSec: Int, val expiresInSec: Int)

    internal val prefs get() = context.getSharedPreferences("cloud_$id", Context.MODE_PRIVATE)

    val isConfigured get() = !clientId.isNullOrBlank()
    val isConnected get() = prefs.getString("refresh_token", null) != null

    /**
     * Connected, but without all the access OnyxNotes now needs (e.g. connected with an older
     * version, or the service granted less): connect again. Connections that never recorded what
     * was granted count as outdated.
     */
    val needsReconnect: Boolean get() {
        if (!isConnected) return false
        val granted = prefs.getString("granted_scope", null)?.lowercase()?.split(' ')?.toSet() ?: return true
        // Services may answer "Files.ReadWrite" or "https://graph.microsoft.com/Files.ReadWrite".
        fun has(req: String) = granted.any { it == req || it.endsWith("/$req") || req.endsWith("/$it") }
        return scope.lowercase().split(' ').filter { it != "offline_access" }.any { !has(it) }
    }

    /** The service refused an action for lack of access: ask for a fresh connection. */
    fun markNeedsReconnect() = prefs.edit().putString("granted_scope", "").apply()

    fun lastUpload(): Long = prefs.getLong("last_ok", 0)
    fun lastError(): String? = prefs.getString("last_error", null)
    fun recordResult(error: String?) {
        prefs.edit().apply { if (error == null) putLong("last_ok", System.currentTimeMillis()).remove("last_error") else putString("last_error", error) }.apply()
    }

    fun disconnect() = prefs.edit().clear().apply()

    /** Which version of the library was last uploaded here (so failed uploads get retried). */
    fun uploadedStamp(): Long = prefs.getLong("uploaded_stamp", Long.MIN_VALUE)
    fun setUploadedStamp(stamp: Long) = prefs.edit().putLong("uploaded_stamp", stamp).apply()

    /** Same, for the per-notebook PDFs. */
    fun pdfStamp(): Long = prefs.getLong("pdf_stamp", Long.MIN_VALUE)
    fun setPdfStamp(stamp: Long) = prefs.edit().putLong("pdf_stamp", stamp).apply()

    /** Step 1: ask the service for a code to show the user. */
    fun startSignIn(): DeviceCode {
        val r = Http.request("POST", deviceCodeUrl, mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            Http.form("client_id" to clientId, "scope" to scope))
        if (!r.ok) throw Http.HttpError(r.code, r.body, "Starting sign-in")
        val j = r.json()
        return DeviceCode(
            j.getString("user_code"),
            j.optString("verification_uri").ifEmpty { j.getString("verification_url") }, // Microsoft / Google spelling
            j.getString("device_code"),
            j.optInt("interval", 5),
            j.optInt("expires_in", 900),
        )
    }

    /** Step 2: wait until the user has entered the code (or it expires). */
    /**
     * Asks a waiting [finishSignIn] to check right away (e.g. when the user comes back from the
     * browser) instead of waiting for the next interval.
     */
    fun checkNow() { pollNow = true }
    @Volatile private var pollNow = false

    suspend fun finishSignIn(code: DeviceCode) {
        var interval = code.intervalSec.coerceAtLeast(1)
        val deadline = System.currentTimeMillis() + code.expiresInSec * 1000L
        var networkProblem: java.io.IOException? = null
        while (System.currentTimeMillis() < deadline) {
            // Wait for the interval, or less if asked to check now.
            val until = System.currentTimeMillis() + interval * 1000L
            while (System.currentTimeMillis() < until && !pollNow) delay(200)
            pollNow = false
            val r = try {
                Http.request("POST", tokenUrl, mapOf("Content-Type" to "application/x-www-form-urlencoded"), Http.form(
                    "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                    "client_id" to clientId, "client_secret" to clientSecret, "device_code" to code.deviceCode,
                ))
            } catch (e: java.io.IOException) {
                // While you're in the browser, the device may cut this app's network (Boox does this
                // for apps in the background). That's not a failed sign-in: keep checking.
                networkProblem = e
                continue
            }
            networkProblem = null
            if (r.ok) {
                saveTokens(r.json())
                onConnected(); return
            }
            when (r.json().optString("error")) {
                "authorization_pending" -> continue
                "slow_down" -> interval += 5
                "access_denied", "authorization_declined" -> throw IllegalStateException("Sign-in was declined")
                "expired_token", "code_expired" -> break
                else -> throw Http.HttpError(r.code, r.body, "Signing in")
            }
        }
        networkProblem?.let { throw IllegalStateException("OnyxNotes couldn't reach $displayName while waiting for you to sign in. ${it.message}", it) }
        throw IllegalStateException("The code expired before it was entered. Please try again.")
    }

    /** Called once after a successful sign-in (e.g. to prepare the backup folder). */
    protected open fun onConnected() {}

    private fun saveTokens(j: org.json.JSONObject) {
        prefs.edit().apply {
            putString("access_token", j.getString("access_token"))
            putLong("expires_at", System.currentTimeMillis() + (j.optLong("expires_in", 3600) - 120) * 1000)
            j.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { putString("refresh_token", it) }
            // What the service actually granted (both Microsoft and Google report it).
            putString("granted_scope", j.optString("scope").ifEmpty { scope })
        }.commit()
    }

    /** A valid access token, refreshed when needed. */
    fun accessToken(): String {
        val p = prefs
        val token = p.getString("access_token", null)
        if (token != null && System.currentTimeMillis() < p.getLong("expires_at", 0)) return token
        val refresh = p.getString("refresh_token", null) ?: throw IllegalStateException("$displayName isn't connected")
        val r = Http.request("POST", tokenUrl, mapOf("Content-Type" to "application/x-www-form-urlencoded"), Http.form(
            "grant_type" to "refresh_token", "refresh_token" to refresh,
            "client_id" to clientId, "client_secret" to clientSecret, "scope" to scope,
        ))
        if (!r.ok) {
            if (r.json().optString("error") == "invalid_grant") {
                disconnect()
                throw IllegalStateException("$displayName sign-in has expired or was removed. Please connect again.")
            }
            throw Http.HttpError(r.code, r.body, "Refreshing $displayName sign-in")
        }
        saveTokens(r.json())
        return p.getString("access_token", null)!!
    }

    protected fun auth() = mapOf("Authorization" to "Bearer ${accessToken()}")

    /** Uploads [file] as [name] into the backup folder. [progress] gets (bytes sent, total). */
    fun upload(file: java.io.File, name: String, progress: (Long, Long) -> Unit = { _, _ -> }) {
        uploadFile(file, emptyList(), name, "application/zip", progress)
    }

    /**
     * Uploads [file] as [name] into [folderPath] (sub-folders of the backup folder, created as
     * needed). Returns the uploaded file's id in the cloud.
     */
    abstract fun uploadFile(
        file: java.io.File, folderPath: List<String>, name: String, mime: String,
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): String

    /** Removes a file this app uploaded (no error if it's already gone). */
    abstract fun deleteRemote(fileId: String)

    /** Deletes the oldest OnyxNotes backups in the backup folder beyond [keep]. */
    abstract fun prune(keep: Int)

    /** Where backups go, for the screen, e.g. "Apps/OnyxNotes". */
    abstract val folderDescription: String

    companion object {
        const val CHUNK = 320 * 1024 * 32 // 10 MiB: a multiple of both 320 KiB (OneDrive) and 256 KiB (Google)

        /** Reads [len] bytes at [offset] of [file]. */
        fun readChunk(file: java.io.File, offset: Long, len: Int): ByteArray =
            java.io.RandomAccessFile(file, "r").use { raf -> ByteArray(len).also { raf.seek(offset); raf.readFully(it) } }
    }
}
