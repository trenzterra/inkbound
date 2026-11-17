# OnyxNotes

A handwriting notes app for the **Onyx Boox Air 4C** (and other Boox devices), with the same
low-latency pen as the built-in Notes app, plus colour pens, unlimited notebooks and pages, PDF
export, and automatic backup to OneDrive or Google Drive.

## Features

| | |
|---|---|
| **No refresh lag** | Uses Onyx's pen SDK in *raw drawing* mode (`TouchHelper`). The e-ink controller draws ink straight from the digitizer as you write, skipping Android's render-and-refresh cycle. This is the same mechanism the built-in Notes app uses. On non-Boox devices it falls back to normal Android drawing. |
| **Pens** | Ballpoint, Fountain (pressure-sensitive), Pencil, Brush (strongly pressure-sensitive), Highlighter (translucent). Each pen keeps its own colour and thickness. Thickness can be anything from 0.5 to 60 (slider or typed number, with a live preview) or a one-tap preset. |
| **Select, copy & paste** | The **Select** tool: draw a loop around writing to select it (or tap a stroke). Drag the selection with the pen to move it. The bar at the top has Copy, Cut, Paste, Duplicate, Colour (recolour the selection) and Delete. Paste works on other pages and in other notebooks. Everything can be undone. |
| **Colours** | 15-colour palette tuned for Kaleido colour e-ink. Tap the colour dot, or tap an already-selected pen again. |
| **Eraser** | Eraser tool, the stylus's eraser end, or the side button. Erases whole strokes. |
| **Undo / redo** | Up to 200 steps per page. |
| **Unlimited** | Any number of notebooks, each with any number of pages. Insert or delete pages anywhere. Backgrounds: blank, lined, grid, dotted. |
| **Sub-notebooks** | Split any notebook into topics, shown as a numbered list. Each sub-notebook has its own pages and can contain sub-notebooks of its own. Reorder with *Move up/down*. In the editor, **☰ Sub-notebooks** opens the list and the title shows where you are (e.g. *Physics › Optics*). |
| **Organising** | ⋮ → **Move to…** on any notebook or sub-notebook moves it (with everything inside it) into another notebook or sub-notebook, or back to the top level of the library. |
| **Dates** | Every notebook and sub-notebook has its own date (starts as the day it was made). Change it with *Change date…* in the ⋮ menu. Lists can be sorted by recently edited, date (either way), name, or your own order. |
| **Import PDF** | *Import PDF* (library) or *Import PDF as sub-notebook* turns a PDF into a notebook you can write on, one page per PDF page. Tap a link with your finger: links inside the PDF jump to that page (a ↩ button takes you back), web links open in the browser after you confirm. The PDF's own table of contents opens from the contents button. You can insert blank pages between PDF pages and links still find the right page. |
| **Navigation** | ◀ ▶ buttons or a finger swipe. Tap the page number for **Go to page**: page thumbnails, a slider for long notebooks, and a box to type a page number. Swiping or pressing ▶ past the last page adds a new one. |
| **Toolbar position** | ⋮ → *Toolbar position* puts the pens and tools at the top or in a column on the left or right. |
| **Page backgrounds** | Blank, lined, grid or dotted, with adjustable spacing (line spacing / grid size / dot pitch, 3–20 mm), line width (dot size) and shade (light → black), shown in a live preview. Apply to one page or all handwritten pages of a notebook; new pages copy the page you're on, and new notebooks use your last choice. Exported PDFs use the same settings. |
| **Page shape** | New pages are the exact shape of the writing area, so there are no side margins. Imported PDF pages take the PDF's shape. ⋮ → *Fit pages to screen* reshapes an existing notebook's handwritten pages (never cutting off writing). |
| **Never lose a stroke** | Each stroke is saved to the database as soon as the pen lifts. |
| **PDF export** | Compact, fully vector PDFs. **Imported PDFs you wrote on** are exported by keeping the original file byte for byte and appending only your handwriting (a standard PDF "incremental update"), so a 55 MB, 1,500-page book exports in seconds at about its original size. Its text, links, bookmarks and forms stay exactly as they were, and pages are never re-processed, so damaged pages can't break the export. Inserted handwritten pages and deleted pages are reflected. Other notebooks (handwriting only, or mixing several PDFs) are written page by page through temporary files, with imported pages copied in as real text and damaged pages falling back to a picture. A notebook exports as one PDF including its sub-notebooks. "Export all" (as a ZIP or into a folder) mirrors the tree. |
| **Native backup** | `.onyxnotes.zip` file (an ordinary ZIP any computer, phone or the Drive/OneDrive website can open): readable **PDFs of every notebook** in folders mirroring your library (on by default, can be switched off for smaller backups), plus a standard SQLite database with every stroke (full pen data, not images), plus the original files of imported PDFs. It can be restored, and merges safely into an existing library. Each PDF is stored with a SHA-256 fingerprint: **Check a backup file** confirms a backup is complete and intact without restoring it, every backup saved to a file is read back and checked automatically, and a restore never installs a PDF that doesn't match. Backups are often smaller than their PDFs because the ZIP compresses whatever the PDFs left uncompressed. |
| **Cloud backup** | Upload straight to Google Drive or OneDrive with one button (no file picker involved), or choose a cloud file for automatic backups. File pickers always open Android's standard picker when the device has it (some e-readers substitute one that only shows local storage); **Check this device** explains exactly what's missing if Drive or OneDrive don't appear. |
| **Cloud backup (automatic)** | Automatic backup (every 6h to weekly) to a file in OneDrive or Google Drive, plus 10 rotating local copies. Also "Send backup to…" through the share sheet. |

