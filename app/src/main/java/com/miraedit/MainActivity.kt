package com.miraedit

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import java.util.Locale

private val FX_NAMES = listOf("Speed Ramp", "Beat Zoom", "Transitions", "Color Match", "Auto Captions", "SFX")
private const val DEFAULT_CAPTION_TEXT =
    "Namaste doston|Aaj ka edit ekdum trending|Mira ne banaya hai|Speed ramp aur captions ke saath|Beat pe zoom punches|Color grade bhi mast|Like aur subscribe karo"

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var onSpeechResult: ((String) -> Unit)? = null
    private val requestAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) listenNow()
    }
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) launchAssistant(true) else status = "Notifications are off; allow them to keep Mira’s Stop control visible"
    }
    private val pickReference = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { takePersistable(it); pickedReference = it; status = "Reference video ready" }
    }
    private val pickClips = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach(::takePersistable); pickedClips = uris; status = "${uris.size} raw clip(s) ready"
    }
    private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { takePersistable(it); pickedAudio = it; status = "Background music ready" }
    }
    private val pickVoiceover = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { takePersistable(it); pickedVoiceover = it; status = "Voiceover ready (music ducks under it)" }
    }
    var pickedReference by mutableStateOf<Uri?>(null)
        private set
    var pickedClips by mutableStateOf<List<Uri>>(emptyList())
        private set
    var pickedAudio by mutableStateOf<Uri?>(null)
        private set
    var pickedVoiceover by mutableStateOf<Uri?>(null)
        private set
    var captionText by mutableStateOf(DEFAULT_CAPTION_TEXT)
    var captionStyle by mutableStateOf("reels")
    var colorPreset by mutableStateOf("auto")
    var status by mutableStateOf("Ready when you are")
    var listening by mutableStateOf(false)
    var logLines by mutableStateOf<List<String>>(emptyList())
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        setContent { MiraScreen(this) }
    }

    private fun takePersistable(uri: Uri) {
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    override fun onInit(result: Int) {
        if (result == TextToSpeech.SUCCESS) {
            tts?.let { engine ->
                // Explicitly prefer the Indian Hindi/Hinglish voice, then en-IN.
                MiraTts.applyPreferredVoice(engine)
                engine.setSpeechRate(0.96f)
                engine.setPitch(1.04f)
            }
        }
    }

    fun speak(message: String) { tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "mira-reply") }

    fun beginListening(callback: (String) -> Unit) {
        onSpeechResult = callback
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestAudio.launch(Manifest.permission.RECORD_AUDIO)
        } else listenNow()
    }

    private fun listenNow() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status = "Speech recognition is unavailable on this device"; return }
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { recognizer ->
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { listening = true; status = "Listening…" }
                override fun onResults(results: Bundle?) {
                    listening = false
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    status = if (text.isBlank()) "I didn’t catch that. Try again?" else "Heard: $text"
                    if (text.isNotBlank()) { onSpeechResult?.invoke(text); speak("Theek hai, $text") }
                }
                override fun onError(error: Int) { listening = false; status = "Mic didn’t catch that — tap and try again" }
                override fun onBeginningOfSpeech() {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { listening = false }
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onRmsChanged(rmsdB: Float) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            }
            recognizer.startListening(intent)
        }
    }

    fun chooseReference() = pickReference.launch(arrayOf("video/*"))
    fun chooseClips() = pickClips.launch(arrayOf("video/*"))
    fun chooseAudio() = pickAudio.launch(arrayOf("audio/*"))
    fun chooseVoiceover() = pickVoiceover.launch(arrayOf("audio/*"))
    private fun addLog(line: String) {
        if (line.isBlank()) return
        logLines = (logLines + line).takeLast(80)
    }

    fun render(target: String, effects: Set<String>) {
        if (target != "Auto-Render") {
            val pkg = if (target == "CapCut") CAPCUT_PACKAGE else VN_PACKAGE
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch == null) {
                status = "$target isn't installed. Choose Auto-Render or install the editor."
                return
            }
            if (pickedReference == null && pickedClips.isEmpty()) {
                status = "Choose a reference video first so Mira can analyze the edit plan"
                speak("Pehle reference video select kar lo, tab main $target mein edit plan bana sakti hoon.")
                return
            }
            val request = RenderRequest(
                referenceUri = pickedReference,
                clipUris = pickedClips.toList(),
                audioUri = pickedAudio,
                voiceoverUri = pickedVoiceover,
                effects = effects.toSet(),
                captionText = captionText,
                captionStyle = captionStyle,
                colorPreset = colorPreset,
            )
            status = "Analyzing reference for $target…"
            addLog("Analyzing reference for $target…")
            Thread {
                val result = runCatching {
                    MiraRenderer(this).analyzeOnly(request) { line ->
                        runOnUiThread { status = line; addLog(line) }
                    }
                }
                runOnUiThread {
                    result.fold(
                        onSuccess = { plan ->
                            val cuts = plan.cuts.dropLast(1).map { round3(it.end) }
                                .filter { it > 0.0 && it < plan.totalDuration - 0.05 }
                            val autoPlan = AutomationPlan(
                                target = target,
                                packageName = pkg,
                                cutCount = plan.cuts.size,
                                beatCount = plan.beats.size,
                                duration = plan.totalDuration,
                                aspectRatio = plan.aspectRatio.ifBlank { "9:16" },
                                cutTimes = cuts,
                                beats = plan.beats,
                                clipsToSelect = pickedClips.size.coerceAtLeast(1),
                                summary = "$target plan: ${plan.cuts.size} cut(s) · ${plan.beats.size} beat(s) · " +
                                    "${fmt2(plan.totalDuration)}s · ${plan.aspectRatio}",
                            )
                            MiraState.prepareAutomation(autoPlan)
                            val svcIntent = Intent(this, MiraForegroundService::class.java)
                                .setAction(MiraForegroundService.ACTION_START)
                            ContextCompat.startForegroundService(this, svcIntent)
                            startActivity(launch)
                            val access = MiraAccessibilityService.instance
                            addLog(autoPlan.summary)
                            if (access != null) {
                                access.startAutomation()
                                status = autoPlan.summary + " — $target auto-editing shuru"
                                speak("$target ka edit plan ready hai. ${plan.cuts.size} cuts aur ${plan.beats.size} beats ke saath auto-editing shuru kar rahi hoon.")
                            } else {
                                status = autoPlan.summary + " — Accessibility on karo taaki Mira $target controls chala sake"
                                speak("$target ka edit plan ready hai, lekin Accessibility service on nahi hai. Settings mein MiraEdit screen assistant on karo, phir automation khud shuru ho jayegi.")
                            }
                        },
                        onFailure = { err ->
                            val msg = "Plan failed: ${err.message ?: "unknown error"}"
                            status = msg
                            addLog("[ANALYZE ERROR] $msg")
                            speak("Plan nahi ban paya. $msg")
                        },
                    )
                }
            }.start()
            return
        }
        if (pickedClips.isEmpty()) { status = "Choose one or more raw clips first"; speak("Pehle raw clips select kar lo"); return }
        val request = RenderRequest(
            referenceUri = pickedReference,
            clipUris = pickedClips.toList(),
            audioUri = pickedAudio,
            voiceoverUri = pickedVoiceover,
            effects = effects.toSet(),
            captionText = captionText,
            captionStyle = captionStyle,
            colorPreset = colorPreset,
        )
        status = "Preparing a safe copy for render…"
        addLog("Preparing a safe copy for render…")
        Thread {
            val result = runCatching {
                MiraRenderer(this).render(request) { line ->
                    runOnUiThread { status = line; addLog(line) }
                }
            }
            runOnUiThread {
                result.fold(
                    onSuccess = { uri ->
                        val msg = "Render saved: ${uri.substringAfterLast('/')}"
                        status = msg
                        addLog(msg)
                        speak("Render ready hai. Original clips safe hain.")
                    },
                    onFailure = { err ->
                        val msg = "Render stopped: ${err.message ?: "unknown error"}"
                        status = msg
                        addLog(msg)
                        speak("Render complete nahi hua. $msg")
                    },
                )
            }
        }.start()
    }
    fun toggleAssistant(active: Boolean) {
        if (active && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            status = "Allow notifications so Mira’s Stop control stays visible"
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchAssistant(active)
    }
    private fun launchAssistant(active: Boolean) {
        val intent = Intent(this, MiraForegroundService::class.java).setAction(if (active) MiraForegroundService.ACTION_START else MiraForegroundService.ACTION_STOP)
        if (active) ContextCompat.startForegroundService(this, intent) else startService(intent)
        status = if (active) "Mira is active. Editing waits for your choice." else "Mira stopped"
        if (active) speak("Main ready hoon. Tumhare control mein.")
    }
    fun openOverlaySettings() { if (!Settings.canDrawOverlays(this)) startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
    fun openAccessibilitySettings() = startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

    override fun onDestroy() { speechRecognizer?.destroy(); tts?.shutdown(); super.onDestroy() }
}

private val Backdrop = Color(0xFF080B13)
private val Panel = Color(0xFF111827)
private val Neon = Color(0xFF55E6D1)
private val Lavender = Color(0xFF9B83FF)

@Composable
private fun MiraScreen(activity: MainActivity) {
    var active by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf("Auto-Render") }
    val effects = remember { mutableStateListOf(*FX_NAMES.toTypedArray()) }
    val status = activity.status
    val pulse by rememberInfiniteTransition(label = "orb").animateFloat(0.85f, 1.08f,
        infiniteRepeatable(tween(1150, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse")

    MaterialTheme(colorScheme = darkColorScheme(primary = Neon, background = Backdrop, surface = Panel)) {
        LazyColumn(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF11182A), Backdrop, Backdrop))).padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, contentPadding = PaddingValues(top = 24.dp, bottom = 32.dp)) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("MIRA", color = Neon, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp)
                    Spacer(Modifier.weight(1f)); Text("MIRAEDIT  •  LOCAL", color = Color.LightGray, fontSize = 10.sp, letterSpacing = 1.sp)
                }
                Spacer(Modifier.height(28.dp))
                Box(Modifier.size(188.dp).scale(pulse).clip(CircleShape).background(Brush.radialGradient(listOf(Color(0x9955E6D1), Color(0x559B83FF), Color.Transparent))), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(128.dp).clip(CircleShape).border(1.dp, Neon.copy(alpha = .75f), CircleShape).background(Brush.radialGradient(listOf(Color(0xFF284B5A), Color(0xFF16162B), Color(0xFF0A0D16)))), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (activity.listening) "◉" else "✦", color = Neon, fontSize = 35.sp)
                            Text("MIRA", color = Color.White, fontSize = 12.sp, letterSpacing = 3.sp)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(if (activity.listening) "LISTENING" else "YOUR EDITING PARTNER", color = Neon, fontSize = 10.sp, letterSpacing = 2.sp)
                Spacer(Modifier.height(6.dp))
                Text(status, color = Color(0xFFB7C0CF), fontSize = 13.sp)
                if (activity.logLines.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF0C1422)).padding(12.dp)) {
                        Text("RENDER LOG", color = Neon, fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            activity.logLines.takeLast(14).joinToString("\n"),
                            color = Color(0xFFBFD0E2),
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                        )
                    }
                }
                Spacer(Modifier.height(18.dp))
                Button(onClick = { active = !active; activity.toggleAssistant(active) }, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(17.dp), colors = ButtonDefaults.buttonColors(containerColor = if (active) Color(0xFF34243A) else Neon, contentColor = if (active) Color(0xFFFFA8C6) else Color(0xFF061315))) {
                    Text(if (active) "■   STOP ASSISTANT" else "✦   START ASSISTANT", fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = { activity.beginListening { phrase -> if (phrase.contains("stop", true) || phrase.contains("ruko", true)) activity.toggleAssistant(false) } }, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(15.dp), border = BorderStroke(1.dp, Color(0xFF344255))) {
                    Text("🎙  Tap to speak in Hinglish", color = Color.White)
                }
                Spacer(Modifier.height(24.dp))
                SectionTitle("SOURCE MEDIA")
                Spacer(Modifier.height(10.dp))
                MediaCard("REFERENCE VIDEO", activity.pickedReference?.lastPathSegment ?: "Choose a style reference", "＋") { activity.chooseReference() }
                Spacer(Modifier.height(9.dp))
                MediaCard("RAW CLIPS  •  ${activity.pickedClips.size} SELECTED", if (activity.pickedClips.isEmpty()) "Choose the clips to edit" else activity.pickedClips.joinToString { it.lastPathSegment ?: "video" }.take(54), "＋") { activity.chooseClips() }
                Spacer(Modifier.height(9.dp))
                MediaCard("OPTIONAL MUSIC", activity.pickedAudio?.lastPathSegment ?: "Background music for beat sync", "♪") { activity.chooseAudio() }
                Spacer(Modifier.height(9.dp))
                MediaCard("OPTIONAL VOICEOVER", activity.pickedVoiceover?.lastPathSegment ?: "Music auto-ducks under your voice", "🎙") { activity.chooseVoiceover() }
                Spacer(Modifier.height(22.dp))
                SectionTitle("EDIT DESTINATION")
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("CapCut", "VN", "Auto-Render").forEach { option ->
                        FilterChip(selected = target == option, onClick = { target = option }, label = { Text(option, fontSize = 12.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Neon, selectedLabelColor = Color.Black))
                    }
                }
                if (target != "Auto-Render") {
                    Text("Mira analyzes the reference first, then auto-edits in $target: New project → clips → Split / Audio / Effects / Ratio. It pauses at Pro/paywall screens; enable Accessibility for automatic controls.", color = Color(0xFFACB7C7), fontSize = 11.sp, lineHeight = 16.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { activity.openAccessibilitySettings() }) { Text("Set up Accessibility") }
                        TextButton(onClick = { if (MiraAccessibilityService.instance?.tapSafeLabel("next") == true) activity.status = "Tapped visible Next" else activity.status = "No safe Next button found, or Accessibility is off" }) { Text("Tap safe Next") }
                        TextButton(onClick = { if (MiraAccessibilityService.instance?.swipeUp() == true) activity.status = "Swiped up" else activity.status = "Open CapCut/VN and enable Accessibility first" }) { Text("Swipe up") }
                    }
                }
                Spacer(Modifier.height(18.dp))
                SectionTitle("PRO FX")
                Spacer(Modifier.height(8.dp))
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(horizontal = 14.dp)) {
                    FX_NAMES.forEachIndexed { index, fx ->
                        Row(Modifier.fillMaxWidth().height(45.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(fx, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            Switch(checked = fx in effects, onCheckedChange = { if (it) effects.add(fx) else effects.remove(fx) }, colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = Neon))
                        }
                        if (index < FX_NAMES.size - 1) HorizontalDivider(color = Color(0xFF263142))
                    }
                }
                if ("Auto Captions" in effects) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = activity.captionText,
                        onValueChange = { activity.captionText = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Hinglish caption script (use | between lines)", fontSize = 10.sp) },
                        minLines = 2,
                        maxLines = 4,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedLabelColor = Neon,
                            unfocusedLabelColor = Color(0xFF91A0B5),
                            focusedBorderColor = Neon,
                            unfocusedBorderColor = Color(0xFF344255),
                            cursorColor = Neon,
                        ),
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("reels", "neon", "clean").forEach { style ->
                            FilterChip(selected = activity.captionStyle == style, onClick = { activity.captionStyle = style }, label = { Text(style, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Neon, selectedLabelColor = Color.Black))
                        }
                    }
                }
                if ("Color Match" in effects) {
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            "auto" to "Auto Match",
                            "vibrant_reel" to "Vibrant",
                            "moody_dark" to "Moody",
                            "cinematic_teal_orange" to "Teal-Orange",
                            "warm_film" to "Warm Film",
                        ).forEach { (preset, label) ->
                            FilterChip(selected = activity.colorPreset == preset, onClick = { activity.colorPreset = preset }, label = { Text(label, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Neon, selectedLabelColor = Color.Black))
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("FFmpegKit renders real beat-synced cuts, speed ramps, beat zoom/shake, xfade transitions, colour match, animated .ass captions, procedural SFX and voiceover ducking locally.", color = Color(0xFF8E9AAA), fontSize = 10.sp, lineHeight = 14.sp)
                Spacer(Modifier.height(18.dp))
                Button(onClick = { activity.render(target, effects.toSet()) }, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = Lavender, contentColor = Color.White)) {
                    Text(if (target == "Auto-Render") "✦   RENDER A SAFE COPY" else "↗   OPEN $target", fontWeight = FontWeight.Bold, letterSpacing = .8.sp)
                }
        if (target != "Auto-Render") Text("Mira will open $target and run the Observe → Plan → Act → Verify editing loop using your analyzed edit plan.", color = Color(0xFF9AA7BA), fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
                Spacer(Modifier.height(18.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { activity.openOverlaySettings() }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(13.dp), border = BorderStroke(1.dp, Color(0xFF344255))) { Text("Overlay bubble", fontSize = 11.sp) }
                    OutlinedButton(onClick = { activity.toggleAssistant(false); active = false }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(13.dp), border = BorderStroke(1.dp, Color(0xFFFF6483))) { Text("Emergency stop", color = Color(0xFFFF8097), fontSize = 11.sp) }
                }
                Spacer(Modifier.height(12.dp))
                Text("Original media is read-only. Mira will never press Pro, subscribe, or purchase controls.", color = Color(0xFF8E9AAA), fontSize = 10.sp, lineHeight = 14.sp)
            }
        }
    }
}

@Composable private fun SectionTitle(text: String) { Text(text, Modifier.fillMaxWidth(), color = Color(0xFF91A0B5), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.8.sp) }

@Composable private fun MediaCard(title: String, detail: String, glyph: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(Panel).clickable(onClick = onClick).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, color = Color(0xFFB6C4D5), fontSize = 10.sp, letterSpacing = 1.sp); Spacer(Modifier.height(4.dp)); Text(detail, color = Color.White, fontSize = 13.sp, maxLines = 1) }
        Text(glyph, color = Neon, fontSize = 23.sp)
    }
}
