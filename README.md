# MiraEdit Android app

MiraEdit is a native Android app in Kotlin and Jetpack Compose. It does not need the existing Python server, Termux, or Termux:API. The original `JarvisEdit/` project is left intact; its verified editing logic is ported into this app and runs on-device with FFmpegKit.

## Open and build

Open the `MiraEdit/` folder in Android Studio, let Gradle sync, then choose **Build > Build Bundle(s) / APK(s) > Build APK(s)**. The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

For a machine with JDK 17, Android SDK 35, and Gradle 8.9 installed:

```sh
cd MiraEdit
gradle :app:assembleDebug
```

A GitHub Actions workflow is included at `.github/workflows/build-apk.yml`; it runs on `ubuntu-latest` with JDK 17 and Android SDK 35, sets up Gradle 8.9 and the Gradle wrapper, builds `gradle :app:assembleDebug`, and uploads the debug APK as the `MiraEdit-debug-apk` artifact.

Install the resulting debug APK from Android Studio's build notification or transfer it to the phone and approve installation for that source. Normal use of the installed app does not require terminal commands.

## First run

1. Choose a reference video and one or more raw clips with Android's document picker. Mira gets read access only; originals are never edited or removed.
2. Optionally choose background music (used for beat detection and audio mixing) and a voiceover clip (music is ducked under it with a sidechain compressor).
3. Choose **Auto-Render** and render a new file to `Movies/MiraEdit`, or select CapCut/VN to open that app.
4. On **Auto-Render**, the app analyzes the reference with FFmpegKit (FFmpeg scene detection + PCM onset/BPM beat grid + colour stats), snaps cuts to beats, and renders with real Pro FX:
   - beat-synced cuts from sequential raw footage
   - speed ramps (`setpts` curve per shot)
   - beat zoom punches, slow push-in and handheld shake (`zoompan`)
   - `xfade` transitions with beat-drop selection and RGB glitch bursts
   - reference colour match / preset grades (`eq`, `colorbalance`, `curves`, `vibrance`, `vignette`)
   - word-highlighted animated `.ass` Hinglish captions (`reels`, `neon`, `clean`)
   - procedurally synthesized WAV SFX (`whoosh`, `riser`, `bass_hit`, `glitch`) placed on cuts/transitions
   - voiceover ducking (`sidechaincompress`) and loudness mastering (`loudnorm` + `alimiter`)
5. Tap **Start Assistant** for the ongoing notification. Grant overlay access to show the floating Pause/Resume/Emergency Stop controls. Grant Accessibility access in Android Settings if you want paywall detection and the user-triggered safe editor controls.
6. Use the mic button for Android speech recognition in `hi-IN`; Mira uses the installed Android Hindi voice (`Locale("hi", "IN")`, falling back to `Locale("en", "IN")`) for spoken replies.

## Safety and implementation notes

- The accessibility service only observes CapCut/VN. It pauses and speaks when it sees common subscription/paywall text; it never presses a purchase, Pro, trial, or payment control.
- Accessibility actions are user-triggered and restricted to the exact labels `new project`, `create`, `next`, `done`, `cancel`, and `back`, plus an explicit swipe gesture.
- The notification and overlay both have an Emergency Stop. Stop never deletes selected source media.
- If a Pro FX render fails on a device, the renderer logs the failure and retries the plain FFmpeg cut/zoom path so an output is still produced when possible.
- CapCut/VN launch is user initiated; Mira does not claim to automate their full editing workflows.
- Speech recognition availability and Hindi voice quality depend on Android's installed speech/TTS engine. No cloud key or Termux:API is bundled.
- FFmpeg is supplied by the maintained FFmpegKit fork on Maven Central (`dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9`) rather than the retired upstream coordinate. The non-GPL artifact does not include x264, so the command builder automatically uses `libx264` when present and otherwise falls back to FFmpeg's native MPEG-4 encoder. See the [maintained fork migration notes](https://github.com/ffmpegkit-maintained/ffmpeg/blob/main/docs/MIGRATION.md).

## Project layout

```text
MiraEdit/
├── .github/workflows/build-apk.yml
├── app/build.gradle.kts
├── app/src/main/AndroidManifest.xml
├── app/src/main/java/com/miraedit/
│   ├── Analyzer.kt              # reference scene detection, cuts, pacing, plan
│   ├── BeatDetector.kt          # PCM decode + onset/BPM/beat-grid detection
│   ├── FFmpegDriver.kt          # render plan + plain/pro FFmpeg filtergraphs
│   ├── MainActivity.kt          # Compose UI, pickers, speech, TTS, rendering
│   ├── Media.kt                 # FFprobeKit media inspection helpers
│   ├── MiraAccessibilityService.kt
│   ├── MiraForegroundService.kt # Start/Stop FGS, notification, overlay bubble, speaker
│   ├── MiraRenderer.kt          # on-device analysis -> FFmpegKit render -> MediaStore
│   ├── MiraTts.kt               # hi-IN preferred / en-IN fallback TTS voice
│   └── ProFx.kt                 # FX planning, color, ASS captions, SFX synth, audio FX
├── app/src/main/res/xml/mira_accessibility_service.xml
├── build.gradle.kts
└── settings.gradle.kts
```