## Install on the Air 4C

1. Get the APK: download **OnyxNotes-apk** from the latest run on this repo's
   **Actions** tab, or build it yourself (see below).
2. Copy it to the device (USB, BooxDrop, or a cloud drive) and open it with the file manager.
   Allow installing from unknown sources when asked.
3. Recommended Boox settings (long-press the app icon, then **App optimization**, or go to
   *Settings → Apps*):
   * Turn **off** "Freeze when in background" (Boox may call this "Allow background running"),
     so automatic backups can run.
   * Leave the refresh mode at the default. The pen layer doesn't depend on it.

### Setting up OneDrive / Google Drive backup

**OneDrive.** The OneDrive app never appears in Android's file picker when an app saves a *new*
file (on every Android device), only when opening an *existing* one. So OnyxNotes sets it up in two
steps: **Backup & export → Set up automatic OneDrive backup…** opens OneDrive's own upload screen
with a backup called `OnyxNotes-backup.onyxnotes.zip`. Upload it (e.g. into a new "OnyxNotes"
folder), tap **Continue**, and pick that file (☰ → OneDrive). OnyxNotes immediately updates and
re-reads the file to prove the link works, then updates it with every automatic backup; OneDrive
keeps the earlier versions.

**Google Drive (and others).** **Choose a new cloud backup file…**, tap ☰ in the picker, choose
Drive, pick a folder and save.

**Either way:** **Upload backup to Google Drive / OneDrive…** sends a backup straight to the app at
any time, and **Also copy each backup into a folder…** keeps an always-current backup in a folder
of your choice, for a sync app (e.g. one that syncs a folder with OneDrive) to upload.
**Don't see Google Drive or OneDrive? Check this device…** explains what's missing.

No passwords or API keys are stored in OnyxNotes. Access goes through Android's storage framework.

### Restoring

**Backup & export → Restore from backup file…** and pick a `.onyxnotes` file (local or from the
cloud). Notebooks missing from the device are added. If a notebook exists in both, the newer copy
wins. Nothing else is deleted.

## Build

Requirements: JDK 17+, Android SDK (platform 35). The Onyx SDK comes from Onyx's Maven
repository (`repo.boox.com`), which is already configured in `settings.gradle.kts`.

```bash
./gradlew :app:testDebugUnitTest   # storage / backup / restore tests
./gradlew :app:assembleRelease     # app/build/outputs/apk/release/app-release.apk
```

### Signing

Release builds are signed with your permanent key, which is never committed:

* **Local builds:** create `keystore.properties` in the project root (it's gitignored):
  ```properties
  storeFile=/path/to/onyxnotes-release.jks
  storePassword=…
  keyAlias=onyxnotes
  keyPassword=…
  ```
* **GitHub Actions:** add the repository secrets `ONYXNOTES_KEYSTORE_BASE64` (the .jks file,
  base64-encoded), `ONYXNOTES_KEYSTORE_PASSWORD`, `ONYXNOTES_KEY_ALIAS` and `ONYXNOTES_KEY_PASSWORD`.

Without a key, the build falls back to a throwaway debug key and prints a warning. CI then names
the artifact `…-DEBUG-KEY-do-not-install`. Keep the key and its password backed up: Android only
installs updates signed with the same key.

## Code map

```
app/src/main/java/com/onyxnotes/
  ink/OnyxInkInput.kt      Boox raw-drawing pen (TouchHelper) — the low-latency path
  ink/InkInput.kt          input abstraction + generic fallback for non-Boox devices
  ink/InkCanvasView.kt     writing surface: page bitmap, erasing, finger swipe
  ink/StrokeRenderer.kt    pen styles + page backgrounds (shared by screen, thumbnails, PDF)
  data/NotesDatabase.kt    SQLite schema & queries (notebooks → pages → strokes, imported PDFs)
  pdf/PdfStore.kt          PDF import (links + contents via PdfBox), page rendering (PdfRenderer)
  data/DbWriter.kt         app-lifetime serial write queue
  export/PdfExporter.kt    vector PDF export
  backup/BackupManager.kt  .onyxnotes backup / merge-restore
  backup/AutoBackup.kt     scheduled local + cloud backups (WorkManager)
  ui/                      library, sub-notebook list, editor, backup screens
```

Strokes are stored in a fixed 1404 × 1872 page space (the Air 4C's panel resolution), with points
packed as little-endian `float` triples `(x, y, pressure 0..1)`.
