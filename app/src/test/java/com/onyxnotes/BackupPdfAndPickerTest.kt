package com.onyxnotes

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.ui.Pickers
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class BackupPdfAndPickerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @After fun tearDown() { db.writableDatabase.execSQL("DELETE FROM notebooks") }

    private fun entries(zip: ByteArray): Map<String, ByteArray> = HashMap<String, ByteArray>().also { m ->
        ZipInputStream(ByteArrayInputStream(zip)).use { z -> while (true) { val e = z.nextEntry ?: break; m[e.name] = z.readBytes() } }
    }

    private fun library() {
        val physics = db.createNotebook("Physics", PageTemplate.LINED)
        db.insertPage(physics, 1, PageTemplate.LINED)
        val optics = db.createNotebook("Optics", PageTemplate.GRID, physics)
        db.insertStrokes(optics, listOf(Stroke(IdGen.next(), db.listPages(optics).single().id, PenType.BALLPOINT, Color.BLUE, 4f, floatArrayOf(10f, 10f, .5f, 90f, 90f, .5f))))
        db.createNotebook("History", PageTemplate.BLANK)
    }

    @Test fun backupCanIncludeReadablePdfs() {
        library()
        PDFBoxResourceLoader.init(ctx)
        val zip = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it, includePdfs = true) }.toByteArray()
        val e = entries(zip)
        assertTrue(e.keys.containsAll(listOf("PDFs/Physics.pdf", "PDFs/Physics/Optics.pdf", "PDFs/History.pdf", "README.txt", "onyxnotes.db", "manifest.json")))
        PDDocument.load(e["PDFs/Physics.pdf"]).use { assertEquals(2, it.numberOfPages) }
        PDDocument.load(e["PDFs/Physics/Optics.pdf"]).use { assertEquals(1, it.numberOfPages) }
        assertEquals(3, org.json.JSONObject(e["manifest.json"]!!.decodeToString()).getInt("pdfs"))
        assertTrue(e["README.txt"]!!.decodeToString().contains("PDFs/"))

        // Still a normal, checkable, restorable backup.
        assertTrue(BackupManager.check(ctx, ByteArrayInputStream(zip)).ok)
        db.writableDatabase.execSQL("DELETE FROM notebooks")
        assertEquals(3, BackupManager.restore(ctx, ByteArrayInputStream(zip)).added) // Physics, Optics, History
        assertEquals(setOf("Physics", "History"), db.listNotebooks().map { it.title }.toSet())
    }

    @Test fun pdfsAreOptional() {
        library()
        val e = entries(ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it, includePdfs = false) }.toByteArray())
        assertTrue(e.keys.none { it.startsWith("PDFs/") })
        assertTrue(e.containsKey("README.txt"))
    }

    @Test fun oneFailingNotebookDoesNotSpoilTheOthers() {
        library()
        val problems = ArrayList<String>()
        val out = ByteArrayOutputStream()
        val n = ZipOutputStream(out).use { zip ->
            PdfExporter.writeTreeInto(ctx, zip, "PDFs/", writeOne = { nb, o ->
                o.write("%PDF-partial".toByteArray())
                if (nb.title == "Optics") error("boom")
                o.write(" ok".toByteArray())
            }, onError = { nb, t -> problems += "${nb.title}: ${t.message}" })
        }
        assertEquals(2, n)
        assertEquals(listOf("Optics: boom"), problems)
        val e = entries(out.toByteArray())
        assertFalse("no half-written PDF", e.containsKey("PDFs/Physics/Optics.pdf"))
        assertEquals("%PDF-partial ok", e["PDFs/History.pdf"]!!.decodeToString())
    }

    @Test fun backupNamesOpenAnywhereAndOldOnesAreStillRecognised() {
        val name = BackupManager.suggestedFileName()
        assertTrue(name.endsWith(".onyxnotes.zip"))
        assertTrue(name.contains(BackupManager.MARKER))
        assertTrue("OnyxNotes-backup-2026-01-01_1200.onyxnotes".contains(BackupManager.MARKER))
        assertEquals("application/zip", BackupManager.MIME)
    }

    private fun addPicker(pkg: String, cls: String, action: String, appLabel: String) {
        val pm = shadowOf(ctx.packageManager)
        val component = ComponentName(pkg, cls)
        val app = android.content.pm.ApplicationInfo().apply { packageName = pkg; nonLocalizedLabel = appLabel; enabled = true }
        // Like a real picker app: the activity is exported (open to other apps) and enabled.
        val activity = android.content.pm.ActivityInfo().apply {
            packageName = pkg; name = cls; exported = true; enabled = true; applicationInfo = app
        }
        pm.installPackage(android.content.pm.PackageInfo().apply { packageName = pkg; applicationInfo = app })
        pm.addOrUpdateActivity(activity)
        pm.addActivityIfNotPresent(component)
        pm.addIntentFilterForActivity(component, IntentFilter(action).apply {
            addCategory(Intent.CATEGORY_OPENABLE); addCategory(Intent.CATEGORY_DEFAULT)
            if (action != Intent.ACTION_OPEN_DOCUMENT_TREE) addDataType("*/*")
        })
    }

    @Test fun pickerPrefersAndroidsFilesPickerOverTheDevicesOwn() {
        val tree = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        // Only the e-reader's own picker: leave it to the device (but ask for all storage).
        addPicker("com.onyx.android.filepicker", "com.onyx.Pick", Intent.ACTION_OPEN_DOCUMENT_TREE, "File picker")
        val plain = Pickers.preferStandard(ctx, Intent(tree))
        assertNull(plain.component)
        assertTrue(plain.getBooleanExtra("android.content.extra.SHOW_ADVANCED", false))

        // An app called "Files" that can pick folders is preferred over the device's own.
        addPicker("com.vendor.files", "com.vendor.files.Picker", Intent.ACTION_OPEN_DOCUMENT_TREE, "Files")
        assertEquals("com.vendor.files", Pickers.preferStandard(ctx, Intent(tree)).component?.packageName)

        // Android's DocumentsUI, under any package name, beats both.
        addPicker("com.vendor.documentsui", "com.android.documentsui.picker.PickActivity", Intent.ACTION_OPEN_DOCUMENT_TREE, "Files")
        val chosen = Pickers.preferStandard(ctx, Intent(tree))
        assertEquals(ComponentName("com.vendor.documentsui", "com.android.documentsui.picker.PickActivity"), chosen.component)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, chosen.action)
    }

    /** Import PDF / restore use "get content": the Files picker then lists other apps too. */
    @Test fun importAndRestoreAskForContentFromAnyApp() {
        addPicker("com.google.android.documentsui", "com.android.documentsui.picker.PickActivity", Intent.ACTION_GET_CONTENT, "Files")
        val i = Pickers.GetFile().createIntent(ctx, "application/pdf")
        assertEquals(Intent.ACTION_GET_CONTENT, i.action)
        assertEquals("application/pdf", i.type)
        assertTrue(i.hasCategory(Intent.CATEGORY_OPENABLE))
        assertFalse(i.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, true))
        assertEquals("com.google.android.documentsui", i.component?.packageName) // the Files picker, with its sidebar
    }

    @Test fun openAndSaveRequestsUseItToo() {
        addPicker("com.google.android.documentsui", "com.android.documentsui.picker.PickActivity", Intent.ACTION_OPEN_DOCUMENT, "Files")
        val open = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        assertEquals("com.google.android.documentsui", Pickers.preferStandard(ctx, open).component?.packageName)
    }
}
