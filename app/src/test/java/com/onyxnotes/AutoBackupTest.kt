package com.onyxnotes

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.onyxnotes.backup.AutoBackup
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class AutoBackupTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Before fun init() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        ctx.getSharedPreferences("backup", Context.MODE_PRIVATE).edit().clear().commit()
        AutoBackup.appBackupDir(ctx).listFiles()?.forEach { it.delete() }
    }

    @After fun tearDown() { NotesDatabase.get(ctx).writableDatabase.execSQL("DELETE FROM notebooks") }

    @Test fun withoutAFolderBackupsGoToTheAppAndOnlyTheNewestAreKept() {
        NotesDatabase.get(ctx).createNotebook("A", PageTemplate.BLANK)
        val dir = AutoBackup.appBackupDir(ctx)
        // Pretend there are already 12 older backups.
        repeat(12) { i -> java.io.File(dir, "OnyxNotes-backup-2020-01-${10 + i}_0000.onyxnotes.zip").apply { writeText("old"); setLastModified(1_000L * i) } }
        val r = runBlocking { AutoBackup.runBackup(ctx, force = true) }
        assertTrue(r.isSuccess)
        val files = dir.listFiles()!!.filter { it.name.contains(BackupManager.MARKER) }
        assertEquals(AutoBackup.KEEP, files.size)
        val newest = files.maxByOrNull { it.lastModified() }!!
        assertTrue(newest.inputStream().use { BackupManager.check(ctx, it) }.ok)

        // Nothing changed → no new file.
        assertEquals("No changes since the last backup", runBlocking { AutoBackup.runBackup(ctx) }.getOrThrow())
    }

    @Test fun folderNameIsReadable() {
        AutoBackup.setFolder(ctx, Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FOnyxNotes"))
        assertEquals("Documents/OnyxNotes", AutoBackup.folderLabel(ctx))
    }

    @Test fun unavailableFolderFallsBackToTheAppAndSaysSo() {
        NotesDatabase.get(ctx).createNotebook("A", PageTemplate.BLANK)
        AutoBackup.setFolder(ctx, Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3ABackups"))
        val r = runBlocking { AutoBackup.runBackup(ctx, force = true) }
        assertTrue(r.isSuccess)
        assertTrue(r.getOrThrow().contains("app's storage"))
        assertNotNull(AutoBackup.lastError(ctx))
        assertEquals(1, AutoBackup.appBackupDir(ctx).listFiles()!!.count { it.name.contains(BackupManager.MARKER) })
    }
}
