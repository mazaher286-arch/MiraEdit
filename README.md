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
3. Choose a destination (**Auto-Render**, **CapCut**, or **VN**) and type a high-level goal such as `"Is reel jaisa viral cinematic edit bana do"` (or tap **Use default goal**), then tap **Run Goal**. MiraMind plans and autonomously runs six steps: **Inspect Media → Analyze Reference → Build Edit Strategy → Execute → Verify Output → Report & Suggest Polish**, updating the floating bubble with live `GOAL step/6` progress. You can also speak a goal, a preference, or `"stop/ruko"` with the mic button.
4. On **Auto-Render**, the app analyzes the reference with FFmpegKit (FFmpeg scene detection + PCM onset/BPM beat grid + colour stats), snaps cuts to beats, and renders a new file to `Movies/MiraEdit` with real Pro FX:
   - beat-synced cuts from sequential raw footage
   - speed ramps (`setpts` curve per shot)
   - beat zoom punches, slow push-in and handheld shake (`zoompan`)
   - `xfade` transitions with beat-drop selection and RGB glitch bursts
   - reference colour match / preset grades (`eq`, `colorbalance`, `curves`, `vibrance`, `vignette`)
   - word-highlighted animated `.ass` Hinglish captions (`reels`, `neon`, `clean`)
   - procedurally synthesized WAV SFX (`whoosh`, `riser`, `bass_hit`, `glitch`) placed on cuts/transitions
   - voiceover ducking (`sidechaincompress`) and loudness mastering (`loudnorm` + `alimiter`)
5. **Persistent memory:** Mira remembers editing style (fast/cinematic), favorite/avoided transitions, caption style/color, color preset, pacing, default editor, effects preferences, and edit history in `filesDir/mira_memory.json` across restarts. Chat/speech preferences are learned too — for example saying `"mujhe glitch zyada nahi pasand"` lowers future glitch usage, and `"default CapCut rakho"` changes the default editor. Open **What Mira Remembers** in Settings to inspect everything; **Reset Memory** requires a second tap to confirm.
6. Tap **Start Assistant** for the ongoing notification. Grant overlay access to show the floating Pause/Resume/Emergency Stop controls. Grant Accessibility access in Android Settings so Mira can run the CapCut/VN Observe → Plan → Act → Verify loop.
7. Use the mic button for Android speech recognition in `hi-IN`; Mira uses the installed Android Hindi voice (`Locale("hi", "IN")`, falling back to `Locale("en", "IN")`) for spoken milestone replies.

## Self-critique and safety notes

- **Auto-Render self-correction:** if the reference yields 0/1 cuts, MiraMind/MiraRenderer lowers the scene threshold (`0.35 → 0.20`) and retries once; if reference analysis fails it falls back to a raw-clip plan; if an FFmpeg filter fails it retries once with a stable fallback filter (disabling risky captions/SFX/transitions/speed-ramp as appropriate, never a silent plain copy). Every fix is logged and reported to the user.
- **Output verification:** before claiming success, the published MP4 is re-opened through MediaStore and probed for duration, video stream, audio stream, dimensions, and file size. A mismatch or failure is reported honestly.
- **Proactive partner suggestions:** Mira suggests creative fixes in natural Hinglish (e.g. dark clip vs reference → color match + brightness; single clip → beat cuts/zoom punches) and pauses for confirmation before destructive or paid actions.
- **CapCut/VN automation:** MiraMind reuses the shared automation plan, foreground service, and accessibility state machine. It re-observes visible nodes and re-plans safe taps, pausing only for a paywall/missing button after 3 tries; it reports blocked/pending if Accessibility is off and never claims success unless the accessibility loop reports `automationDone`.
- The accessibility service never presses a purchase, Pro, subscribe, trial, or payment control; it pauses and speaks on common paywall text. Only safe labels and explicit gestures are used.
- The notification and overlay both have an Emergency Stop, which cancels any active MiraMind goal and automation. Stop never deletes selected source media.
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
│   ├── MainActivity.kt          # Compose UI, pickers, goal input, mic routing, memory viewer
│   ├── Media.kt                 # FFprobeKit media inspection helpers
│   ├── MiraAccessibilityService.kt # CapCut/VN Observe → Plan → Act → Verify automation
│   ├── MiraBrain.kt             # Async facade, main-thread callbacks, TTS, cancellation
│   ├── MiraForegroundService.kt # Start/Stop FGS, notification, overlay bubble, speaker
│   ├── MiraMemory.kt            # Persistent JSON memory, preference learning, history
│   ├── MiraMind.kt              # 6-step autonomous goal planner/executor/self-critic
│   ├── MiraRenderer.kt          # inspect -> analyze -> render -> verify -> MediaStore
│   ├── MiraState.kt             # Shared bubble/automation/goal progress state
│   ├── MiraTts.kt               # hi-IN preferred / en-IN fallback TTS voice
│   └── ProFx.kt                 # FX planning, color, ASS captions, SFX synth, audio FX
├── app/src/main/res/xml/mira_accessibility_service.xml
├── build.gradle.kts
└── settings.gradle.kts
```
