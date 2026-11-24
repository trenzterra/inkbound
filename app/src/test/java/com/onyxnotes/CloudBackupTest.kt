package com.onyxnotes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.onyxnotes.backup.AutoBackup
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.cloud.CloudSetup
import com.onyxnotes.cloud.GoogleDriveAccount
import com.onyxnotes.cloud.OneDriveAccount
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import kotlin.random.Random

/**
 * Google's and Microsoft's servers can't be reached from tests, so a local server plays them,
 * following their documented request/response formats.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class CloudBackupTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(ArrayList<Pair<RecordedRequest, ByteArray>>())
    private var handler: (RecordedRequest, ByteArray) -> MockResponse = { _, _ -> MockResponse().setResponseCode(404) }

    @Before fun start() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readByteArray()
                requests += request to body
                return handler(request, body)
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        OneDriveAccount.loginBase = "$base/ms"; OneDriveAccount.graphBase = "$base/graph"
        GoogleDriveAccount.oauthBase = "$base/goauth"; GoogleDriveAccount.driveBase = "$base/drive"; GoogleDriveAccount.uploadBase = "$base/upload"
        com.onyxnotes.cloud.retryDelayMs = 1
        CloudSetup.setOneDrive(ctx, "ms-client-id")
        CloudSetup.setGoogle(ctx, "g-client-id.apps.googleusercontent.com", "g-secret")
        ctx.getSharedPreferences("backup", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun stop() {
        server.shutdown()
        CloudSetup.accounts(ctx).forEach { it.disconnect() }
        NotesDatabase.get(ctx).writableDatabase.execSQL("DELETE FROM notebooks")
    }

    private fun json(code: Int, j: Any) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(j.toString())
    private fun form(body: ByteArray) = body.decodeToString().split("&").associate { val (k, v) = it.split("="); k to java.net.URLDecoder.decode(v, "UTF-8") }

    /** Pretends the user already signed in (valid token for an hour). */
    private fun connected(acc: com.onyxnotes.cloud.CloudAccount) {
        ctx.getSharedPreferences("cloud_${acc.id}", Context.MODE_PRIVATE).edit()
            .putString("access_token", "AT").putString("refresh_token", "RT").putLong("expires_at", System.currentTimeMillis() + 3_600_000)
            .putString("granted_scope", acc.let { if (it is OneDriveAccount) "Files.ReadWrite" else "https://www.googleapis.com/auth/drive.file" }).commit()
    }

    // ------------------------------------------------------------------ sign-in

    @Test fun signInWithACode() {
        var polls = 0
        handler = { r, body ->
            when (r.path) {
                "/ms/consumers/oauth2/v2.0/devicecode" -> json(200, JSONObject().put("user_code", "ABCD-1234").put("device_code", "DEV")
                    .put("verification_uri", "https://microsoft.com/devicelogin").put("interval", 1).put("expires_in", 60))
                "/ms/consumers/oauth2/v2.0/token" -> when (++polls) {
                    1 -> json(400, JSONObject().put("error", "authorization_pending"))
                    2 -> json(400, JSONObject().put("error", "slow_down"))
                    else -> json(200, JSONObject().put("access_token", "AT").put("refresh_token", "RT").put("expires_in", 3600)
                        .put("scope", "Files.ReadWrite"))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val acc = OneDriveAccount(ctx)
        val code = acc.startSignIn()
        assertEquals("ABCD-1234", code.userCode)
        assertEquals("https://microsoft.com/devicelogin", code.verificationUrl)
        val start = form(requests.first().second)
        assertEquals("ms-client-id", start["client_id"]); assertEquals("Files.ReadWrite offline_access", start["scope"])
        runBlocking { acc.finishSignIn(code) }
        assertTrue(acc.isConnected)
        val poll = form(requests.last { it.first.path!!.endsWith("/token") }.second)
        assertEquals("urn:ietf:params:oauth:grant-type:device_code", poll["grant_type"]); assertEquals("DEV", poll["device_code"])
        assertTrue("backup folder prepared right after connecting", requests.any { it.first.path!!.startsWith("/graph/me/drive/root:/OnyxNotes%20Backups") })
        assertFalse(acc.needsReconnect)
        assertEquals("AT", acc.accessToken())
    }

    @Test fun googleSignInSendsSecretAndUsesItsUrlSpelling() {
        handler = { r, _ ->
            when (r.path) {
                "/goauth/device/code" -> json(200, JSONObject().put("user_code", "GGG-HHH").put("device_code", "D")
                    .put("verification_url", "https://www.google.com/device").put("interval", 1).put("expires_in", 60))
                "/goauth/token" -> json(200, JSONObject().put("access_token", "AT").put("refresh_token", "RT").put("expires_in", 3600))
                "/drive/files?fields=id" -> json(200, JSONObject().put("id", "FOLDER"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val acc = GoogleDriveAccount(ctx)
        val code = acc.startSignIn()
        assertEquals("https://www.google.com/device", code.verificationUrl)
        assertEquals("https://www.googleapis.com/auth/drive.file", form(requests.first().second)["scope"])
        runBlocking { acc.finishSignIn(code) }
        val tokenReq = form(requests.first { it.first.path == "/goauth/token" }.second)
        assertEquals("g-secret", tokenReq["client_secret"])
        assertEquals("FOLDER", acc.folderId()) // backup folder created on connect
    }

    @Test fun expiredTokensAreRefreshedAndRevokedSignInsDisconnect() {
        val acc = OneDriveAccount(ctx)
        ctx.getSharedPreferences("cloud_onedrive", Context.MODE_PRIVATE).edit()
            .putString("access_token", "OLD").putString("refresh_token", "RT").putLong("expires_at", 0).commit()
        handler = { _, _ -> json(200, JSONObject().put("access_token", "NEW").put("refresh_token", "RT2").put("expires_in", 3600)) }
        assertEquals("NEW", acc.accessToken())
        assertEquals("refresh_token", form(requests.last().second)["grant_type"])

        ctx.getSharedPreferences("cloud_onedrive", Context.MODE_PRIVATE).edit().putLong("expires_at", 0).commit()
        handler = { _, _ -> json(400, JSONObject().put("error", "invalid_grant")) }
        val r = runCatching { acc.accessToken() }
        assertTrue(r.exceptionOrNull()!!.message!!.contains("connect again"))
        assertFalse(acc.isConnected)
    }

    /** Reported bug: coming back from the browser, the first check hit a cut network and sign-in failed. */
    @Test fun signInSurvivesNetworkDropsWhileTheUserIsInTheBrowser() {
        var polls = 0
        handler = { r, _ ->
            when (r.path) {
                "/ms/consumers/oauth2/v2.0/devicecode" -> json(200, JSONObject().put("user_code", "C").put("device_code", "D")
                    .put("verification_uri", "https://microsoft.com/devicelogin").put("interval", 1).put("expires_in", 60))
                "/ms/consumers/oauth2/v2.0/token" -> when (++polls) {
                    1, 2 -> MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST) // network cut
                    3 -> json(400, JSONObject().put("error", "authorization_pending"))
                    else -> json(200, JSONObject().put("access_token", "AT").put("refresh_token", "RT").put("expires_in", 3600))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val acc = OneDriveAccount(ctx)
        runBlocking { acc.finishSignIn(acc.startSignIn()) }
        assertTrue(acc.isConnected)
        assertTrue(polls >= 4)
    }

    @Test fun checkNowSkipsTheWait() {
        handler = { r, _ ->
            when (r.path) {
                "/ms/consumers/oauth2/v2.0/devicecode" -> json(200, JSONObject().put("user_code", "C").put("device_code", "D")
                    .put("verification_uri", "https://microsoft.com/devicelogin").put("interval", 30).put("expires_in", 600))
                else -> json(200, JSONObject().put("access_token", "AT").put("refresh_token", "RT").put("expires_in", 3600))
            }
        }
        val acc = OneDriveAccount(ctx)
        val code = acc.startSignIn()
        val t0 = System.currentTimeMillis()
        Thread { Thread.sleep(300); acc.checkNow() }.start()
        runBlocking { acc.finishSignIn(code) }
        assertTrue("didn't wait the full 30 s", System.currentTimeMillis() - t0 < 5_000)
    }

    @Test fun networkThatNeverReturnsGivesAClearMessage() {
        handler = { r, _ ->
            when (r.path) {
                "/ms/consumers/oauth2/v2.0/devicecode" -> json(200, JSONObject().put("user_code", "C").put("device_code", "D")
                    .put("verification_uri", "https://microsoft.com/devicelogin").put("interval", 1).put("expires_in", 3))
                else -> MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
        }
        val acc = OneDriveAccount(ctx)
        val e = runCatching { runBlocking { acc.finishSignIn(acc.startSignIn()) } }.exceptionOrNull()!!
        assertTrue(e.message, e.message!!.contains("couldn't reach OneDrive while waiting"))
    }

    @Test fun offlineDevicesGetAPlainExplanation() {
        OneDriveAccount.loginBase = "http://no-such-host.invalid" // plain HTTP: bypasses this sandbox's HTTPS proxy, like a phone with no DNS
        val e = runCatching { OneDriveAccount(ctx).startSignIn() }.exceptionOrNull()!!
        assertTrue(e.message, e.message!!.contains("Can't reach no-such-host.invalid") && e.message!!.contains("Wi-Fi"))
    }

    // ------------------------------------------------------------------ uploads

    private fun bigFile(mb: Int) = File(ctx.cacheDir, "big-$mb.zip").apply { writeBytes(Random(1).nextBytes(mb * 1024 * 1024 + 123)) }

    /** A OneDrive account with the folder "OnyxNotes" (id APP) already chosen. */
    private fun oneDriveWithFolder() = OneDriveAccount(ctx).also { connected(it); it.setFolder("APP", "OnyxNotes") }
    private fun folderOk(r: RecordedRequest) = r.method == "GET" && r.path!!.startsWith("/graph/me/drive/items/APP?")

    @Test fun oneDriveUploadsLargeFilesInChunksAndPrunes() {
        val acc = oneDriveWithFolder()
        val received = ByteArrayOutputStream()
        handler = { r, body ->
            when {
                folderOk(r) -> json(200, JSONObject().put("id", "APP").put("name", "OnyxNotes"))
                r.path == "/graph/me/drive/items/APP:/OnyxNotes-backup-x.onyxnotes.zip:/createUploadSession" -> json(200, JSONObject().put("uploadUrl", server.url("/session/1").toString()))
                r.path == "/session/1" -> { received.write(body); json(if (received.size() < 12 * 1024 * 1024) 202 else 201, JSONObject()) }
                r.path!!.startsWith("/graph/me/drive/items/APP/children") -> json(200, JSONObject().put("value", JSONArray().apply {
                    for (d in 10..22) put(JSONObject().put("id", "id$d").put("name", "OnyxNotes-backup-2026-01-${d}_0900.onyxnotes.zip"))
                    put(JSONObject().put("id", "other").put("name", "my-other-file.pdf"))
                }))
                r.method == "DELETE" -> MockResponse().setResponseCode(204)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val f = bigFile(12)
        acc.upload(f, "OnyxNotes-backup-x.onyxnotes.zip")
        assertTrue("uploaded intact", received.toByteArray().contentEquals(f.readBytes()))
        val chunks = requests.filter { it.first.path == "/session/1" }
        assertEquals(2, chunks.size)
        assertEquals("bytes 0-10485759/${f.length()}", chunks[0].first.getHeader("Content-Range"))
        assertNull("no token sent to the upload URL", chunks[0].first.getHeader("Authorization"))
        assertEquals("Bearer AT", requests.first().first.getHeader("Authorization"))
        assertEquals("“OnyxNotes” in your OneDrive", acc.folderDescription)

        acc.prune(10)
        val deleted = requests.filter { it.first.method == "DELETE" }.map { it.first.path!!.substringAfterLast('/') }
        assertEquals(listOf("id12", "id11", "id10"), deleted) // the three oldest; other files untouched
    }

    @Test fun oneDriveRetriesAChunkAfterAServerHiccup() {
        val acc = oneDriveWithFolder()
        var failures = 1
        handler = { r, _ ->
            when {
                folderOk(r) -> json(200, JSONObject().put("id", "APP"))
                r.path!!.endsWith(":/createUploadSession") -> json(200, JSONObject().put("uploadUrl", server.url("/s").toString()))
                r.path == "/s" -> if (failures-- > 0) MockResponse().setResponseCode(503) else json(201, JSONObject())
                else -> MockResponse().setResponseCode(404)
            }
        }
        acc.upload(bigFile(5), "OnyxNotes-backup-y.onyxnotes.zip")
        assertEquals(2, requests.count { it.first.path == "/s" })
    }

    /** Reported: "Uploading to OneDrive failed (HTTP 404): Item not found" (app-folder quirk). */
    @Test fun oneDriveDefaultsToAnOrdinaryFolderItCreates() {
        val acc = OneDriveAccount(ctx); connected(acc)
        handler = { r, _ ->
            when {
                r.path!!.startsWith("/graph/me/drive/root:/OnyxNotes%20Backups") -> json(404, JSONObject().put("error", JSONObject().put("code", "itemNotFound").put("message", "Item not found")))
                r.path!!.startsWith("/graph/me/drive/root?") -> json(200, JSONObject().put("id", "ROOT"))
                r.method == "POST" && r.path == "/graph/me/drive/items/ROOT/children" -> json(201, JSONObject().put("id", "F1").put("name", "OnyxNotes Backups"))
                r.method == "PUT" && r.path == "/graph/me/drive/items/F1:/OnyxNotes-backup-s.onyxnotes.zip:/content" -> json(201, JSONObject())
                else -> json(404, JSONObject().put("error", JSONObject().put("message", "Item not found")))
            }
        }
        acc.upload(bigFile(1), "OnyxNotes-backup-s.onyxnotes.zip")
        assertTrue(requests.none { it.first.path!!.contains("approot") })
        val created = JSONObject(requests.first { it.first.method == "POST" }.second.decodeToString())
        assertEquals("OnyxNotes Backups", created.getString("name"))
        assertEquals("“OnyxNotes Backups” in your OneDrive", acc.folderDescription)
    }

    @Test fun oneDriveFolderBrowsingAndChoosing() {
        val acc = OneDriveAccount(ctx); connected(acc)
        handler = { r, body ->
            when {
                r.path == "/graph/me/drive/items/ROOT/children?\$top=200&\$select=id,name,folder" -> json(200, JSONObject()
                    .put("value", JSONArray()
                        .put(JSONObject().put("id", "d1").put("name", "Documents").put("folder", JSONObject()))
                        .put(JSONObject().put("id", "f1").put("name", "photo.jpg")))
                    .put("@odata.nextLink", server.url("/graph/page2").toString()))
                r.path == "/graph/page2" -> json(200, JSONObject().put("value", JSONArray()
                    .put(JSONObject().put("id", "d2").put("name", "Backups").put("folder", JSONObject()))))
                r.method == "POST" && r.path == "/graph/me/drive/items/d1/children" ->
                    json(201, JSONObject().put("id", "new").put("name", JSONObject(body.decodeToString()).getString("name")))
                r.path!!.startsWith("/graph/me/drive/items/new?") -> json(200, JSONObject().put("id", "new"))
                r.method == "PUT" && r.path!!.startsWith("/graph/me/drive/items/new:/") -> json(201, JSONObject())
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertEquals(listOf("Backups", "Documents"), acc.listFolders("ROOT").map { it.name }) // folders only, all pages
        val made = acc.createFolder("d1", "Boox notes")
        acc.setFolder(made.id, "Documents/Boox notes")
        acc.upload(bigFile(1), "OnyxNotes-backup-c.onyxnotes.zip")
        assertTrue(requests.any { it.first.method == "PUT" && it.first.path!!.startsWith("/graph/me/drive/items/new:/OnyxNotes-backup-c") })
        assertEquals("“Documents/Boox notes” in your OneDrive", acc.folderDescription)
    }

    @Test fun deletedFolderFallsBackToTheDefault() {
        val acc = oneDriveWithFolder()
        handler = { r, _ ->
            when {
                folderOk(r) -> json(404, JSONObject().put("error", JSONObject().put("message", "Item not found")))
                r.path!!.startsWith("/graph/me/drive/root:/OnyxNotes%20Backups") -> json(200, JSONObject().put("id", "DEF"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertEquals("DEF", acc.folderId())
        assertEquals("“OnyxNotes Backups” in your OneDrive", acc.folderDescription)
    }

    @Test fun olderOneDriveConnectionsAreAskedToReconnect() {
        val acc = OneDriveAccount(ctx); connected(acc)
        val prefs = ctx.getSharedPreferences("cloud_onedrive", Context.MODE_PRIVATE)
        assertFalse(acc.needsReconnect)
        prefs.edit().putString("granted_scope", "Files.ReadWrite.AppFolder offline_access").commit()
        assertTrue("app-folder-only access", acc.needsReconnect)
        prefs.edit().remove("granted_scope").commit()
        assertTrue("reported bug: connections from before this check have no record", acc.needsReconnect)
    }

    /** Reported: "Choose folder" showed nothing and "New folder" gave 403. */
    @Test fun forbiddenFolderAccessAsksToConnectAgain() {
        val acc = OneDriveAccount(ctx); connected(acc)
        handler = { _, _ -> json(403, JSONObject().put("error", JSONObject().put("code", "accessDenied").put("message", "Access denied"))) }
        val e = runCatching { acc.listFolders(acc.rootId()) }.exceptionOrNull()!!
        assertTrue(e.message, e.message!!.contains("Connect again"))
        assertTrue(acc.needsReconnect)
    }

    @Test fun grantedAccessIsReadFromTheTokenReply() {
        val acc = OneDriveAccount(ctx)
        ctx.getSharedPreferences("cloud_onedrive", Context.MODE_PRIVATE).edit()
            .putString("refresh_token", "RT").putLong("expires_at", 0).commit()
        handler = { _, _ -> json(200, JSONObject().put("access_token", "A").put("expires_in", 3600).put("scope", "Files.ReadWrite.AppFolder")) }
        acc.accessToken()
        assertTrue("service granted less than asked", acc.needsReconnect)
        handler = { _, _ -> json(200, JSONObject().put("access_token", "B").put("expires_in", 3600).put("scope", "https://graph.microsoft.com/Files.ReadWrite openid")) }
        ctx.getSharedPreferences("cloud_onedrive", Context.MODE_PRIVATE).edit().putLong("expires_at", 0).commit()
        acc.accessToken()
        assertFalse(acc.needsReconnect)
    }

    @Test fun oneDriveRestartsALostUploadSessionOnce() {
        val acc = oneDriveWithFolder()
        var sessions = 0
        handler = { r, _ ->
            when {
                folderOk(r) -> json(200, JSONObject().put("id", "APP"))
                r.path!!.endsWith(":/createUploadSession") -> { sessions++; json(200, JSONObject().put("uploadUrl", server.url("/s$sessions").toString())) }
                r.path == "/s1" -> json(404, JSONObject().put("error", JSONObject().put("code", "itemNotFound").put("message", "Item not found")))
                r.path == "/s2" -> json(201, JSONObject())
                else -> MockResponse().setResponseCode(404)
            }
        }
        acc.upload(bigFile(5), "OnyxNotes-backup-r.onyxnotes.zip")
        assertEquals(2, sessions)
    }

    @Test fun oneDriveErrorsSayWhichStepFailed() {
        val acc = OneDriveAccount(ctx); connected(acc)
        handler = { _, _ -> json(404, JSONObject().put("error", JSONObject().put("code", "itemNotFound").put("message", "Item not found"))) }
        val e = runCatching { acc.upload(bigFile(1), "OnyxNotes-backup-e.onyxnotes.zip") }.exceptionOrNull()!!
        assertTrue(e.message, e.message!!.startsWith("Opening your OneDrive failed (HTTP 404): Item not found"))
    }

    @Test fun googleResumableUploadIntoItsFolder() {
        val acc = GoogleDriveAccount(ctx); connected(acc)
        val received = ByteArrayOutputStream()
        handler = { r, body ->
            when {
                r.path == "/drive/files?fields=id" -> json(200, JSONObject().put("id", "FOLDER"))
                r.path!!.startsWith("/upload/files?uploadType=resumable") ->
                    MockResponse().setResponseCode(200).setHeader("Location", server.url("/resumable/abc").toString())
                r.path == "/resumable/abc" -> { received.write(body); if (received.size() < 12 * 1024 * 1024) MockResponse().setResponseCode(308) else json(200, JSONObject().put("id", "FILE")) }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val f = bigFile(12)
        acc.upload(f, "OnyxNotes-backup-z.onyxnotes.zip")
        assertTrue(received.toByteArray().contentEquals(f.readBytes()))
        val start = requests.first { it.first.path!!.startsWith("/upload/files") }
        assertEquals(f.length().toString(), start.first.getHeader("X-Upload-Content-Length"))
        val meta = JSONObject(start.second.decodeToString())
        assertEquals("OnyxNotes-backup-z.onyxnotes.zip", meta.getString("name"))
        assertEquals("FOLDER", meta.getJSONArray("parents").getString(0))
        assertEquals(GoogleDriveAccount.FOLDER_NAME, JSONObject(requests.first().second.decodeToString()).getString("name"))
    }

    // ------------------------------------------------------------------ notebook PDFs in the cloud

    /** A fake OneDrive that stores path-uploaded files by path (path-based upload = replace in place). */
    private fun fakeOneDriveFiles(files: MutableMap<String, String>, deleted: MutableList<String>) {
        handler = { r, _ ->
            when {
                folderOk(r) -> json(200, JSONObject().put("id", "APP"))
                r.method == "PUT" && r.path!!.startsWith("/graph/me/drive/items/APP:/") -> {
                    val path = java.net.URLDecoder.decode(r.path!!.removePrefix("/graph/me/drive/items/APP:/").removeSuffix(":/content"), "UTF-8")
                    val id = files.getOrPut(path) { "id-" + path.hashCode() }
                    json(201, JSONObject().put("id", id))
                }
                r.method == "DELETE" -> { val id = r.path!!.substringAfterLast('/'); deleted += id; files.entries.removeIf { it.value == id }; MockResponse().setResponseCode(204) }
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Test fun notebookPdfsAreUploadedInFoldersAndOnlyWhenChanged() {
        val db = NotesDatabase.get(ctx)
        val physics = db.createNotebook("Physics", PageTemplate.LINED)
        val optics = db.createNotebook("Optics", PageTemplate.GRID, physics)
        val history = db.createNotebook("History", PageTemplate.BLANK)
        val acc = oneDriveWithFolder()
        val files = LinkedHashMap<String, String>(); val deleted = ArrayList<String>()
        fakeOneDriveFiles(files, deleted)

        assertEquals(3, com.onyxnotes.cloud.PdfSync.sync(ctx, acc))
        assertEquals(setOf("PDFs/Physics.pdf", "PDFs/Physics/Optics.pdf", "PDFs/History.pdf"), files.keys)
        assertEquals(0, com.onyxnotes.cloud.PdfSync.sync(ctx, acc)) // nothing changed

        Thread.sleep(5)
        db.insertPage(optics, 1, PageTemplate.GRID) // edits Optics (and marks Physics as edited too)
        requests.clear()
        assertEquals(2, com.onyxnotes.cloud.PdfSync.sync(ctx, acc))
        assertTrue(requests.none { it.first.path!!.contains("History") })

        Thread.sleep(5)
        db.renameNotebook(history, "World history")
        com.onyxnotes.cloud.PdfSync.sync(ctx, acc)
        assertTrue(files.containsKey("PDFs/World history.pdf"))
        assertFalse("old PDF removed", files.containsKey("PDFs/History.pdf"))

        db.deleteNotebook(physics)
        com.onyxnotes.cloud.PdfSync.sync(ctx, acc)
        assertEquals(setOf("PDFs/World history.pdf"), files.keys) // Physics and Optics PDFs removed too
    }

    @Test fun googleDrivePdfsGoIntoFoldersItCreatesAndOldCopiesAreRemoved() {
        val db = NotesDatabase.get(ctx)
        val physics = db.createNotebook("Physics", PageTemplate.LINED)
        db.createNotebook("Optics", PageTemplate.GRID, physics)
        val acc = GoogleDriveAccount(ctx); connected(acc)
        ctx.getSharedPreferences("cloud_gdrive", Context.MODE_PRIVATE).edit().putString("folder_id", "ROOTF").commit()
        val folders = HashMap<Pair<String, String>, String>() // (parent, name) → id
        var n = 0
        val deleted = ArrayList<String>()
        handler = { r, body ->
            val p = r.path!!
            when {
                p.startsWith("/drive/files/ROOTF?") -> json(200, JSONObject().put("id", "ROOTF"))
                r.method == "GET" && p.startsWith("/drive/files?q=") -> {
                    val q = java.net.URLDecoder.decode(p.substringAfter("q=").substringBefore('&'), "UTF-8")
                    val parent = q.substringAfter("'").substringBefore("'")
                    val name = q.substringAfter("name='").substringBefore("'")
                    json(200, JSONObject().put("files", org.json.JSONArray().apply { folders[parent to name]?.let { put(JSONObject().put("id", it)) } }))
                }
                r.method == "POST" && p == "/drive/files?fields=id" -> {
                    val m = JSONObject(body.decodeToString())
                    val id = "folder${++n}"; folders[m.getJSONArray("parents").getString(0) to m.getString("name")] = id
                    json(200, JSONObject().put("id", id))
                }
                p.startsWith("/upload/files?uploadType=resumable") ->
                    MockResponse().setResponseCode(200).setHeader("Location", server.url("/res/${++n}").toString())
                p.startsWith("/res/") -> json(200, JSONObject().put("id", "file${p.substringAfterLast('/')}"))
                r.method == "DELETE" -> { deleted += p.substringAfterLast('/'); MockResponse().setResponseCode(204) }
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertEquals(2, com.onyxnotes.cloud.PdfSync.sync(ctx, acc))
        assertTrue("PDFs folder", folders.containsKey("ROOTF" to "PDFs"))
        assertTrue("sub-notebook folder", folders.containsKey(folders["ROOTF" to "PDFs"]!! to "Physics"))
        val foldersBefore = folders.size

        Thread.sleep(5)
        db.insertPage(physics, 1, PageTemplate.LINED)
        com.onyxnotes.cloud.PdfSync.sync(ctx, acc)
        assertEquals("folders reused", foldersBefore, folders.size)
        assertTrue("replaced copies removed", deleted.isNotEmpty())
    }

    @Test fun recordingsAreUploadedOnceUnderAudio() {
        val db = NotesDatabase.get(ctx)
        val physics = db.createNotebook("Physics", PageTemplate.LINED)
        val uuid = java.util.UUID.randomUUID().toString()
        com.onyxnotes.audio.AudioFiles.fileFor(ctx, uuid).writeBytes(ByteArray(1000) { 1 })
        val id = db.insertRecording(uuid, physics, null, "Lecture 1", 1_000, listOf(com.onyxnotes.audio.AudioSegment(1_000, -1, 0)))
        val acc = oneDriveWithFolder()
        val files = LinkedHashMap<String, String>(); val deleted = ArrayList<String>()
        fakeOneDriveFiles(files, deleted)

        com.onyxnotes.cloud.PdfSync.sync(ctx, acc)
        assertFalse("still recording: not uploaded yet", files.keys.any { it.startsWith("Audio/") })
        db.finishRecording(id, 9_000, listOf(com.onyxnotes.audio.AudioSegment(1_000, 10_000, 0)))
        com.onyxnotes.cloud.PdfSync.sync(ctx, acc)
        assertTrue(files.containsKey("Audio/Physics/Lecture 1.aac"))
        requests.clear()
        com.onyxnotes.cloud.PdfSync.sync(ctx, acc)
        assertTrue("uploaded only once", requests.none { it.first.path!!.contains("Audio") })

        db.deleteRecording(id)
        com.onyxnotes.cloud.PdfSync.sync(ctx, acc)
        assertFalse(files.containsKey("Audio/Physics/Lecture 1.aac"))
    }

    @Test fun choosingAnotherFolderStartsFresh() {
        val acc = oneDriveWithFolder()
        acc.setUploadedStamp(42); acc.setPdfStamp(42)
        acc.prefs.edit().putString("pdf_state", "{\"x\":{\"path\":\"a\",\"id\":\"b\",\"stamp\":1}}").commit()
        acc.setFolder("OTHER", "Elsewhere")
        assertEquals(Long.MIN_VALUE, acc.uploadedStamp())
        assertNull(acc.prefs.getString("pdf_state", null))
    }

    // ------------------------------------------------------------------ automatic backups

    @Test fun automaticBackupUploadsAndRetriesFailedUploadsWithoutNewBackups() {
        NotesDatabase.get(ctx).createNotebook("Synced", PageTemplate.LINED)
        val acc = oneDriveWithFolder()
        var down = true
        val uploaded = ArrayList<String>()
        val pdfs = ArrayList<String>()
        handler = { r, body ->
            when {
                down -> MockResponse().setResponseCode(503)
                folderOk(r) -> json(200, JSONObject().put("id", "APP"))
                r.method == "PUT" && r.path!!.startsWith("/graph/me/drive/items/APP:/PDFs/") -> { pdfs += r.path!!; json(201, JSONObject().put("id", "pdf-" + r.path!!.hashCode())) }
                r.method == "PUT" && r.path!!.startsWith("/graph/me/drive/items/APP:/") && r.path!!.endsWith(":/content") -> { uploaded += r.path!!; java.io.File(ctx.cacheDir, "cloud.zip").writeBytes(body); json(201, JSONObject()) }
                r.path!!.contains("/children") -> json(200, JSONObject().put("value", JSONArray()))
                else -> MockResponse().setResponseCode(404)
            }
        }
        // Cloud unavailable: the local backup is still made; the upload is reported as failed.
        val first = runBlocking { AutoBackup.runBackup(ctx) }
        assertTrue(first.isFailure)
        assertTrue(first.exceptionOrNull()!!.message!!.contains("will be retried"))
        assertTrue(AutoBackup.lastSuccess(ctx) > 0)
        val localCount = AutoBackup.appBackupDir(ctx).listFiles()!!.size
        assertTrue(acc.lastError() != null)

        // Next run (nothing edited): only the pending upload happens, with the same backup.
        down = false
        val second = runBlocking { AutoBackup.runBackup(ctx) }
        assertTrue(second.exceptionOrNull()?.toString() ?: "", second.isSuccess)
        assertEquals(1, uploaded.size)
        assertEquals(localCount, AutoBackup.appBackupDir(ctx).listFiles()!!.size) // no duplicate local backup
        assertNull(acc.lastError())
        val check = File(ctx.cacheDir, "cloud.zip").inputStream().use { BackupManager.check(ctx, it) }
        assertTrue(check.ok); assertEquals(1, check.notebooks)

        assertEquals(listOf("/graph/me/drive/items/APP:/PDFs/Synced.pdf:/content"), pdfs) // the notebook as a PDF too

        // Nothing changed and nothing pending: no upload.
        assertEquals("No changes since the last backup", runBlocking { AutoBackup.runBackup(ctx) }.getOrThrow())
        assertEquals(1, uploaded.size)
        assertEquals(1, pdfs.size)

        // Leaving a notebook after editing: a backup on the device only, no upload…
        NotesDatabase.get(ctx).createNotebook("Later", PageTemplate.LINED)
        val local = runBlocking { AutoBackup.runBackup(ctx, cloud = false) }
        assertEquals("Backed up to the app's storage", local.getOrThrow())
        assertEquals(1, uploaded.size)
        // …and the next scheduled backup uploads that same backup (it doesn't make another).
        val scheduled = runBlocking { AutoBackup.runBackup(ctx) }.getOrThrow()
        assertFalse(scheduled, scheduled.contains("app's storage"))
        assertTrue(scheduled, scheduled.contains(acc.displayName))
        assertEquals(2, uploaded.size)
    }
}
