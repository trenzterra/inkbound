package com.onyxnotes

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.backup.AutoBackup
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A storage app that only accepts some write modes, like real cloud apps. */
class PickyProvider : ContentProvider() {
    companion object { var accepted = setOf<String>(); lateinit var file: File }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode !in accepted) throw UnsupportedOperationException("mode $mode not supported")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }
    override fun onCreate() = true
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri) = "application/zip"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class CloudWriteTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val uri = Uri.parse("content://picky.cloud/OnyxNotes-backup.onyxnotes.zip")

    @org.junit.Before fun initWorkManager() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
    }

    @After fun tearDown() {
        NotesDatabase.get(ctx).writableDatabase.execSQL("DELETE FROM notebooks")
        AutoBackup.clearCloudTarget(ctx)
    }

    private fun setup(modes: Set<String>, existing: ByteArray): File {
        Robolectric.setupContentProvider(PickyProvider::class.java, "picky.cloud")
        PickyProvider.accepted = modes
        PickyProvider.file = File(ctx.cacheDir, "cloud-${System.nanoTime()}.zip").apply { writeBytes(existing) }
        return PickyProvider.file
    }

    @Test fun fallsBackToAnotherWriteModeAndReplacesOldContentCompletely() {
        val cloud = setup(setOf("rwt"), ByteArray(2_000_000) { 7 }) // big old file; "wt" refused
        val src = File(ctx.cacheDir, "src.bin").apply { writeBytes("new backup".toByteArray()) }
        AutoBackup.overwrite(ctx, uri, src)
        assertEquals("new backup", cloud.readText()) // truncated: no leftover old bytes
    }

    @Test fun clearErrorWhenTheStorageAppRefusesWrites() {
        setup(setOf("r"), ByteArray(10))
        val src = File(ctx.cacheDir, "src.bin").apply { writeBytes(byteArrayOf(1)) }
        val r = runCatching { AutoBackup.overwrite(ctx, uri, src) }
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("didn't let OnyxNotes update"))
    }

    @Test fun automaticBackupUpdatesALinkedFile() {
        val cloud = setup(setOf("wt"), ByteArray(3_000_000) { 1 })
        NotesDatabase.get(ctx).createNotebook("Linked", PageTemplate.LINED)
        AutoBackup.setCloudTarget(ctx, uri, "OnyxNotes-backup.onyxnotes.zip (OneDrive)")
        val r = runBlocking { AutoBackup.runBackup(ctx, force = true) }
        assertTrue(r.exceptionOrNull()?.toString() ?: "", r.isSuccess)
        assertTrue(r.getOrThrow().contains("OneDrive"))
        val check = cloud.inputStream().use { BackupManager.check(ctx, it) }
        assertTrue(check.problems.toString(), check.ok)
        assertEquals(1, check.notebooks)
    }
}
