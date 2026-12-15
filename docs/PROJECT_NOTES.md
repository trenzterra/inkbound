# Inkbound: project notes

A summary of what has been built, how it works, and the decisions made along the way, so work
can pick up in a new session without losing context. Keep this file up to date when things change.

Target device: **Onyx Boox Air 4C** (Android 13, colour e-ink, 64-bit ARM). The app is a native
Kotlin handwriting notes app, written for the Boox pen SDK.

---

## 0. Name

- The app is **Inkbound**, app ID `com.inkbound` (Transcriber: `com.inkbound.transcriber`). It was
  **OnyxNotes** (`com.onyxnotes`) until Dec 2026 and was renamed so it doesn't look like an official
  Onyx / Boox product. The app ID changed too (the user's choice), so it's a separate install:
  notes move across with Backup → Restore.
- **Compatibility kept on purpose:** restore and "Check a backup" accept old backups, which hold
  `onyxnotes.db` (`BackupManager.LEGACY_DB_ENTRY`) and are named `….onyxnotes.zip`. CI accepts
  secrets named `ONYXNOTES_…` as well as `INKBOUND_…`. The signing key's alias is still `onyxnotes`
  (it's inside the key file, which is unchanged).
- References to the **Onyx pen SDK** (`com.onyx.android.sdk`, `OnyxInkInput`, comments about Boox)
  stay: they name the third-party library the app uses.
- The GitHub repository was renamed too: `trenzterra/inkbound` (the old address redirects).

## 1. Features (what the user sees)

### Notebooks and pages
- Unlimited notebooks, **sub-notebooks** (shown as a list; can be moved between notebooks), unlimited pages.
- Notebooks have a changeable **date** and can be **sorted** (recent, name, date, manual).
- Page shape follows the screen (fit to viewport). A page picker offers "go to page".
- **Page styles**: Blank, Lined, Grid, Dotted, **Tasks (planner)**. Backgrounds are customisable (spacing, line width or dot size, shade).
- **Toolbar** with graphical buttons. It can sit at the top or on the left or right side.
- **New notebook dialog**: a Name field at the top, with page styles listed below it in one scrolling view. Choosing the planner style swaps the *suggested* name to "Planner"; a name the user typed is kept.

### Writing
- Pens: Ballpoint, Fountain, Pencil, Brush, Highlighter. Each has its own colour (palette tuned for colour e-ink) and width (presets plus a custom width).
- Uses Onyx **low-latency raw drawing** (TouchHelper) for the pen.
- **Eraser**: tap the eraser again (or long-press it) for options:
  - erase **whole strokes**, or **only where touched** (splits strokes);
  - four sizes.
  - Erasing is **live**: ink disappears under the pen as it moves. One undo step per gesture.
  - The pen's side button also erases.
- **Selection tool**: lasso or tap, then move, copy, cut, paste, duplicate, recolour or delete. The **Hear** button plays the audio for the selected writing.
- **Text tool**: tap with the pen to type at that spot (the box wraps at the right margin). Tap text to edit it, change its size or delete it; drag to move it. Text is drawn *under* the ink, exported as real PDF text, and undoable.
- Undo and redo.

### PDF
- **Import a PDF** (via the Files picker, using GET_CONTENT so the sidebar lists other apps such as OneDrive and Drive). Links work, and the PDF's table of contents is available.
- **Export to PDF** in vector form, compact, and fine for very large notebooks.
  - Notebooks made from a single imported PDF are exported by keeping the original file and appending only the ink (incremental update).
  - Typed text becomes real PDF text, using the device's Roboto font, embedded.

### Audio
- **Recording** runs in a foreground service and keeps going in the background and with the screen off (notification with Pause, Resume and Stop). It is AAC at about 28 MB per hour.
- Writing done while recording is **linked to the audio**. To hear the moment something was written, use any of:
  - the **Listen tool** (pen tap);
  - a finger tap;
  - selection → **Hear**.
  Note: finger taps may not reach the app on the user's Boox, which is why the Listen tool exists.
- **Multiple clips per notebook.** A clips panel (button next to the mic, or ⋮ → Audio clips):
  - record a clip, import an audio file (MP3, M4A, WAV, OGG, FLAC and others), save all clips to a folder;
  - per clip: play, go to page, rename, save to, share, delete.
  - A clip can be played while another is recording.
- **Transcription**, on-device and English only, using Whisper via whisper.cpp:
  - Models: Standard `base.en` (148 MB), Fast `tiny.en` (78 MB), Most accurate `small.en-q5_1` (190 MB). The model downloads once from Hugging Face and is checked by SHA-256.
  - Runs in a background service in 5-minute pieces cut at quiet moments, and resumes after interruption.
  - Transcript view: tap a line to play it; copy, share or save as `.txt`; **put the transcript on the page** as typed text (it continues onto new pages if long).
  - **Search what was said** across all notebooks.

### Planner (calendar organiser)
- A notebook with the **Tasks (planner)** style. Each page is a **day**, titled with its date, with rows of checkbox + task line.
- Write tasks with the pen. **Any mark in the box = done.**
- **Carry-over**: opening the planner on a new day shows today's page with every unticked task copied in.
  - Carry-over is tracked **per task row**, so tasks are never copied twice.
  - If days are skipped, tasks go to the next day actually used.
- **Pages only for days you write on**: auto-made day pages are *drafts* until something is written, ticked or erased on them; an untouched draft is deleted. This applies to today's page, days opened from the calendar, the next day, and extra pages.
- **+ menu** in a planner: *Another page for this day*, *Next day*, *Move unfinished tasks to <next day>* (available any time, not only at midnight).
- Moved tasks show **→** in their box on the day they left. On the new day the box shows the **date they were first written** (for example "23 Nov"), kept across repeated moves.
- **Calendar button**: month grid with each day's open-task count (or ✓). Tap a day to go there; Previous / Next / Today buttons.
- The page label shows the date, for example "Tue 24 Nov · today · 2/3".

### Backups and cloud
- Backup file `….inkbound.zip`, an ordinary ZIP containing:
  - the database;
  - original imported PDFs;
  - audio;
  - optionally each notebook as a PDF;
  - `manifest.json` with SHA-256 fingerprints, and a README.
- Restore merges by uuid, never deletes, and refuses damaged files. "Check a backup file" is available.
- **Automatic backups** (WorkManager):
  - **Scheduled** run every 3 h, 6 h, 12 h, **daily (default)**, every 2 days or weekly. It writes a dated backup to the chosen folder (keeping the newest 10) **and uploads to the cloud**.
  - **After leaving a notebook**, or when a recording or transcription finishes, after about 2 minutes: a backup **on the device only**, with no upload. *User asked for this: cloud uploads must not happen on every notebook exit.*
  - **Back up now** backs up and uploads immediately.
  - A run is skipped if nothing changed. Failed uploads are retried using the same backup.
- **Cloud: Google Drive and OneDrive only** (user's choice).
  - Device-code sign-in using the **user's own app registrations**.
  - OneDrive uses scope `Files.ReadWrite offline_access` and a regular folder (default "Inkbound Backups", choosable). Google uses scope `drive.file` and a named folder.
  - The cloud also gets readable copies: `PDFs/<notebook path>.pdf`, `Audio/<path>/<clip>.<ext>` and transcripts as `.txt`.
- The backup screen was deliberately kept **simple** at the user's request.

### File pickers
- All file and folder choices open Android's **Files (DocumentsUI)** picker explicitly. Import and restore use GET_CONTENT, so other apps appear in the sidebar.

---

## 2. Boox / e-ink lessons (important, learned the hard way)

1. **Never switch raw drawing off and on automatically while the user may be writing.**
   - An "idle release" (toggling every 1.5 s or 5 s to let toolbar updates through) caused **lost and vanishing strokes**. It was removed.
   - Toolbar touches may still pause the pen layer briefly (about 350 ms), but **never while the pen is down or within 400 ms of pen input**, so a palm resting on a toolbar can't cut a stroke.
2. **Re-enabling raw drawing resets the SDK's drawing settings**, which once made the eraser draw black ink. `OnyxInkInput.enableRaw()` re-applies the pen settings every time.
3. **Pausing the pen layer drops the fast ink.** Repaint the area of ink added since the last repaint from our own bitmap (`InkCanvasView.inkDirty`), or strokes vanish until a full refresh.
4. **Toolbars can look frozen** because pen mode holds back other views' screen updates. Fix used: `EpdController.refreshScreen(view, GU)` after toolbar taps, and DU every second for the recording timer and player. This doesn't touch the pen layer.
5. **Eraser**: raw drawing is *off* while the eraser tool is selected. The stylus MotionEvents are handled directly for live erasing, with DU updates during the gesture and a full-quality redraw at the end.
6. **Finger taps on the page may never reach the app** on the user's Boox. Always offer a pen-based way to do things (Listen tool, Text tool).
7. A **top-right dead spot** where ink didn't show turned out to be a **system overlay**, not the app. The workaround was reverted at the user's request.
8. The user did **not** want a keep-screen-awake / wake-lock feature. It was removed.
9. `RectF.union(x, y)` only moves one side per call, so a single point gives a broken box. Use `Selection.extent()`.

---

## 3. Architecture (package map)

Code is under `app/src/main/java/com/inkbound/`.

| Package | Contents |
|---|---|
| `data` | `Models.kt` (Notebook, Page, Stroke, TextBox, PageTemplate, PenType, BackgroundStyle), `NotesDatabase.kt` (SQLiteOpenHelper), `DbWriter` (serial DB queue), `Planner.kt` (planner layout, analysis, carry-over, drafts), `PageSizes` |
| `ink` | `InkCanvasView` (SurfaceView page; strokes and text boxes, eraser, selection, tap tools), `InkInput` (generic touch input), `OnyxInkInput` (Boox raw drawing, live eraser, EPD refresh), `StrokeRenderer`/`PageRenderer` (drawing, templates), `Selection` (geometry, area erase), `TextRenderer` (StaticLayout text, splitting) |
| `pdf` | `PdfStore` (imported PDFs), `PageComposer` (page drawing for thumbnails and pickers) |
| `export` | `PdfExporter` (vector export, `PdfInkPainter` also draws text), `OriginalPdfExport` (incremental save onto the original PDF) |
| `audio` | `RecordingService`, `AudioPlayer`, `AudioFiles` (file types, import, save all, repair), `Recording` + `AudioTimeline` |
| `transcribe` | `Whisper` (JNI wrapper, models, download), `Pcm` (MediaCodec decoder + resampler, chunking), `Transcriber` (piecewise loop), `TranscribeService`, `Transcript` |
| `backup` | `BackupManager` (write, check, restore and merge), `AutoBackup` (WorkManager schedule, device-only vs cloud runs) |
| `cloud` | `CloudAccount` (device-code OAuth), `OneDriveAccount`, `GoogleDriveAccount`, `Http`, `PdfSync` (PDFs, audio and transcripts in the cloud), `CloudSetup` |
| `ui` | `MainActivity` (library), `NotebookActivity` (editor; tools, audio, transcripts, text, planner, calendar), `NotebookActions`, `BackupActivity`, `Pickers`, others |

**Native code**: `app/src/main/cpp/`.
- whisper.cpp **v1.9.5** is vendored and pruned (MIT licence included), with a JNI bridge in `whisper_jni.cpp`.
- ggml is built with `GGML_BACKEND_DL` + `GGML_CPU_ALL_VARIANTS`: one CPU library per ARM generation, and the best one is loaded at run time from `nativeLibraryDir`.
- It uses `c++_static`, `useLegacyPackaging = true` (libraries are extracted on install), and the ABI is **arm64-v8a only**.

### Database schema versions (migrations only ever add)

| Version | Change |
|---|---|
| v2 | sub-notebooks |
| v3 | notebook dates + imported PDFs |
| v4 | per-page size |
| v5 | page background style |
| v6 | audio recordings |
| v7 | clip file type (`ext`) |
| v8 | transcripts (`transcript`, `transcript_upto`, `transcript_done`) |
| v9 | `texts` table (text boxes) |
| v10 | `pages.day`, `pages.carried` (planner) |
| v11 | `pages.draft`, `pages.carry_from` (planner drafts; `carry_from` holds pending rows as JSON) |
| v12 | `pages.carried_rows` (per-row carry-over) |

Backups copy every table, and restore handles backups from older versions.

---

## 4. Building, testing, signing

- **Toolchain**:
  - JDK 17;
  - Android SDK at `/opt/android-sdk`;
  - **NDK 27.2.12479018** and **CMake 3.22.1**. Install with:
    ```
    sdkmanager "ndk;27.2.12479018" "cmake;3.22.1"
    ```
- **Commands**: `./gradlew :app:testDebugUnitTest` (Robolectric; **122 tests**, all passing at the time of writing) and `./gradlew :app:assembleRelease`.
- **Cloud session environment**:
  - Builds used a Gradle init script that puts a Google-hosted Maven Central mirror first, also for Robolectric (`robolectric.dependency.repo.url`):
    ```
    https://maven-central.storage-download.googleapis.com/maven2/
    ```
  - The environment's allowed hosts include `repo.boox.com`, `jitpack.io`, `dl.google.com`, Hugging Face and its CDN (`us.aws.cdn.hf.co`) for model tests.
- **Testing the speech engine** on a computer: `app/src/main/cpp/CMakeLists.txt` also builds for desktop with JNI. The x86 ggml sources must be copied back in, because they are pruned from the vendored copy. The test ran with whisper.cpp's `samples/jfk.wav`.
- **Release signing**:
  - Permanent key, certificate `CN=Inkbound, O=Personal`, SHA-256 `98c490fbdaad66b8f084203c56fb5dfb90352c090130bff6dc4e55b14e6cb724`.
  - Read from `keystore.properties` (gitignored), or from CI secrets `INKBOUND_KEYSTORE_BASE64`, `_PASSWORD`, `INKBOUND_KEY_ALIAS`, `_KEY_PASSWORD` (see `.github/workflows/build.yml`).
  - The `.jks`, its base64 copy and the passwords note were sent to the user earlier. **They must be kept safe**: without the key, updates can't install over the existing app.
- **Git**: development branch `ccr-07657ef6-iryg9q` on `trenzterra/inkbound` (its default branch). Signed APKs: Releases → `latest`.
- **Installing**: APKs are sideloaded. As of Nov 2026, Google's developer verification doesn't block direct installs, but it may from 2027 (advanced install flow, ADB, or a verified developer account).

---

## 5. Things still to verify on the device / open items

- Planner day pages, drafts, the move-tasks option and the date labels: not yet tried on the Boox.
- Whether the toolbar still freezes now that `refreshScreen` is used, and whether the once-a-second refresh flickers.
- Live eraser speed on pages with lots of ink.
- Transcription speed on the Air 4C, and audio decoding (MediaCodec) for imported clip formats.
- The selection and eraser tools don't affect typed text. Text is moved and deleted with the Text tool.
- Undo of a long transcript placed on the page only covers the first page.

---

## 5a. Transcriber (phone app, `transcriber/` module)

Added Nov 2026 at the user's request: a standalone **Android phone** app (not iPhone) to transcribe an
uploaded file on the phone, **with speaker labels**. Details in `transcriber/README.md`.

- Package `com.inkbound.transcriber`, targetSdk 35, arm64 only, same release key as Inkbound.
- Reuses Inkbound' native build (`app/src/main/cpp`). `Whisper.kt` must stay in package
  `com.inkbound.transcribe` (JNI names). `Pcm.kt`/`Transcript.kt` are copies: keep them in step.
- Speaker diarization in Kotlin with ONNX Runtime (Maven Central `onnxruntime-android`): pyannote
  segmentation 3.0 + 3D-Speaker CAM++ (English, VoxCeleb). A Python prototype gave the same
  speakers as the Kotlin port on 371 of 372 lines of a 33-minute meeting. sherpa-onnx itself
  wasn't usable (its Android libraries are only on GitHub releases).
- Jobs: `filesDir/jobs/<id>/` with a copy of the audio and `job.json`; `TranscribeService`
  (foreground, dataSync) runs them one at a time and resumes after a stop.
- Not yet tried on a real phone: speed, memory on long recordings, the share sheet.
- Cloud session builds: Maven Central rate-limits (429), so use the Google mirror init script
  (section 4).

## 6. User preferences to remember

- Keep the UI simple; avoid clutter in the backup screen.
- Cloud: Google Drive and OneDrive only, with the user's own registrations and a chosen folder.
- Cloud backups only on a schedule (every few hours or daily), **not** on every notebook exit.
- Transcription: on-device and English only.
- No keep-awake feature.
- Planner: pages only for days with writing; carry-over automatic or on request; moved tasks show their origin date.
- Writing reliability comes first: never interrupt the pen layer while the user might be writing.
