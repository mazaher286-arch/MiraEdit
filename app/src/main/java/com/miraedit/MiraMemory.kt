package com.miraedit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

fun formatMb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0))

private fun capitalizeWord(value: String): String {
    val clean = value.trim()
    if (clean.isEmpty()) return clean
    return clean.substring(0, 1).uppercase(Locale.US) + clean.substring(1)
}

private fun normalizeMemoryTarget(value: String): String =
    when (value.trim().lowercase(Locale.US).replace("_", " ").replace("-", " ")) {
        "capcut", "cap cut" -> "CapCut"
        "vn", "vlog now" -> "VN"
        else -> "Auto-Render"
    }

private fun normalizeMemoryStyle(value: String): String =
    if (value.trim().lowercase(Locale.US) == "fast") "fast" else "cinematic"

private fun normalizeMemoryPacing(value: String): String =
    when (value.trim().lowercase(Locale.US)) {
        "fast", "quick", "short" -> "fast"
        "cinematic", "slow", "long" -> "cinematic"
        else -> "medium"
    }

private fun normalizeMemoryCaptionStyle(value: String): String {
    val style = value.trim().lowercase(Locale.US)
    return if (style == "neon" || style == "clean" || style == "reels") style else "reels"
}

private fun normalizeMemoryColorPreset(value: String): String =
    when (value.trim().lowercase(Locale.US).replace(" ", "_").replace("-", "_")) {
        "vibrant_reel", "vibrant", "reel" -> "vibrant_reel"
        "moody_dark", "moody", "dark" -> "moody_dark"
        "cinematic_teal_orange", "teal_orange", "tealorange", "cinematic" -> "cinematic_teal_orange"
        "warm_film", "warm", "film" -> "warm_film"
        else -> "auto"
    }

private fun colorPresetLabel(value: String): String =
    when (value) {
        "vibrant_reel" -> "Vibrant"
        "moody_dark" -> "Moody"
        "cinematic_teal_orange" -> "Teal-Orange"
        "warm_film" -> "Warm Film"
        else -> "Auto Match"
    }

private fun transitionLabel(raw: String): String =
    when (raw) {
        "flash_white" -> "White flash"
        "flash_black" -> "Black flash"
        "whip_pan" -> "Whip pan"
        "whip_pan_right" -> "Whip pan right"
        "blur_zoom" -> "Blur zoom"
        "dissolve" -> "Dissolve"
        "slide" -> "Slide"
        "circle" -> "Circle"
        "glitch" -> "Glitch"
        else -> capitalizeWord(raw.replace('_', ' '))
    }

data class RememberedPreference(
    val kind: String,
    val value: String,
    val source: String,
    val timestamp: Long,
)

data class EditHistoryEntry(
    val id: String,
    val timestamp: Long,
    val goal: String,
    val target: String,
    val status: String,
    val summary: String,
    val cuts: Int = 0,
    val beats: Int = 0,
    val plannedDuration: Double = 0.0,
    val outputDurationSeconds: Double = 0.0,
    val outputSizeBytes: Long = 0L,
    val effects: List<String> = emptyList(),
    val colorPreset: String = "auto",
    val captionStyle: String = "reels",
    val style: String = "cinematic",
    val glitchLevel: Double = 1.0,
    val favoriteTransitions: List<String> = emptyList(),
    val selfFixes: List<String> = emptyList(),
    val suggestions: List<String> = emptyList(),
    val outputUri: String = "",
)

data class MiraMemoryData(
    val preferredStyle: String = "cinematic",
    val defaultTarget: String = "Auto-Render",
    val pacing: String = "medium",
    val favoriteTransitions: List<String> = emptyList(),
    val dislikedTransitions: List<String> = emptyList(),
    val captionStyle: String = "reels",
    val captionColor: String = "",
    val colorPreset: String = "auto",
    val preferredEffects: List<String> = emptyList(),
    val dislikedEffects: List<String> = emptyList(),
    val glitchLevel: Double = 1.0,
    val customPreferences: List<RememberedPreference> = emptyList(),
    val history: List<EditHistoryEntry> = emptyList(),
)

