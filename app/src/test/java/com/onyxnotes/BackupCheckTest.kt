package com.onyxnotes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.pdf.PdfStore
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class BackupCheckTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @After fun tearDown() {
        db.writableDatabase.execSQL("DELETE FROM notebooks")
        PdfStore.deleteOrphans(ctx)
    }

    /** A PDF whose page content is stored uncompressed — like many real PDFs, it zips down a lot. */
    private fun importLoosePdf(pages: Int = 40): Pair<Long, String> {
        PDFBoxResourceLoader.init(ctx)
        val f = File(ctx.cacheDir, "loose-${System.nanoTime()}.pdf")
        PDDocument().use { doc ->
            repeat(pages) { i ->
                val p = PDPage(PDRectangle.A4); doc.addPage(p)
                PDPageContentStream(doc, p, PDPageContentStream.AppendMode.OVERWRITE, false).use { cs ->
                    cs.beginText(); cs.setFont(PDType1Font.HELVETICA, 10f); cs.newLineAtOffset(40f, 800f)
                    repeat(60) { l -> cs.showText("Page ${i + 1}, line $l: the quick brown fox jumps over the lazy dog"); cs.newLineAtOffset(0f, -12f) }
                    cs.endText()
                }
            }
            doc.save(f)
        }
        val uuid = UUID.randomUUID().toString()
        f.copyTo(PdfStore.fileFor(ctx, uuid))
        val sizes = List(pages) { 595f to 842f }
        val docId = db.insertDocument(uuid, "Big book", sizes, emptyMap(), emptyList())
        return db.createNotebookFromDocument("Big book", null, docId, sizes) to uuid
    }

    private fun backup(): ByteArray = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()

    /** Rewrites a backup ZIP, letting [change] replace (or drop, by returning null) each entry's bytes. */
    private fun rewrite(zip: ByteArray, change: (String, ByteArray) -> ByteArray?): ByteArray =
        ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                ZipInputStream(ByteArrayInputStream(zip)).use { src ->
                    while (true) {
                        val e = src.nextEntry ?: break
                        val data = change(e.name, src.readBytes()) ?: continue
                        z.putNextEntry(ZipEntry(e.name)); z.write(data); z.closeEntry()
                    }
                }
            }
        }.toByteArray()

    @Test fun backupIsSmallerThanThePdfYetComplete() {
        val (nb, uuid) = importLoosePdf()
        val original = PdfStore.fileFor(ctx, uuid).readBytes()
        val bytes = backup()
        assertTrue("backup ${bytes.size} smaller than PDF ${original.size}", bytes.size < original.size)

        val c = BackupManager.check(ctx, ByteArrayInputStream(bytes))
        assertTrue(c.problems.toString(), c.ok)
        assertEquals(1, c.pdfs.size)
        assertEquals(original.size.toLong(), c.pdfs.single().second) // the full PDF is inside
        assertTrue(c.pdfs.single().third)                          // fingerprint verified
        assertTrue(c.summary().contains("compresses"))

        // Like restoring on a new device: remove the PDF from the app entirely, then restore.
        db.deleteNotebook(nb); PdfStore.deleteOrphans(ctx)
        assertFalse(PdfStore.fileFor(ctx, uuid).exists())
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertArrayEquals(original, PdfStore.fileFor(ctx, uuid).readBytes())
    }

    @Test fun damagedPdfIsDetectedAndNotRestored() {
        val (nb, uuid) = importLoosePdf(5)
        val bad = rewrite(backup()) { name, data ->
            if (name.startsWith("documents/")) data.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } else data
        }
        val c = BackupManager.check(ctx, ByteArrayInputStream(bad))
        assertFalse(c.ok)
        assertTrue(c.problems.single().contains("damaged"))

        db.deleteNotebook(nb); PdfStore.deleteOrphans(ctx)
        val r = runCatching { BackupManager.restore(ctx, ByteArrayInputStream(bad)) }
        assertTrue(r.isFailure)
        assertEquals(0, db.listNotebooks().size)            // nothing half-restored
        assertFalse(PdfStore.fileFor(ctx, uuid).exists())
    }

    @Test fun missingPdfIsReported() {
        importLoosePdf(3)
        val noPdf = rewrite(backup()) { name, data -> if (name.startsWith("documents/")) null else data }
        val c = BackupManager.check(ctx, ByteArrayInputStream(noPdf))
        assertFalse(c.ok)
        assertTrue(c.problems.single().contains("missing"))
    }

    @Test fun olderBackupsWithoutFingerprintsStillCheck() {
        importLoosePdf(3)
        val old = rewrite(backup()) { name, data ->
            if (name == "manifest.json") org.json.JSONObject(data.decodeToString()).apply { remove("documents") }.toString().toByteArray() else data
        }
        val c = BackupManager.check(ctx, ByteArrayInputStream(old))
        assertTrue(c.ok)
        assertFalse(c.pdfs.single().third) // present, but no fingerprint to compare against
        assertTrue(BackupManager.restore(ctx, ByteArrayInputStream(old)).let { true })
    }

    @Test fun notABackup() {
        val c = BackupManager.check(ctx, ByteArrayInputStream("hello".toByteArray()))
        assertFalse(c.ok)
    }
}
