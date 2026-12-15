# Inkbound

A handwriting notes app for the **Onyx Boox Air 4C** (and other Boox devices), with the same
low-latency pen as the built-in Notes app, plus colour pens, unlimited notebooks and pages, PDF
export, and automatic backup to OneDrive or Google Drive.

> **Formerly OnyxNotes.** The app was renamed (and given a new app ID, `com.inkbound`) so its name
> doesn't suggest an official Onyx / Boox product. To move your notes from the old app: in OnyxNotes,
> **Backup → Back up now** (or use a recent automatic backup); install Inkbound; in Inkbound, **Backup →
> Restore from backup file** and pick that backup; check your notebooks, then uninstall OnyxNotes.
> Inkbound reads old `….onyxnotes.zip` backups. Cloud accounts and the speech model need setting up
> again in the new app.

## Features

| | |
|---|---|
| **No refresh lag** | Uses Onyx's pen SDK in *raw drawing* mode (`TouchHelper`). The e-ink controller draws ink straight from the digitizer as you write, skipping Android's render-and-refresh cycle. This is the same mechanism the built-in Notes app uses. On non-Boox devices it falls back to normal Android drawing. |
| **Pens** | Ballpoint, Fountain (pressure-sensitive), Pencil, Brush (strongly pressure-sensitive), Highlighter (translucent). Each pen keeps its own colour and thickness. Thickness can be anything from 0.5 to 60 (slider or typed number, with a live preview) or a one-tap preset. |
| **Select, copy & paste** | The **Select** tool: draw a loop around writing to select it (or tap a stroke). Drag the selection with the pen to move it. The bar at the top has Copy, Cut, Paste, Duplicate, Colour (recolour the selection) and Delete. Paste works on other pages and in other notebooks. Everything can be undone. |
| **Audio recording** | The microphone button records audio into the notebook, and keeps recording in other apps and with the screen off (a notification offers Pause / Resume / Stop). Everything you write meanwhile is linked to the audio: **pick the *Listen* tool and tap any writing with the pen (or tap it with your finger, or select it and tap *Hear*) to hear what was being said when you wrote it**. A notebook can hold any number of **audio clips**: the clips button next to the microphone (or ⋮ → *Audio clips…*) lists them with a ▶ to play any clip at any time (even while another one is recording), and lets you record a new clip, **add an audio file** (MP3, M4A, WAV, OGG, FLAC…; it's copied into the notebook), **save all clips to a folder**, or per clip: go to page, rename, *Save to…*, share, delete. Recorded clips are AAC (~28 MB per hour), stay playable even if recording is cut off, all clips are included in backups (with fingerprints), restored with them, and uploaded to the cloud under "Audio/". On Boox, turn off freezing for Inkbound so long recordings aren't stopped. |
| **Planner** | Create a notebook with the *Tasks (planner)* page style. Each page is a day (titled with its date), with a checkbox and a line per task: write tasks with the pen and tick a box (any mark in it counts) when it's done. When you open the planner on a new day, today's page is shown with every task that wasn't ticked copied onto it. Pages are only kept for days you write on: a day page (or extra page) you leave without writing, ticking or erasing anything is removed again, and its carried tasks then go to the next day you do use. You can also move unfinished tasks to the next day any time with **+ › Move unfinished tasks to …**; moved tasks get an arrow (→) in their box on the day they left, and on the new day their box shows the date they were first written (e.g. “23 Nov”, kept however many times they move), and only tasks that haven't moved yet are ever copied, so moving again later (or the automatic move next morning) adds just the new ones. The calendar button shows a month with each day's open tasks (or ✓); tap a day to go to it. **+** offers *Another page for this day* (a day can have several pages; their open tasks are all carried over and counted together) or *Next day*; swiping past the last page goes to the next day. |
| **Text** | The *Text* tool: tap the page with the pen to type there (the box runs to the right margin and wraps); tap typed text to edit it, change its size or delete it; drag it with the pen to move it. Text is drawn under the ink, so you can mark it up by hand. It's real text in exported PDFs (selectable and searchable), and is included in backups. Undo works. |
| **Eraser** | Tap the eraser again (or long-press it) for its options: erase **whole strokes**, or **only where touched** (like a real eraser, splitting strokes), in four sizes. Undo works for both. |
| **Transcription** | Any clip can be transcribed to text **on the device** (English, with Whisper via whisper.cpp; audio is never uploaded). Clip ⋮ → *Transcribe*, or *Transcribe all clips* in the clips panel. The first time, you choose a speech model, which downloads once: Standard (148 MB, recommended), Fast (78 MB) or Most accurate (190 MB). Each download is checked against its SHA-256 fingerprint. Transcription runs in the background with a progress notification, works through long clips 5 minutes at a time and **continues where it stopped** if it was interrupted. The transcript shows a time on each line; **tap a line to hear it**. You can copy, share or save it as a text file, or **put it on the page** as typed text (tap where it should start; a long transcript continues on new pages). *Search what was said…* finds words across the transcripts of every notebook. Transcripts are in backups (restored with their clips) and uploaded to the cloud as a .txt next to the audio. |
| **Colours** | 15-colour palette tuned for Kaleido colour e-ink. Tap the colour dot, or tap an already-selected pen again. |
| **Eraser** | Eraser tool, the stylus's eraser end, or the side button. Erases whole strokes. |
| **Undo / redo** | Up to 200 steps per page. |
| **Unlimited** | Any number of notebooks, each with any number of pages. Insert or delete pages anywhere. Backgrounds: blank, lined, grid, dotted. |
| **Sub-notebooks** | Split any notebook into topics, shown as a numbered list. Each sub-notebook has its own pages and can contain sub-notebooks of its own. Reorder with *Move up/down*. In the editor, **☰ Sub-notebooks** opens the list and the title shows where you are (e.g. *Physics › Optics*). |
| **Organising** | ⋮ → **Move to…** on any notebook or sub-notebook moves it (with everything inside it) into another notebook or sub-notebook, or back to the top level of the library. |
| **Dates** | Every notebook and sub-notebook has its own date (starts as the day it was made). Change it with *Change date…* in the ⋮ menu. Lists can be sorted by recently edited, date (either way), name, or your own order. |
| **Import PDF** | *Import PDF* (library) or *Import PDF as sub-notebook* opens Android's Files picker in "get content" mode: its ☰ sidebar lists storage locations *and* other apps that can provide files (file managers, OneDrive, Google Drive, Photos…), so PDFs can come from anywhere; it turns a PDF into a notebook you can write on, one page per PDF page. Tap a link with your finger: links inside the PDF jump to that page (a ↩ button takes you back), web links open in the browser after you confirm. The PDF's own table of contents opens from the contents button. You can insert blank pages between PDF pages and links still find the right page. |
| **Navigation** | ◀ ▶ buttons or a finger swipe. Tap the page number for **Go to page**: page thumbnails, a slider for long notebooks, and a box to type a page number. Swiping or pressing ▶ past the last page adds a new one. |
| **Toolbar position** | ⋮ → *Toolbar position* puts the pens and tools at the top or in a column on the left or right. |
| **Page backgrounds** | Blank, lined, grid or dotted, with adjustable spacing (line spacing / grid size / dot pitch, 3–20 mm), line width (dot size) and shade (light → black), shown in a live preview. Apply to one page or all handwritten pages of a notebook; new pages copy the page you're on, and new notebooks use your last choice. Exported PDFs use the same settings. |
| **Page shape** | New pages are the exact shape of the writing area, so there are no side margins. Imported PDF pages take the PDF's shape. ⋮ → *Fit pages to screen* reshapes an existing notebook's handwritten pages (never cutting off writing). |
| **Never lose a stroke** | Each stroke is saved to the database as soon as the pen lifts. |
| **PDF export** | Compact, fully vector PDFs. **Imported PDFs you wrote on** are exported by keeping the original file byte for byte and appending only your handwriting (a standard PDF "incremental update"), so a 55 MB, 1,500-page book exports in seconds at about its original size. Its text, links, bookmarks and forms stay exactly as they were, and pages are never re-processed, so damaged pages can't break the export. Inserted handwritten pages and deleted pages are reflected. Other notebooks (handwriting only, or mixing several PDFs) are written page by page through temporary files, with imported pages copied in as real text and damaged pages falling back to a picture. A notebook exports as one PDF including its sub-notebooks. "Export all" (as a ZIP or into a folder) mirrors the tree. |
| **Backups** | **Automatic uploads to Google Drive and/or OneDrive** after a one-time set-up (see below). **Back up to Google Drive / OneDrive** also hands a single backup to those apps. **Automatic backups** run on a schedule you choose (every 3 h – weekly; daily by default) and go to a folder you choose on the device and to the connected cloud accounts, keeping the newest 10. Shortly after you close a notebook there's also a backup on the device only; cloud uploads wait for the next scheduled backup (or *Back up now*). A backup (`….inkbound.zip`) is an ordinary ZIP: every notebook as a PDF (optional, on by default), all notes with full pen data, and the original files of imported PDFs, each with a fingerprint. Restoring adds missing notebooks, keeps the newer copy of any notebook in both places, never deletes anything, and refuses damaged files. Backups in Drive or OneDrive can be restored from the picker. |

## Transcriber (phone app)

This repository also has **Transcriber**, a separate Android phone app: pick or share a
recording, and it's transcribed on the phone with the same speech engine, optionally labelled
with who spoke when. See [transcriber/README.md](transcriber/README.md). Its APK is the
**Transcriber-apk** artifact of each Actions run.

## Install on the Air 4C

1. Get the APK: download **Inkbound-apk** from the latest run on this repo's
   **Actions** tab, or build it yourself (see below).
2. Copy it to the device (USB, BooxDrop, or a cloud drive) and open it with the file manager.
   Allow installing from unknown sources when asked.
3. Recommended Boox settings (long-press the app icon, then **App optimization**, or go to
   *Settings → Apps*):
   * Turn **off** "Freeze when in background" (Boox may call this "Allow background running"),
     so automatic backups can run.
   * Leave the refresh mode at the default. The pen layer doesn't depend on it.

### Automatic backup to Google Drive and OneDrive

Inkbound uploads every automatic backup straight to Google Drive and/or OneDrive once you've
connected them. Google and Microsoft only let an app use your Drive / OneDrive if it's registered
with them, and since Inkbound is your own app, you register it once (free, ~10 minutes each, on a
computer). You then paste the ID(s) into Inkbound: **Backup & export → Set up Google Drive… /
Set up OneDrive…**. Sign-in uses a short code: Inkbound shows it, you open the web page it names
on your phone or computer (or the Boox browser), sign in and type the code.

**Choosing the folder:** once connected, tap **Choose folder…**. For OneDrive you browse your
folders (or make a new one) and pick one; the default is "Inkbound Backups" at the top of your
OneDrive. Google only lets this kind of sign-in see folders Inkbound created, so for Google Drive
you name a new folder (default "Inkbound Backups") and can then move it anywhere in Drive:
Inkbound follows it. The newest 10 backups are kept in the chosen folder.

**PDFs in the cloud:** with **Also upload each notebook as a PDF** (on by default), the cloud
folder also gets a **PDFs** folder with every notebook as its own PDF, arranged like your library
(sub-notebooks in folders). Only notebooks that changed are uploaded again; PDFs of notebooks you
rename or delete are moved or removed.

**Access:** Google Drive access is limited to files Inkbound creates (*drive.file*). OneDrive
access is to your files (*Files.ReadWrite*), which is what allows choosing a folder; Inkbound only
lists folders and only writes and removes its own backup files.

**Google Drive**

1. Open <https://console.cloud.google.com>, signed in with the Google account whose Drive you'll
   use. Create a project (e.g. "Inkbound").
2. **APIs & Services → Library**, search **Google Drive API**, click **Enable**.
3. **Google Auth Platform** (older consoles: **APIs & Services → OAuth consent screen**) →
   **Get started**: app name "Inkbound", your email for support and contact, audience
   **External**, then **Create**.
4. **Audience → Publish app** and confirm (status "In production"). While an app is in "Testing",
   Google ends its sign-ins after 7 days. Inkbound only asks for the *drive.file* permission, which
   doesn't need a review by Google.
5. **Clients → Create client**: application type **TVs and Limited Input devices**, name
   "Inkbound" → **Create**. Copy the **Client ID** and **Client secret**.
6. In Inkbound: **Set up Google Drive…**, paste both, **Save & connect**, and follow the code
   screen. If Google warns that it hasn't verified the app, that's because it's your own private
   app: choose to continue.

Backups go to a folder called **Inkbound Backups** in your Drive (you can move or rename it).

**OneDrive**

1. Open <https://entra.microsoft.com>, signed in with the Microsoft account that has your OneDrive.
   (If it asks you to create a directory or a free Azure account first, do that; it costs nothing.)
2. **Applications → App registrations → New registration**: name "Inkbound", supported account
   types **Personal Microsoft accounts only**, no redirect URI → **Register**.
3. On the **Overview** page, copy the **Application (client) ID**.
4. **Authentication → Advanced settings → Allow public client flows → Yes → Save.**
5. In Inkbound: **Set up OneDrive…**, paste the ID, **Save & connect**, and enter the code at the
   page shown (microsoft.com/devicelogin).

Backups go to the folder you choose with **Choose folder…** (default "Inkbound Backups").
If you connected OneDrive with an earlier version, the backup screen asks you to **connect
again** once (Inkbound now asks for access to your files so you can choose the folder).

**Good to know**

* On the Boox, allow Inkbound to run in the background (long-press the app icon → App
  optimization → turn off freezing), or uploads can only happen while the app is open.
* If an upload fails (no Wi-Fi, for example), the backup is still saved on the device and the upload
  is retried later. The backup screen shows the last upload and any problem.
* **Back up to Google Drive / OneDrive** (in "Or send one backup through the app") still works
  without any of this, by handing a backup to the Drive or OneDrive app.
* Automatic backups are also saved on the device: **Choose backup folder on this device…**
  (e.g. Documents/Inkbound); the newest 10 are kept there.

### Restoring

**Backup & export → Restore from a backup…** and pick a backup file (on the device, or in Google
Drive / OneDrive via ☰ in the picker). Notebooks missing from the device are added. If a notebook exists in both, the newer copy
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
  storeFile=/path/to/inkbound-release.jks
  storePassword=…
  keyAlias=inkbound
  keyPassword=…
  ```
* **GitHub Actions:** add the repository secrets `INKBOUND_KEYSTORE_BASE64` (the .jks file,
  base64-encoded), `INKBOUND_KEYSTORE_PASSWORD`, `INKBOUND_KEY_ALIAS` and `INKBOUND_KEY_PASSWORD`.

Without a key, the build falls back to a throwaway debug key and prints a warning. CI then names
the artifact `…-DEBUG-KEY-do-not-install`. Keep the key and its password backed up: Android only
installs updates signed with the same key.

## Code map

```
app/src/main/java/com/inkbound/
  ink/OnyxInkInput.kt      Boox raw-drawing pen (TouchHelper) — the low-latency path
  ink/InkInput.kt          input abstraction + generic fallback for non-Boox devices
  ink/InkCanvasView.kt     writing surface: page bitmap, erasing, finger swipe
  ink/StrokeRenderer.kt    pen styles + page backgrounds (shared by screen, thumbnails, PDF)
  data/NotesDatabase.kt    SQLite schema & queries (notebooks → pages → strokes, imported PDFs)
  pdf/PdfStore.kt          PDF import (links + contents via PdfBox), page rendering (PdfRenderer)
  data/DbWriter.kt         app-lifetime serial write queue
  export/PdfExporter.kt    vector PDF export
  backup/BackupManager.kt  .inkbound backup / merge-restore
  backup/AutoBackup.kt     scheduled backups into a chosen folder + cloud uploads (WorkManager)
  cloud/                   Google Drive & OneDrive: code sign-in, chunked uploads, pruning
  ui/                      library, sub-notebook list, editor, backup screens
```

Strokes are stored in a fixed 1404 × 1872 page space (the Air 4C's panel resolution), with points
packed as little-endian `float` triples `(x, y, pressure 0..1)`.