/**
 * Persistent long-term memory stored as a small JSON document in the app's private files dir.
 * Remembers editing style, default editor, transition/caption/color preferences, learned chat
 * preferences and a bounded edit history. Source media is never touched.
 */
object MiraMemory {
    fun interface Listener {
        fun onMemoryChanged()
    }

    private const val MEMORY_FILE = "mira_memory.json"
    private const val MAX_PREFS = 80
    private const val MAX_HISTORY = 40

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private var loaded = false
    private var fileRef: File? = null
    private var data = MiraMemoryData()

    @Volatile
    var revision: Long = 0L
        private set

    fun init(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (loaded) return
            val file = File(app.filesDir, MEMORY_FILE)
            fileRef = file
            if (file.isFile) {
                runCatching { file.readText() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { raw -> data = parseData(raw) }
            }
            loaded = true
        }
    }

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun snapshot(): MiraMemoryData = synchronized(lock) { data }

    private fun notifyListeners() {
        for (listener in listeners) runCatching { listener.onMemoryChanged() }
    }

    private fun update(block: (MiraMemoryData) -> MiraMemoryData): Boolean {
        val changed = synchronized(lock) {
            if (!loaded) return false
            val next = block(data)
            if (next == data) return false
            data = next
            saveLocked()
            revision++
            true
        }
        if (changed) notifyListeners()
        return changed
    }

    fun setDefaultTarget(target: String) {
        if (target !in listOf("CapCut", "VN", "Auto-Render")) return
        update { it.copy(defaultTarget = normalizeMemoryTarget(target)) }
    }

    fun setCaptionStyle(style: String) {
        update { it.copy(captionStyle = normalizeMemoryCaptionStyle(style)) }
    }

    fun setColorPreset(preset: String) {
        update { it.copy(colorPreset = normalizeMemoryColorPreset(preset)) }
    }

    fun setPreferredStyle(style: String) {
        val normalized = normalizeMemoryStyle(style)
        update {
            it.copy(
                preferredStyle = normalized,
                pacing = if (normalized == "fast") "fast" else it.pacing,
            )
        }
    }

    fun rememberRunSettings(target: String, captionStyle: String, colorPreset: String) {
        update { d ->
            d.copy(
                defaultTarget = normalizeMemoryTarget(target),
                captionStyle = normalizeMemoryCaptionStyle(captionStyle),
                colorPreset = normalizeMemoryColorPreset(colorPreset),
            )
        }
    }

    fun recordEdit(entry: EditHistoryEntry) {
        update { d -> d.copy(history = (d.history + entry).takeLast(MAX_HISTORY)) }
    }

    fun reset() {
        val changed = synchronized(lock) {
            if (!loaded) return
            if (data == MiraMemoryData()) return@synchronized false
            data = MiraMemoryData()
            saveLocked()
            revision++
            true
        }
        if (changed) notifyListeners()
    }

