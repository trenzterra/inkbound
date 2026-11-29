# Transcriber (Android phone app)

A small phone app, in the same repository as OnyxNotes, that turns a recording into text **on the
phone**, and can say **who spoke when**.

- **Pick a file** ("Transcribe a file"), or **share** a recording to Transcriber from another app
  (voice recorder, Files, WhatsApp, a cloud drive). MP3, M4A, AAC, WAV, OGG, FLAC, and the sound of
  video files all work (anything Android can decode).
- **Speakers**: *Work out how many* or a number of people (2–10), or *Don't label speakers*.
  Each part of the transcript is labelled Speaker 1, Speaker 2… in the order they first speak. Tap
  a label to give it a name. *Find speakers again…* redoes only the labels (e.g. with the right
  number of people) without transcribing again.
- **Speech model**: Fast (78 MB), Standard (148 MB) or Most accurate (190 MB, the default:
  best with accents and meetings). English only.
- Runs in the background with a progress notification; you can leave the app or turn the screen
  off. A stopped transcription continues where it stopped.
- Tap any part of the transcript to hear it; long-press to copy it. **Share**, **Copy** or **Save
  as a text file** (with speaker names and times).
- Nothing is uploaded. The internet is only used to download the models once (from Hugging Face,
  each checked by SHA-256): the speech model, plus 36 MB of speaker models if you label speakers.
  *Free up space…* removes downloaded models.

## How speaker labelling works

`Diarizer.kt`, run with ONNX Runtime (`OnnxModels.kt`):

1. **pyannote segmentation 3.0** (MIT licence, 6 MB) looks at 10-second windows every 2 seconds
   and says, for each ~17 ms, which of up to three people in that window is talking.
2. For each person in a window, the speech where only they talk is turned into a **voiceprint**
   by the **3D-Speaker CAM++** model trained on VoxCeleb (Apache 2.0, 30 MB). Its input is an
   80-band Kaldi filterbank (`Fbank.kt`, checked against kaldi-native-fbank in `FbankTest`).
3. Voiceprints are grouped by average-linkage clustering on cosine distance (`Clustering`). With
   *Work out how many*, voices closer than 0.6 count as the same person, and groups with less than
   10 s of speech (coughs, crosstalk) are joined to the nearest real speaker. With a number of
   people, the groups are split or joined until there are that many.
4. The windows are combined into turns, and each transcript line goes to the speaker heard most
   during it (`Speakers.kt`).

This follows the pyannote / sherpa-onnx approach. On a 33-minute meeting it found 6 speakers whose
turns matched the conversation, and took about 2½ minutes on a 4-core desktop CPU; expect a few
minutes on a phone, after the transcription itself.

Limits: people talking over each other, very short interjections ("yes", "okay") and two similar
voices can be mixed up. Telling it the number of people usually helps.

## Building

`./gradlew :transcriber:testDebugUnitTest` and `./gradlew :transcriber:assembleRelease`
(64-bit ARM only). The speech engine is built from OnyxNotes' `app/src/main/cpp`;
`Pcm.kt` and `Transcript.kt` are copies of OnyxNotes' files, and `Whisper.kt` is adapted from it.
The release key is the same as OnyxNotes' (`keystore.properties` or the CI secrets). GitHub
Actions uploads **Transcriber-apk** next to OnyxNotes-apk.

`RealModelsTest` runs the real speaker models when `TRANSCRIBER_TEST_MODELS` points to a folder
with `speaker-segmentation.onnx`, `speaker-embedding.onnx` and `2-two-speakers-en.wav`; it's
skipped otherwise.