    /**
     * Parses natural Hinglish/English preference statements from chat/speech and persists them.
     * Examples: "mujhe glitch zyada nahi pasand", "default CapCut rakho",
     * "mujhe neon captions pasand hain", "flash transitions pasand hain".
     * Returns short confirmations for the lines that were remembered.
     */
    fun rememberFromText(rawText: String): List<String> {
        val text = rawText.trim()
        if (text.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val confirmations = mutableListOf<String>()
        var savedAny = false
        var matchedAny = false

        synchronized(lock) {
            if (!loaded) return emptyList()
            val low = text.lowercase(Locale.US)
            val cue = Regex(
                """\b(pasand|pasand hai|pasand nahi|na pasand|nahi pasand|yaad rakh|yaad rakho|yaad rakhna|remember|hamesha|always|default|by default|from now|aage se|prefer|rakho|rakhna|avoid|dislike|hate|mat use|use karo|use kar|lagao|chahiye|band karo|band rakho|no glitch|zero glitch|without glitch|i like|i love)\b""",
            )
            if (!cue.containsMatchIn(low)) return emptyList()

            var preferredStyle = data.preferredStyle
            var pacing = data.pacing
            var defaultTarget = data.defaultTarget
            val favoriteTransitions = data.favoriteTransitions.toMutableList()
            val dislikedTransitions = data.dislikedTransitions.toMutableList()
            var captionStyle = data.captionStyle
            var captionColor = data.captionColor
            var colorPreset = data.colorPreset
            val preferredEffects = data.preferredEffects.toMutableList()
            val dislikedEffects = data.dislikedEffects.toMutableList()
            var glitchLevel = data.glitchLevel
            val newPrefs = mutableListOf<RememberedPreference>()

            fun recordPref(kind: String, value: String) {
                if (data.customPreferences.any { it.kind == kind && it.value == value }) return
                if (newPrefs.any { it.kind == kind && it.value == value }) return
                newPrefs.add(RememberedPreference(kind, value, text, now))
            }

            fun confirm(line: String) {
                if (confirmations.none { it == line }) confirmations.add(line)
            }

            val clauses = low.split(Regex("""[,.;!?]|\s+aur\s+|\s+but\s+|\s+lekin\s+"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val negWord = Regex("""\b(nahi|nahin|na|no|not|don't|dont|without|avoid|hate|dislike|band|remove|mat|kam|kum|reduce|less|never)\b""")
            val posWord = Regex("""\b(pasand|like|love|prefer|favorite|favourite|zyada|more|accha|achha|good|always|hamesha|rakho|rakhna|use karo|use kar|chahiye|lagao|default|yaad)\b""")

            for (clause in clauses) {
                val clauseNeg = negWord.containsMatchIn(clause)
                val clausePos = posWord.containsMatchIn(clause)

                // 1. Glitch preference
                if (Regex("""\bglitch(?:es|y)?\b""").containsMatchIn(clause)) {
                    if (clauseNeg || clausePos) matchedAny = true
                    if (clauseNeg) {
                        val zeroGlitch = Regex("""\b(bilkul nahi|no glitch|zero glitch|without glitch|glitch band|remove glitch|never glitch|mat|nahi chahiye|not at all)\b""").containsMatchIn(clause) ||
                            Regex("""\b(no|zero|without)\s+glitch""").containsMatchIn(clause)
                        val targetLevel = if (zeroGlitch) 0.0 else 0.25
                        if (glitchLevel != targetLevel) {
                            glitchLevel = targetLevel
                            confirm(
                                if (targetLevel == 0.0) "Glitch usage band — yaad rakh liya."
                                else "Glitch usage kam kar diya — yaad rakh liya.",
                            )
                        }
                        recordPref("glitch_level", if (targetLevel == 0.0) "off" else "low")
                        favoriteTransitions.removeAll { it == "glitch" }
                        if (targetLevel == 0.0 && "glitch" !in dislikedTransitions) dislikedTransitions.add("glitch")
                    } else if (clausePos) {
                        if (glitchLevel < 0.95) {
                            glitchLevel = 1.0
                            confirm("Glitch usage full kar diya — yaad rakh liya.")
                        }
                        dislikedTransitions.removeAll { it == "glitch" }
                        if ("glitch" !in favoriteTransitions) {
                            favoriteTransitions.add("glitch")
                            confirm("Glitch transitions favorite mein add kiye — yaad rakh liya.")
                        }
                        recordPref("glitch_level", "full")
                    }
                }

                // 2. Transition preferences
                val hasTransitionWord = Regex("""\b(transition|transitions)\b""").containsMatchIn(clause)
                val mentionKinds = mutableListOf<String>()
                if (Regex("""\bflash\b""").containsMatchIn(clause)) mentionKinds.addAll(listOf("flash_white", "flash_black"))
                if (Regex("""\bwhip(?:\s*pan)?\b""").containsMatchIn(clause)) mentionKinds.addAll(listOf("whip_pan", "whip_pan_right"))
                if (Regex("""\b(blur\s*zoom|zoom\s*transition|transition\s*zoom)\b""").containsMatchIn(clause) ||
                    (hasTransitionWord && Regex("""\bzoom\b""").containsMatchIn(clause))
                ) mentionKinds.add("blur_zoom")
                if (Regex("""\bdissolve\b""").containsMatchIn(clause) ||
                    (hasTransitionWord && Regex("""\bfade\b""").containsMatchIn(clause))
                ) mentionKinds.add("dissolve")
                if (Regex("""\bslide\b""").containsMatchIn(clause)) mentionKinds.add("slide")
                if (Regex("""\bcircle\b""").containsMatchIn(clause)) mentionKinds.add("circle")
                if (Regex("""\bglitch\b""").containsMatchIn(clause)) mentionKinds.add("glitch")
                val distinctMentions = mentionKinds.distinct().filter { it != "glitch" }
                if (distinctMentions.isNotEmpty()) {
                    if (clauseNeg || clausePos) matchedAny = true
                    val addedFav = mutableListOf<String>()
                    val addedDis = mutableListOf<String>()
                    for (kind in distinctMentions) {
                        if (clauseNeg) {
                            favoriteTransitions.remove(kind)
                            if (kind !in dislikedTransitions) {
                                dislikedTransitions.add(kind)
                                addedDis.add(kind)
                            }
                        } else if (clausePos) {
                            dislikedTransitions.remove(kind)
                            if (kind !in favoriteTransitions) {
                                favoriteTransitions.add(kind)
                                addedFav.add(kind)
                            }
                        }
                    }
                    if (addedFav.isNotEmpty()) {
                        confirm("Favorite transitions: ${addedFav.joinToString(", ") { transitionLabel(it) }} — yaad rakh liya.")
                        recordPref("favorite_transitions", addedFav.joinToString(","))
                    }
                    if (addedDis.isNotEmpty()) {
                        confirm("Transitions avoid: ${addedDis.joinToString(", ") { transitionLabel(it) }} — yaad rakh liya.")
                        recordPref("disliked_transitions", addedDis.joinToString(","))
                    }
                }

                // 3. Effect preferences
                val effectDefs = listOf(
                    Regex("""\b(speed\s*ramp(?:s|ing)?)\b""") to "Speed Ramp",
                    Regex("""\b(beat\s*zoom|zoom\s*punch(?:es)?|beat\s*punch(?:es)?)\b""") to "Beat Zoom",
                    Regex("""\bcolor\s*(?:match|grad(?:e|ing))\b|\bcolour\s*(?:match|grad(?:e|ing))\b""") to "Color Match",
                    Regex("""\b(auto\s*)?captions?\b|\bsubtitles?\b""") to "Auto Captions",
                    Regex("""\b(sfx|sound\s*effects?)\b""") to "SFX",
                    Regex("""\btransitions?\b""") to "Transitions",
                )
                val addedEffects = mutableListOf<String>()
                val removedEffects = mutableListOf<String>()
                for ((pattern, fxName) in effectDefs) {
                    if (!pattern.containsMatchIn(clause)) continue
                    if (clauseNeg || clausePos) matchedAny = true
                    if (clauseNeg) {
                        preferredEffects.remove(fxName)
                        if (fxName !in dislikedEffects) {
                            dislikedEffects.add(fxName)
                            removedEffects.add(fxName)
                        }
                    } else if (clausePos) {
                        dislikedEffects.remove(fxName)
                        if (fxName !in preferredEffects) {
                            preferredEffects.add(fxName)
                            addedEffects.add(fxName)
                        }
                    }
                }
                if (addedEffects.isNotEmpty()) {
                    confirm("Preferred effects: ${addedEffects.joinToString(", ")} — yaad rakh liya.")
                    recordPref("preferred_effects", addedEffects.joinToString(","))
                }
                if (removedEffects.isNotEmpty()) {
                    confirm("Avoid effects: ${removedEffects.joinToString(", ")} — yaad rakh liya.")
                    recordPref("disliked_effects", removedEffects.joinToString(","))
                }

                // 4. Caption style + colour
                val captionContext = Regex("""\b(caption|captions|subtitle|subtitles)\b""").containsMatchIn(clause)
                if (captionContext) {
                    val styleHits = listOf("neon", "clean", "reels")
                        .filter { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(clause) }
                    if (!clauseNeg && styleHits.isNotEmpty()) {
                        matchedAny = true
                        val chosen = styleHits.last()
                        if (captionStyle != chosen) captionStyle = chosen
                        confirm("Caption style: ${capitalizeWord(chosen)} — yaad rakh liya.")
                        recordPref("caption_style", chosen)
                    }
                    val colorHits = listOf("yellow", "red", "pink", "cyan", "blue", "green", "white", "orange", "purple")
                        .filter { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(clause) }
                    if (!clauseNeg && colorHits.isNotEmpty()) {
                        matchedAny = true
                        val chosenColor = colorHits.last()
                        val mappedStyle = when (chosenColor) {
                            "yellow", "red", "pink", "orange" -> "reels"
                            "cyan", "blue", "green", "purple" -> "neon"
                            "white" -> "clean"
                            else -> captionStyle
                        }
                        captionColor = chosenColor
                        confirm("Caption color: ${capitalizeWord(chosenColor)} — yaad rakh liya.")
                        recordPref("caption_color", chosenColor)
                        if (styleHits.isEmpty() && captionStyle != mappedStyle) {
                            captionStyle = mappedStyle
                            confirm("Caption style: ${capitalizeWord(mappedStyle)} — yaad rakh liya.")
                            recordPref("caption_style", mappedStyle)
                        }
                    }
                }

                // 5. Color preset
                val presetMatch: Pair<String, String>? = when {
                    Regex("""\b(teal\s*[- ]?\s*orange|tealorange)\b""").containsMatchIn(clause) -> "cinematic_teal_orange" to "Teal-Orange"
                    Regex("""\b(vibrant|vibrant\s*reel)\b""").containsMatchIn(clause) -> "vibrant_reel" to "Vibrant"
                    Regex("""\b(moody|moody\s*dark|dark\s*grade)\b""").containsMatchIn(clause) -> "moody_dark" to "Moody"
                    Regex("""\b(warm\s*film|warm\s*grade|warm\s*look|warm)\b""").containsMatchIn(clause) -> "warm_film" to "Warm Film"
                    Regex("""\b(auto\s*(?:color|colour)?\s*match|auto\s*preset)\b""").containsMatchIn(clause) -> "auto" to "Auto Match"
                    else -> null
                }
                if (presetMatch != null && !captionContext) {
                    if (clauseNeg || clausePos) matchedAny = true
                    val (preset, label) = presetMatch
                    if (clauseNeg) {
                        if (colorPreset == preset) {
                            colorPreset = "auto"
                            confirm("Color preset hata kar Auto Match kiya — yaad rakh liya.")
                            recordPref("color_preset", "auto")
                        }
                    } else if (clausePos) {
                        if (colorPreset != preset) {
                            colorPreset = preset
                            confirm("Color preset: $label — yaad rakh liya.")
                        }
                        recordPref("color_preset", preset)
                    }
                }

                // 6. Editing style + pacing
                val fastHit = Regex("""\b(fast|tez|quick|rapid|snappy|fast[- ]paced|jaldi|energetic|pacy)\b""").containsMatchIn(clause)
                val cineHit = Regex("""\b(cinematic|slow|smooth|calm|classy|filmy|aesthetic|shanti)\b""").containsMatchIn(clause)
                if (!clauseNeg && fastHit && !cineHit) {
                    matchedAny = true
                    preferredStyle = "fast"
                    pacing = "fast"
                    confirm("Editing style: Fast — yaad rakh liya.")
                    recordPref("preferred_style", "fast")
                } else if (!clauseNeg && cineHit && !fastHit) {
                    matchedAny = true
                    preferredStyle = "cinematic"
                    if (Regex("""\b(slow|long\s*shots?|calm|shanti|cinematic\s*pacing)\b""").containsMatchIn(clause)) {
                        pacing = "cinematic"
                    }
                    confirm("Editing style: Cinematic — yaad rakh liya.")
                    recordPref("preferred_style", "cinematic")
                }
                val pacingHit = Regex("""\b(pacing|cuts?|shots?)\b""").containsMatchIn(clause)
                if (pacingHit && !clauseNeg) {
                    if (Regex("""\b(fast|quick|tez|short|snappy)\b""").containsMatchIn(clause)) {
                        pacing = "fast"
                        confirm("Pacing: Fast cuts — yaad rakh liya.")
                        recordPref("pacing", "fast")
                    } else if (Regex("""\b(slow|long|cinematic|calm)\b""").containsMatchIn(clause)) {
                        pacing = "cinematic"
                        confirm("Pacing: Cinematic shots — yaad rakh liya.")
                        recordPref("pacing", "cinematic")
                    }
                }

                // 7. Default editor
                val mentionedTarget = when {
                    Regex("""\bcapcut\b""").containsMatchIn(clause) -> "CapCut"
                    Regex("""\bvn\b""").containsMatchIn(clause) -> "VN"
                    Regex("""\bauto[- ]?render\b""").containsMatchIn(clause) -> "Auto-Render"
                    else -> null
                }
                if (mentionedTarget != null) {
                    val defaultCue = Regex("""\b(default|by default|hamesha|always|prefer|pasand|yaad rakh|yaad rakho|remember|from now|aage se|rakho|rakhna|use karo|use kar)\b""").containsMatchIn(clause)
                    if (defaultCue && !clauseNeg) {
                        matchedAny = true
                        if (defaultTarget != mentionedTarget) {
                            defaultTarget = mentionedTarget
                            confirm("Default editor: $mentionedTarget — yaad rakh liya.")
                        } else {
                            confirm("Default editor: $mentionedTarget hi hai — yaad hai.")
                        }
                        recordPref("default_target", mentionedTarget)
                    }
                }
            }

            if (confirmations.isEmpty() && matchedAny) {
                confirm("Yeh preference pehle se yaad hai boss.")
            }
            if (confirmations.isEmpty() && newPrefs.isEmpty()) return emptyList()

            val mergedPrefs = data.customPreferences.toMutableList()
            for (pref in newPrefs) {
                mergedPrefs.removeAll { it.kind == pref.kind && it.value == pref.value }
                mergedPrefs.add(pref)
            }
            val trimmedPrefs = if (mergedPrefs.size > MAX_PREFS) mergedPrefs.takeLast(MAX_PREFS) else mergedPrefs

            val next = data.copy(
                preferredStyle = preferredStyle,
                pacing = pacing,
                defaultTarget = defaultTarget,
                favoriteTransitions = favoriteTransitions.toList(),
                dislikedTransitions = dislikedTransitions.toList(),
                captionStyle = captionStyle,
                captionColor = captionColor,
                colorPreset = colorPreset,
                preferredEffects = preferredEffects.toList(),
                dislikedEffects = dislikedEffects.toList(),
                glitchLevel = glitchLevel,
                customPreferences = trimmedPrefs,
            )
            if (next != data) {
                data = next
                saveLocked()
                revision++
                savedAny = true
            }
        }
        if (savedAny) notifyListeners()
        return confirmations.distinct()
    }

    /** Human-readable summary for the Settings "What Mira Remembers" viewer. */
    fun viewerLines(): List<String> {
        val d = snapshot()
        val lines = mutableListOf<String>()
        lines.add("Default editor: ${d.defaultTarget}")
        lines.add(
            "Editing style: ${if (d.preferredStyle == "fast") "Fast / energetic" else "Cinematic / smooth"} · " +
                "Pacing: ${capitalizeWord(d.pacing)}",
        )
        val glitchText = when {
            d.glitchLevel <= 0.05 -> "Off"
            d.glitchLevel < 0.6 -> "${Math.round(d.glitchLevel * 100)}% (low)"
            d.glitchLevel < 0.95 -> "${Math.round(d.glitchLevel * 100)}%"
            else -> "Full"
        }
        lines.add("Glitch usage: $glitchText")
        if (d.favoriteTransitions.isNotEmpty()) {
            lines.add("Favorite transitions: ${d.favoriteTransitions.joinToString(", ") { transitionLabel(it) }}")
        } else {
            lines.add("Favorite transitions: none set yet")
        }
        if (d.dislikedTransitions.isNotEmpty()) {
            lines.add("Avoided transitions: ${d.dislikedTransitions.joinToString(", ") { transitionLabel(it) }}")
        }
        val captionLine = buildString {
            append("Caption style: ${capitalizeWord(d.captionStyle)}")
            if (d.captionColor.isNotBlank()) append(" · Color: ${capitalizeWord(d.captionColor)}")
        }
        lines.add(captionLine)
        lines.add("Color preset: ${colorPresetLabel(d.colorPreset)}")
        if (d.preferredEffects.isNotEmpty()) lines.add("Preferred effects: ${d.preferredEffects.joinToString(", ")}")
        if (d.dislikedEffects.isNotEmpty()) lines.add("Avoided effects: ${d.dislikedEffects.joinToString(", ")}")
        if (d.customPreferences.isEmpty()) {
            lines.add("Learned from chat: kuch nahi — bolo \"mujhe glitch zyada nahi pasand\"")
        } else {
            lines.add("Learned from chat (${d.customPreferences.size}):")
            d.customPreferences.takeLast(6).forEach { p ->
                lines.add("• \"${p.source.take(48)}\" → ${p.kind.replace('_', ' ')}: ${p.value}")
            }
        }
        if (d.history.isEmpty()) {
            lines.add("Past edits: none yet")
        } else {
            lines.add("Past edits (${d.history.size}):")
            d.history.takeLast(5).reversed().forEach { e ->
                val sizePart = if (e.outputDurationSeconds > 0.0) {
                    " · ${fmt2(e.outputDurationSeconds)}s / ${formatMb(e.outputSizeBytes)} MB"
                } else {
                    ""
                }
                lines.add("• ${e.target} · ${e.status} · ${e.cuts} cuts / ${e.beats} beats$sizePart")
                if (e.selfFixes.isNotEmpty()) lines.add("  auto-fix: ${e.selfFixes.first().take(70)}")
            }
        }
        return lines
    }

    private fun saveLocked() {
        val file = fileRef ?: return
        runCatching {
            val json = serializeData(data).toString(2)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(file)) {
                file.writeText(json)
                tmp.delete()
            }
        }
    }

    private fun serializeData(d: MiraMemoryData): JSONObject {
        val root = JSONObject()
        root.put("version", 1)
        root.put("preferredStyle", d.preferredStyle)
        root.put("defaultTarget", d.defaultTarget)
        root.put("pacing", d.pacing)
        root.put("favoriteTransitions", JSONArray(d.favoriteTransitions))
        root.put("dislikedTransitions", JSONArray(d.dislikedTransitions))
        root.put("captionStyle", d.captionStyle)
        root.put("captionColor", d.captionColor)
        root.put("colorPreset", d.colorPreset)
        root.put("preferredEffects", JSONArray(d.preferredEffects))
        root.put("dislikedEffects", JSONArray(d.dislikedEffects))
        root.put("glitchLevel", d.glitchLevel)

        val prefs = JSONArray()
        for (p in d.customPreferences) {
            prefs.put(
                JSONObject().apply {
                    put("kind", p.kind)
                    put("value", p.value)
                    put("source", p.source)
                    put("timestamp", p.timestamp)
                },
            )
        }
        root.put("customPreferences", prefs)

        val history = JSONArray()
        for (e in d.history) {
            history.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("timestamp", e.timestamp)
                    put("goal", e.goal)
                    put("target", e.target)
                    put("status", e.status)
                    put("summary", e.summary)
                    put("cuts", e.cuts)
                    put("beats", e.beats)
                    put("plannedDuration", e.plannedDuration)
                    put("outputDurationSeconds", e.outputDurationSeconds)
                    put("outputSizeBytes", e.outputSizeBytes)
                    put("effects", JSONArray(e.effects))
                    put("colorPreset", e.colorPreset)
                    put("captionStyle", e.captionStyle)
                    put("style", e.style)
                    put("glitchLevel", e.glitchLevel)
                    put("favoriteTransitions", JSONArray(e.favoriteTransitions))
                    put("selfFixes", JSONArray(e.selfFixes))
                    put("suggestions", JSONArray(e.suggestions))
                    put("outputUri", e.outputUri)
                },
            )
        }
        root.put("history", history)
        return root
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val value = array.optString(i, "")
            if (value.isNotBlank()) out.add(value)
        }
        return out
    }

    private fun parseData(raw: String): MiraMemoryData {
        return runCatching {
            val root = JSONObject(raw)
            val prefs = mutableListOf<RememberedPreference>()
            root.optJSONArray("customPreferences")?.let { array ->
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val kind = obj.optString("kind", "")
                    val value = obj.optString("value", "")
                    if (kind.isBlank() || value.isBlank()) continue
                    prefs.add(
                        RememberedPreference(
                            kind = kind,
                            value = value,
                            source = obj.optString("source", ""),
                            timestamp = obj.optLong("timestamp", 0L),
                        ),
                    )
                }
            }
            val history = mutableListOf<EditHistoryEntry>()
            root.optJSONArray("history")?.let { array ->
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "")
                    val target = obj.optString("target", "")
                    if (id.isBlank() || target.isBlank()) continue
                    history.add(
                        EditHistoryEntry(
                            id = id,
                            timestamp = obj.optLong("timestamp", 0L),
                            goal = obj.optString("goal", ""),
                            target = target,
                            status = obj.optString("status", ""),
                            summary = obj.optString("summary", ""),
                            cuts = obj.optInt("cuts", 0),
                            beats = obj.optInt("beats", 0),
                            plannedDuration = obj.optDouble("plannedDuration", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                            outputDurationSeconds = obj.optDouble("outputDurationSeconds", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                            outputSizeBytes = obj.optLong("outputSizeBytes", 0L),
                            effects = stringList(obj.optJSONArray("effects")),
                            colorPreset = obj.optString("colorPreset", "auto"),
                            captionStyle = obj.optString("captionStyle", "reels"),
                            style = obj.optString("style", "cinematic"),
                            glitchLevel = (obj.optDouble("glitchLevel", 1.0).takeIf { !it.isNaN() } ?: 1.0).coerceIn(0.0, 1.0),
                            favoriteTransitions = stringList(obj.optJSONArray("favoriteTransitions")),
                            selfFixes = stringList(obj.optJSONArray("selfFixes")),
                            suggestions = stringList(obj.optJSONArray("suggestions")),
                            outputUri = obj.optString("outputUri", ""),
                        ),
                    )
                }
            }
            val rawGlitch = root.optDouble("glitchLevel", 1.0)
            MiraMemoryData(
                preferredStyle = normalizeMemoryStyle(root.optString("preferredStyle", "cinematic")),
                defaultTarget = normalizeMemoryTarget(root.optString("defaultTarget", "Auto-Render")),
                pacing = normalizeMemoryPacing(root.optString("pacing", "medium")),
                favoriteTransitions = stringList(root.optJSONArray("favoriteTransitions")),
                dislikedTransitions = stringList(root.optJSONArray("dislikedTransitions")),
                captionStyle = normalizeMemoryCaptionStyle(root.optString("captionStyle", "reels")),
                captionColor = root.optString("captionColor", ""),
                colorPreset = normalizeMemoryColorPreset(root.optString("colorPreset", "auto")),
                preferredEffects = stringList(root.optJSONArray("preferredEffects")).filter { it in MIRA_FX_NAMES },
                dislikedEffects = stringList(root.optJSONArray("dislikedEffects")).filter { it in MIRA_FX_NAMES },
                glitchLevel = (if (rawGlitch.isNaN()) 1.0 else clamp(rawGlitch, 0.0, 1.0)),
                customPreferences = prefs.takeLast(MAX_PREFS),
                history = history.takeLast(MAX_HISTORY),
            )
        }.getOrElse { MiraMemoryData() }
    }
}
